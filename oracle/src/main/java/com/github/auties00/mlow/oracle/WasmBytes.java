/* Implements the LEB128 integers and byte runs of the WebAssembly binary format. */
package com.github.auties00.mlow.oracle;

import java.io.ByteArrayOutputStream;

/**
 * Reads and writes the LEB128 integers and byte runs of the WebAssembly binary format.
 *
 * <p>Instances are not thread-safe.
 */
final class WasmBytes {
    private final byte[] bytes;
    private int position;

    WasmBytes(byte[] bytes, int position) {
        this.bytes = bytes;
        this.position = position;
    }

    int position() {
        return position;
    }

    void position(int position) {
        this.position = position;
    }

    byte[] bytes() {
        return bytes;
    }

    int u8() {
        return bytes[position++] & 0xFF;
    }

    int u32() {
        long result = 0;
        int shift = 0;
        while (true) {
            int b = u8();
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
            shift += 7;
            if (shift > 35) {
                throw new IllegalStateException("LEB128 u32 too long at " + position);
            }
        }
        return (int) result;
    }

    long s64() {
        long result = 0;
        int shift = 0;
        int b;
        do {
            b = u8();
            result |= (long) (b & 0x7F) << shift;
            shift += 7;
        } while ((b & 0x80) != 0 && shift < 70);
        if (shift < 64 && (b & 0x40) != 0) {
            result |= -1L << shift;
        }
        return result;
    }

    void skip(int count) {
        position += count;
    }

    static void writeU32(ByteArrayOutputStream out, long value) {
        long v = value & 0xFFFFFFFFL;
        do {
            int b = (int) (v & 0x7F);
            v >>>= 7;
            if (v != 0) {
                b |= 0x80;
            }
            out.write(b);
        } while (v != 0);
    }

    static void writeS64(ByteArrayOutputStream out, long value) {
        boolean more = true;
        while (more) {
            int b = (int) (value & 0x7F);
            value >>= 7;
            if ((value == 0 && (b & 0x40) == 0) || (value == -1 && (b & 0x40) != 0)) {
                more = false;
            } else {
                b |= 0x80;
            }
            out.write(b);
        }
    }

    static void writeName(ByteArrayOutputStream out, String name) {
        byte[] utf8 = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        writeU32(out, utf8.length);
        out.writeBytes(utf8);
    }
}
