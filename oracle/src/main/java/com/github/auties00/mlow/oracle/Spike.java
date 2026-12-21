/* Implements the oracle's Chicory spike: one encode and decode through the module's Opus entry points. */
package com.github.auties00.mlow.oracle;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Runs the Chicory spike: patch a pinned build, instantiate it, then encode and decode a synthetic stream through the
 * module's Opus entry points, timing each step.
 *
 * <p>Usage: {@code Spike <build id> <output directory> [interpret]}. The output directory receives the patched
 * module (for the Node comparison; never commit it) and the packets and PCM of the run.
 */
public final class Spike {
    private Spike() {
    }

    /**
     * Runs the spike.
     *
     * @param args the build id, the output directory and optionally {@code interpret}
     * @throws Exception if any step fails
     */
    public static void main(String[] args) throws Exception {
        OracleBuilds.Build build = OracleBuilds.pinned(args[0]);
        Path out = Path.of(args[1]);
        boolean compile = args.length < 3 || !args[2].equals("interpret");
        Files.createDirectories(out);
        FunctionMap functions = FunctionMap.load(build.id());
        long t0 = System.nanoTime();
        byte[] original = OracleBuilds.read(build);
        ModulePatcher.Result patched = ModulePatcher.patch(original, functions.exports());
        long t1 = System.nanoTime();
        Files.write(out.resolve(build.id() + ".patched.wasm"), patched.module());
        System.out.printf("patched %s: %d -> %d bytes, sha256 %s, %d helpers, %.0f ms%n", build.id(),
                original.length, patched.module().length, OracleBuilds.sha256(patched.module()),
                patched.helperFunctions(), (t1 - t0) / 1e6);
        System.out.println("atomics: " + patched.atomicCounts());
        System.out.println("opcodes: " + patched.opcodeCounts());
        EmscriptenHost host = new EmscriptenHost(patched.module(), compile);
        long t2 = System.nanoTime();
        System.out.printf("instantiated (%s) and ran the constructors in %.0f ms%n",
                compile ? "compiled" : "interpreted", (t2 - t1) / 1e6);
        System.out.println("imports called: " + host.importCalls());
        System.out.println("embind registrations: " + host.embindRegistrations().size());
        SpikeRun.run(host, functions, out.resolve(build.id()));
        System.out.println("imports called: " + host.importCalls());
        if (!host.log().isEmpty()) {
            System.out.println("module log:\n" + host.log());
        }
    }
}
