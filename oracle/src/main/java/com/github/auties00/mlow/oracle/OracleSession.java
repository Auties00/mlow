/* Implements the oracle's session over the stage map and offsets of oracle/recipes/<build>. */
package com.github.auties00.mlow.oracle;

import com.dylibso.chicory.runtime.ExportFunction;
import com.dylibso.chicory.runtime.Memory;
import com.dylibso.chicory.wasm.types.ExternalType;
import com.dylibso.chicory.wasm.types.FunctionType;
import com.dylibso.chicory.wasm.types.ValType;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * One pinned build of the module, patched with the stage map's exports and the requested probes, instantiated in
 * Chicory, with its tables built ({@code smpl_global_init}) and a snapshot of that state.
 *
 * <p>{@link #restore()} puts the memory and the globals back to the snapshot, so that every derivation starts from
 * the same codec state whatever ran before it: a fixture depends only on its recipe and the build, and fixtures can
 * be added or re-derived one at a time. Memory that grew during a derivation cannot shrink; it is cleared, and
 * nothing in the codec reads the memory size. The host's own state (clock, entropy, log) is not reset: the codec
 * calls reach no import ({@link #importCallsSince}), which {@code Derive} checks after every recipe. The allocations {@code smpl_global_init} makes are recorded through the
 * {@code malloc} and {@code free} probes for the table extractor.
 *
 * <p>Instances are not thread-safe.
 */
public final class OracleSession {
    private static final int SCRATCH = 256;
    private static final int PROBE_BUFFER = 256;

    private final OracleBuilds.Build build;
    private final FunctionMap map;
    private final EmscriptenHost host;
    private final Memory memory;
    private final ExportFunction malloc;
    private final int scratch;
    private final int probeBuffer;
    private final Map<Integer, int[]> paramSizes = new HashMap<>();
    private final Map<Integer, Integer> resultSizes = new HashMap<>();
    private final Deque<Object[]> savedArgs = new ArrayDeque<>();
    private Map<String, Integer> importMark = Map.of();
    private final List<long[]> initAllocations = new ArrayList<>();
    private final int mallocIndex;
    private final int freeIndex;
    private final byte[] snapshotMemory;
    private final long[] snapshotGlobals;
    private ProbeSink sink;

    /**
     * Receives probe calls with their arguments as stored at the entry.
     */
    @FunctionalInterface
    public interface ProbeSink {
        /**
         * Handles one probe call.
         *
         * @param function the probed function's index in the original module
         * @param exit whether the call is at the function's exit
         * @param args the parameters as stored at the entry, 8 bytes each, little-endian
         * @param result the result's bytes at the exit (4 or 8), or an empty array at the entry or for no result
         */
        void probe(int function, boolean exit, byte[] args, byte[] result);
    }

    private OracleSession(OracleBuilds.Build build, FunctionMap map, Collection<String> probedRoles, boolean compile)
            throws IOException {
        this.build = build;
        this.map = map;
        Set<Integer> probed = new TreeSet<>();
        for (String role : probedRoles) {
            probed.add(map.index(role));
        }
        mallocIndex = map.index("malloc");
        freeIndex = map.index("free");
        probed.add(mallocIndex);
        probed.add(freeIndex);
        ModulePatcher.Result patched = ModulePatcher.patch(OracleBuilds.read(build), map.exports(), Set.of(), probed);
        host = new EmscriptenHost(patched.module(), compile);
        memory = host.memory();
        malloc = host.export("malloc");
        scratch = (int) malloc.apply(SCRATCH)[0];
        probeBuffer = (int) malloc.apply(PROBE_BUFFER)[0];
        int imports = 0;
        var importSection = host.module().importSection();
        for (int i = 0; i < importSection.importCount(); i++) {
            if (importSection.getImport(i).importType() == ExternalType.FUNCTION) {
                imports++;
            }
        }
        // The probe import is the last function import; original index f is patched index f + 1.
        int originalImports = imports - 1;
        for (int f : probed) {
            FunctionType type = host.module().functionSection().getFunctionType(f + 1 - imports,
                    host.module().typeSection());
            int[] sizes = new int[type.params().size()];
            if (8 * sizes.length > PROBE_BUFFER) {
                throw new IllegalArgumentException("function " + f + " has too many parameters to probe");
            }
            for (int i = 0; i < sizes.length; i++) {
                sizes[i] = size(type.params().get(i));
            }
            paramSizes.put(f, sizes);
            resultSizes.put(f, type.returns().isEmpty() ? 0 : size(type.returns().get(0)));
        }
        if (originalImports < 0) {
            throw new IllegalStateException("no probe import");
        }
        host.instance().global(patched.traceGlobal() + 2).setValue(probeBuffer);
        host.probeListener(this::onProbe);
        Map<Integer, Long> live = new java.util.LinkedHashMap<>();
        sink = (function, exit, args, result) -> {
            if (function == mallocIndex && exit) {
                int size = le32(args, 0);
                int pointer = le32(result, 0);
                live.put(pointer, (long) size);
            } else if (function == freeIndex && !exit) {
                live.remove(le32(args, 0));
            }
        };
        host.export("oracle_smpl_global_init").apply();
        sink = null;
        live.forEach((pointer, size) -> initAllocations.add(new long[]{pointer & 0xFFFFFFFFL, size}));
        snapshotMemory = memory.readBytes(0, memory.pages() * 65536);
        int globals = host.module().globalSection().globalCount();
        snapshotGlobals = new long[globals];
        for (int i = 0; i < globals; i++) {
            snapshotGlobals[i] = host.instance().global(i).getValue();
        }
    }

    private static int size(ValType t) {
        return t.equals(ValType.I64) || t.equals(ValType.F64) ? 8 : 4;
    }

    /**
     * Opens a build.
     *
     * @param buildId the build id of {@code builds.tsv}
     * @param probedRoles the roles to probe, besides {@code malloc} and {@code free}
     * @param compile whether to compile the module to JVM bytecode rather than interpret it
     * @return the session, after {@code smpl_global_init}
     * @throws IOException if the build or its recipe files cannot be read
     */
    public static OracleSession open(String buildId, Collection<String> probedRoles, boolean compile)
            throws IOException {
        OracleBuilds.Build build = OracleBuilds.pinned(buildId);
        return new OracleSession(build, FunctionMap.load(buildId), probedRoles, compile);
    }

    private void onProbe(int id, int buffer) {
        boolean exit = (id & ModulePatcher.PROBE_EXIT) != 0;
        int function = id & ~ModulePatcher.PROBE_EXIT;
        int[] sizes = paramSizes.get(function);
        byte[] args;
        byte[] result = new byte[0];
        if (!exit) {
            args = memory.readBytes(buffer, 8 * sizes.length);
            savedArgs.push(new Object[]{function, args});
        } else {
            Object[] saved = savedArgs.pop();
            if ((int) saved[0] != function) {
                throw new IllegalStateException("probe exit of function " + function + " while " + saved[0]
                        + " is open");
            }
            args = (byte[]) saved[1];
            int r = resultSizes.get(function);
            if (r > 0) {
                result = memory.readBytes(buffer, r);
            }
        }
        if (sink != null) {
            sink.probe(function, exit, args, result);
        }
    }

    /**
     * Sets the receiver of probe calls, or removes it.
     *
     * @param sink the receiver, or {@code null}
     */
    public void sink(ProbeSink sink) {
        this.sink = sink;
    }

    /**
     * Puts the memory and the globals back to the state right after {@code smpl_global_init}.
     */
    public void restore() {
        memory.write(0, snapshotMemory, 0, snapshotMemory.length);
        int total = memory.pages() * 65536;
        if (total > snapshotMemory.length) {
            memory.fill((byte) 0, snapshotMemory.length, total);
        }
        for (int i = 0; i < snapshotGlobals.length; i++) {
            host.instance().global(i).setValue(snapshotGlobals[i]);
        }
        savedArgs.clear();
        importMark = new java.util.TreeMap<>(host.importCalls());
    }

    /**
     * Returns the imports the module called since the last {@link #restore()}, other than the probe import.
     *
     * @return the calls by {@code module.name}, empty when the codec reached no import
     */
    public Map<String, Integer> importCallsSince() {
        Map<String, Integer> out = new java.util.TreeMap<>();
        host.importCalls().forEach((k, v) -> {
            int before = importMark.getOrDefault(k, 0);
            if (v > before && !k.equals(ModulePatcher.PROBE_MODULE + "." + ModulePatcher.PROBE_NAME)) {
                out.put(k, v - before);
            }
        });
        return out;
    }

    /**
     * {@return the blocks {@code smpl_global_init} allocated and did not free, as address and size, in order}
     */
    public List<long[]> initAllocations() {
        return initAllocations;
    }

    /**
     * {@return the build}
     */
    public OracleBuilds.Build build() {
        return build;
    }

    /**
     * {@return the stage map}
     */
    public FunctionMap map() {
        return map;
    }

    /**
     * {@return the module's memory}
     */
    public Memory memory() {
        return memory;
    }

    /**
     * Returns the number of parameters of a probed function.
     *
     * @param function the function index in the original module
     * @return the number of parameters
     */
    public int parameters(int function) {
        return paramSizes.get(function).length;
    }

    /**
     * Returns the size of a parameter of a probed function.
     *
     * @param function the function index in the original module
     * @param index the parameter index
     * @return 4 or 8
     */
    public int parameterSize(int function, int index) {
        return paramSizes.get(function)[index];
    }

    private long call(String role, long... args) {
        return host.export("oracle_" + role).apply(args)[0];
    }

    /**
     * Allocates module memory.
     *
     * @param bytes the size
     * @return the address
     */
    public int malloc(int bytes) {
        return (int) malloc.apply(bytes)[0];
    }

    /**
     * Creates an encoder with {@code opus_encoder_init}.
     *
     * @param rate the input rate
     * @param channels the channel count
     * @param application the Opus application
     * @return the encoder's address
     * @throws IOException if the module refuses
     */
    public int encoderCreate(int rate, int channels, int application) throws IOException {
        int st = malloc(map.offset("encoder_size_base") + channels * map.offset("encoder_size_per_channel"));
        int err = (int) call("opus_encoder_init", st, rate, channels, application);
        if (err != 0) {
            throw new IOException("opus_encoder_init returned " + err);
        }
        return st;
    }

    /**
     * Issues a set request on an encoder.
     *
     * @param st the encoder
     * @param request the request
     * @param value the value
     * @return the module's return code
     */
    public int encoderCtl(int st, int request, int value) {
        memory.writeI32(scratch, value);
        return (int) call("opus_encoder_ctl", st, request, scratch);
    }

    /**
     * Issues a get request on an encoder.
     *
     * @param st the encoder
     * @param request the request
     * @return the value
     * @throws IOException if the module refuses
     */
    public int encoderGet(int st, int request) throws IOException {
        memory.writeI32(scratch, scratch + 16);
        int r = (int) call("opus_encoder_ctl", st, request, scratch);
        if (r != 0) {
            throw new IOException("encoder request " + request + " returned " + r);
        }
        return memory.readInt(scratch + 16);
    }

    /**
     * Encodes one frame with {@code opus_encode} into a packet capacity of 4000 bytes.
     *
     * @param st the encoder
     * @param pcm the samples
     * @param offset the first sample
     * @param frame the samples per channel
     * @return the packet
     * @throws IOException if the module returns an error
     */
    public byte[] encode(int st, short[] pcm, int offset, int frame) throws IOException {
        return encode(st, pcm, offset, frame, 4000);
    }

    /**
     * Encodes one frame with {@code opus_encode}.
     *
     * @param st the encoder
     * @param pcm the samples
     * @param offset the first sample
     * @param frame the samples per channel
     * @param maxBytes the packet capacity ({@code max_data_bytes}), positive
     * @return the packet
     * @throws IOException if the module returns an error
     */
    public byte[] encode(int st, short[] pcm, int offset, int frame, int maxBytes) throws IOException {
        return encode(st, pcm, offset, frame, 1, maxBytes);
    }

    /**
     * Encodes one frame of interleaved samples with {@code opus_encode}.
     *
     * @param st the encoder
     * @param pcm the samples, interleaved
     * @param offset the first sample
     * @param frame the samples per channel
     * @param channels the encoder's channel count
     * @param maxBytes the packet capacity ({@code max_data_bytes}), positive
     * @return the packet
     * @throws IOException if the module returns an error
     */
    public byte[] encode(int st, short[] pcm, int offset, int frame, int channels, int maxBytes) throws IOException {
        int in = malloc(2 * frame * channels);
        int out = malloc(maxBytes);
        try {
            byte[] b = new byte[2 * frame * channels];
            for (int i = 0; i < frame * channels; i++) {
                short s = pcm[offset + i];
                b[2 * i] = (byte) s;
                b[2 * i + 1] = (byte) (s >> 8);
            }
            memory.write(in, b, 0, b.length);
            int n = (int) call("opus_encode", st, in, frame, out, maxBytes);
            if (n < 0) {
                throw new IOException("opus_encode returned " + n);
            }
            return memory.readBytes(out, n);
        } finally {
            host.export("free").apply(in);
            host.export("free").apply(out);
        }
    }

    /**
     * Creates a decoder with {@code opus_decoder_create}.
     *
     * @param rate the output rate
     * @param channels the channel count
     * @return the decoder's address
     * @throws IOException if the module refuses
     */
    public int decoderCreate(int rate, int channels) throws IOException {
        int st = (int) call("opus_decoder_create", rate, channels, scratch + 32);
        int err = memory.readInt(scratch + 32);
        if (st == 0 || err != 0) {
            throw new IOException("opus_decoder_create returned " + err);
        }
        return st;
    }

    /**
     * Issues a set request on a decoder.
     *
     * @param st the decoder
     * @param request the request
     * @param value the value
     * @return the module's return code
     */
    public int decoderCtl(int st, int request, int value) {
        memory.writeI32(scratch, value);
        return (int) call("opus_decoder_ctl", st, request, scratch);
    }

    /**
     * Issues a get request on a decoder.
     *
     * @param st the decoder
     * @param request the request
     * @return the value
     * @throws IOException if the module refuses
     */
    public int decoderGet(int st, int request) throws IOException {
        memory.writeI32(scratch, scratch + 16);
        int r = (int) call("opus_decoder_ctl", st, request, scratch);
        if (r != 0) {
            throw new IOException("decoder request " + request + " returned " + r);
        }
        return memory.readInt(scratch + 16);
    }

    /**
     * Decodes with {@code opus_decode}.
     *
     * @param st the decoder
     * @param packet the packet, or {@code null} for a lost one
     * @param frame the samples per channel to produce or allow
     * @param fec whether to decode the packet's in-band FEC data instead of its frame
     * @param channels the decoder's output channels
     * @param out where the samples go, interleaved; at least {@code frame * channels} long
     * @return the module's return value: the samples produced per channel, or a negative error
     */
    public int decode(int st, byte[] packet, int frame, boolean fec, int channels, short[] out) {
        int data = 0;
        int pcm = malloc(2 * frame * channels);
        try {
            if (packet != null) {
                data = malloc(StrictMath.max(1, packet.length));
                memory.write(data, packet, 0, packet.length);
            }
            int n = (int) call("opus_decode", st, data, packet == null ? 0 : packet.length, pcm, frame, fec ? 1 : 0);
            if (n > 0) {
                byte[] b = memory.readBytes(pcm, 2 * n * channels);
                for (int i = 0; i < n * channels; i++) {
                    out[i] = (short) ((b[2 * i] & 0xFF) | (b[2 * i + 1] << 8));
                }
            }
            return n;
        } finally {
            if (data != 0) {
                host.export("free").apply(data);
            }
            host.export("free").apply(pcm);
        }
    }

    /**
     * Reads a little-endian 32-bit integer from a byte array.
     *
     * @param b the bytes
     * @param at the offset
     * @return the integer
     */
    public static int le32(byte[] b, int at) {
        return (b[at] & 0xFF) | (b[at + 1] & 0xFF) << 8 | (b[at + 2] & 0xFF) << 16 | (b[at + 3] & 0xFF) << 24;
    }
}
