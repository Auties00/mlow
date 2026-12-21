/* Implements MLow per spec/encoder/parameters.md. */
package com.github.auties00.mlow.internal.encoder;

import java.util.Arrays;

/**
 * The parameters of one MLow frame as the encoder hands them to the range encoder: the fields of the module's
 * 1416-byte parameter record that the parameter coder reads, each at the byte offset given in its documentation.
 *
 * <p>The record differs from the decoder's in its pulses: the encoder keeps one signed pulse count per sample of the
 * frame rather than a list of positions. Entries 8 and 9 of {@link #lag} share their place with the energy indices of
 * a frame that is not voiced ({@link #ENERGY_INDEX}, {@link #ENERGY_SHAPE}).
 */
public final class ParameterRecord {
    /** The most samples a frame holds at 16 kHz. */
    public static final int MAX_SAMPLES = 320;
    /** The entry of {@link #lag} that holds the energy index of a frame that is not voiced (offset 80). */
    public static final int ENERGY_INDEX = 8;
    /** The entry of {@link #lag} that holds the energy shape index of a frame that is not voiced (offset 84). */
    public static final int ENERGY_SHAPE = 9;

    /** The signal type, 1 voiced, 0 otherwise (offset 0). */
    public int type;
    /** The per-subframe gain index (voiced) or shape index (otherwise), where the subframe has pulses (offset 4). */
    public final short[] gainIndex = new short[4];
    /** The per-subframe long-term predictor filter index of a voiced frame (offset 12). */
    public final short[] ltpIndex = new short[4];
    /** The first-stage LSF index, then the sixteen second-stage indices, signed (offset 20). */
    public final byte[] lsfIndex = new byte[17];
    /** The LSF interpolation index (offset 40). */
    public int interpolation;
    /** The pitch contour index of a voiced frame (offset 44). */
    public int contour;
    /** The pitch lag of each 2.5 ms segment of a voiced frame, or the energy indices of another (offset 48). */
    public final int[] lag = new int[14];
    /** The per-subframe log gain, Q14, of a frame that is not voiced (offset 104). */
    public final int[] gain = new int[4];
    /** The signed pulse count at each sample of the frame (offset 120). */
    public final short[] pulse = new short[MAX_SAMPLES];
    /** The total number of pulses of the frame (offset 1404). */
    public int pulses;
    /** The number of pulses of each subframe (offset 1408). */
    public final short[] subframePulses = new short[4];

    /**
     * Clears every field, as the module clears the record before each frame.
     */
    public void clear() {
        type = 0;
        Arrays.fill(gainIndex, (short) 0);
        Arrays.fill(ltpIndex, (short) 0);
        Arrays.fill(lsfIndex, (byte) 0);
        interpolation = 0;
        contour = 0;
        Arrays.fill(lag, 0);
        Arrays.fill(gain, 0);
        Arrays.fill(pulse, (short) 0);
        pulses = 0;
        Arrays.fill(subframePulses, (short) 0);
    }

    /**
     * Copies every field of another record.
     *
     * @param other the record to copy
     */
    public void copyFrom(ParameterRecord other) {
        type = other.type;
        System.arraycopy(other.gainIndex, 0, gainIndex, 0, gainIndex.length);
        System.arraycopy(other.ltpIndex, 0, ltpIndex, 0, ltpIndex.length);
        System.arraycopy(other.lsfIndex, 0, lsfIndex, 0, lsfIndex.length);
        interpolation = other.interpolation;
        contour = other.contour;
        System.arraycopy(other.lag, 0, lag, 0, lag.length);
        System.arraycopy(other.gain, 0, gain, 0, gain.length);
        System.arraycopy(other.pulse, 0, pulse, 0, pulse.length);
        pulses = other.pulses;
        System.arraycopy(other.subframePulses, 0, subframePulses, 0, subframePulses.length);
    }
}
