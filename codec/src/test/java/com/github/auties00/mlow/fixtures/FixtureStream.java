package com.github.auties00.mlow.fixtures;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A derived stream fixture, split into what the codec tests compare with: the packets, and for each decode pass the
 * decoder's output and final range per packet, and the probe records by probe and section.
 *
 * <p>A committed fixture holds the stream part of its derivation; the probe records of a recipe that probes are its
 * probe part, in the hosted test data ({@link Testdata}). They are read when a test first asks for a probe's
 * records: a test that does skips when the test data is absent, and one that reads only the stream runs from the
 * repository alone. A development fixture (a directory of its own, with its {@code manifest.json}) finds its probe
 * part beside it or else in the test data; a fixture file that still holds its probe records is read whole.
 */
public final class FixtureStream {
    /** The directory of the derived fixtures, relative to the codec module. */
    public static final Path FIXTURES = Path.of("src/test/resources/fixtures");

    private final String name;
    private final List<byte[]> packets = new ArrayList<>();
    private final List<Integer> encoderRanges = new ArrayList<>();
    private final Map<String, Pass> passes = new LinkedHashMap<>();
    private final Map<String, List<Probe>> probes = new HashMap<>();
    private short[] input;
    /** The input's channels: 2 when the recipe gives a right signal, interleaved in {@link #input()}. */
    private int inputChannels = 1;
    /** The decoders' output channels: 2 when the recipe asks for them, interleaved in the passes' samples. */
    private int decoderChannels = 1;
    /** The manifest entry whose probe part is still to be read, or {@code null}. */
    private FixtureManifest.Entry pendingProbes;
    /** The directory of a development fixture, where its probe part may lie, or {@code null}. */
    private Path probesDirectory;

    /**
     * The decoder's output for one packet.
     *
     * @param packet the packet index
     * @param result the decoder's return value
     * @param lost whether the packet was withheld from the decoder
     * @param recovered whether it was rebuilt from the next packet's redundancy
     * @param pcm the samples
     * @param finalRange the decoder's final range after the call
     */
    public record Output(int packet, int result, boolean lost, boolean recovered, short[] pcm, int finalRange) {
    }

    /**
     * One decode pass.
     *
     * @param rate the output rate
     * @param name the pass as written in the recipe
     * @param outputs one output per packet
     */
    public record Pass(int rate, String name, List<Output> outputs) {
    }

    /**
     * One probe record.
     *
     * @param section the section it was recorded in
     * @param exit whether it was recorded at the function's exit
     * @param packet the packet index
     * @param call the call number within the section
     * @param captures the captured values, as written by the recipe
     */
    public record Probe(String section, boolean exit, int packet, int call, List<ByteBuffer> captures) {
    }

    private FixtureStream(String name) {
        this.name = name;
    }

    /**
     * Reads a stream fixture.
     *
     * @param name the recipe name
     * @return the fixture
     * @throws IOException if the file cannot be read or is malformed
     */
    public static FixtureStream load(String name) throws IOException {
        return load(FIXTURES, name);
    }

    /**
     * Reads a stream fixture from a directory.
     *
     * @param directory the fixtures directory
     * @param name the recipe name
     * @return the fixture
     * @throws IOException if the file cannot be read or is malformed
     */
    public static FixtureStream load(Path directory, String name) throws IOException {
        var f = FixtureFile.read(directory.resolve(name + ".mlfx.gz"));
        var s = new FixtureStream(name);
        s.add(f, false);
        if (f.records(FixtureFile.PROBE).isEmpty() && f.records(FixtureFile.PROBE_DEF).isEmpty()) {
            var listing = directory.resolve("manifest.json");
            var committed = directory.equals(FIXTURES);
            var entry = committed ? FixtureManifest.committed().get(name)
                    : Files.isRegularFile(listing) ? FixtureManifest.read(listing).get(name) : null;
            if (committed && entry == null || entry != null && !entry.fileSha().equals(f.payloadSha256())) {
                throw new IOException(name + ": the fixture is not the one " + listing + " records");
            }
            if (entry != null && entry.probesFile() != null) {
                s.pendingProbes = entry;
                s.probesDirectory = committed ? null : directory;
            }
        }
        return s;
    }

