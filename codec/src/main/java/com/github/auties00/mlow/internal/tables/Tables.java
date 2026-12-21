/* Data: extracted from the WhatsApp Web voip module, builds 67bc7cef (sep) and 44ef0533 (nov), recipes
   oracle/recipes/derivations/tables.recipe and rodata.recipe; tables.tsv and rodata.tsv give each hash. */
package com.github.auties00.mlow.internal.tables;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The tables of the MLow codec, laid out in one little-endian arena: the ranges of the module's static data the codec
 * reads ({@code rodata.bin}, indexed by {@code rodata.tsv}), then the tables the module builds at initialization
 * ({@code tNN.bin}, indexed by {@code tables.tsv}), with the pointers between them set to arena addresses.
 *
 * <p>A static-data address is named by its address in the module's build {@code nov} and translated by
 * {@link #rodata(int)}; a built table by its index, {@link #heap(int)}. Pointers held in the tables are arena
 * addresses, so the codec follows them with the accessors.
 *
 * <p>This class is thread-safe: the arena is filled once and never written after.
 */
public final class Tables {
    private static final VarHandle I16 = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle I32 = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle F32 = MethodHandles.byteArrayViewVarHandle(float[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle I64 = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle F64 = MethodHandles.byteArrayViewVarHandle(double[].class, ByteOrder.LITTLE_ENDIAN);

    private static final byte[] ARENA;
    private static final int[] RANGE_ADDRESS;
    private static final int[] RANGE_OFFSET;
    private static final int[] RANGE_LENGTH;
    private static final int[] HEAP_BASE;

    static {
        try {
            var rodata = read("rodata.bin");
            var ranges = rows("rodata.tsv");
            var column = List.of(ranges.removeFirst()).indexOf("nov");
            RANGE_ADDRESS = new int[ranges.size()];
            RANGE_OFFSET = new int[ranges.size()];
            RANGE_LENGTH = new int[ranges.size()];
            for (var i = 0; i < ranges.size(); i++) {
                var row = ranges.get(i);
                RANGE_OFFSET[i] = Integer.parseInt(row[1]);
                RANGE_LENGTH[i] = Integer.parseInt(row[2]);
                RANGE_ADDRESS[i] = Integer.parseInt(row[column]);
            }
            var tables = rows("tables.tsv");
            tables.removeFirst();
            HEAP_BASE = new int[tables.size()];
            var heap = new byte[tables.size()][];
            var size = align(rodata.length);
            for (var i = 0; i < tables.size(); i++) {
                heap[i] = read(tables.get(i)[0] + ".bin");
                HEAP_BASE[i] = size;
                size = align(size + heap[i].length);
            }
            ARENA = new byte[size];
            System.arraycopy(rodata, 0, ARENA, 0, rodata.length);
            for (var i = 0; i < tables.size(); i++) {
                System.arraycopy(heap[i], 0, ARENA, HEAP_BASE[i], heap[i].length);
            }
            for (var i = 0; i < tables.size(); i++) {
                relocate(i, tables.get(i)[3]);
            }
        } catch (IOException e) {
            throw new InternalError("broken MLow tables", e);
        }
    }

    private Tables() {
    }

    /**
     * Returns the arena address of a static-data address of the module.
     *
     * @param address the address in build {@code nov}
     * @return the arena address
     * @throws IllegalArgumentException if no extracted range holds the address
     */
    public static int rodata(int address) {
        for (var i = 0; i < RANGE_ADDRESS.length; i++) {
            if (address >= RANGE_ADDRESS[i] && address < RANGE_ADDRESS[i] + RANGE_LENGTH[i]) {
                return RANGE_OFFSET[i] + address - RANGE_ADDRESS[i];
            }
        }
        throw new IllegalArgumentException("no extracted static data at " + address);
    }

    /**
     * Returns the arena address of a table the module builds at initialization.
     *
     * @param index the table's index in {@code tables.tsv}
     * @return the arena address of its first byte
     */
    public static int heap(int index) {
        return HEAP_BASE[index];
    }

    /**
     * {@return the unsigned byte at an arena address}
     *
     * @param address the arena address
     */
    public static int u8(int address) {
        return ARENA[address] & 0xFF;
    }

    /**
     * {@return the signed byte at an arena address}
     *
     * @param address the arena address
     */
    public static int s8(int address) {
        return ARENA[address];
    }

    /**
     * {@return the unsigned 16-bit integer at an arena address}
     *
     * @param address the arena address
     */
    public static int u16(int address) {
        return (short) I16.get(ARENA, address) & 0xFFFF;
    }

    /**
     * {@return the signed 16-bit integer at an arena address}
     *
     * @param address the arena address
     */
    public static int s16(int address) {
        return (short) I16.get(ARENA, address);
    }

    /**
     * {@return the 32-bit integer at an arena address}
     *
     * @param address the arena address
     */
    public static int i32(int address) {
        return (int) I32.get(ARENA, address);
    }

    /**
     * {@return the 32-bit float at an arena address}
     *
     * @param address the arena address
     */
    public static float f32(int address) {
        return (float) F32.get(ARENA, address);
    }

    /**
     * {@return the 64-bit float at an arena address}
     *
     * @param address the arena address
     */
    public static double f64(int address) {
        return (double) F64.get(ARENA, address);
    }

    /**
     * {@return the 64-bit integer at an arena address}
     *
     * @param address the arena address
     */
    public static long i64(int address) {
        return (long) I64.get(ARENA, address);
    }

    /**
     * Copies floats out of the arena.
     *
     * @param address the arena address of the first float
     * @param out receives the floats
     * @param offset the index of the first float in {@code out}
     * @param count the number of floats
     */
    public static void floats(int address, float[] out, int offset, int count) {
        for (var i = 0; i < count; i++) {
            out[offset + i] = f32(address + 4 * i);
        }
    }

    private static void relocate(int table, String relocations) {
        if (relocations.equals("-") || relocations.startsWith("aligned")) {
            return;
        }
        for (var item : relocations.split(";")) {
            var colon = item.indexOf(':');
            var at = HEAP_BASE[table] + Integer.parseInt(item.substring(0, colon));
            var target = item.substring(colon + 1);
            int value;
            if (target.startsWith("static@")) {
                value = rodata(Integer.parseInt(target.substring(7)));
            } else {
                var plus = target.indexOf('+');
                value = HEAP_BASE[Integer.parseInt(target.substring(1, plus))]
                        + Integer.parseInt(target.substring(plus + 1));
            }
            I32.set(ARENA, at, value);
        }
    }

    private static int align(int size) {
        return (size + 15) & -16;
    }

    private static byte[] read(String name) throws IOException {
        try (InputStream in = Tables.class.getResourceAsStream(name)) {
            if (in == null) {
                throw new IOException("missing " + name);
            }
            return in.readAllBytes();
        }
    }

    private static List<String[]> rows(String name) throws IOException {
        var out = new ArrayList<String[]>();
        for (var line : new String(read(name), StandardCharsets.UTF_8).split("\n")) {
            if (!line.isEmpty() && !line.startsWith("#")) {
                out.add(line.split("\t"));
            }
        }
        return out;
    }
}
