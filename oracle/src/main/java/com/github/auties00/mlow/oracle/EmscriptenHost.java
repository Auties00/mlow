/* Implements the Emscripten runtime imports the module reaches, observed in the module. */
package com.github.auties00.mlow.oracle;

import com.dylibso.chicory.compiler.MachineFactoryCompiler;
import com.dylibso.chicory.runtime.ByteArrayMemory;
import com.dylibso.chicory.runtime.ExportFunction;
import com.dylibso.chicory.runtime.HostFunction;
import com.dylibso.chicory.runtime.ImportFunction;
import com.dylibso.chicory.runtime.ImportMemory;
import com.dylibso.chicory.runtime.ImportValues;
import com.dylibso.chicory.runtime.Instance;
import com.dylibso.chicory.runtime.Memory;
import com.dylibso.chicory.runtime.WasmFunctionHandle;
import com.dylibso.chicory.wasm.Parser;
import com.dylibso.chicory.wasm.WasmModule;
import com.dylibso.chicory.wasm.types.ExternalType;
import com.dylibso.chicory.wasm.types.FunctionImport;
import com.dylibso.chicory.wasm.types.FunctionType;
import com.dylibso.chicory.wasm.types.Import;
import com.dylibso.chicory.wasm.types.MemoryImport;
import com.dylibso.chicory.wasm.types.MemoryLimits;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;

/**
 * Hosts the patched voip module in Chicory, single-threaded, with the smallest Emscripten runtime that its
 * initialization and the codec calls reach.
 *
 * <p>Every import the host does not emulate traps with its name when called, so a run that reaches one fails
 * loudly instead of computing with a made-up value. Clocks and entropy are deterministic: the clock advances one
 * microsecond per read and the entropy is a fixed-seed generator, so two runs give the same bytes. Each import
 * called is counted ({@link #importCalls()}), and what the module writes to stdout, stderr or its logging
 * callback is kept in {@link #log()}.
 *
 * <p>Instances are not thread-safe.
 */
public final class EmscriptenHost {
    private final Instance instance;
    private final WasmModule module;
    private final Map<String, Integer> importCalls = new TreeMap<>();
    private final StringBuilder log = new StringBuilder();
    private final SplittableRandom entropy = new SplittableRandom(0x6D6C6F77L);
    private final Map<String, WasmFunctionHandle> handlers = new HashMap<>();
    private final List<String> embind = new ArrayList<>();
    private double clockMillis;
    private boolean compiled;
    private ProbeListener probeListener;

    /**
     * Receives the calls of the probe import that {@link ModulePatcher} inserts at the entry and exit of probed
     * functions.
     */
    @FunctionalInterface
    public interface ProbeListener {
        /**
         * Handles one probe call.
         *
         * @param id the probed function's index in the original module, with {@link ModulePatcher#PROBE_EXIT} set
         *        at its exit
         * @param buffer the address of the probe buffer, holding the parameters at the entry and the result at the
         *        exit
         */
        void probe(int id, int buffer);
    }

