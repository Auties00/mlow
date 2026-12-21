/* Implements MLow per spec/bitstream.md. */
package com.github.auties00.mlow.internal.decoder;

/**
 * The fields of an MLow frame's table-of-contents byte, as the decoder reads them.
 */
final class Toc {
    /** Bit 7: a comfort-noise update. */
    boolean comfortNoise;
    /** Bit 6 or bit 1: coded as active speech. */
    boolean active;
    /** Bit 6: voice activity. */
    boolean voice;
    /** Bit 2: the low-bitrate layout. */
    boolean lowBitrate;
    /** Bit 5: the internal rate, 16000 or 32000. */
    int rate;
    /** Bits 4 and 3: the frame duration in milliseconds, 10, 20, 60 or 120. */
    int durationMs;
    /** Bits 6 and 1: in-band redundancy. */
    boolean redundancy;
    /** Bit 0: a second coded channel. */
    boolean stereo;

    private static final int[] DURATIONS = {10, 20, 60, 120};

    /**
     * Returns the frame duration a table-of-contents byte gives.
     *
     * @param toc the byte
     * @return the duration in milliseconds
     */
    static int durationMs(int toc) {
        return DURATIONS[(toc >>> 3) & 3];
    }

    /**
     * Reads a table-of-contents byte.
     *
     * @param toc the byte
     */
    void read(int toc) {
        comfortNoise = (toc & 0x80) != 0;
        voice = (toc & 0x40) != 0;
        active = (toc & 0x42) != 0;
        lowBitrate = (toc & 0x04) != 0;
        rate = (toc & 0x20) != 0 ? 32000 : 16000;
        durationMs = DURATIONS[(toc >>> 3) & 3];
        redundancy = (toc & 0x42) == 0x42;
        stereo = (toc & 0x01) != 0;
    }

    /**
     * Clears every field, as a zeroed record reads.
     */
    void clear() {
        comfortNoise = false;
        active = false;
        voice = false;
        lowBitrate = false;
        rate = 0;
        durationMs = 0;
        redundancy = false;
        stereo = false;
    }

    void copyFrom(Toc other) {
        comfortNoise = other.comfortNoise;
        active = other.active;
        voice = other.voice;
        lowBitrate = other.lowBitrate;
        rate = other.rate;
        durationMs = other.durationMs;
        redundancy = other.redundancy;
        stereo = other.stereo;
    }
}
