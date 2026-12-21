/* Implements a reader of the WebAssembly binary format's code section (the constants and memory offsets each
   function body holds). */
package com.github.auties00.mlow.oracle;

import java.util.ArrayList;
import java.util.List;

/**
 * The address-like immediates of each function body of a module: the values of its {@code i32.const} instructions
 * and the static offsets of its loads and stores, in instruction order. The static-data drift check uses them to find
 * where a build's code reads a table.
 *
 * <p>Instances are immutable and thread-safe.
 */
final class CodeConstants {
    private final int importedFunctions;
    private final int[] bodyStart;
    private final int[] bodyEnd;
    private final byte[] bytes;

    private CodeConstants(byte[] bytes, int importedFunctions, int[] bodyStart, int[] bodyEnd) {
        this.bytes = bytes;
        this.importedFunctions = importedFunctions;
        this.bodyStart = bodyStart;
        this.bodyEnd = bodyEnd;
    }

    /**
     * Indexes the function bodies of a module.
     *
     * @param module the module's bytes
     * @return the index
     * @throws IllegalArgumentException if the module is malformed
     */
    static CodeConstants read(byte[] module) {
        var in = new WasmBytes(module, 8);
        var imported = 0;
        int[] starts = null;
        int[] ends = null;
        while (in.position() < module.length) {
            var id = in.u8();
            var size = in.u32();
            var end = in.position() + size;
            if (id == 2) {
                var n = in.u32();
                for (var i = 0; i < n; i++) {
                    in.skip(in.u32());
                    in.skip(in.u32());
                    var kind = in.u8();
                    switch (kind) {
                        case 0 -> {
                            in.u32();
                            imported++;
                        }
                        case 1 -> {
                            in.u8();
                            limits(in);
                        }
                        case 2 -> limits(in);
                        case 3 -> {
                            in.u8();
                            in.u8();
                        }
                        default -> throw new IllegalArgumentException("import kind " + kind);
                    }
                }
            } else if (id == 10) {
                var n = in.u32();
                starts = new int[n];
                ends = new int[n];
                for (var i = 0; i < n; i++) {
                    var bodySize = in.u32();
                    starts[i] = in.position();
                    ends[i] = in.position() + bodySize;
                    in.position(ends[i]);
                }
            }
            in.position(end);
        }
        if (starts == null) {
            throw new IllegalArgumentException("no code section");
        }
        return new CodeConstants(module, imported, starts, ends);
    }

    private static void limits(WasmBytes in) {
        var flags = in.u8();
        in.u32();
        if ((flags & 1) != 0) {
            in.u32();
        }
    }

    /**
     * Returns the address-like immediates of one function: every {@code i32.const} value and every load or store
     * offset, in order.
     *
     * @param function the function's index in the module (imports first)
     * @return the immediates
     */
    List<Long> constants(int function) {
        var body = function - importedFunctions;
        var in = new WasmBytes(bytes, bodyStart[body]);
        var groups = in.u32();
        for (var i = 0; i < groups; i++) {
            in.u32();
            in.u8();
        }
        var out = new ArrayList<Long>();
        var end = bodyEnd[body];
        while (in.position() < end) {
            var op = in.u8();
            switch (op) {
                case 0x02, 0x03, 0x04 -> blockType(in);
                case 0x0C, 0x0D, 0x10, 0x20, 0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0xD2 -> in.u32();
                case 0x0E -> {
                    var n = in.u32();
                    for (var i = 0; i <= n; i++) {
                        in.u32();
                    }
                }
                case 0x11 -> {
                    in.u32();
                    in.u32();
                }
                case 0x1C -> in.skip(in.u32());
                case 0x3F, 0x40, 0xD0 -> in.u8();
                case 0x41 -> out.add(in.s64() & 0xFFFFFFFFL);
                case 0x42 -> in.s64();
                case 0x43 -> in.skip(4);
                case 0x44 -> in.skip(8);
                case 0xFC -> prefixFc(in);
                case 0xFE -> {
                    if (in.u32() == 3) {
                        in.u8();
                    } else {
                        in.u32();
                        out.add((long) in.u32());
                    }
                }
                default -> {
                    if (op >= 0x28 && op <= 0x3E) {
                        in.u32();
                        out.add((long) in.u32());
                    } else if ((op < 0x45 || op > 0xC4) && op != 0x00 && op != 0x01 && op != 0x05 && op != 0x0B
                            && op != 0x0F && op != 0x1A && op != 0x1B && op != 0xD1) {
                        throw new IllegalArgumentException("opcode 0x" + Integer.toHexString(op));
                    }
                }
            }
        }
        return out;
    }

    private static void blockType(WasmBytes in) {
        var b = in.bytes()[in.position()] & 0xFF;
        if (b == 0x40 || b == 0x7F || b == 0x7E || b == 0x7D || b == 0x7C || b == 0x7B || b == 0x70 || b == 0x6F) {
            in.u8();
        } else {
            in.s64();
        }
    }

    private static void prefixFc(WasmBytes in) {
        var sub = in.u32();
        switch (sub) {
            case 0, 1, 2, 3, 4, 5, 6, 7 -> {
            }
            case 8 -> {
                in.u32();
                in.u8();
            }
            case 9, 13, 15, 16, 17 -> in.u32();
            case 10 -> {
                in.u8();
                in.u8();
            }
            case 11 -> in.u8();
            case 12, 14 -> {
                in.u32();
                in.u32();
            }
            default -> throw new IllegalArgumentException("0xFC " + sub);
        }
    }
}
