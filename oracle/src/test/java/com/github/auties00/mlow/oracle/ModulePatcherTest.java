package com.github.auties00.mlow.oracle;

import com.dylibso.chicory.runtime.ByteArrayMemory;
import com.dylibso.chicory.runtime.HostFunction;
import com.dylibso.chicory.runtime.ImportMemory;
import com.dylibso.chicory.runtime.ImportValues;
import com.dylibso.chicory.runtime.Instance;
import com.dylibso.chicory.wasm.Parser;
import com.dylibso.chicory.wasm.types.FunctionType;
import com.dylibso.chicory.wasm.types.MemoryLimits;
import com.dylibso.chicory.wasm.types.ValType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ModulePatcher")
class ModulePatcherTest {
    // A module importing a shared memory, with functions that use atomics; assembled by hand so that the test needs
    // no WhatsApp module.
    private static byte[] module() {
        ByteArrayOutputStream m = new ByteArrayOutputStream();
        m.writeBytes(new byte[]{0, 'a', 's', 'm', 1, 0, 0, 0});
        // Types: 0 = (i32, i32) -> i32, 1 = (i32, i32, i32) -> i32, 2 = (i32) -> i32
        section(m, 1, bytes(3, 0x60, 2, 0x7F, 0x7F, 1, 0x7F, 0x60, 3, 0x7F, 0x7F, 0x7F, 1, 0x7F, 0x60, 1, 0x7F, 1,
                0x7F));
        // Import env.memory, shared, min 1, max 1
        ByteArrayOutputStream imp = new ByteArrayOutputStream();
        imp.write(1);
        WasmBytes.writeName(imp, "env");
        WasmBytes.writeName(imp, "memory");
        imp.writeBytes(bytes(2, 0x03, 1, 1));
        section(m, 2, imp.toByteArray());
        // Functions: add (type 0), cmpxchg (type 1), load8 (type 2), xchg16 (type 0)
        section(m, 3, bytes(4, 0, 1, 2, 0));
        section(m, 6, bytes(0));
        ByteArrayOutputStream exp = new ByteArrayOutputStream();
        exp.write(4);
        String[] names = {"add", "cmpxchg", "load8", "xchg16"};
        for (int i = 0; i < 4; i++) {
            WasmBytes.writeName(exp, names[i]);
            exp.write(0);
            exp.write(i);
        }
        section(m, 7, exp.toByteArray());
        ByteArrayOutputStream code = new ByteArrayOutputStream();
        code.write(4);
        // add(addr, v): i32.atomic.rmw.add offset=8, then an atomic fence
        body(code, bytes(0, 0x20, 0, 0x20, 1, 0xFE, 0x1E, 2, 8, 0xFE, 0x03, 0, 0x0B));
        // cmpxchg(addr, expected, replacement): i32.atomic.rmw8.cmpxchg_u offset=0
        body(code, bytes(0, 0x20, 0, 0x20, 1, 0x20, 2, 0xFE, 0x4A, 0, 0, 0x0B));
        // load8(addr): i32.atomic.load8_u offset=4
        body(code, bytes(0, 0x20, 0, 0xFE, 0x12, 0, 4, 0x0B));
        // xchg16(addr, v): i32.atomic.rmw16.xchg_u offset=2
        body(code, bytes(0, 0x20, 0, 0x20, 1, 0xFE, 0x44, 1, 2, 0x0B));
        section(m, 10, code.toByteArray());
        return m.toByteArray();
    }

