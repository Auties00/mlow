/* Implements MLow per spec/bitstream.md. */
package com.github.auties00.mlow;

import com.github.auties00.mlow.internal.framing.PacketParser;
import com.github.auties00.smalt.exception.MediaException;

import java.util.Objects;

/**
 * Inspects MLow packets on plain arrays without decoding them: the mode, the frame count, the duration, the
 * discontinuous transmission state, the in-band redundancy and the voice activity of a packet.
 *
 * <p>An MLow packet starts with a table-of-contents byte ({@link MlowToc}). It holds one frame, or several frames each
 * with its own table-of-contents byte behind a frame count byte and their lengths; the flags of a packet are those of
 * its first frame. None of the methods allocates.
 */
public final class MlowPackets {
    private MlowPackets() {
        throw new AssertionError();
    }

    /**
     * Returns the coding mode of a packet.
     *
     * @param packet the buffer holding the packet
     * @param offset the index of the table-of-contents byte
     * @return the mode
     * @throws IndexOutOfBoundsException if {@code offset} lies outside {@code packet}
     */
    public static MlowMode mode(byte[] packet, int offset) {
        Objects.requireNonNull(packet, "packet");
        Objects.checkIndex(offset, packet.length);
        return MlowToc.mode(packet[offset]);
    }

    /**
     * Returns the number of frames in a packet, read from its first two bytes.
     *
     * @param packet the buffer holding the packet
     * @param offset the index of the table-of-contents byte
     * @param length the packet length, at least 1
     * @return the frame count: 1 to 18 for MLow, 1 to 63 for CELT
     * @throws IllegalArgumentException if {@code length} is zero
     * @throws IndexOutOfBoundsException if the packet lies outside {@code packet}
     * @throws MediaException.Malformed if the packet lacks its frame count byte or the count is invalid
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static int frames(byte[] packet, int offset, int length) throws MediaException {
        checkPacket(packet, offset, length);
        var count = PacketParser.frameCount(packet, offset, length);
        if (count <= 0) {
            throw new MediaException.Malformed("invalid MLow packet: bad frame count");
        }
        return count;
    }

    /**
     * Returns the number of samples a packet decodes to: its frame count times the duration of its first frame.
     *
     * @param packet the buffer holding the packet
     * @param offset the index of the table-of-contents byte
     * @param length the packet length, at least 1
     * @param sampleRate the rate the samples are counted at: 8000, 16000, 24000, 32000 or 48000
     * @return the number of samples per channel, at most 120 ms worth
     * @throws IllegalArgumentException if {@code length} is zero or {@code sampleRate} is not a listed rate
     * @throws IndexOutOfBoundsException if the packet lies outside {@code packet}
     * @throws MediaException.Malformed if the packet lacks its frame count byte, the count is invalid or the packet
     * is longer than 120 ms
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static int duration(byte[] packet, int offset, int length, int sampleRate) throws MediaException {
        checkPacket(packet, offset, length);
        MlowToc.checkRate(sampleRate);
        var count = frames(packet, offset, length);
        var samples = MlowToc.frameSamples(packet[offset], sampleRate) * count;
        if (samples * 25 > sampleRate * 3) {
            throw new MediaException.Malformed("invalid MLow packet: longer than 120 ms");
        }
        return samples;
    }

    /**
     * Returns whether a packet carries no coded frame: an MLow packet whose single frame has at most one byte after
     * its table-of-contents byte, which a decoder renders as concealment or comfort noise. As in the shipped
     * decoder, the length counts modulo 65536 as a signed 16-bit value, so a packet of 32768 bytes or more may count
     * too.
     *
     * @param packet the buffer holding the packet
     * @param offset the index of the table-of-contents byte
     * @param length the packet length, at least 1
     * @return {@code true} for a discontinuous transmission packet
     * @throws IllegalArgumentException if {@code length} is zero
     * @throws IndexOutOfBoundsException if the packet lies outside {@code packet}
     */
    public static boolean isDtx(byte[] packet, int offset, int length) {
        checkPacket(packet, offset, length);
        var toc = packet[offset];
        // The module reads a single frame's length back as a signed 16-bit value.
        return !MlowToc.isCelt(toc) && !MlowToc.isMultiframe(toc) && (short) length <= 2;
    }

    /**
     * Returns whether a packet carries the in-band redundancy from which a decoder rebuilds the packet lost before
     * it: the flag of the first frame's table-of-contents byte.
     *
     * @param packet the buffer holding the packet
     * @param offset the index of the table-of-contents byte
     * @param length the packet length, at least 1
     * @return {@code true} when the packet carries redundancy; {@code false} for CELT
     * @throws IllegalArgumentException if {@code length} is zero
     * @throws IndexOutOfBoundsException if the packet lies outside {@code packet}
     * @throws MediaException.Malformed if the framing of an MLow packet is invalid, or a CELT packet lacks its frame
     * count byte
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static boolean hasRedundancy(byte[] packet, int offset, int length) throws MediaException {
        return MlowToc.hasRedundancy(firstToc(packet, offset, length));
    }

    /**
     * Returns whether the encoder detected voice in a packet: the flag of the first frame's table-of-contents byte.
     *
     * @param packet the buffer holding the packet
     * @param offset the index of the table-of-contents byte
     * @param length the packet length, at least 1
     * @return {@code true} when the first frame has voice activity, or for CELT
     * @throws IllegalArgumentException if {@code length} is zero
     * @throws IndexOutOfBoundsException if the packet lies outside {@code packet}
     * @throws MediaException.Malformed if the framing of an MLow packet is invalid, or a CELT packet lacks its frame
     * count byte
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static boolean voiceActivity(byte[] packet, int offset, int length) throws MediaException {
        return MlowToc.voiceActivity(firstToc(packet, offset, length));
    }

    /**
     * Returns the table-of-contents byte of the first frame of a packet.
     *
     * @param packet the buffer holding the packet
     * @param offset the index of the table-of-contents byte
     * @param length the packet length, at least 1
     * @return the byte, unsigned
     * @throws IllegalArgumentException if {@code length} is zero
     * @throws IndexOutOfBoundsException if the packet lies outside {@code packet}
     * @throws MediaException.Malformed if the packet framing is invalid
     */
    private static int firstToc(byte[] packet, int offset, int length) throws MediaException.Malformed {
        checkPacket(packet, offset, length);
        var toc = packet[offset] & 0xFF;
        if (MlowToc.isCelt(toc)) {
            if (PacketParser.frameCount(packet, offset, length) <= 0) {
                throw new MediaException.Malformed("invalid MLow packet: bad frame count");
            }
            return toc;
        }
        var first = PacketParser.firstFrame(packet, offset, length);
        if (first < 0) {
            throw new MediaException.Malformed("invalid MLow packet: bad framing");
        }
        return packet[first] & 0xFF;
    }

    /**
     * Checks that a packet span is non-empty and inside its buffer.
     *
     * @param packet the buffer
     * @param offset the index of the first byte
     * @param length the span length
     * @throws IllegalArgumentException if {@code length} is zero
     * @throws IndexOutOfBoundsException if the span lies outside {@code packet}
     */
    private static void checkPacket(byte[] packet, int offset, int length) {
        Objects.requireNonNull(packet, "packet");
        Objects.checkFromIndexSize(offset, length, packet.length);
        if (length == 0) {
            throw new IllegalArgumentException("empty MLow packet");
        }
    }
}
