/* Implements the oracle's module patcher per the WebAssembly binary format (W3C, core 2.0 and the threads proposal). */
package com.github.auties00.mlow.oracle;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Rewrites the shipped voip module so that it runs on one thread with a non-shared memory, and adds exports for
 * the internal functions a recipe names.
 *
 * <p>The memory import loses its shared flag. Every atomic instruction becomes its single-threaded equivalent:
 * atomic loads and stores become plain loads and stores with the same memory argument, a fence becomes a
 * {@code nop}, {@code memory.atomic.notify} wakes nobody and returns 0, a wait returns 1 ("not equal") when the
 * value differs and 2 ("timed out") otherwise, since no other thread exists to wake it, and each read-modify-write
 * becomes a call to an appended helper function that loads, computes, stores and returns the old value (one
 * helper per opcode and static offset). Appended functions take the highest function indices, so no existing index
 * moves. The result is deterministic: the same input gives the same bytes.
 *
 * <p>A traced function keeps its index, and its body becomes a wrapper that records its entry (the function index
 * and its first argument, if an {@code i32}) and its exit (the index with the top bit set, and its {@code i32}
 * result) as pairs of {@code i32} words in a trace buffer, then calls the original body, moved to an appended
 * function. The buffer is given by two exported mutable globals, {@code oracle_trace_ptr} (the next free word,
 * advanced by each record) and {@code oracle_trace_end} (its limit; recording stops there); both start at 0, so
 * nothing is recorded until the host sets them.
 *
 * <p>A probed function also keeps its index, and its body becomes a wrapper that calls an imported host function,
 * {@code oracle.probe(id, buffer)}, at its entry and at its exit, then or before calling the original body, moved
 * to an appended function. Before the entry call the wrapper stores every parameter in the probe buffer, parameter
 * {@code i} at byte {@code 8 * i} in its own type; before the exit call it stores the result, if any, at byte 0. The
 * id is the function's index in the original module, with the top bit set at the exit. The buffer is the exported
 * mutable global {@code oracle_probe_buf}; it starts at 0, and while it is 0 the wrapper calls nothing, so nothing is
 * probed until the host points it at a buffer of at least {@code 8 * parameters} bytes. The host reads the stage's
 * inputs from memory at the entry and its outputs at the exit, from real runs. Adding the import moves every defined
 * function up by one index; the rewrite renumbers every call, function reference, element segment, export and the
 * start function, so that callers and recipes keep using the original indices.
 *
 * <p>The rewrite reads every instruction of the code section and fails on an opcode it does not know (SIMD, wasm
 * exceptions, tail calls), which the module does not use; {@link Result#opcodeCounts()} reports what it saw.
 *
 * <p>This class is thread-safe.
 */
public final class ModulePatcher {
    private static final int SECTION_TYPE = 1;
    private static final int SECTION_IMPORT = 2;
    private static final int SECTION_FUNCTION = 3;
    private static final int SECTION_GLOBAL = 6;
    private static final int SECTION_EXPORT = 7;
    private static final int SECTION_START = 8;
    private static final int SECTION_ELEMENT = 9;
    private static final int SECTION_CODE = 10;

    /** The module name of the probe import. */
    public static final String PROBE_MODULE = "oracle";
    /** The field name of the probe import, of type {@code (i32 id, i32 buffer) -> ()}. */
    public static final String PROBE_NAME = "probe";
    /** The bit set in a probe id at a function's exit. */
    public static final int PROBE_EXIT = 0x80000000;

    private ModulePatcher() {
    }

    /**
     * The patched module and what the rewrite did.
     *
     * @param module the patched module bytes
     * @param atomicCounts the number of atomic instructions rewritten, by mnemonic family and sub-opcode
     * @param opcodeCounts counts of the instructions seen, by family (prefix {@code 0xFC}, {@code 0xFD} SIMD,
     *        {@code 0xFE} atomics, exception and tail-call opcodes)
     * @param helperFunctions the number of helper functions appended
     * @param traceGlobal the index of the {@code oracle_trace_ptr} global ({@code oracle_trace_end} follows it, then
     *        {@code oracle_probe_buf})
     */
    public record Result(byte[] module, Map<String, Integer> atomicCounts, Map<String, Integer> opcodeCounts,
                         int helperFunctions, int traceGlobal) {
    }

    /**
     * Patches a module.
     *
     * @param original the original module bytes, not modified
     * @param exports the exports to add, by export name, each naming a function index of the original module
     * @return the patched module
     * @throws IllegalArgumentException if the module is malformed or uses an instruction the rewrite does not know
     */
    public static Result patch(byte[] original, Map<String, Integer> exports) {
        return patch(original, exports, java.util.Set.of());
    }

    /**
     * Patches a module and traces some of its functions.
     *
     * @param original the original module bytes, not modified
     * @param exports the exports to add, by export name, each naming a function index of the original module
     * @param traced the indices of the defined functions to trace
     * @return the patched module
     * @throws IllegalArgumentException if the module is malformed or uses an instruction the rewrite does not know
     */
    public static Result patch(byte[] original, Map<String, Integer> exports, java.util.Set<Integer> traced) {
        return patch(original, exports, traced, java.util.Set.of());
    }

    /**
     * Patches a module, traces some of its functions and probes others.
     *
     * @param original the original module bytes, not modified
     * @param exports the exports to add, by export name, each naming a function index of the original module
     * @param traced the indices of the defined functions to trace
     * @param probed the indices of the defined functions to probe, disjoint from {@code traced}
     * @return the patched module
     * @throws IllegalArgumentException if the module is malformed, uses an instruction the rewrite does not know, or
     *         a function is both traced and probed
     */
    public static Result patch(byte[] original, Map<String, Integer> exports, java.util.Set<Integer> traced,
                               java.util.Set<Integer> probed) {
        java.util.Set<Integer> both = new java.util.TreeSet<>(traced);
        both.retainAll(probed);
        if (!both.isEmpty()) {
            throw new IllegalArgumentException("functions both traced and probed: " + both);
        }
        return new Rewrite(original.clone(), exports, new java.util.TreeSet<>(traced),
                new java.util.TreeSet<>(probed)).run();
    }

    private record Section(int id, int start, int end) {
    }

    private record HelperKey(int subOpcode, long offset) {
    }

    private static final class Rewrite {
        private final byte[] bytes;
        private final Map<String, Integer> exports;
        private final java.util.SortedSet<Integer> traced;
        private final java.util.SortedSet<Integer> probed;
        private final Map<Integer, byte[]> tracedBodies = new TreeMap<>();
        // 1 when the probe import is added: every defined function moves up by one index
        private final int shift;
        private final List<byte[][]> types = new ArrayList<>();
        private int[] functionTypes;
        private int globalCount;
        private final List<Section> sections = new ArrayList<>();
        private final Map<HelperKey, Integer> helperOrder = new LinkedHashMap<>();
        private final Map<String, Integer> atomicCounts = new TreeMap<>();
        private final Map<String, Integer> opcodeCounts = new TreeMap<>();
        private final Map<String, Integer> newTypes = new LinkedHashMap<>();
        private int typeCount;
        private int importedFunctions;
        private int definedFunctions;

        Rewrite(byte[] bytes, Map<String, Integer> exports, java.util.SortedSet<Integer> traced,
                java.util.SortedSet<Integer> probed) {
            this.bytes = bytes;
            this.exports = exports;
            this.traced = traced;
            this.probed = probed;
            this.shift = probed.isEmpty() ? 0 : 1;
        }

        /** Maps a function index of the original module to its index in the patched one. */
        private int moved(int function) {
            return function >= importedFunctions ? function + shift : function;
        }

        Result run() {
            if (bytes.length < 8 || bytes[0] != 0 || bytes[1] != 'a' || bytes[2] != 's' || bytes[3] != 'm') {
                throw new IllegalArgumentException("not a wasm module");
            }
            WasmBytes in = new WasmBytes(bytes, 8);
            while (in.position() < bytes.length) {
                int id = in.u8();
                int size = in.u32();
                int start = in.position();
                sections.add(new Section(id, start, start + size));
                in.position(start + size);
            }
            readCounts();
            clearSharedMemory();
            if (shift != 0) {
                typeIndex("ii>");
            }
            byte[] code = rewriteCode();
            ByteArrayOutputStream out = new ByteArrayOutputStream(bytes.length + 4096);
            out.write(bytes, 0, 8);
            for (Section s : sections) {
                byte[] payload = switch (s.id) {
                    case SECTION_TYPE -> rewriteTypes(s);
                    case SECTION_IMPORT -> rewriteImports(s);
                    case SECTION_START -> rewriteStart(s);
                    case SECTION_ELEMENT -> rewriteElements(s);
                    case SECTION_FUNCTION -> rewriteFunctions(s);
                    case SECTION_EXPORT -> rewriteExports(s);
                    case SECTION_GLOBAL -> rewriteGlobals(s);
                    case SECTION_CODE -> code;
                    default -> java.util.Arrays.copyOfRange(bytes, s.start, s.end);
                };
                out.write(s.id);
                WasmBytes.writeU32(out, payload.length);
                out.writeBytes(payload);
            }
            return new Result(out.toByteArray(), atomicCounts, opcodeCounts, helperOrder.size(), globalCount);
        }

        private Section section(int id) {
            for (Section s : sections) {
                if (s.id == id) {
                    return s;
                }
            }
            throw new IllegalArgumentException("section " + id + " missing");
        }

        private void readCounts() {
            WasmBytes t = new WasmBytes(bytes, section(SECTION_TYPE).start);
            typeCount = t.u32();
            for (int i = 0; i < typeCount; i++) {
                if (t.u8() != 0x60) {
                    throw new IllegalArgumentException("type " + i + " is not a function type");
                }
                int np = t.u32();
                byte[] params = java.util.Arrays.copyOfRange(bytes, t.position(), t.position() + np);
                t.skip(np);
                int nr = t.u32();
                byte[] results = java.util.Arrays.copyOfRange(bytes, t.position(), t.position() + nr);
                t.skip(nr);
                types.add(new byte[][]{params, results});
            }
            WasmBytes fn = new WasmBytes(bytes, section(SECTION_FUNCTION).start);
            definedFunctions = fn.u32();
            functionTypes = new int[definedFunctions];
            for (int i = 0; i < definedFunctions; i++) {
                functionTypes[i] = fn.u32();
            }
            globalCount = new WasmBytes(bytes, section(SECTION_GLOBAL).start).u32();
            WasmBytes in = new WasmBytes(bytes, section(SECTION_IMPORT).start);
            int count = in.u32();
            for (int i = 0; i < count; i++) {
                in.skip(in.u32());
                in.skip(in.u32());
                int kind = in.u8();
                switch (kind) {
                    case 0 -> {
                        in.u32();
                        importedFunctions++;
                    }
                    case 1 -> {
                        in.u8();
                        skipLimits(in);
                    }
                    case 2 -> skipLimits(in);
                    case 3 -> throw new IllegalArgumentException(
                            "imported globals are not supported: the oracle's globals are numbered after the module's");
                    default -> throw new IllegalArgumentException("import kind " + kind);
                }
            }
        }

        private static void skipLimits(WasmBytes in) {
            int flags = in.u8();
            in.u32();
            if ((flags & 1) != 0) {
                in.u32();
            }
        }

        private void clearSharedMemory() {
            WasmBytes in = new WasmBytes(bytes, section(SECTION_IMPORT).start);
            int count = in.u32();
            for (int i = 0; i < count; i++) {
                in.skip(in.u32());
                in.skip(in.u32());
                int kind = in.u8();
                switch (kind) {
                    case 0 -> in.u32();
                    case 1 -> {
                        in.u8();
                        skipLimits(in);
                    }
                    case 2 -> {
                        int at = in.position();
                        bytes[at] = (byte) (bytes[at] & ~0x02);
                        skipLimits(in);
                    }
                    default -> in.skip(2);
                }
            }
        }

        private byte[] rewriteTypes(Section s) {
            WasmBytes in = new WasmBytes(bytes, s.start);
            int count = in.u32();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            WasmBytes.writeU32(out, count + newTypes.size());
            out.write(bytes, in.position(), s.end - in.position());
            for (String signature : newTypes.keySet()) {
                String[] parts = signature.split(">", -1);
                out.write(0x60);
                WasmBytes.writeU32(out, parts[0].length());
                for (char c : parts[0].toCharArray()) {
                    out.write(valType(c));
                }
                WasmBytes.writeU32(out, parts[1].length());
                for (char c : parts[1].toCharArray()) {
                    out.write(valType(c));
                }
            }
            return out.toByteArray();
        }

        private static int valType(char c) {
            return switch (c) {
                case 'i' -> 0x7F;
                case 'I' -> 0x7E;
                default -> throw new IllegalArgumentException("value type " + c);
            };
        }

        private byte[] rewriteFunctions(Section s) {
            WasmBytes in = new WasmBytes(bytes, s.start);
            int count = in.u32();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            WasmBytes.writeU32(out, count + helperOrder.size() + tracedBodies.size());
            out.write(bytes, in.position(), s.end - in.position());
            for (HelperKey key : helperOrder.keySet()) {
                WasmBytes.writeU32(out, typeIndex(helperSignature(key.subOpcode)));
            }
            for (int f : tracedBodies.keySet()) {
                WasmBytes.writeU32(out, functionTypes[f - importedFunctions]);
            }
            return out.toByteArray();
        }

        private byte[] rewriteImports(Section s) {
            if (shift == 0) {
                return java.util.Arrays.copyOfRange(bytes, s.start, s.end);
            }
            WasmBytes in = new WasmBytes(bytes, s.start);
            int count = in.u32();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            WasmBytes.writeU32(out, count + 1);
            out.write(bytes, in.position(), s.end - in.position());
            WasmBytes.writeName(out, PROBE_MODULE);
            WasmBytes.writeName(out, PROBE_NAME);
            out.write(0);
            WasmBytes.writeU32(out, typeIndex("ii>"));
            return out.toByteArray();
        }

        private byte[] rewriteStart(Section s) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            WasmBytes.writeU32(out, moved(new WasmBytes(bytes, s.start).u32()));
            return out.toByteArray();
        }

        private byte[] rewriteElements(Section s) {
            if (shift == 0) {
                return java.util.Arrays.copyOfRange(bytes, s.start, s.end);
            }
            WasmBytes in = new WasmBytes(bytes, s.start);
            int count = in.u32();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            WasmBytes.writeU32(out, count);
            for (int i = 0; i < count; i++) {
                int flags = in.u32();
                WasmBytes.writeU32(out, flags);
                int at = in.position();
                switch (flags) {
                    case 0 -> skipConstExpr(in);
                    case 1, 3 -> in.u8();
                    case 2 -> {
                        in.u32();
                        skipConstExpr(in);
                        in.u8();
                    }
                    default -> throw new IllegalArgumentException("element segment kind " + flags);
                }
                out.write(bytes, at, in.position() - at);
                int n = in.u32();
                WasmBytes.writeU32(out, n);
                for (int k = 0; k < n; k++) {
                    WasmBytes.writeU32(out, moved(in.u32()));
                }
            }
            return out.toByteArray();
        }

        /** Skips an {@code i32.const n end} or {@code global.get n end} offset expression. */
        private static void skipConstExpr(WasmBytes in) {
            int op = in.u8();
            switch (op) {
                case 0x41, 0x42 -> in.s64();
                case 0x23 -> in.u32();
                default -> throw new IllegalArgumentException("offset expression opcode 0x" + Integer.toHexString(op));
            }
            if (in.u8() != 0x0B) {
                throw new IllegalArgumentException("offset expression longer than one instruction");
            }
        }

        private byte[] rewriteExports(Section s) {
            WasmBytes in = new WasmBytes(bytes, s.start);
            int count = in.u32();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            WasmBytes.writeU32(out, count + exports.size() + 3);
            for (int i = 0; i < count; i++) {
                int at = in.position();
                in.skip(in.u32());
                int kind = in.u8();
                out.write(bytes, at, in.position() - at);
                int index = in.u32();
                WasmBytes.writeU32(out, kind == 0 ? moved(index) : index);
            }
            for (Map.Entry<String, Integer> e : new TreeMap<>(exports).entrySet()) {
                WasmBytes.writeName(out, e.getKey());
                out.write(0);
                WasmBytes.writeU32(out, moved(e.getValue()));
            }
            WasmBytes.writeName(out, "oracle_trace_ptr");
            out.write(3);
            WasmBytes.writeU32(out, globalCount);
            WasmBytes.writeName(out, "oracle_trace_end");
            out.write(3);
            WasmBytes.writeU32(out, globalCount + 1);
            WasmBytes.writeName(out, "oracle_probe_buf");
            out.write(3);
            WasmBytes.writeU32(out, globalCount + 2);
            return out.toByteArray();
        }

        private byte[] rewriteGlobals(Section s) {
            WasmBytes in = new WasmBytes(bytes, s.start);
            int count = in.u32();
            if (shift != 0) {
                WasmBytes scan = new WasmBytes(bytes, in.position());
                for (int i = 0; i < count; i++) {
                    scan.u8();
                    scan.u8();
                    // Constant expressions here are i32/i64/f32/f64.const, global.get or ref.null/ref.func, then end.
                    while (true) {
                        int op = scan.u8();
                        if (op == 0x0B) {
                            break;
                        }
                        switch (op) {
                            case 0x41, 0x42 -> scan.s64();
                            case 0x43 -> scan.skip(4);
                            case 0x44 -> scan.skip(8);
                            case 0x23 -> scan.u32();
                            case 0xD0 -> scan.u8();
                            case 0xD2 -> throw new IllegalArgumentException(
                                    "ref.func in a global initializer cannot be renumbered");
                            default -> throw new IllegalArgumentException(
                                    "global initializer opcode 0x" + Integer.toHexString(op));
                        }
                    }
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            WasmBytes.writeU32(out, count + 3);
            out.write(bytes, in.position(), s.end - in.position());
            for (int i = 0; i < 3; i++) {
                out.writeBytes(new byte[]{0x7F, 0x01, 0x41, 0x00, 0x0B});
            }
            return out.toByteArray();
        }

        private int typeIndex(String signature) {
            Integer index = newTypes.get(signature);
            if (index == null) {
                index = typeCount + newTypes.size();
                newTypes.put(signature, index);
            }
            return index;
        }

        private byte[] rewriteCode() {
            Section s = section(SECTION_CODE);
            WasmBytes in = new WasmBytes(bytes, s.start);
            int count = in.u32();
            ByteArrayOutputStream out = new ByteArrayOutputStream(s.end - s.start + 4096);
            ByteArrayOutputStream body = new ByteArrayOutputStream(1 << 16);
            List<byte[]> bodies = new ArrayList<>(count);
            for (int f = 0; f < count; f++) {
                int size = in.u32();
                int end = in.position() + size;
                body.reset();
                int locals = in.u32();
                WasmBytes.writeU32(body, locals);
                for (int i = 0; i < locals; i++) {
                    WasmBytes.writeU32(body, in.u32());
                    body.write(in.u8());
                }
                while (in.position() < end) {
                    instruction(in, body);
                }
                if (in.position() != end) {
                    throw new IllegalArgumentException("function " + f + " overruns its body");
                }
                int index = importedFunctions + f;
                if (traced.contains(index) || probed.contains(index)) {
                    tracedBodies.put(index, body.toByteArray());
                    bodies.add(null);
                } else {
                    bodies.add(body.toByteArray());
                }
            }
            for (HelperKey key : helperOrder.keySet()) {
                typeIndex(helperSignature(key.subOpcode));
            }
            java.util.Set<Integer> wrapped = new java.util.TreeSet<>(traced);
            wrapped.addAll(probed);
            if (!tracedBodies.keySet().equals(wrapped)) {
                wrapped.removeAll(tracedBodies.keySet());
                throw new IllegalArgumentException("traced or probed functions not defined: " + wrapped);
            }
            Map<Integer, Integer> moved = new TreeMap<>();
            int next = importedFunctions + shift + definedFunctions + helperOrder.size();
            for (int f : tracedBodies.keySet()) {
                moved.put(f, next++);
            }
            WasmBytes.writeU32(out, count + helperOrder.size() + tracedBodies.size());
            for (int f = 0; f < count; f++) {
                byte[] b = bodies.get(f);
                if (b == null) {
                    int index = importedFunctions + f;
                    b = probed.contains(index) ? probeWrapper(index, moved.get(index))
                            : traceWrapper(index, moved.get(index));
                }
                WasmBytes.writeU32(out, b.length);
                out.writeBytes(b);
            }
            for (HelperKey key : helperOrder.keySet()) {
                byte[] b = helperBody(key);
                WasmBytes.writeU32(out, b.length);
                out.writeBytes(b);
            }
            for (byte[] b : tracedBodies.values()) {
                WasmBytes.writeU32(out, b.length);
                out.writeBytes(b);
            }
            return out.toByteArray();
        }

        private byte[] probeWrapper(int function, int original) {
            byte[][] type = types.get(functionTypes[function - importedFunctions]);
            byte[] params = type[0];
            byte[] results = type[1];
            if (results.length > 1) {
                throw new IllegalArgumentException("cannot probe function " + function + ": several results");
            }
            int buffer = globalCount + 2;
            int temp = params.length;
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            if (results.length == 1) {
                b.write(1);
                b.write(1);
                b.write(results[0]);
            } else {
                b.write(0);
            }
            // if (buf != 0) { spill the parameters; probe(id, buf) }
            b.write(0x23);
            WasmBytes.writeU32(b, buffer);
            b.write(0x04);
            b.write(0x40);
            for (int i = 0; i < params.length; i++) {
                b.write(0x23);
                WasmBytes.writeU32(b, buffer);
                b.write(0x20);
                WasmBytes.writeU32(b, i);
                store(b, params[i], 8 * i);
            }
            callProbe(b, function, buffer);
            b.write(0x0B);
            for (int i = 0; i < params.length; i++) {
                b.write(0x20);
                WasmBytes.writeU32(b, i);
            }
            b.write(0x10);
            WasmBytes.writeU32(b, original);
            if (results.length == 1) {
                b.write(0x21);
                WasmBytes.writeU32(b, temp);
            }
            b.write(0x23);
            WasmBytes.writeU32(b, buffer);
            b.write(0x04);
            b.write(0x40);
            if (results.length == 1) {
                b.write(0x23);
                WasmBytes.writeU32(b, buffer);
                b.write(0x20);
                WasmBytes.writeU32(b, temp);
                store(b, results[0], 0);
            }
            callProbe(b, function | PROBE_EXIT, buffer);
            b.write(0x0B);
            if (results.length == 1) {
                b.write(0x20);
                WasmBytes.writeU32(b, temp);
            }
            b.write(0x0B);
            return b.toByteArray();
        }

        private void callProbe(ByteArrayOutputStream b, int id, int buffer) {
            b.write(0x41);
            WasmBytes.writeS64(b, id);
            b.write(0x23);
            WasmBytes.writeU32(b, buffer);
            b.write(0x10);
            WasmBytes.writeU32(b, importedFunctions);
        }

        /** Emits a store of the value on the stack, of a value type, at a byte offset of the address below it. */
        private static void store(ByteArrayOutputStream b, byte valueType, int offset) {
            switch (valueType) {
                case 0x7F -> {
                    b.write(0x36);
                    b.write(2);
                }
                case 0x7E -> {
                    b.write(0x37);
                    b.write(3);
                }
                case 0x7D -> {
                    b.write(0x38);
                    b.write(2);
                }
                case 0x7C -> {
                    b.write(0x39);
                    b.write(3);
                }
                default -> throw new IllegalArgumentException("cannot probe value type 0x"
                        + Integer.toHexString(valueType & 0xFF));
            }
            WasmBytes.writeU32(b, offset);
        }

        private byte[] traceWrapper(int function, int original) {
            byte[][] type = types.get(functionTypes[function - importedFunctions]);
            byte[] params = type[0];
            byte[] results = type[1];
            boolean i32Result = results.length == 1 && results[0] == 0x7F;
            int temp = params.length;
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            if (i32Result) {
                b.write(1);
                b.write(1);
                b.write(0x7F);
            } else {
                b.write(0);
            }
            record(b, function, params.length > 0 && params[0] == 0x7F ? 0 : -1);
            for (int i = 0; i < params.length; i++) {
                b.write(0x20);
                WasmBytes.writeU32(b, i);
            }
            b.write(0x10);
            WasmBytes.writeU32(b, original);
            if (i32Result) {
                b.write(0x21);
                WasmBytes.writeU32(b, temp);
                record(b, function | 0x80000000, temp);
                b.write(0x20);
                WasmBytes.writeU32(b, temp);
            } else {
                record(b, function | 0x80000000, -1);
            }
            b.write(0x0B);
            return b.toByteArray();
        }

        /** Emits: if (ptr < end) { mem[ptr] = id; mem[ptr + 4] = local or 0; ptr += 8 } */
        private void record(ByteArrayOutputStream b, int id, int local) {
            int ptr = globalCount;
            int end = globalCount + 1;
            b.write(0x23);
            WasmBytes.writeU32(b, ptr);
            b.write(0x23);
            WasmBytes.writeU32(b, end);
            b.write(0x49);
            b.write(0x04);
            b.write(0x40);
            b.write(0x23);
            WasmBytes.writeU32(b, ptr);
            b.write(0x41);
            WasmBytes.writeS64(b, id);
            b.write(0x36);
            b.write(2);
            b.write(0);
            b.write(0x23);
            WasmBytes.writeU32(b, ptr);
            if (local >= 0) {
                b.write(0x20);
                WasmBytes.writeU32(b, local);
            } else {
                b.write(0x41);
                b.write(0);
            }
            b.write(0x36);
            b.write(2);
            b.write(4);
            b.write(0x23);
            WasmBytes.writeU32(b, ptr);
            b.write(0x41);
            b.write(8);
            b.write(0x6A);
            b.write(0x24);
            WasmBytes.writeU32(b, ptr);
            b.write(0x0B);
        }

        private void count(Map<String, Integer> counts, String key) {
            counts.merge(key, 1, Integer::sum);
        }

        private void copy(WasmBytes in, ByteArrayOutputStream out, int from) {
            out.write(bytes, from, in.position() - from);
        }

        private void instruction(WasmBytes in, ByteArrayOutputStream out) {
            int at = in.position();
            int op = in.u8();
            switch (op) {
                case 0x00, 0x01, 0x05, 0x0B, 0x0F, 0x1A, 0x1B, 0xD1 -> {
                }
                case 0x02, 0x03, 0x04 -> blockType(in);
                case 0x10, 0xD2 -> {
                    int target = in.u32();
                    if (shift != 0 && target >= importedFunctions) {
                        out.write(op);
                        WasmBytes.writeU32(out, target + shift);
                        return;
                    }
                }
                case 0x0C, 0x0D, 0x20, 0x21, 0x22, 0x23, 0x24, 0x25, 0x26 -> in.u32();
                case 0x0E -> {
                    int n = in.u32();
                    for (int i = 0; i <= n; i++) {
                        in.u32();
                    }
                }
                case 0x11 -> {
                    in.u32();
                    in.u32();
                }
                case 0x1C -> {
                    int n = in.u32();
                    in.skip(n);
                }
                case 0x3F, 0x40 -> in.u8();
                case 0x41, 0x42 -> in.s64();
                case 0x43 -> in.skip(4);
                case 0x44 -> in.skip(8);
                case 0xD0 -> in.u8();
                case 0xFC -> {
                    count(opcodeCounts, "0xFC");
                    prefixFc(in);
                }
                case 0xFE -> {
                    count(opcodeCounts, "0xFE");
                    atomic(in, out, at);
                    return;
                }
                case 0xFD -> throw new IllegalArgumentException("SIMD opcode at " + at);
                case 0x06, 0x07, 0x08, 0x09, 0x0A, 0x18, 0x19, 0x1F -> throw new IllegalArgumentException(
                        "exception opcode 0x" + Integer.toHexString(op) + " at " + at);
                case 0x12, 0x13 -> throw new IllegalArgumentException("tail call at " + at);
                default -> {
                    if (op >= 0x28 && op <= 0x3E) {
                        in.u32();
                        in.u32();
                    } else if (op < 0x45 || op > 0xC4) {
                        throw new IllegalArgumentException("unknown opcode 0x" + Integer.toHexString(op) + " at " + at);
                    }
                }
            }
            copy(in, out, at);
        }

        private static void blockType(WasmBytes in) {
            int b = in.bytes()[in.position()] & 0xFF;
            if (b == 0x40 || b == 0x7F || b == 0x7E || b == 0x7D || b == 0x7C || b == 0x7B || b == 0x70
                    || b == 0x6F) {
                in.u8();
            } else {
                in.s64();
            }
        }

        private static void prefixFc(WasmBytes in) {
            int sub = in.u32();
            switch (sub) {
                case 0, 1, 2, 3, 4, 5, 6, 7 -> {
                }
                case 8 -> {
                    in.u32();
                    in.u8();
                }
                case 9, 13, 15, 16, 17 -> in.u32();
                case 10 -> in.skip(2);
                case 11 -> in.u8();
                case 12, 14 -> {
                    in.u32();
                    in.u32();
                }
                default -> throw new IllegalArgumentException("unknown 0xFC sub-opcode " + sub);
            }
        }

        private void atomic(WasmBytes in, ByteArrayOutputStream out, int at) {
            int sub = in.u32();
            if (sub == 0x03) {
                in.u8();
                count(atomicCounts, "atomic.fence");
                out.write(0x01);
                return;
            }
            int align = in.u32();
            long offset = in.u32() & 0xFFFFFFFFL;
            if (sub == 0x00) {
                count(atomicCounts, "memory.atomic.notify");
                out.write(0x1A);
                out.write(0x1A);
                out.write(0x41);
                out.write(0x00);
                return;
            }
            if (sub == 0x01 || sub == 0x02) {
                count(atomicCounts, sub == 0x01 ? "memory.atomic.wait32" : "memory.atomic.wait64");
                call(out, sub, offset);
                return;
            }
            if (sub >= 0x10 && sub <= 0x16) {
                count(atomicCounts, "load 0x" + Integer.toHexString(sub));
                out.write(LOAD[sub - 0x10]);
                WasmBytes.writeU32(out, align);
                WasmBytes.writeU32(out, offset);
                return;
            }
            if (sub >= 0x17 && sub <= 0x1D) {
                count(atomicCounts, "store 0x" + Integer.toHexString(sub));
                out.write(STORE[sub - 0x17]);
                WasmBytes.writeU32(out, align);
                WasmBytes.writeU32(out, offset);
                return;
            }
            if (sub >= 0x1E && sub <= 0x4E) {
                count(atomicCounts, "rmw 0x" + Integer.toHexString(sub));
                call(out, sub, offset);
                return;
            }
            throw new IllegalArgumentException("unknown atomic sub-opcode 0x" + Integer.toHexString(sub) + " at " + at);
        }

        private void call(ByteArrayOutputStream out, int sub, long offset) {
            HelperKey key = new HelperKey(sub, offset);
            // Helpers are numbered in the order of first use, after every defined function.
            int order = helperOrder.computeIfAbsent(key, k -> helperOrder.size());
            out.write(0x10);
            WasmBytes.writeU32(out, importedFunctions + shift + definedFunctions + order);
        }

        private String helperSignature(int sub) {
            if (sub == 0x01) {
                return "iiI>i";
            }
            if (sub == 0x02) {
                return "iII>i";
            }
            char t = wide(variant(sub)) ? 'I' : 'i';
            return sub >= 0x48 ? "i" + t + t + ">" + t : "i" + t + ">" + t;
        }

        private static int variant(int sub) {
            return (sub - 0x1E) % 7;
        }

        private static boolean wide(int variant) {
            return variant == 1 || variant >= 4;
        }

        private byte[] helperBody(HelperKey key) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            int sub = key.subOpcode;
            if (sub == 0x01 || sub == 0x02) {
                b.write(0);
                b.write(0x20);
                b.write(0);
                b.write(sub == 0x01 ? 0x28 : 0x29);
                WasmBytes.writeU32(b, sub == 0x01 ? 2 : 3);
                WasmBytes.writeU32(b, key.offset);
                b.write(0x20);
                b.write(1);
                b.write(sub == 0x01 ? 0x47 : 0x52);
                b.write(0x04);
                b.write(0x7F);
                b.write(0x41);
                b.write(1);
                b.write(0x05);
                b.write(0x41);
                b.write(2);
                b.write(0x0B);
                b.write(0x0B);
                return b.toByteArray();
            }
            int v = variant(sub);
            boolean wide = wide(v);
            int load = RMW_LOAD[v];
            int store = RMW_STORE[v];
            int align = RMW_ALIGN[v];
            boolean cmpxchg = sub >= 0x48;
            int oldLocal = cmpxchg ? 3 : 2;
            b.write(1);
            b.write(1);
            b.write(wide ? 0x7E : 0x7F);
            b.write(0x20);
            b.write(0);
            b.write(load);
            WasmBytes.writeU32(b, align);
            WasmBytes.writeU32(b, key.offset);
            b.write(0x21);
            b.write(oldLocal);
            if (cmpxchg) {
                b.write(0x20);
                b.write(3);
                b.write(0x20);
                b.write(1);
                long mask = MASK[v];
                if (mask != 0) {
                    b.write(wide ? 0x42 : 0x41);
                    WasmBytes.writeS64(b, wide ? mask : (int) mask);
                    b.write(wide ? 0x83 : 0x71);
                }
                b.write(wide ? 0x51 : 0x46);
                b.write(0x04);
                b.write(0x40);
                b.write(0x20);
                b.write(0);
                b.write(0x20);
                b.write(2);
                b.write(store);
                WasmBytes.writeU32(b, align);
                WasmBytes.writeU32(b, key.offset);
                b.write(0x0B);
            } else {
                b.write(0x20);
                b.write(0);
                int group = (sub - 0x1E) / 7;
                if (group == 5) {
                    b.write(0x20);
                    b.write(1);
                } else {
                    b.write(0x20);
                    b.write(2);
                    b.write(0x20);
                    b.write(1);
                    b.write(wide ? BINOP_I64[group] : BINOP_I32[group]);
                }
                b.write(store);
                WasmBytes.writeU32(b, align);
                WasmBytes.writeU32(b, key.offset);
            }
            b.write(0x20);
            b.write(oldLocal);
            b.write(0x0B);
            return b.toByteArray();
        }
    }

    private static final int[] LOAD = {0x28, 0x29, 0x2D, 0x2F, 0x31, 0x33, 0x35};
    private static final int[] STORE = {0x36, 0x37, 0x3A, 0x3B, 0x3C, 0x3D, 0x3E};
    private static final int[] RMW_LOAD = LOAD;
    private static final int[] RMW_STORE = STORE;
    private static final int[] RMW_ALIGN = {2, 3, 0, 1, 0, 1, 2};
    private static final long[] MASK = {0, 0, 0xFF, 0xFFFF, 0xFF, 0xFFFF, 0xFFFFFFFFL};
    private static final int[] BINOP_I32 = {0x6A, 0x6B, 0x71, 0x72, 0x73};
    private static final int[] BINOP_I64 = {0x7C, 0x7D, 0x83, 0x84, 0x85};
}
