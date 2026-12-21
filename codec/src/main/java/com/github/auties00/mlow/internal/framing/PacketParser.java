/* Implements MLow per spec/bitstream.md. */
package com.github.auties00.mlow.internal.framing;

/**
 * Splits an MLow packet into its frames, as the shipped module's packet parser does, without allocating.
 *
 * <p>A packet whose table-of-contents byte is below {@code 0xC0} is MLow. Unless bits 7 and 1 are both set it holds a
 * single frame, which starts with the table-of-contents byte itself. Otherwise its second byte holds the frame count
 * (1 to 18) in its low six bits and a padding flag in bit 6; the padding lengths follow (Opus style), then the lengths
 * of every frame but the last (one or two bytes each, Opus style), then the frames, each starting with its own
 * table-of-contents byte, which may not announce several frames itself (the last frame's is not checked); the last
 * frame takes the bytes left before the padding.
 *
 * <p>A packet from {@code 0xC0} up is CELT. Without bit 0 it holds one frame after the table-of-contents byte; with
 * bit 0 the second byte holds the frame count in its low six bits, bit 6 the padding flag and bit 7 the variable
 * length flag, as an Opus code 3 packet; a count of 1 is read as a packet without a count byte.
 *
 * <p>Methods return {@link #INVALID} for a malformed packet; the caller turns it into its own exception.
 */
public final class PacketParser {
    /** The result of a malformed packet. */
    public static final int INVALID = -4;
    /** The most frames a packet holds: 48 CELT frames of 2.5 ms. */
    public static final int MAX_FRAMES = 48;
    /** The most bytes one CELT frame holds. */
    private static final int MAX_CELT_FRAME = 1275;
    /** The most bytes the last MLow frame of a packet of several frames holds. */
    private static final int MAX_MLOW_LAST_FRAME = 32767;
    /** The longest packet, in samples at 48 kHz: 120 ms. */
    private static final int MAX_PACKET_SAMPLES_48K = 5760;

    private PacketParser() {
    }

    /**
     * Returns the frame count of a packet from its first two bytes, without checking the rest.
     *
     * @param packet the buffer
     * @param offset the index of the table-of-contents byte
     * @param length the packet length
     * @return the frame count, 1 to 63, or {@link #INVALID}
     */
    public static int frameCount(byte[] packet, int offset, int length) {
        if (length <= 0) {
            return INVALID;
        }
        var toc = packet[offset] & 0xFF;
        if (toc <= 0xBF) {
            if ((toc & 0x82) != 0x82) {
                return 1;
            }
            if (length < 2) {
                return INVALID;
            }
            var count = packet[offset + 1] & 0x3F;
            return count < 1 || count > 18 ? INVALID : count;
        }
        if ((toc & 1) == 0) {
            return 1;
        }
        if (length < 2) {
            return INVALID;
        }
        return packet[offset + 1] & 0x3F;
    }

    /**
     * Splits a packet into frames.
     *
     * <p>For an MLow packet of one frame, the frame is the whole packet, table-of-contents byte included; every MLow
     * frame starts with its table-of-contents byte. A CELT frame does not.
     *
     * @param packet the buffer
     * @param offset the index of the table-of-contents byte
     * @param length the packet length
     * @param offsets receives the index of each frame in {@code packet}, at least {@link #MAX_FRAMES} long, or
     *                {@code null} for an MLow packet when only the count is wanted
     * @param sizes receives the length of each frame, at least {@link #MAX_FRAMES} long, or {@code null} with
     *              {@code offsets}
     * @return the frame count, or {@link #INVALID}
     */
    public static int parse(byte[] packet, int offset, int length, int[] offsets, int[] sizes) {
        if (length <= 0) {
            return INVALID;
        }
        var toc = packet[offset] & 0xFF;
        return toc <= 0xBF ? parseMlow(packet, offset, length, toc, offsets, sizes)
                : parseCelt(packet, offset, length, toc, offsets, sizes);
    }

