/* Implements the oracle's derivation runner: recipes, fixtures, the drift check and the table extractor. */
package com.github.auties00.mlow.oracle;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Runs derivations on the pinned builds, checks that the builds agree (the drift check), and writes or checks the
 * fixtures, the manifest and the heap tables.
 *
 * <p>Usage: {@code Derive [--builds nov,sep] [--recipes all|name,...] [--fixtures DIR] [--probes DIR] [--tables DIR]
 * [--check] [--interpret]}, or {@code Derive --split [--fixtures DIR] [--probes DIR]}; a name ending in
 * {@code .recipe} is read from that file. Every selected recipe runs on every selected build, each from the state
 * right after {@code smpl_global_init} ({@link OracleSession#restore()}), so a recipe's fixture does not depend on
 * what else ran: new recipes can be derived alone, and the manifest keeps the entries of the recipes not run. The
 * first build listed writes the files; every other build must give the same payload, byte for byte, or the run
 * reports the first difference and exits with status 2 without writing anything. With {@code --check}, nothing is
 * written: the payloads are compared with the manifest and the table files, and any difference exits with status 3.
 * The builds are found through {@code MLOW_SNAPSHOT_STORE} or {@code MLOW_ORACLE_DIR} ({@link OracleBuilds}); a
 * selected build that neither holds fails the run before anything is derived, with a message naming both.
 *
 * <p>The fixtures go to {@code codec/src/test/resources/fixtures} and the tables to
 * {@code codec/src/main/resources/com/github/auties00/mlow/internal/tables} by default, relative to the working
 * directory (the repository's root). Each payload is written in two parts ({@link Fixture#split}): the stream part
 * to the fixtures directory, and the probe part, when the recipe probes, to the probes directory: by default the
 * fixtures directory itself when it is not the committed one, and else the {@code probes} directory of the local test
 * data ({@code MLOW_TESTDATA}, or {@code ~/.mlow/testdata}), from which
 * {@code tools/testdata/testdata.py pack} builds the hosted archives. The manifest records the hash of the whole
 * payload (the one the builds agree on) and of each part. {@code --split} derives nothing: it splits the fixtures of
 * the fixtures directory that still hold probe records, after checking each against the manifest. The module itself
 * is never written anywhere.
 */
public final class Derive {
    private static final String DEFAULT_FIXTURES = "codec/src/test/resources/fixtures";
    private static final String DEFAULT_TABLES = "codec/src/main/resources/com/github/auties00/mlow/internal/tables";
    /** The file name suffix of a stream part. */
    static final String STREAM_SUFFIX = ".mlfx.gz";
    /** The file name suffix of a probe part. */
    static final String PROBES_SUFFIX = ".probes.mlfx.gz";
    private static final int APPLICATION_VOIP = 2048;
    private static final int GET_FINAL_RANGE = 4031;

    private Derive() {
    }

    /**
     * Runs the derivations.
     *
     * @param args the options
     * @throws Exception if a build, a recipe or a file cannot be read or written
     */
    public static void main(String[] args) throws Exception {
        List<String> builds = List.of("nov", "sep");
        String recipeArg = "all";
        Path fixtures = Path.of(DEFAULT_FIXTURES);
        Path tables = Path.of(DEFAULT_TABLES);
        Path probes = null;
        boolean check = false;
        boolean compile = true;
        boolean split = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--builds" -> builds = List.of(args[++i].split(","));
                case "--recipes" -> recipeArg = args[++i];
                case "--fixtures" -> fixtures = Path.of(args[++i]);
                case "--probes" -> probes = Path.of(args[++i]);
                case "--tables" -> tables = Path.of(args[++i]);
                case "--check" -> check = true;
                case "--interpret" -> compile = false;
                case "--split" -> split = true;
                default -> throw new IllegalArgumentException("unknown option " + args[i]);
            }
        }
        if (probes == null) {
            // beside a development fixtures directory, so that its derivations never overwrite the test data's parts
            var committed = Path.of(DEFAULT_FIXTURES).toAbsolutePath().normalize();
            probes = fixtures.toAbsolutePath().normalize().equals(committed) ? defaultProbes() : fixtures;
        }
        if (split) {
            splitExisting(fixtures, probes);
            return;
        }
        List<Recipe> recipes = new ArrayList<>();
        for (String name : recipeArg.equals("all") ? Recipe.names() : List.of(recipeArg.split(","))) {
            recipes.add(Recipe.load(name));
        }
        for (Recipe r : recipes) {
            if (r.kind().equals("rodata") && (builds.size() < 2 || !builds.contains(RODATA_REFERENCE))) {
                throw new IllegalArgumentException(r.name() + ": rodata ranges are addresses in build "
                        + RODATA_REFERENCE + ", checked against a second build");
            }
        }
        Set<String> probed = new LinkedHashSet<>();
        for (Recipe r : recipes) {
            for (Recipe.Probe p : r.probes()) {
                probed.add(p.role());
            }
        }
        for (String build : builds) {
            OracleBuilds.Build pinned = OracleBuilds.pinned(build);
            if (OracleBuilds.locate(pinned).isEmpty()) {
                throw new IOException(OracleBuilds.missing(pinned));
            }
        }
        Map<String, Map<String, Result>> results = new LinkedHashMap<>();
        for (String build : builds) {
            long t0 = System.nanoTime();
            OracleSession session = OracleSession.open(build, probed, compile);
            System.out.printf("%s: instantiated and initialized in %.0f s%n", build, (System.nanoTime() - t0) / 1e9);
            Map<String, Result> byRecipe = new LinkedHashMap<>();
            for (Recipe r : recipes) {
                long t1 = System.nanoTime();
                session.restore();
                Result result = switch (r.kind()) {
                    case "stream" -> stream(session, r);
                    case "rodata" -> rawStatics(session);
                    default -> rawTables(session);
                };
                if (!session.importCallsSince().isEmpty()) {
                    throw new IOException(r.name() + " on " + build + " reached imports " + session.importCallsSince()
                            + ": the host's state would leak into the fixture");
                }
                byRecipe.put(r.name(), result);
                System.out.printf("%s %s: %s, %.1f s%n", build, r.name(), result.summary,
                        (System.nanoTime() - t1) / 1e9);
            }
            results.put(build, byRecipe);
        }
        String first = builds.get(0);
        for (Recipe r : recipes) {
            if (r.kind().equals("rodata")) {
                if (!builds.contains(RODATA_REFERENCE)) {
                    throw new IOException(r.name() + ": rodata ranges are addresses in build " + RODATA_REFERENCE);
                }
                if (builds.size() < 2) {
                    throw new IOException(r.name() + ": rodata ranges are checked by comparing two builds");
                }
                byte[] reference = results.get(RODATA_REFERENCE).get(r.name()).raw.statics();
                Map<String, byte[]> statics = new LinkedHashMap<>();
                for (String b : builds) {
                    statics.put(b, results.get(b).get(r.name()).raw.statics());
                    results.get(b).put(r.name(), rodata(r, reference, statics.get(b), b.equals(RODATA_REFERENCE)));
                }
                if (!codeCheck(r, reference, statics)) {
                    System.out.println("the builds' code reads different static data; nothing written");
                    System.exit(2);
                }
            }
            if (r.kind().equals("tables")) {
                // A fixed reference order (sorted ids), so the tables do not depend on the order of --builds.
                List<String> sorted = builds.stream().sorted().toList();
                List<RawTables> raw = new ArrayList<>();
                for (String b : sorted) {
                    raw.add(results.get(b).get(r.name()).raw);
                }
                for (int i = 0; i < sorted.size(); i++) {
                    results.get(sorted.get(i)).put(r.name(), tables(r, raw, i));
                }
            }
        }
        boolean drift = false;
        for (Recipe r : recipes) {
            byte[] reference = results.get(first).get(r.name()).payload;
            for (String other : builds.subList(1, builds.size())) {
                byte[] payload = results.get(other).get(r.name()).payload;
                String difference = firstDifference(reference, payload);
                if (difference != null) {
                    drift = true;
                    System.out.printf("DRIFT %s: %s and %s differ: %s%n", r.name(), first, other, difference);
                }
            }
        }
        if (drift) {
            System.out.println("the builds disagree; nothing written");
            System.exit(2);
        }
        System.out.printf("drift check: %s give identical payloads on %d derivations%n", builds, recipes.size());
        Manifest manifest = Manifest.read(fixtures.resolve("manifest.json"));
        boolean mismatch = false;
        boolean skippedTables = false;
        for (Recipe r : recipes) {
            Result result = results.get(first).get(r.name());
            if (r.kind().equals("rodata")) {
                mismatch |= writeRodata(tables, r, results, check, builds);
                continue;
            }
            if (r.kind().equals("tables")) {
                if (builds.size() < 2) {
                    System.out.println("tables: pointers are told from data by comparing two builds; with one build "
                            + "the tables are neither written nor checked");
                    skippedTables = true;
                    continue;
                }
                mismatch |= writeTables(tables, r, result, check, builds.stream().sorted().toList());
            } else {
                String sha = Fixture.sha256(result.payload);
                if (check) {
                    String recorded = manifest.payloadSha(r.name());
                    if (!sha.equals(recorded)) {
                        System.out.printf("CHECK %s: payload %s, manifest %s%n", r.name(), sha, recorded);
                        mismatch = true;
                    }
                    // the stored parts: the stream part's hash, and the probe part's file and hash
                    Map<String, Object> entry = manifest.entry(r.name());
                    Fixture.Split parts = Fixture.split(result.payload);
                    Map<String, Object> expected = new LinkedHashMap<>();
                    expected.put("recipe", r.name());
                    Manifest.parts(expected, parts);
                    for (String key : List.of("file_sha256", "probes_file", "probes_sha256")) {
                        Object want = expected.get(key);
                        Object have = entry == null ? null : entry.get(key);
                        if (want == null ? have != null : !want.equals(have)) {
                            System.out.printf("CHECK %s: %s %s, manifest %s%n", r.name(), key, want, have);
                            mismatch = true;
                        }
                    }
                } else {
                    Fixture.Split parts = Fixture.split(result.payload);
                    writePart(fixtures.resolve(r.name() + STREAM_SUFFIX), parts.stream());
                    if (parts.probes() != null) {
                        writePart(probes.resolve(r.name() + PROBES_SUFFIX), parts.probes());
                    }
                    manifest.put(r, result, sha, builds, parts);
                }
            }
        }
        if (check) {
            System.out.println(mismatch ? "check failed" : skippedTables ? "check passed, tables not checked"
                    : "check passed");
            System.exit(mismatch ? 3 : 0);
        }
        if (recipeArg.equals("all")) {
            manifest.prune(recipes, fixtures, probes);
        }
        List<OracleBuilds.Build> pinned = new ArrayList<>();
        for (String b : builds) {
            pinned.add(OracleBuilds.pinned(b));
        }
        manifest.write(fixtures.resolve("manifest.json"), pinned);
    }

    /** The local test data's probes directory: {@code MLOW_TESTDATA}, or {@code ~/.mlow/testdata}, then probes. */
    private static Path defaultProbes() {
        String root = System.getenv("MLOW_TESTDATA");
        Path base = root == null || root.isBlank()
                ? Path.of(System.getProperty("user.home"), ".mlow", "testdata") : Path.of(root);
        return base.resolve("probes");
    }

    /** Reads the payload of a fixture file. */
    private static byte[] readPart(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return Fixture.read(in);
        }
    }

    /**
     * Writes one part of a payload, unless the file already holds that payload (an unchanged payload keeps its
     * file, whatever deflater wrote it), and reads it back.
     */
    private static void writePart(Path file, byte[] payload) throws IOException {
        String sha = Fixture.sha256(payload);
        if (Files.isRegularFile(file) && Fixture.sha256(readPart(file)).equals(sha)) {
            return;
        }
        Files.createDirectories(file.toAbsolutePath().getParent());
        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        Fixture.write(payload, gz);
        Files.write(file, gz.toByteArray());
        if (!Fixture.sha256(readPart(file)).equals(sha)) {
            throw new IOException(file + ": the file read back differs from the payload written");
        }
    }

    /**
     * Splits the fixtures of a directory that still hold their whole payload, as the manifest records it, into their
     * stream and probe parts, and records the parts in the manifest. A fixture already split is left alone; one that
     * matches neither hash stops the run before anything is written.
     */
    private static void splitExisting(Path fixtures, Path probes) throws IOException {
        Path file = fixtures.resolve("manifest.json");
        Manifest manifest = Manifest.read(file);
        Map<String, Fixture.Split> pending = new LinkedHashMap<>();
        for (String recipe : manifest.recipes()) {
            Map<String, Object> e = manifest.entry(recipe);
            byte[] payload = readPart(fixtures.resolve((String) e.get("file")));
            String sha = Fixture.sha256(payload);
            if (sha.equals(e.get("payload_sha256"))) {
                pending.put(recipe, Fixture.split(payload));
            } else if (!sha.equals(e.get("file_sha256"))) {
                throw new IOException(recipe + ": payload " + sha + " is neither the manifest's payload nor its"
                        + " stream part; nothing written");
            }
        }
        int split = 0;
        for (Map.Entry<String, Fixture.Split> p : pending.entrySet()) {
            Map<String, Object> e = manifest.entry(p.getKey());
            Fixture.Split parts = p.getValue();
            writePart(fixtures.resolve((String) e.get("file")), parts.stream());
            if (parts.probes() != null) {
                writePart(probes.resolve(p.getKey() + PROBES_SUFFIX), parts.probes());
                split++;
            }
            Manifest.parts(e, parts);
        }
        manifest.write(file, List.of());
        System.out.printf("%d fixtures with probe records split, %d whole payloads recorded, %d already split%n",
                split, pending.size(), manifest.recipes().size() - pending.size());
    }

    /** The outcome of one recipe on one build. */
    record Result(byte[] payload, Map<String, Object> facts, String summary, RawTables raw) {
        Result(byte[] payload, Map<String, Object> facts, String summary) {
            this(payload, facts, summary, null);
        }
    }

    /** The heap tables of one build as read, before pointers are told apart from data. */
    record RawTables(List<long[]> allocations, List<byte[]> bytes, byte[] statics) {
    }

    /** The build whose addresses a rodata recipe names. */
    private static final String RODATA_REFERENCE = "nov";

    /**
     * Extracts the ranges of a rodata recipe from one build's static data. The ranges are named by their addresses
     * in the reference build; in another build each is found by searching its static data for the same bytes, so a
     * build whose data differs gives a different payload, which the drift check reports.
     */
    private static Result rodata(Recipe r, byte[] reference, byte[] statics, boolean isReference) {
        Fixture.Writer payload = new Fixture.Writer();
        List<Object> found = new ArrayList<>();
        int total = 0;
        for (Recipe.Range range : r.ranges()) {
            if (range.address() + range.length() > reference.length) {
                throw new IllegalArgumentException(range.name() + " lies outside the static data");
            }
            byte[] want = java.util.Arrays.copyOfRange(reference, range.address(), range.address() + range.length());
            int at = isReference ? range.address() : indexOf(statics, want);
            payload.record(Fixture.TABLE, new Fixture.Body().u16(found.size())
                    .bytes(at < 0 ? new byte[range.length()] : want).build());
            found.add(at);
            total += range.length();
        }
        return new Result(payload.payload(), Map.of("addresses", found), r.ranges().size() + " ranges, " + total
                + " bytes");
    }

    /** For each build, the address in that build at which its code reads each rodata range, or -1. */
    private static final Map<String, Map<String, List<Integer>>> CODE_ADDRESSES = new LinkedHashMap<>();

    /**
     * Proves that every build's code reads the rodata ranges' bytes. The ranges are merged into contiguous areas, and
     * every constant or memory offset of a function of the reference build's stage map that falls in an area starts
     * a segment, which runs to the next such constant or the area's end. For each segment and each function
     * addressing its start, the function of the same role in the other build (or, for a role the other build
     * inlined, any of its mapped functions) must hold the start shifted by a distance {@code d}, and the other
     * build's static data must hold the segment's bytes at the start plus {@code d}; every segment starting in one
     * range must be read at one and the same {@code d}. Bytes of an area before its first addressed segment fail
     * the check, unless the range is reached through a pointer table (its name ends in {@code _by_pointer}).
     *
     * @return whether every addressed segment is read with the same bytes by every build
     */
    private static boolean codeCheck(Recipe r, byte[] reference, Map<String, byte[]> statics) throws IOException {
        FunctionMap refMap = FunctionMap.load(RODATA_REFERENCE);
        CodeConstants refCode = CodeConstants.read(OracleBuilds.read(OracleBuilds.pinned(RODATA_REFERENCE)));
        List<long[]> areas = new ArrayList<>();
        for (Recipe.Range range : r.ranges()) {
            long lo = range.address();
            long hi = lo + range.length();
            if (!areas.isEmpty() && areas.getLast()[1] == lo) {
                areas.getLast()[1] = hi;
            } else {
                areas.add(new long[]{lo, hi});
            }
        }
        TreeMap<Long, List<FunctionMap.Row>> starts = new TreeMap<>();
        for (FunctionMap.Row row : refMap.rows()) {
            for (long c : new LinkedHashSet<>(refCode.constants(row.index()))) {
                for (long[] area : areas) {
                    if (c >= area[0] && c < area[1]) {
                        starts.computeIfAbsent(c, k -> new ArrayList<>()).add(row);
                    }
                }
            }
        }
        boolean ok = true;
        for (String b : statics.keySet()) {
            List<Integer> proven = new ArrayList<>();
            if (b.equals(RODATA_REFERENCE)) {
                for (Recipe.Range range : r.ranges()) {
                    proven.add(range.address());
                }
                CODE_ADDRESSES.computeIfAbsent(b, k -> new LinkedHashMap<>()).put(r.name(), proven);
                continue;
            }
            FunctionMap map = FunctionMap.load(b);
            CodeConstants code = CodeConstants.read(OracleBuilds.read(OracleBuilds.pinned(b)));
            Map<String, Set<Long>> byRole = new LinkedHashMap<>();
            Set<Long> everywhere = new java.util.HashSet<>();
            for (FunctionMap.Row row : map.rows()) {
                Set<Long> constants = new java.util.HashSet<>(code.constants(row.index()));
                byRole.put(row.role(), constants);
                everywhere.addAll(constants);
            }
            byte[] other = statics.get(b);
            long unaddressed = 0;
            int segments = 0;
            // Per range, the shifts at which every segment starting in it is read with the same bytes.
            List<Set<Long>> shifts = new ArrayList<>();
            for (int i = 0; i < r.ranges().size(); i++) {
                shifts.add(null);
            }
            for (long[] area : areas) {
                Long first = starts.ceilingKey(area[0]);
                long head = first == null || first >= area[1] ? area[1] : first;
                if (head > area[0] && !unaddressedAllowed(r, area[0])) {
                    ok = false;
                    System.out.printf("DRIFT %s at %d: %d bytes no mapped function addresses; trim the range%n",
                            r.name(), area[0], head - area[0]);
                }
                unaddressed += head - area[0];
                for (Long c = first; c != null && c < area[1]; c = starts.higherKey(c)) {
                    Long next = starts.higherKey(c);
                    long end = next == null || next > area[1] ? area[1] : next;
                    byte[] want = java.util.Arrays.copyOfRange(reference, (int) (long) c, (int) end);
                    segments++;
                    int range = rangeOf(r, c);
                    for (FunctionMap.Row row : starts.get(c)) {
                        Set<Long> candidates = byRole.getOrDefault(row.role(), everywhere);
                        Set<Long> found = new java.util.TreeSet<>();
                        for (long at : candidates) {
                            if (at < 0 || at + want.length > other.length) {
                                continue;
                            }
                            if (java.util.Arrays.equals(want, java.util.Arrays.copyOfRange(other, (int) at,
                                    (int) at + want.length))) {
                                found.add(at - c);
                            }
                        }
                        if (shifts.get(range) == null) {
                            shifts.set(range, found);
                        } else {
                            shifts.get(range).retainAll(found);
                        }
                        if (shifts.get(range).isEmpty()) {
                            ok = false;
                            System.out.printf("DRIFT %s at %d (%d bytes): build %s's %s reads other bytes than the "
                                    + "rest of range %s%n", r.name(), c, want.length, b,
                                    byRole.containsKey(row.role()) ? row.role() : "code (" + row.role()
                                            + " is inlined there)", r.ranges().get(range).name());
                        }
                    }
                }
            }
            for (int i = 0; i < r.ranges().size(); i++) {
                Set<Long> range = shifts.get(i);
                if (range != null && range.size() > 1) {
                    ok = false;
                    System.out.printf("DRIFT %s range %s: build %s's code reads it at %d shifts%n", r.name(),
                            r.ranges().get(i).name(), b, range.size());
                }
                proven.add(range == null || range.isEmpty() ? -1
                        : (int) (r.ranges().get(i).address() + range.iterator().next()));
            }
            System.out.printf("%s: %d addressed segments read with the same bytes by build %s; %d bytes before any "
                    + "addressed segment%n", r.name(), segments, b, unaddressed);
            CODE_ADDRESSES.computeIfAbsent(b, k -> new LinkedHashMap<>()).put(r.name(), proven);
        }
        return ok;
    }

    /** The index of the range holding an address. */
    private static int rangeOf(Recipe r, long address) {
        for (int i = 0; i < r.ranges().size(); i++) {
            Recipe.Range range = r.ranges().get(i);
            if (address >= range.address() && address < range.address() + range.length()) {
                return i;
            }
        }
        throw new IllegalStateException("no range holds " + address);
    }

    /**
     * Tells whether an area may start with bytes no mapped function addresses: its range's name ends in
     * {@code _by_pointer}, for tables the code reaches only through a pointer table in static data.
     */
    private static boolean unaddressedAllowed(Recipe r, long address) {
        return r.ranges().get(rangeOf(r, address)).name().endsWith("_by_pointer");
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    @SuppressWarnings("unchecked")
    private static boolean writeRodata(Path dir, Recipe r, Map<String, Map<String, Result>> results, boolean check,
                                       List<String> builds) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (Fixture.Record rec : Fixture.records(results.get(RODATA_REFERENCE).get(r.name()).payload)) {
            all.write(rec.payload(), 2, rec.payload().length - 2);
        }
        byte[] bytes = all.toByteArray();
        StringBuilder tsv = new StringBuilder();
        tsv.append("# Ranges of the module's static data (recipe ").append(r.name()).append(", ")
                .append(r.sha256(), 0, 12).append("), concatenated in ").append(r.name()).append(".bin.\n")
                .append("# Identical in builds ").append(String.join(" and ", builds))
                .append(" in the sense of the drift check: each range's bytes occur in every build (column <build>:\n")
                .append("# the first occurrence outside the reference build). Column <build>_code is where that\n")
                .append("# build's code reads the range: each address a mapped function of the reference build uses\n")
                .append("# inside the ranges starts a segment, which the paired function of the other build (any\n")
                .append("# mapped one where the role is inlined) reads with the same bytes, at one shift per range\n")
                .append("# (-1: no mapped function addresses the range).\n")
                .append("name\toffset\tbytes\tsha256");
        for (String b : builds) {
            tsv.append('\t').append(b);
        }
        for (String b : builds) {
            tsv.append('\t').append(b).append("_code");
        }
        tsv.append('\n');
        int offset = 0;
        List<Recipe.Range> ranges = r.ranges();
        for (int i = 0; i < ranges.size(); i++) {
            Recipe.Range range = ranges.get(i);
            tsv.append(range.name()).append('\t').append(offset).append('\t').append(range.length()).append('\t')
                    .append(Fixture.sha256(java.util.Arrays.copyOfRange(bytes, offset, offset + range.length())));
            for (String b : builds) {
                tsv.append('\t').append(((List<Object>) results.get(b).get(r.name()).facts.get("addresses")).get(i));
            }
            for (String b : builds) {
                tsv.append('\t').append(CODE_ADDRESSES.get(b).get(r.name()).get(i));
            }
            tsv.append('\n');
            offset += range.length();
        }
        Path bin = dir.resolve(r.name() + ".bin");
        Path index = dir.resolve(r.name() + ".tsv");
        if (check) {
            boolean same = Files.isRegularFile(bin) && java.util.Arrays.equals(Files.readAllBytes(bin), bytes)
                    && Files.isRegularFile(index) && Files.readString(index).equals(tsv.toString());
            if (!same) {
                System.out.println("CHECK " + r.name() + " differs");
            }
            return !same;
        }
        Files.createDirectories(dir);
        Files.write(bin, bytes);
        Files.writeString(index, tsv.toString());
        return false;
    }

    /** The low memory the static data of every pinned build lies in, searched whole for rodata ranges. */
    private static final int STATIC_SEARCH = 1 << 21;

    private static Result rawStatics(OracleSession s) {
        return new Result(new byte[0], Map.of(), "static data", new RawTables(List.of(), List.of(),
                s.memory().readBytes(0, STATIC_SEARCH)));
    }

    private static Result rawTables(OracleSession s) {
        List<byte[]> bytes = new ArrayList<>();
        long total = 0;
        long heapStart = Long.MAX_VALUE;
        for (long[] a : s.initAllocations()) {
            bytes.add(s.memory().readBytes((int) a[0], (int) a[1]));
            total += a[1];
            heapStart = StrictMath.min(heapStart, a[0]);
        }
        return new Result(new byte[0], Map.of(), s.initAllocations().size() + " tables, " + total + " bytes", 
                new RawTables(s.initAllocations(), bytes, s.memory().readBytes(0, (int) heapStart)));
    }

    private static String firstDifference(byte[] a, byte[] b) throws IOException {
        if (java.util.Arrays.equals(a, b)) {
            return null;
        }
        List<Fixture.Record> ra = Fixture.records(a);
        List<Fixture.Record> rb = Fixture.records(b);
        String section = "";
        for (int i = 0; i < StrictMath.min(ra.size(), rb.size()); i++) {
            Fixture.Record x = ra.get(i);
            Fixture.Record y = rb.get(i);
            if (x.type() == Fixture.SECTION) {
                section = new String(x.payload(), StandardCharsets.UTF_8);
            }
            if (x.type() != y.type() || !java.util.Arrays.equals(x.payload(), y.payload())) {
                return "record " + i + " (type " + x.type() + "/" + y.type() + ") in section '" + section + "'";
            }
        }
        return "record counts " + ra.size() + " and " + rb.size();
    }

    private static Result stream(OracleSession s, Recipe r) throws IOException {
        Fixture.Writer w = new Fixture.Writer();
        int channels = r.rightSignal().isEmpty() ? 1 : 2;
        short[] input = input(r, r.encoderRate());
        String inputSha = OracleBuilds.sha256(new Fixture.Body().s16(input, input.length).build());
        w.text(Fixture.META, "recipe=" + r.name() + "\nrecipe_sha256=" + r.sha256() + "\nsignal=" + r.signal()
                + (channels == 2 ? "\nsignal.right=" + r.rightSignal() : "")
                + "\nencoder.rate=" + r.encoderRate() + "\nencoder.frame_ms=" + r.frameMsText()
                + (r.maxBytes() != 4000 ? "\nencoder.max_bytes=" + r.maxBytes() : "")
                + (r.decoderChannels() != 1 ? "\ndecoder.channels=" + r.decoderChannels() : "") + "\ninput_sha256="
                + inputSha + "\n");
        for (int i = 0; i < r.probes().size(); i++) {
            w.record(Fixture.PROBE_DEF, new Fixture.Body().u16(i)
                    .bytes(r.probes().get(i).spec().getBytes(StandardCharsets.UTF_8)).build());
        }
        w.record(Fixture.INPUT, new Fixture.Body().s16(input, input.length).build());
        ProbeWriter probes = new ProbeWriter(s, r, w);
        s.sink(probes);
        boolean firstPass = true;
        int frame = r.frameSamples(r.encoderRate());
        int count = input.length / channels / frame;
        Map<String, SortedMap<Integer, ?>> byKey = Map.of("encoder.append", r.encoderAppend(), "decoder.packet",
                r.decoderPackets(), "encoder.schedule", r.schedule(), "encoder.switch", r.encoderSwitch());
        for (Map.Entry<String, SortedMap<Integer, ?>> e : byKey.entrySet()) {
            SortedMap<Integer, ?> byPacket = e.getValue();
            if (!byPacket.isEmpty() && (byPacket.firstKey() < 0 || byPacket.lastKey() >= count)) {
                throw new IOException(r.name() + ": " + e.getKey() + " names a packet outside 0 to " + (count - 1));
            }
        }
        w.text(Fixture.SECTION, "encode");
        probes.section(r.probeSections().contains("encode"));
        int enc = s.encoderCreate(r.encoderRate(), channels, APPLICATION_VOIP);
        for (int[] c : r.encoderCtl()) {
            int ret = s.encoderCtl(enc, c[0], c[1]);
            if (ret != 0) {
                throw new IOException(r.name() + ": encoder request " + c[0] + "=" + c[1] + " returned " + ret);
            }
        }
        List<byte[]> packets = new ArrayList<>();
        Map<String, Integer> tocs = new TreeMap<>();
        short[] source = input;
        int sourceFrame = frame;
        for (int p = 0; p < count; p++) {
            Integer switchRate = r.encoderSwitch().get(p);
            if (switchRate != null) {
                enc = s.encoderCreate(switchRate, channels, APPLICATION_VOIP);
                for (int[] c : r.encoderCtl()) {
                    int ret = s.encoderCtl(enc, c[0], c[1]);
                    if (ret != 0) {
                        throw new IOException(r.name() + ": encoder request " + c[0] + "=" + c[1] + " returned " + ret);
                    }
                }
                source = input(r, switchRate);
                sourceFrame = r.frameSamples(switchRate);
            }
            for (int[] c : r.schedule().getOrDefault(p, List.of())) {
                int ret = s.encoderCtl(enc, c[0], c[1]);
                if (ret != 0) {
                    throw new IOException(r.name() + ": scheduled request " + c[0] + "=" + c[1] + " returned " + ret);
                }
            }
            probes.packet = p;
            byte[] packet = s.encode(enc, source, p * sourceFrame * channels, sourceFrame, channels, r.maxBytes());
            Integer append = r.encoderAppend().get(p);
            if (append != null && append < 0) {
                if (-append >= packet.length) {
                    throw new IOException(r.name() + ": packet " + p + " has " + packet.length + " bytes, "
                            + -append + " to drop");
                }
                packet = java.util.Arrays.copyOf(packet, packet.length + append);
            } else if (append != null) {
                byte[] longer = java.util.Arrays.copyOf(packet, packet.length + append);
                long state = 0x9E3779B97F4A7C15L * (p + 1);
                for (int i = packet.length; i < longer.length; i++) {
                    state += 0x9E3779B97F4A7C15L;
                    long z = state;
                    z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
                    z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
                    longer[i] = (byte) (z ^ (z >>> 31));
                }
                packet = longer;
            }
            byte[] given = r.decoderPackets().get(p);
            if (given != null) {
                packet = given.clone();
            }
            packets.add(packet);
            w.record(Fixture.PACKET, new Fixture.Body().i32(p).bytes(packet).build());
            w.record(Fixture.ENC_RANGE, new Fixture.Body().i32(p).i32(s.encoderGet(enc, GET_FINAL_RANGE)).build());
            tocs.merge(packet.length == 0 ? "empty" : String.format(Locale.ROOT, "0x%02x", packet[0] & 0xFF), 1, Integer::sum);
        }
        long decoded = 0;
        for (int rate : r.decoderRates()) {
            int out = r.frameSamples(rate);
            int max = rate * 120 / 1000 * StrictMath.max(1, r.frameTenths() / 1200 + 1);
            int outChannels = r.decoderChannels();
            short[] pcm = new short[max * outChannels];
            for (Recipe.Pass pass : r.passes()) {
                w.text(Fixture.SECTION, "decode " + rate + " " + pass.name());
                probes.section(r.probeSections().contains("all-decodes")
                        || (firstPass && r.probeSections().contains("first-decode")));
                firstPass = false;
                int dec = s.decoderCreate(rate, outChannels);
                for (int[] c : r.decoderCtl()) {
                    int ret = s.decoderCtl(dec, c[0], c[1]);
                    if (ret != 0) {
                        throw new IOException(r.name() + ": decoder request " + c[0] + "=" + c[1] + " returned " + ret);
                    }
                }
                int losses = 0;
                for (int p = 0; p < count; p++) {
                    probes.packet = p;
                    int flags = 0;
                    int n;
                    if (pass.lost(p)) {
                        flags = 1;
                        if (pass.mode().equals("gaps")) {
                            int tenths = pass.spans()[losses++ % pass.spans().length];
                            n = s.decode(dec, null, rate * tenths / 10000, false, outChannels, pcm);
                        } else if (pass.mode().equals("fec") && p + 1 < count && !pass.lost(p + 1)) {
                            flags |= 2;
                            n = s.decode(dec, packets.get(p + 1), out, true, outChannels, pcm);
                        } else {
                            n = s.decode(dec, null, out, false, outChannels, pcm);
                        }
                    } else {
                        n = s.decode(dec, packets.get(p), max, false, outChannels, pcm);
                    }
                    if (n < 0) {
                        throw new IOException(r.name() + ": opus_decode returned " + n + " at packet " + p + " in "
                                + rate + " " + pass.name());
                    }
                    w.record(Fixture.DEC_PCM, new Fixture.Body().i32(p).i32(n).u8(flags)
                            .s16(pcm, StrictMath.max(0, n) * outChannels).build());
                    w.record(Fixture.DEC_RANGE, new Fixture.Body().i32(p).i32(s.decoderGet(dec, GET_FINAL_RANGE))
                            .build());
                    decoded += StrictMath.max(0, n);
                }
            }
        }
        s.sink(null);
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("signal", r.signal());
        facts.put("input_sha256", inputSha);
        facts.put("packets", (long) count);
        facts.put("tocs", new LinkedHashMap<>(tocs));
        facts.put("probe_records", (long) w.count(Fixture.PROBE));
        long bytes = 0;
        for (byte[] p : packets) {
            bytes += p.length;
        }
        facts.put("packet_bytes", bytes);
        facts.put("decoded_samples", decoded);
        String summary = count + " packets, " + bytes + " bytes, TOCs " + tocs + ", " + decoded + " samples decoded, "
                + w.count(Fixture.PROBE) + " probe records";
        return new Result(w.payload(), facts, summary);
    }

    /**
     * Generates a recipe's input at a rate: its signal, or with a right signal the two interleaved, left first.
     */
    private static short[] input(Recipe r, int rate) {
        short[] left = Signals.generate(r.signal(), rate);
        if (r.rightSignal().isEmpty()) {
            return left;
        }
        short[] right = Signals.generate(r.rightSignal(), rate);
        int n = StrictMath.min(left.length, right.length);
        short[] out = new short[2 * n];
        for (int i = 0; i < n; i++) {
            out[2 * i] = left[i];
            out[2 * i + 1] = right[i];
        }
        return out;
    }

    /** Writes the probe records of the recipe's probes. */
    private static final class ProbeWriter implements OracleSession.ProbeSink {
        private final OracleSession session;
        private final Recipe recipe;
        private final Fixture.Writer writer;
        private final Map<Integer, List<Integer>> byFunction = new LinkedHashMap<>();
        private final int[] calls;
        private int packet;
        private boolean active;

        ProbeWriter(OracleSession session, Recipe recipe, Fixture.Writer writer) {
            this.session = session;
            this.recipe = recipe;
            this.writer = writer;
            for (int i = 0; i < recipe.probes().size(); i++) {
                byFunction.computeIfAbsent(session.map().index(recipe.probes().get(i).role()), k -> new ArrayList<>())
                        .add(i);
            }
            calls = new int[recipe.probes().size()];
        }

        void section(boolean active) {
            this.active = active;
            java.util.Arrays.fill(calls, 0);
        }

        @Override
        public void probe(int function, boolean exit, byte[] args, byte[] result) {
            List<Integer> ids = byFunction.get(function);
            if (ids == null || !active) {
                return;
            }
            for (int id : ids) {
                Recipe.Probe probe = recipe.probes().get(id);
                if (probe.exit() != exit) {
                    continue;
                }
                int call = calls[id]++;
                if (call >= recipe.probeLimit()) {
                    continue;
                }
                Fixture.Body b = new Fixture.Body().u16(id).u8(exit ? 1 : 0).i32(packet).i32(call);
                for (Recipe.Capture c : probe.captures()) {
                    byte[] value = switch (c.kind()) {
                        case "ret" -> {
                            if (result.length == 0) {
                                throw new IllegalStateException(probe.spec() + ": the function returns nothing");
                            }
                            yield result;
                        }
                        case "arg" -> java.util.Arrays.copyOfRange(args, 8 * c.arg(),
                                8 * c.arg() + session.parameterSize(function, c.arg()));
                        default -> {
                            int address = OracleSession.le32(args, 8 * c.arg()) + c.offset();
                            int count = c.countArg() < 0 ? c.count()
                                    : OracleSession.le32(args, 8 * c.countArg()) + c.count();
                            long length = (long) count * c.elementSize();
                            if (count < 0 || length > (1 << 20)) {
                                throw new IllegalStateException(probe.spec() + ": count " + count + " out of range");
                            }
                            yield session.memory().readBytes(address, (int) length);
                        }
                    };
                    b.i32(value.length).bytes(value);
                }
                writer.record(Fixture.PROBE, b.build());
            }
        }
    }

    /**
     * Tells the pointers in the tables apart from data and builds the tables payload of one build.
     *
     * <p>The heap layouts differ between builds, so a pointer differs between builds while data does not. A word
     * is a heap pointer when its value differs between the builds and, in every build, points into the same table;
     * a static pointer when its values differ, all lie in the static data below the heap, and the 32 bytes they
     * point to are the same in every build and not all zero. Both are cleared and listed (a static pointer with its
     * address in the reference build, the first id in sorted order). Some blocks hold data aligned inside the allocation (FFT states: padding and a back-pointer,
     * then 64-byte aligned arrays), so the same data sits at different offsets: such a block is found from
     * pointers that reach it at different offsets, all by one shift; its data is moved to offset 0 (pointers into
     * it count from there), only the window every build holds is kept, and everything outside the window must be
     * zero but the back-pointer, or the extraction fails. Whatever still differs is drift, which the payloads
     * show. Words of the static data that point to the start of a table's data (the roots) are listed for the
     * reference build when every build has as many. With
     * one build, any word that points into a table counts as a pointer, which can mistake a pair of 16-bit values
     * for one: such a payload serves the run's summary only, and is never written or checked.
     */
    private static Result tables(Recipe r, List<RawTables> builds, int which) {
        int tableCount = builds.get(0).allocations().size();
        for (RawTables t : builds) {
            if (t.allocations().size() != tableCount) {
                throw new IllegalStateException("the builds allocate different numbers of tables");
            }
            for (int i = 0; i < tableCount; i++) {
                if (t.bytes().get(i).length != builds.get(0).bytes().get(i).length) {
                    throw new IllegalStateException(String.format(Locale.ROOT, "t%02d has different sizes", i));
                }
            }
        }
        // Shifts: words that differ between builds and reach the same table at different offsets.
        long[][] shift = new long[builds.size()][tableCount];
        boolean[][] shiftKnown = new boolean[builds.size()][tableCount];
        long[] dataStart = new long[tableCount];
        boolean[] shifted = new boolean[tableCount];
        java.util.Arrays.fill(dataStart, Long.MAX_VALUE);
        for (int i = 0; i < tableCount; i++) {
            int size = builds.get(0).bytes().get(i).length;
            for (int off = 0; off + 4 <= size; off += 4) {
                int[] target = targets(builds, i, off);
                if (target == null || !differs(builds, i, off)) {
                    continue;
                }
                boolean same = true;
                for (int b = 1; b < builds.size(); b++) {
                    same &= target[1 + b] == target[1];
                }
                if (same) {
                    continue;
                }
                int j = target[0];
                shifted[j] = true;
                dataStart[j] = StrictMath.min(dataStart[j], target[1]);
                for (int b = 0; b < builds.size(); b++) {
                    long sh = target[1 + b] - target[1];
                    if (shiftKnown[b][j] && shift[b][j] != sh) {
                        throw new IllegalStateException(String.format(Locale.ROOT,
                                "pointers reach t%02d with different shifts", j));
                    }
                    shift[b][j] = sh;
                    shiftKnown[b][j] = true;
                }
            }
        }
        RawTables own = builds.get(which);
        Fixture.Writer w = new Fixture.Writer();
        StringBuilder relocations = new StringBuilder();
        List<Object> list = new ArrayList<>();
        long total = 0;
        for (int i = 0; i < tableCount; i++) {
            byte[] raw = own.bytes().get(i);
            int size = raw.length;
            byte[] bytes;
            StringBuilder rel = new StringBuilder();
            if (shifted[i]) {
                long maxShift = 0;
                for (int b = 0; b < builds.size(); b++) {
                    maxShift = StrictMath.max(maxShift, shift[b][i]);
                }
                int length = (int) (size - dataStart[i] - maxShift);
                if (length <= 0) {
                    throw new IllegalStateException(String.format(Locale.ROOT, "t%02d: empty aligned window", i));
                }
                for (int b = 0; b < builds.size(); b++) {
                    checkOutsideWindow(builds.get(b), i, (int) (dataStart[i] + shift[b][i]), length);
                }
                int from = (int) (dataStart[i] + shift[which][i]);
                bytes = new byte[size];
                System.arraycopy(raw, from, bytes, 0, length);
                rel.append("aligned data moved to +0, ").append(length).append(" bytes");
            } else {
                bytes = raw.clone();
                for (int off = 0; off + 4 <= size; off += 4) {
                    String found = null;
                    int[] target = targets(builds, i, off);
                    boolean differs = differs(builds, i, off);
                    if (target != null && (differs || builds.size() == 1)) {
                        found = String.format(Locale.ROOT, "t%02d+%d", target[0],
                                target[1] - (shifted[target[0]] ? dataStart[target[0]] : 0));
                    } else if (differs && sameStaticTarget(builds, i, off)) {
                        found = "static@" + (OracleSession.le32(builds.get(0).bytes().get(i), off) & 0xFFFFFFFFL);
                    }
                    if (found != null) {
                        rel.append(rel.isEmpty() ? "" : ";").append(off).append(':').append(found);
                        bytes[off] = 0;
                        bytes[off + 1] = 0;
                        bytes[off + 2] = 0;
                        bytes[off + 3] = 0;
                    }
                }
            }
            w.record(Fixture.TABLE, new Fixture.Body().u16(i).bytes(bytes).build());
            relocations.append(String.format(Locale.ROOT, "t%02d", i)).append('=').append(rel.isEmpty() ? "-" : rel)
                    .append('\n');
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("name", String.format(Locale.ROOT, "t%02d", i));
            t.put("bytes", (long) size);
            t.put("sha256", OracleBuilds.sha256(bytes));
            t.put("relocations", rel.isEmpty() ? "-" : rel.toString());
            t.put("roots", roots(builds, i, shifted[i] ? dataStart[i] : 0, shifted[i] ? shift : null));
            list.add(t);
            total += size;
        }
        w.text(Fixture.META, "recipe=" + r.name() + "\nrecipe_sha256=" + r.sha256() + "\n" + relocations);
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("tables", list);
        return new Result(w.payload(), facts, tableCount + " tables, " + total + " bytes, pointers "
                + (builds.size() > 1 ? "found by comparing " + builds.size() + " builds" : "guessed from one build"));
    }

    private static boolean differs(List<RawTables> builds, int table, int off) {
        int first = OracleSession.le32(builds.get(0).bytes().get(table), off);
        for (RawTables t : builds) {
            if (OracleSession.le32(t.bytes().get(table), off) != first) {
                return true;
            }
        }
        return false;
    }

    /** Whether the word is, in every build, an address in the static data whose 32 bytes agree across builds. */
    private static boolean sameStaticTarget(List<RawTables> builds, int table, int off) {
        byte[] reference = null;
        for (RawTables t : builds) {
            long word = OracleSession.le32(t.bytes().get(table), off) & 0xFFFFFFFFL;
            if (word < 1024 || word + 32 > t.statics().length) {
                return false;
            }
            byte[] here = java.util.Arrays.copyOfRange(t.statics(), (int) word, (int) word + 32);
            if (reference != null && !java.util.Arrays.equals(reference, here)) {
                return false;
            }
            boolean zero = true;
            for (byte x : here) {
                zero &= x == 0;
            }
            if (zero) {
                return false;
            }
            reference = here;
        }
        return true;
    }

    /** Fails unless the block is zero outside its data window, but for one back-pointer to the block's start. */
    private static void checkOutsideWindow(RawTables t, int table, int start, int length) {
        byte[] raw = t.bytes().get(table);
        long base = t.allocations().get(table)[0];
        for (int k = 0; k < raw.length; k++) {
            if (k >= start && k < start + length) {
                continue;
            }
            if (raw[k] == 0) {
                continue;
            }
            int word = k & ~3;
            boolean backPointer = word + 4 <= start && word + 4 > start - 8
                    && (OracleSession.le32(raw, word) & 0xFFFFFFFFL) == base;
            if (!backPointer) {
                throw new IllegalStateException(String.format(Locale.ROOT,
                        "t%02d: byte %d outside the aligned window is not zero", table, k));
            }
        }
    }

    /**
     * Lists the words of the static data that point to the start of a table's data (offset 0 after any move), as
     * addresses in the reference build, when every build has as many such words; otherwise {@code ?}.
     */
    private static String roots(List<RawTables> builds, int table, long dataStart, long[][] shift) {
        String reference = null;
        int count = -1;
        for (int b = 0; b < builds.size(); b++) {
            RawTables t = builds.get(b);
            long target = t.allocations().get(table)[0] + dataStart + (shift == null ? 0 : shift[b][table]);
            StringBuilder sb = new StringBuilder();
            int n = 0;
            byte[] statics = t.statics();
            for (int a = 1024; a + 4 <= statics.length; a += 4) {
                if ((OracleSession.le32(statics, a) & 0xFFFFFFFFL) == target) {
                    sb.append(sb.isEmpty() ? "" : ";").append(a);
                    n++;
                }
            }
            if (b == 0) {
                reference = sb.isEmpty() ? "-" : sb.toString();
                count = n;
            } else if (n != count) {
                return "?";
            }
        }
        return reference;
    }

    /**
     * Returns the table a word points into in every build, and the offset in each build, or {@code null} when the
     * word does not point into one same table in all of them.
     */
    private static int[] targets(List<RawTables> builds, int table, int off) {
        int[] out = new int[1 + builds.size()];
        int target = -1;
        for (int b = 0; b < builds.size(); b++) {
            RawTables t = builds.get(b);
            long word = OracleSession.le32(t.bytes().get(table), off) & 0xFFFFFFFFL;
            int found = -1;
            for (int j = 0; j < t.allocations().size(); j++) {
                long start = t.allocations().get(j)[0];
                if (word >= start && word < start + t.allocations().get(j)[1]) {
                    found = j;
                    out[1 + b] = (int) (word - start);
                    break;
                }
            }
            if (found < 0 || (target >= 0 && found != target)) {
                return null;
            }
            target = found;
        }
        out[0] = target;
        return out;
    }

    @SuppressWarnings("unchecked")
    private static boolean writeTables(Path dir, Recipe r, Result result, boolean check, List<String> builds)
            throws IOException {
        List<Fixture.Record> records = Fixture.records(result.payload);
        List<Object> tables = (List<Object>) result.facts.get("tables");
        StringBuilder tsv = new StringBuilder();
        tsv.append("# The heap tables smpl_global_init builds, read after it returns, in allocation order (recipe ")
                .append(r.name()).append(", ").append(r.sha256(), 0, 12).append(").\n")
                .append("# Words that pointed into another table are cleared and listed as relocations, offset:table+delta.\n")
                .append("# Identical in builds ").append(String.join(" and ", builds))
                .append(" (the drift check); roots are the addresses, in build ").append(builds.get(0))
                .append(", of the static words that point to the start of the table's data.\n")
                .append("name\tbytes\tsha256\trelocations\troots\n");
        boolean mismatch = false;
        int i = 0;
        for (Fixture.Record rec : records) {
            if (rec.type() != Fixture.TABLE) {
                continue;
            }
            Map<String, Object> t = (Map<String, Object>) tables.get(i++);
            byte[] bytes = java.util.Arrays.copyOfRange(rec.payload(), 2, rec.payload().length);
            Path file = dir.resolve(t.get("name") + ".bin");
            if (check) {
                if (!Files.isRegularFile(file) || !java.util.Arrays.equals(Files.readAllBytes(file), bytes)) {
                    System.out.println("CHECK table " + t.get("name") + " differs from " + file);
                    mismatch = true;
                }
            } else {
                Files.createDirectories(dir);
                Files.write(file, bytes);
            }
            tsv.append(t.get("name")).append('\t').append(t.get("bytes")).append('\t').append(t.get("sha256"))
                    .append('\t').append(t.get("relocations")).append('\t').append(t.get("roots")).append('\n');
        }
        if (!check) {
            Files.writeString(dir.resolve("tables.tsv"), tsv.toString());
        } else if (!Files.isRegularFile(dir.resolve("tables.tsv"))
                || !Files.readString(dir.resolve("tables.tsv")).equals(tsv.toString())) {
            System.out.println("CHECK tables.tsv differs");
            mismatch = true;
        }
        return mismatch;
    }

    /** The fixtures manifest: one entry per recipe, merged with the entries already there. */
    static final class Manifest {
        private final Map<String, Map<String, Object>> entries = new TreeMap<>();
        private final Map<String, Object> builds = new TreeMap<>();

        @SuppressWarnings("unchecked")
        static Manifest read(Path file) throws IOException {
            Manifest m = new Manifest();
            if (Files.isRegularFile(file)) {
                Map<String, Object> root = (Map<String, Object>) Json.parse(Files.readString(file));
                for (Object o : (List<Object>) root.getOrDefault("fixtures", List.of())) {
                    Map<String, Object> e = (Map<String, Object>) o;
                    m.entries.put((String) e.get("recipe"), e);
                }
                m.builds.putAll((Map<String, Object>) root.getOrDefault("builds", Map.of()));
            }
            return m;
        }

        String payloadSha(String recipe) {
            Map<String, Object> e = entries.get(recipe);
            return e == null ? null : (String) e.get("payload_sha256");
        }

        void put(Recipe r, Result result, String sha, List<String> agreeing, Fixture.Split parts) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("recipe", r.name());
            e.put("file", r.name() + STREAM_SUFFIX);
            e.put("recipe_sha256", r.sha256());
            e.put("payload_sha256", sha);
            e.put("payload_bytes", (long) result.payload.length);
            e.put("identical_on", new ArrayList<Object>(agreeing));
            e.putAll(result.facts);
            parts(e, parts);
            entries.put(r.name(), e);
        }

        /** Records the parts of an entry's payload: the stream part's hash, and the probe part's file and hash. */
        static void parts(Map<String, Object> e, Fixture.Split parts) {
            e.remove("file_sha256");
            e.remove("probes_file");
            e.remove("probes_sha256");
            e.put("file_sha256", Fixture.sha256(parts.stream()));
            if (parts.probes() != null) {
                e.put("probes_file", e.get("recipe") + PROBES_SUFFIX);
                e.put("probes_sha256", Fixture.sha256(parts.probes()));
            }
        }

        /** The entry of a recipe, or {@code null}. */
        Map<String, Object> entry(String recipe) {
            return entries.get(recipe);
        }

        /** The recipes listed, in order. */
        Set<String> recipes() {
            return entries.keySet();
        }

        /** Drops the entries, and the files, of recipes that are no longer in the index. */
        void prune(List<Recipe> current, Path dir, Path probes) throws IOException {
            Set<String> names = new java.util.HashSet<>();
            for (Recipe r : current) {
                names.add(r.name());
            }
            for (String name : new ArrayList<>(entries.keySet())) {
                if (!names.contains(name)) {
                    entries.remove(name);
                    Files.deleteIfExists(dir.resolve(name + STREAM_SUFFIX));
                    Files.deleteIfExists(probes.resolve(name + PROBES_SUFFIX));
                    System.out.println("pruned " + name);
                }
            }
        }

        void write(Path file, List<OracleBuilds.Build> ran) throws IOException {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("format", "MLFX " + Fixture.VERSION + ": gzip of the payload described in oracle Fixture.java");
            root.put("generator", "oracle Signals.java (SplitMix64, StrictMath); input_sha256 pins each input");
            for (OracleBuilds.Build build : ran) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("revision", build.revision());
                e.put("file", build.file());
                e.put("sha256", build.sha256());
                builds.put(build.id(), e);
            }
            root.put("builds", new LinkedHashMap<>(builds));
            root.put("fixtures", new ArrayList<Object>(entries.values()));
            Files.createDirectories(file.getParent());
            Files.writeString(file, Json.write(root));
        }
    }
}