    private static byte[] bytes(int... values) {
        byte[] b = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            b[i] = (byte) values[i];
        }
        return b;
    }

    private static void section(ByteArrayOutputStream m, int id, byte[] payload) {
        m.write(id);
        WasmBytes.writeU32(m, payload.length);
        m.writeBytes(payload);
    }

    private static void body(ByteArrayOutputStream code, byte[] b) {
        WasmBytes.writeU32(code, b.length);
        code.writeBytes(b);
    }

    private static Instance instantiate(byte[] module) {
        var memory = new ByteArrayMemory(new MemoryLimits(1, 1));
        return Instance.builder(Parser.parse(module))
                .withImportValues(ImportValues.builder().addMemory(new ImportMemory("env", "memory", memory)).build())
                .build();
    }

    @Nested
    @DisplayName("strips atomics")
    class Strip {
        @Test
        @DisplayName("leaves no atomic instruction and clears the shared flag")
        void noAtomics() {
            ModulePatcher.Result once = ModulePatcher.patch(module(), Map.of());
            assertEquals(5, once.atomicCounts().values().stream().mapToInt(Integer::intValue).sum());
            ModulePatcher.Result twice = ModulePatcher.patch(once.module(), Map.of());
            assertTrue(twice.atomicCounts().isEmpty());
            assertTrue(Parser.parse(once.module()).importSection().stream()
                    .noneMatch(i -> i.toString().contains("shared=true")));
        }

        @Test
        @DisplayName("keeps the read-modify-write semantics on one thread")
        void semantics() {
            Instance instance = instantiate(ModulePatcher.patch(module(), Map.of()).module());
            var mem = instance.memory();
            mem.writeI32(108, 40);
            assertEquals(40, instance.export("add").apply(100, 2)[0]);
            assertEquals(42, mem.readInt(108));
            mem.writeByte(200, (byte) 0x7F);
            assertEquals(0x7F, instance.export("cmpxchg").apply(200, 0x17F, 5)[0], "expected is wrapped to 8 bits");
            assertEquals(5, mem.read(200));
            assertEquals(5, instance.export("cmpxchg").apply(200, 6, 9)[0]);
            assertEquals(5, mem.read(200), "no store when the value differs");
            mem.writeByte(304, (byte) 0xF0);
            assertEquals(0xF0, instance.export("load8").apply(300)[0]);
            mem.writeShort(402, (short) 0xBEEF);
            assertEquals(0xBEEF, instance.export("xchg16").apply(400, 0x12345)[0]);
            assertEquals(0x2345, mem.readShort(402) & 0xFFFF);
        }

        @Test
        @DisplayName("is deterministic")
        void deterministic() {
            assertEquals(OracleBuilds.sha256(ModulePatcher.patch(module(), Map.of("x", 0)).module()),
                    OracleBuilds.sha256(ModulePatcher.patch(module(), Map.of("x", 0)).module()));
        }
    }

    @Nested
    @DisplayName("traces")
    class Trace {
        @Test
        @DisplayName("records entry and exit of a traced function without changing its result")
        void trace() {
            ModulePatcher.Result r = ModulePatcher.patch(module(), Map.of(), Set.of(0));
            Instance instance = instantiate(r.module());
            var mem = instance.memory();
            instance.global(r.traceGlobal()).setValue(1024);
            instance.global(r.traceGlobal() + 1).setValue(2048);
            mem.writeI32(108, 1);
            assertEquals(1, instance.export("add").apply(100, 2)[0]);
            assertEquals(3, mem.readInt(108));
            assertEquals(1040, instance.global(r.traceGlobal()).getValue());
            assertEquals(0, mem.readInt(1024));
            assertEquals(100, mem.readInt(1028));
            assertEquals(0x80000000, mem.readInt(1032));
            assertEquals(1, mem.readInt(1036));
        }
    }

    @Nested
    @DisplayName("probes")
    class Probe {
        @Test
        @DisplayName("calls the probe import at entry and exit with the parameters and the result")
        void probe() {
            ModulePatcher.Result r = ModulePatcher.patch(module(), Map.of("oracle_add", 0), Set.of(), Set.of(0));
            List<int[]> calls = new ArrayList<>();
            var memory = new ByteArrayMemory(new MemoryLimits(1, 1));
            HostFunction probe = new HostFunction(ModulePatcher.PROBE_MODULE, ModulePatcher.PROBE_NAME,
                    FunctionType.of(List.of(ValType.I32, ValType.I32), List.of()), (inst, args) -> {
                        int buffer = (int) args[1];
                        calls.add(new int[]{(int) args[0], inst.memory().readInt(buffer),
                                inst.memory().readInt(buffer + 8)});
                        return null;
                    });
            Instance instance = Instance.builder(Parser.parse(r.module()))
                    .withImportValues(ImportValues.builder().addMemory(new ImportMemory("env", "memory", memory))
                            .addFunction(probe).build())
                    .build();
            memory.writeI32(108, 1);
            assertEquals(1, instance.export("add").apply(100, 2)[0]);
            assertTrue(calls.isEmpty(), "no probe call while the buffer is 0");
            instance.global(r.traceGlobal() + 2).setValue(4096);
            assertEquals(3, instance.export("oracle_add").apply(100, 2)[0]);
            assertEquals(5, memory.readInt(108));
            assertEquals(2, calls.size());
            assertEquals(List.of(0, 100, 2), List.of(calls.get(0)[0], calls.get(0)[1], calls.get(0)[2]));
            assertEquals(List.of(ModulePatcher.PROBE_EXIT, 3), List.of(calls.get(1)[0], calls.get(1)[1]));
        }

        @Test
        @DisplayName("renumbers the other functions so that they still run")
        void renumbers() {
            ModulePatcher.Result r = ModulePatcher.patch(module(), Map.of(), Set.of(1), Set.of(0));
            var memory = new ByteArrayMemory(new MemoryLimits(1, 1));
            HostFunction probe = new HostFunction(ModulePatcher.PROBE_MODULE, ModulePatcher.PROBE_NAME,
                    FunctionType.of(List.of(ValType.I32, ValType.I32), List.of()), (inst, args) -> null);
            Instance instance = Instance.builder(Parser.parse(r.module()))
                    .withImportValues(ImportValues.builder().addMemory(new ImportMemory("env", "memory", memory))
                            .addFunction(probe).build())
                    .build();
            memory.writeByte(200, (byte) 7);
            assertEquals(7, instance.export("cmpxchg").apply(200, 7, 9)[0]);
            assertEquals(9, memory.read(200));
            memory.writeShort(402, (short) 0x1234);
            assertEquals(0x1234, instance.export("xchg16").apply(400, 5)[0]);
        }
    }

    // A module with an imported function, a call and a ref.func to defined functions, element segments of both
    // active kinds, a start function, and functions of i64, f32 and f64 types; assembled by hand.
    private static byte[] renumberingModule() {
        ByteArrayOutputStream m = new ByteArrayOutputStream();
        m.writeBytes(new byte[]{0, 'a', 's', 'm', 1, 0, 0, 0});
        // Types: 0 (i32)->i32, 1 (i64 f32 f64)->(), 2 (f64)->f64, 3 ()->(), 4 (i32 i32)->i32, 5 ()->i32
        section(m, 1, bytes(6, 0x60, 1, 0x7F, 1, 0x7F, 0x60, 3, 0x7E, 0x7D, 0x7C, 0, 0x60, 1, 0x7C, 1, 0x7C,
                0x60, 0, 0, 0x60, 2, 0x7F, 0x7F, 1, 0x7F, 0x60, 0, 1, 0x7F));
        ByteArrayOutputStream imp = new ByteArrayOutputStream();
        imp.write(2);
        WasmBytes.writeName(imp, "env");
        WasmBytes.writeName(imp, "ext");
        imp.writeBytes(bytes(0, 0));
        WasmBytes.writeName(imp, "env");
        WasmBytes.writeName(imp, "memory");
        imp.writeBytes(bytes(2, 0, 1));
        section(m, 2, imp.toByteArray());
        // Defined functions 1..6: sq (2), store3 (1), caller (4), indirect (0), start (3), callsq (5)
        section(m, 3, bytes(6, 2, 1, 4, 0, 3, 5));
        section(m, 4, bytes(1, 0x70, 0, 4));
        section(m, 6, bytes(0));
        ByteArrayOutputStream exp = new ByteArrayOutputStream();
        String[] names = {"sq", "store3", "caller", "indirect", "callsq"};
        int[] indices = {1, 2, 3, 4, 6};
        exp.write(names.length);
        for (int i = 0; i < names.length; i++) {
            WasmBytes.writeName(exp, names[i]);
            exp.write(0);
            exp.write(indices[i]);
        }
        section(m, 7, exp.toByteArray());
        section(m, 8, bytes(5));
        // Element segments: flags 0 puts sq at slot 0; flags 2 puts sq and caller at slots 1 and 2
        section(m, 9, bytes(2, 0, 0x41, 0, 0x0B, 1, 1, 2, 0, 0x41, 1, 0x0B, 0, 2, 1, 3));
        ByteArrayOutputStream code = new ByteArrayOutputStream();
        code.write(6);
        // sq(x) = x * x
        body(code, bytes(0, 0x20, 0, 0x20, 0, 0xA2, 0x0B));
        // store3(a, b, c): mem[0] = a (i64), mem[8] = b (f32), mem[16] = c (f64)
        body(code, bytes(0, 0x41, 0, 0x20, 0, 0x37, 3, 0, 0x41, 8, 0x20, 1, 0x38, 2, 0, 0x41, 16, 0x20, 2, 0x39, 3, 0,
                0x0B));
        // caller(a, b) = ext(a) + b
        body(code, bytes(0, 0x20, 0, 0x10, 0, 0x20, 1, 0x6A, 0x0B));
        // indirect(i) = (int) table[i](3.0)
        body(code, bytes(0, 0x44, 0, 0, 0, 0, 0, 0, 8, 0x40, 0x20, 0, 0x11, 2, 0, 0xAA, 0x0B));
        // start: mem[1000] = 77
        body(code, bytes(0, 0x41, 0xE8, 7, 0x41, 0xCD, 0, 0x36, 2, 0, 0x0B));
        // callsq() = (int) sq(2.0) + ref.is_null(ref.func sq)
        body(code, bytes(0, 0x44, 0, 0, 0, 0, 0, 0, 0, 0x40, 0x10, 1, 0xAA, 0xD2, 1, 0xD1, 0x6A, 0x0B));
        section(m, 10, code.toByteArray());
        return m.toByteArray();
    }

    @Nested
    @DisplayName("renumbers")
    class Renumber {
        @Test
        @DisplayName("calls, function references, element segments, the start function and exports")
        void everything() {
            ModulePatcher.Result r = ModulePatcher.patch(renumberingModule(), Map.of("oracle_sq", 1), Set.of(3),
                    Set.of(1, 2));
            var memory = new ByteArrayMemory(new MemoryLimits(1, 1));
            List<long[]> calls = new ArrayList<>();
            HostFunction probe = new HostFunction(ModulePatcher.PROBE_MODULE, ModulePatcher.PROBE_NAME,
                    FunctionType.of(List.of(ValType.I32, ValType.I32), List.of()), (inst, args) -> {
                        java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(inst.memory().readBytes((int) args[1], 24))
                                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
                        calls.add(new long[]{args[0], b.getLong(0), b.getInt(8), b.getLong(16)});
                        return null;
                    });
            HostFunction ext = new HostFunction("env", "ext", FunctionType.of(List.of(ValType.I32),
                    List.of(ValType.I32)), (inst, args) -> new long[]{args[0] * 2});
            Instance instance = Instance.builder(Parser.parse(r.module()))
                    .withImportValues(ImportValues.builder().addMemory(new ImportMemory("env", "memory", memory))
                            .addFunction(ext).addFunction(probe).build())
                    .build();
            assertEquals(77, memory.readInt(1000), "the start function ran");
            instance.global(r.traceGlobal() + 2).setValue(4096);
            long nine = instance.export("sq").apply(Double.doubleToRawLongBits(3.0))[0];
            assertEquals(9.0, Double.longBitsToDouble(nine));
            assertEquals(2, calls.size());
            assertEquals(1, calls.get(0)[0]);
            assertEquals(3.0, Double.longBitsToDouble(calls.get(0)[1]));
            assertEquals(1 | ModulePatcher.PROBE_EXIT, (int) calls.get(1)[0]);
            assertEquals(9.0, Double.longBitsToDouble(calls.get(1)[1]));
            calls.clear();
            instance.export("store3").apply(5, Float.floatToRawIntBits(1.5f), Double.doubleToRawLongBits(2.25));
            assertEquals(5, java.nio.ByteBuffer.wrap(memory.readBytes(0, 8)).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .getLong());
            assertEquals(2, calls.size());
            assertEquals(5, calls.get(0)[1]);
            assertEquals(1.5f, Float.intBitsToFloat((int) calls.get(0)[2]));
            assertEquals(2.25, Double.longBitsToDouble(calls.get(0)[3]));
            assertEquals(2 | ModulePatcher.PROBE_EXIT, (int) calls.get(1)[0]);
            assertEquals(21, instance.export("caller").apply(10, 1)[0], "the imported function keeps its index");
            assertEquals(9, instance.export("indirect").apply(0)[0], "slot 0, from an element segment of kind 0");
            assertEquals(9, instance.export("indirect").apply(1)[0], "slot 1, from an element segment of kind 2");
            assertEquals(4, instance.export("callsq").apply()[0], "call and ref.func reach the moved function");
            assertEquals(Double.doubleToRawLongBits(9.0),
                    instance.export("oracle_sq").apply(Double.doubleToRawLongBits(3.0))[0]);
        }
    }
}