    private static int parseMlow(byte[] packet, int offset, int length, int toc, int[] offsets, int[] sizes) {
        if ((toc & 0x82) != 0x82) {
            if (offsets != null) {
                offsets[0] = offset;
                // The module keeps a frame length in 16 bits and reads it back signed: a single frame's length is
                // taken modulo 65536 as a signed value, and one of at most 2 (a payload of at most one byte, or a
                // negative length) decodes as a lost frame.
                sizes[0] = (short) length;
            }
            return 1;
        }
        if (length < 2) {
            return INVALID;
        }
        var header = packet[offset + 1] & 0xFF;
        var count = header & 0x3F;
        if (count < 1 || count > 18) {
            return INVALID;
        }
        var remaining = length - 2;
        var pos = offset + 2;
        if ((header & 0x40) != 0) {
            int pad;
            do {
                if (remaining <= 0) {
                    return INVALID;
                }
                pad = packet[pos++] & 0xFF;
                remaining -= pad == 255 ? 255 : pad + 1;
            } while (pad == 255);
            if (remaining < 0) {
                return INVALID;
            }
        }
        var lengths = pos;
        for (var k = 0; k < count - 1; k++) {
            if (remaining <= 0) {
                return INVALID;
            }
            var used = (packet[pos] & 0xFF) >= 252 ? 2 : 1;
            if (used == 2 && remaining < 2) {
                return INVALID;
            }
            if (sizeAt(packet, pos) == 0) {
                return INVALID;
            }
            remaining -= used;
            pos += used;
        }
        for (var k = 0; k < count - 1; k++) {
            if (remaining <= 0) {
                return INVALID;
            }
            var frameToc = packet[pos] & 0xFF;
            if (frameToc <= 0xBF && (frameToc & 0x82) == 0x82) {
                return INVALID;
            }
            var size = sizeAt(packet, lengths);
            lengths += (packet[lengths] & 0xFF) >= 252 ? 2 : 1;
            if (offsets != null) {
                offsets[k] = pos;
                sizes[k] = size;
            }
            remaining -= size;
            pos += size;
        }
        if (remaining <= 0 || remaining > MAX_MLOW_LAST_FRAME) {
            return INVALID;
        }
        if (offsets != null) {
            offsets[count - 1] = pos;
            sizes[count - 1] = remaining;
        }
        return count;
    }

    /**
     * Returns the index of the first frame of a packet, checking the whole packet as {@link #parse} does.
     *
     * @param packet the buffer
     * @param offset the index of the table-of-contents byte
     * @param length the packet length
     * @return the index of the first frame (its table-of-contents byte for MLow), or {@link #INVALID}
     */
    public static int firstFrame(byte[] packet, int offset, int length) {
        if (length <= 0) {
            return INVALID;
        }
        var toc = packet[offset] & 0xFF;
        if (toc > 0xBF) {
            return INVALID;
        }
        if ((toc & 0x82) != 0x82) {
            return offset;
        }
        if (parseMlow(packet, offset, length, toc, null, null) < 0) {
            return INVALID;
        }
        var header = packet[offset + 1] & 0xFF;
        var pos = offset + 2;
        if ((header & 0x40) != 0) {
            while ((packet[pos++] & 0xFF) == 255) {
                // Padding lengths, already checked.
            }
        }
        for (var k = 0; k < (header & 0x3F) - 1; k++) {
            pos += (packet[pos] & 0xFF) >= 252 ? 2 : 1;
        }
        return pos;
    }

    /**
     * Reads a one- or two-byte frame length, Opus style.
     *
     * @param packet the buffer
     * @param pos the index of the first length byte
     * @return the length
     */
    private static int sizeAt(byte[] packet, int pos) {
        var size = packet[pos] & 0xFF;
        return size >= 252 ? size + ((packet[pos + 1] & 0xFF) << 2) : size;
    }

    private static int parseCelt(byte[] packet, int offset, int length, int toc, int[] offsets, int[] sizes) {
        var count = frameCount(packet, offset, length);
        if (count <= 0) {
            return INVALID;
        }
        var pos = offset + 1;
        int last;
        if (count == 1) {
            last = length - 1;
        } else {
            var header = packet[offset + 1] & 0xFF;
            var frameSamples48k = 48_000 / 400 << ((toc >>> 2) & 3);
            if (frameSamples48k * count > MAX_PACKET_SAMPLES_48K) {
                return INVALID;
            }
            var remaining = length - 2;
            pos = offset + 2;
            if ((header & 0x40) != 0) {
                int pad;
                do {
                    if (remaining <= 0) {
                        return INVALID;
                    }
                    pad = packet[pos++] & 0xFF;
                    remaining -= (pad >= 254 ? 254 : pad) + 1;
                } while (pad == 255);
                if (remaining < 0) {
                    return INVALID;
                }
            }
            if ((header & 0x80) != 0) {
                last = remaining;
                for (var k = 0; k < count - 1; k++) {
                    if (remaining <= 0) {
                        return INVALID;
                    }
                    var size = packet[pos] & 0xFF;
                    var used = 1;
                    if (size >= 252) {
                        if (remaining < 2) {
                            return INVALID;
                        }
                        size += (packet[pos + 1] & 0xFF) << 2;
                        used = 2;
                    }
                    sizes[k] = size;
                    remaining -= used;
                    if (remaining < size) {
                        return INVALID;
                    }
                    pos += used;
                    last -= size + used;
                }
                if (last < 0) {
                    return INVALID;
                }
            } else {
                last = remaining / count;
                if (last * count != remaining) {
                    return INVALID;
                }
                for (var k = 0; k < count - 1; k++) {
                    sizes[k] = last;
                }
            }
        }
        if (last > MAX_CELT_FRAME) {
            return INVALID;
        }
        sizes[count - 1] = last;
        for (var k = 0; k < count; k++) {
            offsets[k] = pos;
            pos += sizes[k];
        }
        return count;
    }
}
