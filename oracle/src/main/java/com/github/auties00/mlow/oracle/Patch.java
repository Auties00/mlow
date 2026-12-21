/* Implements the oracle's patch tool over ModulePatcher, writing a patched build for the Node runner. */
package com.github.auties00.mlow.oracle;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;

/**
 * Writes a patched build to a file, for the Node runner and for experiments.
 *
 * <p>Usage: {@code Patch <build id> <output file> [traced function indices, comma-separated]}. The output is a
 * patched copy of WhatsApp's module: keep it outside the repository and never commit it.
 */
public final class Patch {
    private Patch() {
    }

    /**
     * Patches a build.
     *
     * @param args the build id, the output file and optionally the functions to trace
     * @throws Exception if the build cannot be read or patched
     */
    public static void main(String[] args) throws Exception {
        OracleBuilds.Build build = OracleBuilds.pinned(args[0]);
        Set<Integer> traced = new TreeSet<>();
        if (args.length > 2) {
            for (String s : args[2].split(",")) {
                traced.add(Integer.parseInt(s.strip()));
            }
        }
        ModulePatcher.Result r = ModulePatcher.patch(OracleBuilds.read(build),
                FunctionMap.load(build.id()).exports(), traced);
        Files.write(Path.of(args[1]), r.module());
        System.out.printf("%s: %d bytes, sha256 %s, %d helpers, %d traced%n", args[1], r.module().length,
                OracleBuilds.sha256(r.module()), r.helperFunctions(), traced.size());
    }
}