    /**
     * Adds the records of a fixture file, or the probe records of a probe part (whose metadata and sections repeat
     * the stream part's).
     */
    private void add(FixtureFile f, boolean probesOnly) {
        var s = this;
        var defs = new HashMap<Integer, String>();
        String section = null;
        Pass pass = null;
        var pending = new HashMap<Integer, Object[]>();
        for (var r : f.records()) {
            var b = r.buffer();
            switch (r.type()) {
                case FixtureFile.META -> {
                    if (!probesOnly) {
                        for (var line : r.text().split("\n")) {
                            if (line.startsWith("signal.right=")) {
                                s.inputChannels = 2;
                            } else if (line.startsWith("decoder.channels=")) {
                                s.decoderChannels = Integer.parseInt(line.substring("decoder.channels=".length()));
                            }
                        }
                    }
                }
                case FixtureFile.SECTION -> {
                    section = r.text();
                    if (!probesOnly && section.startsWith("decode ")) {
                        var parts = section.split(" ", 3);
                        pass = new Pass(Integer.parseInt(parts[1]), parts[2], new ArrayList<>());
                        s.passes.put(parts[1] + " " + parts[2], pass);
                    }
                }
                case FixtureFile.INPUT -> {
                    s.input = new short[r.payload().length / 2];
                    b.asShortBuffer().get(s.input);
                }
                case FixtureFile.PACKET -> {
                    b.getInt();
                    var p = new byte[b.remaining()];
                    b.get(p);
                    s.packets.add(p);
                }
                case FixtureFile.ENC_RANGE -> {
                    b.getInt();
                    s.encoderRanges.add(b.getInt());
                }
                case FixtureFile.DEC_PCM -> {
                    var packet = b.getInt();
                    var result = b.getInt();
                    var flags = b.get();
                    var pcm = new short[b.remaining() / 2];
                    b.asShortBuffer().get(pcm);
                    pending.put(packet, new Object[] {result, flags, pcm});
                }
                case FixtureFile.DEC_RANGE -> {
                    var packet = b.getInt();
                    var range = b.getInt();
                    var o = pending.remove(packet);
                    var flags = (byte) o[1];
                    pass.outputs().add(new Output(packet, (int) o[0], (flags & 1) != 0, (flags & 2) != 0,
                            (short[]) o[2], range));
                }
                case FixtureFile.PROBE_DEF -> {
                    var id = b.getShort() & 0xFFFF;
                    defs.put(id, new String(r.payload(), 2, r.payload().length - 2,
                            java.nio.charset.StandardCharsets.UTF_8));
                }
                case FixtureFile.PROBE -> {
                    var id = b.getShort() & 0xFFFF;
                    var exit = b.get() != 0;
                    var packet = b.getInt();
                    var call = b.getInt();
                    var captures = new ArrayList<ByteBuffer>();
                    while (b.hasRemaining()) {
                        var n = b.getInt();
                        var cap = b.slice(b.position(), n).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                        b.position(b.position() + n);
                        captures.add(cap);
                    }
                    s.probes.computeIfAbsent(defs.get(id), k -> new ArrayList<>())
                            .add(new Probe(section, exit, packet, call, captures));
                }
                default -> {
                }
            }
        }
    }

    /**
     * {@return the recipe name}
     */
    public String name() {
        return name;
    }

    /**
     * {@return the input's channels, 1 or 2 (interleaved, left first)}
     */
    public int inputChannels() {
        return inputChannels;
    }

    /**
     * {@return the decoders' output channels, 1 or 2 (interleaved, left first, in each output's samples)}
     */
    public int decoderChannels() {
        return decoderChannels;
    }

    /**
     * {@return the encoder's input samples}
     */
    public short[] input() {
        return input;
    }

    /**
     * {@return the packets, in order}
     */
    public List<byte[]> packets() {
        return packets;
    }

    /**
     * {@return the encoder's final range after each packet, in order}
     */
    public List<Integer> encoderRanges() {
        return encoderRanges;
    }

    /**
     * {@return the decode passes, keyed by rate and pass name ({@code "16000 plain"})}
     */
    public Map<String, Pass> passes() {
        return passes;
    }

    /**
     * Returns the records of one probe, as written in the recipe.
     *
     * <p>Reads the fixture's probe part from the hosted test data the first time, skipping the calling test when it
     * is absent.
     *
     * @param probe the probe text
     * @return the records, in order; empty if the fixture has none
     * @throws IOException if the probe part cannot be read or is not the one the manifest records
     */
    public List<Probe> probes(String probe) throws IOException {
        if (pendingProbes != null) {
            var entry = pendingProbes;
            var beside = probesDirectory == null ? null : probesDirectory.resolve(entry.probesFile());
            var f = FixtureFile.read(beside != null && Files.isRegularFile(beside) ? beside
                    : Testdata.probes(entry.probesFile()));
            if (!f.payloadSha256().equals(entry.probesSha())) {
                throw new IOException(entry.probesFile() + ": payload " + f.payloadSha256() + ", manifest "
                        + entry.probesSha() + " (stale test data: python tools/testdata/testdata.py fetch)");
            }
            if (f.records().stream().anyMatch(r -> r.type() != FixtureFile.META && r.type() != FixtureFile.SECTION
                    && r.type() != FixtureFile.PROBE_DEF && r.type() != FixtureFile.PROBE
                    && r.type() != FixtureFile.POSITIONS)) {
                throw new IOException(entry.probesFile() + ": a probe part holds only metadata, sections, probes and"
                        + " their positions");
            }
            add(f, true);
            pendingProbes = null;
        }
        return probes.getOrDefault(probe, List.of());
    }
}