    /**
     * Signals a C++ exception the module threw through {@code __cxa_throw}; the {@code invoke_*} trampolines catch
     * it as Emscripten's JavaScript glue does.
     */
    static final class CxxException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        CxxException(long pointer) {
            super("C++ exception at 0x" + Long.toHexString(pointer), null, false, false);
        }
    }

    /**
     * Signals that the module called an import the host does not emulate, or aborted.
     */
    public static final class Trap extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Trap(String message) {
            super(message);
        }
    }

    /**
     * Instantiates a patched module and runs its start function and its static constructors.
     *
     * @param patched the module after {@link ModulePatcher}
     * @param compile whether to compile the module to JVM bytecode (Chicory's compiler) rather than interpret it
     */
    public EmscriptenHost(byte[] patched, boolean compile) {
        WasmModule module = Parser.parse(patched);
        this.module = module;
        defineHandlers();
        ImportValues.Builder imports = ImportValues.builder();
        for (int i = 0; i < module.importSection().importCount(); i++) {
            Import imp = module.importSection().getImport(i);
            if (imp.importType() == ExternalType.FUNCTION) {
                FunctionType type = module.typeSection().getType(((FunctionImport) imp).typeIndex());
                imports.addFunction(function(imp.module(), imp.name(), type));
            } else if (imp.importType() == ExternalType.MEMORY) {
                MemoryLimits limits = ((MemoryImport) imp).limits();
                Memory memory = new ByteArrayMemory(new MemoryLimits(limits.initialPages(), limits.maximumPages()));
                imports.addMemory(new ImportMemory(imp.module(), imp.name(), memory));
            } else {
                throw new IllegalArgumentException("unexpected import " + imp);
            }
        }
        Instance.Builder builder = Instance.builder(module).withImportValues(imports.build());
        if (compile) {
            builder.withMachineFactory(MachineFactoryCompiler.compile(module));
        }
        this.compiled = compile;
        this.instance = builder.build();
        export("__wasm_call_ctors").apply();
    }

    private ImportFunction function(String module, String name, FunctionType type) {
        String key = module + "." + name;
        WasmFunctionHandle handler = handlers.get(key);
        if (handler == null && name.startsWith("invoke_")) {
            handler = (inst, args) -> invoke(type, args);
        }
        if (handler == null && name.startsWith("_embind_register")) {
            handler = (inst, args) -> {
                embind.add(name);
                return null;
            };
        }
        WasmFunctionHandle h = handler;
        return new HostFunction(module, name, type, (inst, args) -> {
            importCalls.merge(key, 1, Integer::sum);
            if (h == null) {
                throw new Trap("unemulated import " + key);
            }
            return h.apply(inst, args);
        });
    }

    private void defineHandlers() {
        handlers.put("env.abort", (inst, args) -> {
            throw new Trap("abort()");
        });
        handlers.put("env.__assert_fail", (inst, args) -> {
            throw new Trap("assertion failed: " + cString((int) args[0]) + " at " + cString((int) args[1]) + ":"
                    + args[2]);
        });
        handlers.put("env.__cxa_throw", (inst, args) -> {
            throw new CxxException(args[0]);
        });
        handlers.put("env.emscripten_get_now", (inst, args) -> new long[]{Double.doubleToRawLongBits(tick())});
        handlers.put("env.emscripten_date_now", (inst, args) -> new long[]{Double.doubleToRawLongBits(tick())});
        handlers.put("env._emscripten_get_now_is_monotonic", (inst, args) -> new long[]{1});
        handlers.put("env.emscripten_num_logical_cores", (inst, args) -> new long[]{1});
        handlers.put("env.emscripten_get_heap_max", (inst, args) -> new long[]{(int) 2147483648L});
        handlers.put("env.emscripten_resize_heap", (inst, args) -> {
            long requested = args[0] & 0xFFFFFFFFL;
            Memory memory = inst.memory();
            int pages = (int) ((requested + 65535) / 65536) - memory.pages();
            return new long[]{pages <= 0 || memory.grow(pages) >= 0 ? 1 : 0};
        });
        handlers.put("env.__emscripten_init_main_thread_js", (inst, args) -> {
            // As Emscripten's glue: the main runtime thread may block, has a 64 KiB default stack, no profiling.
            export("_emscripten_thread_init").apply(args[0], 1, 1, 1, 65536, 0);
            export("_emscripten_tls_init").apply();
            return null;
        });
        WasmFunctionHandle nothing = (inst, args) -> null;
        handlers.put("env._emscripten_thread_mailbox_await", nothing);
        handlers.put("env._emscripten_thread_set_strongref", nothing);
        handlers.put("env._emscripten_notify_mailbox_postmessage", nothing);
        handlers.put("env.emscripten_check_blocking_allowed", nothing);
        handlers.put("env.emscripten_runtime_keepalive_push", nothing);
        handlers.put("env.emscripten_runtime_keepalive_pop", nothing);
        handlers.put("env._emval_incref", nothing);
        handlers.put("env._emval_decref", nothing);
        handlers.put("env.getentropy", (inst, args) -> {
            fill((int) args[0], (int) args[1]);
            return new long[]{0};
        });
        handlers.put("env.get_random_bytes_js", (inst, args) -> {
            fill((int) args[0], (int) args[1]);
            return null;
        });
        handlers.put("wasi_snapshot_preview1.environ_sizes_get", (inst, args) -> {
            inst.memory().writeI32((int) args[0], 0);
            inst.memory().writeI32((int) args[1], 0);
            return new long[]{0};
        });
        handlers.put("wasi_snapshot_preview1.environ_get", (inst, args) -> new long[]{0});
        handlers.put("wasi_snapshot_preview1.fd_write", (inst, args) -> {
            Memory m = inst.memory();
            int total = 0;
            for (int i = 0; i < (int) args[2]; i++) {
                int base = m.readInt((int) args[1] + 8 * i);
                int len = m.readInt((int) args[1] + 8 * i + 4);
                log.append(new String(m.readBytes(base, len), StandardCharsets.UTF_8));
                total += len;
            }
            m.writeI32((int) args[3], total);
            return new long[]{0};
        });
        handlers.put("env.emscripten_console_error", (inst, args) -> {
            log.append("[console.error] ").append(cString((int) args[0])).append('\n');
            return null;
        });
        handlers.put(ModulePatcher.PROBE_MODULE + "." + ModulePatcher.PROBE_NAME, (inst, args) -> {
            if (probeListener != null) {
                probeListener.probe((int) args[0], (int) args[1]);
            }
            return null;
        });
        handlers.put("env.loggingCallback_js_sync", (inst, args) -> {
            log.append("[log ").append(args[0]).append("] ").append(cString((int) args[1])).append('\n');
            return null;
        });
    }

    private long[] invoke(FunctionType type, long[] args) {
        long sp = export("emscripten_stack_get_current").apply()[0];
        int function = instance.table(0).requiredRef((int) args[0]);
        long[] rest = java.util.Arrays.copyOfRange(args, 1, args.length);
        try {
            return instance.getMachine().call(function, rest);
        } catch (CxxException e) {
            export("stackRestore").apply(sp);
            export("setThrew").apply(1, 0);
            return type.returns().isEmpty() ? null : new long[]{0};
        }
    }

    private double tick() {
        clockMillis += 0.001;
        return clockMillis;
    }

    private void fill(int address, int length) {
        byte[] b = new byte[length];
        entropy.nextBytes(b);
        instance.memory().write(address, b, 0, length);
    }

    /**
     * Reads a NUL-terminated string from the module's memory.
     *
     * @param address the address of the first byte
     * @return the string, decoded as UTF-8
     */
    public String cString(int address) {
        Memory m = instance.memory();
        int end = address;
        while (m.read(end) != 0) {
            end++;
        }
        return new String(m.readBytes(address, end - address), StandardCharsets.UTF_8);
    }

    /**
     * Returns an export of the patched module.
     *
     * @param name the export name
     * @return the export
     */
    public ExportFunction export(String name) {
        return instance.export(name);
    }

    /**
     * {@return the module's linear memory}
     */
    public Memory memory() {
        return instance.memory();
    }

    /**
     * {@return the parsed patched module}
     */
    public WasmModule module() {
        return module;
    }

    /**
     * {@return the Chicory instance}
     */
    public Instance instance() {
        return instance;
    }

    /**
     * {@return the number of calls of each import so far, by {@code module.name}}
     */
    public Map<String, Integer> importCalls() {
        return importCalls;
    }

    /**
     * {@return what the module wrote to its output streams and logging callback so far}
     */
    public String log() {
        return log.toString();
    }

    /**
     * {@return the embind registration calls the static constructors made, recorded and not run}
     */
    public List<String> embindRegistrations() {
        return embind;
    }

    /**
     * Sets the listener of the probe import, or removes it.
     *
     * @param listener the listener, or {@code null} to ignore probe calls
     */
    public void probeListener(ProbeListener listener) {
        this.probeListener = listener;
    }

    /**
     * {@return whether the module runs compiled to JVM bytecode}
     */
    public boolean compiled() {
        return compiled;
    }
}
