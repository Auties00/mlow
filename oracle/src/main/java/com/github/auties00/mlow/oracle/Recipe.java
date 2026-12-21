/* Implements the oracle's recipe format, specified in this class's documentation. */
package com.github.auties00.mlow.oracle;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * One derivation: the input signal, the settings of the module's encoder and decoder, the decode passes with their
 * loss patterns and the stage probes, read from {@code recipes/derivations/<name>.recipe}.
 *
 * <p>A recipe names functions by role, never by index, so the same recipe runs on every pinned build. Its text is
 * part of what a fixture records ({@link #sha256()}), so changing a recipe invalidates its fixture.
 *
 * <p>The format is one {@code key = value} per line, {@code #} starting a comment:
 * <pre>
 * kind = stream                      stream (encode, then decode), tables (the heap tables after init) or
 *                                    rodata (ranges of the static data)
 * range = name 1157344 64            a rodata range: its name, its address in build nov, its length in bytes
 * signal = speech seed=1 seconds=4   a {@link Signals} kind and its parameters
 * encoder.rate = 16000               the encoder's input rate
 * encoder.frame_ms = 60              samples per opus_encode call, in ms
 * encoder.max_bytes = 4000           the packet capacity each opus_encode call gets (its max_data_bytes)
 * encoder.ctl = 4050=1 4002=16000    opus_encoder_ctl requests, in order, after opus_encoder_init
 * encoder.schedule = 20:4002=8000    requests issued before the packet of the given index; a bare R=V
 *                                    after P:R=V belongs to the same packet
 * encoder.append = 22:20 40:3         bytes appended to the encoder's packet of the given index (SplitMix64 bytes
 *                                    seeded by the index), for frames the module reads past
 * encoder.switch = 22:16000 44:48000 before the packet of the given index, a new encoder at the given input rate
 *                                    (the same requests after init), fed the same signal generated at that rate
 *                                    from the same time on; the decoders see one stream
 * decoder.rate = 16000               the decoder's output rate; repeat for several decoders
 * decoder.ctl = 4050=1               opus_decoder_ctl requests after opus_decoder_create
 * decode = plain                     a decode pass: plain, every N K, burst START LENGTH, random SEED PERCENT,
 *                                    fec N K (lost like every N K, recovered from the next packet's LBRR),
 *                                    gaps N K MS,MS,... (lost like every N K, each loss concealing the next
 *                                    span of the list, in ms, cyclically, instead of the packet's duration)
 * probe = role exit mem(arg1,i32,8)  a stage probe: role, enter or exit, then captures separated by commas
 * probe.limit = 400                  records kept per probe and per section
 * probe.sections = encode first-decode   where probes record: encode, first-decode (the first decode pass of the
 *                                    first decoder), all-decodes
 * </pre>
 * A capture is {@code argK} (the K-th argument as stored, 4 or 8 bytes), {@code ret} (the result, at the exit), or
 * {@code mem(argK,TYPE,COUNT)}: COUNT elements of TYPE ({@code u8}, {@code i16}, {@code i32}, {@code f32},
 * {@code f64}) at the address held by argument K, COUNT being a number, {@code argJ} or {@code argJ+N}.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param name the recipe's name (its file name without {@code .recipe})
 * @param text the recipe's text, as read
 * @param kind {@code stream}, {@code tables} or {@code rodata}
 * @param signal the signal spec
 * @param encoderRate the encoder's input rate
 * @param frameMs the frame duration of each encode call, in ms
 * @param encoderCtl the encoder requests after init, as request and value pairs
 * @param schedule the requests before given packets, by packet index
 * @param encoderSwitch the input rate of a new encoder before given packets, by packet index
 * @param encoderAppend the bytes appended to given packets, by packet index
 * @param decoderRates the output rates of the decoders to run
 * @param decoderCtl the decoder requests after create
 * @param passes the decode passes
 * @param probes the stage probes
 * @param probeLimit the records kept per probe and per section
 * @param probeSections where probes record: {@code encode}, {@code first-decode}, {@code all-decodes}
 * @param maxBytes the packet capacity of each encode call, 4000 by default
 */
public record Recipe(String name, String text, String kind, String signal, int encoderRate, int frameMs,
                     List<int[]> encoderCtl, SortedMap<Integer, List<int[]>> schedule,
                     SortedMap<Integer, Integer> encoderSwitch, SortedMap<Integer, Integer> encoderAppend,
                     List<Integer> decoderRates,
                     List<int[]> decoderCtl, List<Pass> passes, List<Probe> probes, int probeLimit,
                     List<String> probeSections, int maxBytes) {
    /**
     * A decode pass.
     *
     * @param name the pass as written in the recipe, which also names it in the fixture
     * @param mode {@code plain}, {@code every}, {@code burst}, {@code random}, {@code fec} or {@code gaps}
     * @param a the first parameter (N, START or SEED)
     * @param b the second parameter (K, LENGTH or PERCENT)
     * @param spans the concealed spans of a {@code gaps} pass, in tenths of a millisecond; empty otherwise
     */
    public record Pass(String name, String mode, long a, int b, int[] spans) {
        /**
         * Tells whether a packet is lost in this pass.
         *
         * @param packet the packet index
         * @return whether the packet is not given to the decoder
         */
        public boolean lost(int packet) {
            return switch (mode) {
                case "every", "fec", "gaps" -> packet % a == b;
                case "burst" -> packet >= a && packet < a + b;
                case "random" -> {
                    // A fixed hash of the seed and the index, so the pattern does not depend on any RNG library.
                    long h = (a * 0x9E3779B97F4A7C15L) ^ (packet * 0xC2B2AE3D27D4EB4FL);
                    h ^= h >>> 29;
                    h *= 0xBF58476D1CE4E5B9L;
                    h ^= h >>> 32;
                    yield Long.remainderUnsigned(h, 100) < b;
                }
                default -> false;
            };
        }
    }

    /**
     * A stage probe.
     *
     * @param role the probed function's role
     * @param exit whether it records at the exit rather than at the entry
     * @param captures what it records
     * @param spec the probe as written in the recipe
     */
    public record Probe(String role, boolean exit, List<Capture> captures, String spec) {
    }

    /**
     * One captured value.
     *
     * @param kind {@code arg}, {@code ret} or {@code mem}
     * @param arg the argument index ({@code arg} and {@code mem})
     * @param type the element type ({@code mem})
     * @param countArg the argument giving the count, or -1 for a literal count ({@code mem})
     * @param count the literal count, or the amount added to the count argument ({@code mem})
     * @param offset the byte offset added to the argument's address ({@code mem})
     */
    public record Capture(String kind, int arg, String type, int countArg, int count, int offset) {
        /**
         * {@return the size of one element of a {@code mem} capture, in bytes}
         */
        public int elementSize() {
            return switch (type) {
                case "u8" -> 1;
                case "i16" -> 2;
                case "i32", "f32" -> 4;
                case "f64" -> 8;
                default -> throw new IllegalStateException(type);
            };
        }
    }

    private static final List<String> SINGLE_KEYS = List.of("kind", "signal", "encoder.rate", "encoder.frame_ms",
            "encoder.max_bytes", "probe.limit", "probe.sections");
    private static final List<String> SECTIONS = List.of("encode", "first-decode", "all-decodes");

    /**
     * Loads a recipe from the oracle's resources or, when {@code name} ends in {@code .recipe}, from that file (a
     * recipe under development, outside the index); the file's base name is then the recipe's name.
     *
     * @param name the recipe's name, or the path of a recipe file
     * @return the recipe
     * @throws IOException if the recipe is missing, unreadable or malformed
     */
    public static Recipe load(String name) throws IOException {
        if (name.endsWith(".recipe")) {
            java.nio.file.Path file = java.nio.file.Path.of(name);
            String base = file.getFileName().toString();
            return parse(base.substring(0, base.length() - ".recipe".length()), java.nio.file.Files.readString(file));
        }
        try (InputStream in = Recipe.class.getResourceAsStream("recipes/derivations/" + name + ".recipe")) {
            if (in == null) {
                throw new IOException("no recipe " + name);
            }
            return parse(name, new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    /**
     * Lists the recipes of the oracle's resources.
     *
     * @return the recipe names, sorted
     * @throws IOException if the index cannot be read
     */
    public static List<String> names() throws IOException {
        try (InputStream in = Recipe.class.getResourceAsStream("recipes/derivations/index.txt")) {
            if (in == null) {
                throw new IOException("no recipe index");
            }
            List<String> names = new ArrayList<>();
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (!line.isBlank() && !line.startsWith("#")) {
                    names.add(line.strip());
                }
            }
            return names;
        }
    }

    /**
     * Parses a recipe.
     *
     * @param name the recipe's name
     * @param text the recipe's text
     * @return the recipe
     * @throws IOException if the text is malformed
     */
    public static Recipe parse(String name, String text) throws IOException {
        Map<String, String> single = new LinkedHashMap<>();
        List<int[]> encoderCtl = new ArrayList<>();
        SortedMap<Integer, List<int[]>> schedule = new TreeMap<>();
        SortedMap<Integer, Integer> encoderSwitch = new TreeMap<>();
        SortedMap<Integer, Integer> encoderAppend = new TreeMap<>();
        List<Integer> decoderRates = new ArrayList<>();
        List<int[]> decoderCtl = new ArrayList<>();
        List<Pass> passes = new ArrayList<>();
        List<Probe> probes = new ArrayList<>();
        int lineNumber = 0;
        for (String raw : text.split("\n")) {
            lineNumber++;
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq < 0) {
                throw new IOException(name + ":" + lineNumber + ": expected key = value");
            }
            String key = line.substring(0, eq).strip();
            String value = line.substring(eq + 1).strip();
            try {
                switch (key) {
                    case "encoder.ctl" -> encoderCtl.addAll(requests(value));
                    case "encoder.schedule" -> {
                        // "P:R=V" starts the requests before packet P; a bare "R=V" adds to the same packet.
                        int packet = -1;
                        for (String item : value.split("\\s+")) {
                            int colon = item.indexOf(':');
                            if (colon >= 0) {
                                packet = Integer.parseInt(item.substring(0, colon));
                                item = item.substring(colon + 1);
                            } else if (packet < 0) {
                                throw new IllegalArgumentException("schedule item without a packet: " + item);
                            }
                            schedule.computeIfAbsent(packet, k -> new ArrayList<>()).addAll(requests(item));
                        }
                    }
                    case "encoder.switch" -> {
                        for (String item : value.split("\\s+")) {
                            int colon = item.indexOf(':');
                            if (colon < 0) {
                                throw new IllegalArgumentException("switch item without a packet: " + item);
                            }
                            encoderSwitch.put(Integer.parseInt(item.substring(0, colon)),
                                    Integer.parseInt(item.substring(colon + 1)));
                        }
                    }
                    case "encoder.append" -> {
                        for (String item : value.split("\\s+")) {
                            int colon = item.indexOf(':');
                            if (colon < 0) {
                                throw new IllegalArgumentException("append item without a packet: " + item);
                            }
                            encoderAppend.put(Integer.parseInt(item.substring(0, colon)),
                                    Integer.parseInt(item.substring(colon + 1)));
                        }
                    }
                    case "decoder.rate" -> decoderRates.add(Integer.parseInt(value));
                    case "decoder.ctl" -> decoderCtl.addAll(requests(value));
                    case "decode" -> passes.add(pass(value));
                    case "probe" -> probes.add(probe(value));
                    case "range" -> range(value);
                    default -> {
                        if (!SINGLE_KEYS.contains(key)) {
                            throw new IOException(name + ":" + lineNumber + ": unknown key " + key);
                        }
                        if (single.put(key, value) != null) {
                            throw new IOException(name + ":" + lineNumber + ": " + key + " given twice");
                        }
                    }
                }
            } catch (RuntimeException e) {
                throw new IOException(name + ":" + lineNumber + ": " + e.getMessage(), e);
            }
        }
        List<String> sections = List.of(single.getOrDefault("probe.sections", "encode first-decode").split("\\s+"));
        for (String section : sections) {
            if (!SECTIONS.contains(section)) {
                throw new IOException(name + ": unknown probe section " + section);
            }
        }
        String kind = single.getOrDefault("kind", "stream");
        if (!kind.equals("stream") && !kind.equals("tables") && !kind.equals("rodata")) {
            throw new IOException(name + ": unknown kind " + kind);
        }
        if (kind.equals("stream") && (!single.containsKey("signal") || decoderRates.isEmpty() || passes.isEmpty())) {
            throw new IOException(name + ": a stream recipe needs signal, decoder.rate and decode");
        }
        return new Recipe(name, text, kind, single.getOrDefault("signal", ""),
                Integer.parseInt(single.getOrDefault("encoder.rate", "16000")),
                Integer.parseInt(single.getOrDefault("encoder.frame_ms", "60")), encoderCtl, schedule, encoderSwitch,
                encoderAppend, decoderRates,
                decoderCtl, passes, probes, Integer.parseInt(single.getOrDefault("probe.limit", "400")),
                sections, Integer.parseInt(single.getOrDefault("encoder.max_bytes", "4000")));
    }

    /**
     * A range of the static data, for a {@code rodata} recipe.
     *
     * @param name the range's name
     * @param address its address in build nov
     * @param length its length in bytes
     */
    public record Range(String name, int address, int length) {
    }

    /**
     * {@return the ranges of a {@code rodata} recipe, in order}
     */
    public List<Range> ranges() {
        List<Range> out = new ArrayList<>();
        for (String raw : text.split("\n")) {
            String line = raw.strip();
            if (line.startsWith("range") && line.substring(5).strip().startsWith("=")) {
                out.add(range(line.substring(line.indexOf('=') + 1).strip()));
            }
        }
        return out;
    }

    private static Range range(String value) {
        String[] parts = value.split("\\s+");
        if (parts.length != 3) {
            throw new IllegalArgumentException("range needs a name, an address and a length: " + value);
        }
        int address = Integer.parseInt(parts[1]);
        int length = Integer.parseInt(parts[2]);
        if (address <= 0 || length <= 0) {
            throw new IllegalArgumentException("bad range " + value);
        }
        return new Range(parts[0], address, length);
    }

    private static List<int[]> requests(String value) {
        List<int[]> out = new ArrayList<>();
        for (String item : value.split("\\s+")) {
            if (item.isEmpty()) {
                continue;
            }
            int eq = item.indexOf('=');
            out.add(new int[]{Integer.parseInt(item.substring(0, eq)), Integer.parseInt(item.substring(eq + 1))});
        }
        return out;
    }

    private static Pass pass(String value) {
        String[] f = value.split("\\s+");
        return switch (f[0]) {
            case "plain" -> new Pass(value, "plain", 0, 0, new int[0]);
            case "gaps" -> {
                String[] list = f[3].split(",");
                int[] spans = new int[list.length];
                for (int i = 0; i < list.length; i++) {
                    spans[i] = (int) StrictMath.round(Double.parseDouble(list[i]) * 10);
                }
                Pass p = new Pass(value, f[0], Long.parseLong(f[1]), Integer.parseInt(f[2]), spans);
                if (p.a() <= 0) {
                    throw new IllegalArgumentException("the period must be positive");
                }
                yield p;
            }
            case "every", "fec", "burst", "random" -> {
                Pass p = new Pass(value, f[0], Long.parseLong(f[1]), Integer.parseInt(f[2]), new int[0]);
                if ((p.mode().equals("every") || p.mode().equals("fec")) && p.a() <= 0) {
                    throw new IllegalArgumentException("the period must be positive");
                }
                yield p;
            }
            default -> throw new IllegalArgumentException("unknown decode pass " + f[0]);
        };
    }

    private static Probe probe(String value) {
        String[] head = value.split("\\s+", 3);
        if (head.length < 3 || !(head[1].equals("enter") || head[1].equals("exit"))) {
            throw new IllegalArgumentException("probe needs: role enter|exit captures");
        }
        List<Capture> captures = new ArrayList<>();
        // Split on commas outside parentheses.
        int depth = 0;
        int start = 0;
        String rest = head[2];
        for (int i = 0; i <= rest.length(); i++) {
            char c = i < rest.length() ? rest.charAt(i) : ',';
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (c == ',' && depth == 0) {
                captures.add(capture(rest.substring(start, i).strip()));
                start = i + 1;
            }
        }
        boolean exit = head[1].equals("exit");
        for (Capture c : captures) {
            if (c.kind().equals("ret") && !exit) {
                throw new IllegalArgumentException("ret is only known at the exit");
            }
        }
        return new Probe(head[0], exit, captures, value);
    }

    private static Capture capture(String s) {
        if (s.equals("ret")) {
            return new Capture("ret", -1, "", -1, 0, 0);
        }
        if (s.startsWith("arg")) {
            return new Capture("arg", Integer.parseInt(s.substring(3)), "", -1, 0, 0);
        }
        if (s.startsWith("mem(") && s.endsWith(")")) {
            String[] f = s.substring(4, s.length() - 1).split(",");
            // The base may carry a byte offset: mem(arg0+100680, i32, 4).
            String base = f[0].strip();
            int basePlus = base.indexOf('+');
            int arg = Integer.parseInt(basePlus < 0 ? base.substring(3) : base.substring(3, basePlus));
            int offset = basePlus < 0 ? 0 : Integer.parseInt(base.substring(basePlus + 1));
            String type = f[1].strip();
            if (!List.of("u8", "i16", "i32", "f32", "f64").contains(type)) {
                throw new IllegalArgumentException("unknown element type " + type);
            }
            String count = f[2].strip();
            if (count.startsWith("arg")) {
                int plus = count.indexOf('+');
                int countArg = Integer.parseInt(plus < 0 ? count.substring(3) : count.substring(3, plus));
                return new Capture("mem", arg, type, countArg, plus < 0 ? 0 : Integer.parseInt(count.substring(plus + 1)),
                        offset);
            }
            return new Capture("mem", arg, type, -1, Integer.parseInt(count), offset);
        }
        throw new IllegalArgumentException("unknown capture " + s);
    }

    /**
     * {@return the SHA-256 of the recipe's text, which the manifest records}
     */
    public String sha256() {
        return OracleBuilds.sha256(text.getBytes(StandardCharsets.UTF_8));
    }
}
