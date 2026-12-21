/* Implements MLow per spec/bitstream.md. */
package com.github.auties00.mlow;

/**
 * Reads the fields of an MLow table-of-contents byte: the first byte of a packet and, in a packet holding several
 * frames, the first byte of each frame.
 *
 * <p>An MLow packet reinterprets the Opus table of contents. When its two top bits are not both set, the byte
 * describes an MLow frame: bit 7 marks a comfort-noise update, bit 6 voice activity, bit 5 the 32 kHz layout, bits 4
 * and 3 the frame duration, bit 2 the low-bitrate layout and bit 0 a second coded channel; bit 1 together with bit 6
 * announces in-band redundancy, and bits 7 and 1 together announce a packet of several frames. When both top bits are
 * set, the byte describes CELT frames: bits 5 and 4 name the audio bandwidth, bits 3 and 2 the frame duration, bit 1 a
 * second coded channel and bit 0 a frame count byte.
 *
 * <p>Every method accepts any value and reads only its low eight bits, so a signed {@code byte} may be passed as is.
 */
public final class MlowToc {
    private static final int[] MLOW_DURATION_MICROS = {10_000, 20_000, 60_000, 120_000};
    private static final int[] CELT_DURATION_MICROS = {2_500, 5_000, 10_000, 20_000};
    private static final int[] CELT_RATES = {8_000, 16_000, 24_000, 48_000};

    private MlowToc() {
        throw new AssertionError();
    }

    /**
     * Returns the coding mode of a table-of-contents byte.
     *
     * @param toc the table-of-contents byte
     * @return the mode
     */
    public static MlowMode mode(int toc) {
        return isCelt(toc) ? MlowMode.CELT : MlowMode.MLOW;
    }

    /**
     * Returns whether a table-of-contents byte describes CELT frames.
     *
     * @param toc the table-of-contents byte
     * @return {@code true} when the two top bits are set
     */
    public static boolean isCelt(int toc) {
        return (toc & 0xC0) == 0xC0;
    }

    /**
     * Returns the rate a table-of-contents byte codes at: the internal rate of an MLow frame, or the rate that holds
     * the audio bandwidth of CELT frames.
     *
     * @param toc the table-of-contents byte
     * @return 16000 or 32000 for MLow; 8000, 16000, 24000 or 48000 for CELT
     */
    public static int codedRate(int toc) {
        if (isCelt(toc)) {
            return CELT_RATES[(toc >>> 4) & 3];
        }
        return (toc & 0x20) != 0 ? 32_000 : 16_000;
    }

    /**
     * Returns the duration of one frame of a table-of-contents byte.
     *
     * @param toc the table-of-contents byte
     * @return 10000, 20000, 60000 or 120000 for MLow; 2500, 5000, 10000 or 20000 for CELT
     */
    public static int frameDurationMicros(int toc) {
        return isCelt(toc) ? CELT_DURATION_MICROS[(toc >>> 2) & 3] : MLOW_DURATION_MICROS[(toc >>> 3) & 3];
    }

    /**
     * Returns the number of samples in one frame of a table-of-contents byte, counted at a given rate.
     *
     * @param toc the table-of-contents byte
     * @param sampleRate the rate the samples are counted at: 8000, 16000, 24000, 32000 or 48000
     * @return the number of samples per channel in one frame
     * @throws IllegalArgumentException if {@code sampleRate} is not one of the listed rates
     */
    public static int frameSamples(int toc, int sampleRate) {
        checkRate(sampleRate);
        return sampleRate / 100 * frameDurationMicros(toc) / 10_000;
    }

    /**
     * Returns the number of coded channels of a table-of-contents byte.
     *
     * @param toc the table-of-contents byte
     * @return 1 or 2
     */
    public static int channels(int toc) {
        return (toc & (isCelt(toc) ? 0x02 : 0x01)) != 0 ? 2 : 1;
    }

    /**
     * Returns whether a table-of-contents byte announces a packet of several frames: an MLow packet whose second
     * byte counts its frames, or CELT frames followed by a frame count byte.
     *
     * @param toc the table-of-contents byte
     * @return {@code true} when a frame count byte follows
     */
    public static boolean isMultiframe(int toc) {
        return isCelt(toc) ? (toc & 0x01) != 0 : (toc & 0x82) == 0x82;
    }

    /**
     * Returns whether the encoder detected voice in a frame. CELT frames carry no such flag and report {@code true}.
     *
     * @param toc the table-of-contents byte of the frame
     * @return {@code true} when bit 6 of an MLow frame is set, or for CELT
     */
    public static boolean voiceActivity(int toc) {
        return isCelt(toc) || (toc & 0x40) != 0;
    }

    /**
     * Returns whether a frame is coded as active speech: with voice activity, or in the hangover the encoder keeps
     * after voice stops (bit 1 without bit 6). CELT frames report {@code true}.
     *
     * @param toc the table-of-contents byte of the frame
     * @return {@code true} when bit 6 or bit 1 of an MLow frame is set, or for CELT
     */
    public static boolean isActive(int toc) {
        return isCelt(toc) || (toc & 0x42) != 0;
    }

    /**
     * Returns whether a frame carries in-band redundancy, from which a decoder rebuilds the frame lost before it.
     *
     * @param toc the table-of-contents byte of the frame
     * @return {@code true} when bits 6 and 1 of an MLow frame are set; {@code false} for CELT
     */
    public static boolean hasRedundancy(int toc) {
        return !isCelt(toc) && (toc & 0x42) == 0x42;
    }

    /**
     * Returns whether an MLow frame is a comfort-noise update, sent while voice is absent.
     *
     * @param toc the table-of-contents byte of the frame
     * @return {@code true} when bit 7 of an MLow frame is set; {@code false} for CELT
     */
    public static boolean isComfortNoise(int toc) {
        return !isCelt(toc) && (toc & 0x80) != 0;
    }

    /**
     * Returns whether an MLow frame uses the layout the encoder picks at low bitrates.
     *
     * @param toc the table-of-contents byte of the frame
     * @return {@code true} when bit 2 of an MLow frame is set; {@code false} for CELT
     */
    public static boolean isLowBitrate(int toc) {
        return !isCelt(toc) && (toc & 0x04) != 0;
    }

    /**
     * Checks that a counting rate is one MLow supports.
     *
     * @param sampleRate the rate in hertz
     * @throws IllegalArgumentException if the rate is not 8000, 16000, 24000, 32000 or 48000
     */
    static void checkRate(int sampleRate) {
        switch (sampleRate) {
            case 8_000, 16_000, 24_000, 32_000, 48_000 -> {
            }
            default -> throw new IllegalArgumentException("unsupported sample rate " + sampleRate);
        }
    }
}
