/* Implements MLow per spec/decoder/parameters.md. */
package com.github.auties00.mlow.internal.decoder;

import java.util.Arrays;

/**
 * The parameters of one MLow frame as the range decoder yields them, before any of them is turned into a signal.
 *
 * <p>Arrays indexed by subframe hold up to four entries; the pulse arrays hold one entry per distinct pulse position.
 */
public final class FrameParameters {
    /** The most pulse positions a frame holds. */
    static final int MAX_POSITIONS = 160;

    /** The signal type: 1 voiced, 0 otherwise. */
    int type;
    /** The per-subframe gain index (voiced) or shape index (otherwise), where the subframe has pulses. */
    final short[] gainIndex = new short[4];
    /** The per-subframe long-term predictor filter index (voiced). */
    final short[] ltpIndex = new short[4];
    /** The first-stage LSF index, then the sixteen second-stage indices (signed bytes). */
    final byte[] lsfIndex = new byte[17];
    /** The LSF interpolation index of an active frame with two subframes or more. */
    int interpolation;
    /** The index of the pitch contour (voiced), or -1. */
    int contour;
    /** The per-subframe pitch lag (voiced), as many entries as the contour has segments, one more written past them. */
    final int[] lag = new int[14];
    /** The two energy indices of an unvoiced or inactive frame. */
    int energyIndex;
    /** The second energy index of an unvoiced or inactive frame with two subframes or more. */
    int energyShape;
    /** The per-subframe log gain, Q14 (unvoiced or inactive). */
    final int[] gain = new int[4];
    /** The position of each distinct pulse, in samples from the frame start. */
    final short[] position = new short[MAX_POSITIONS];
    /** The signed pulse count at each position. */
    final short[] amplitude = new short[MAX_POSITIONS];
    /** The number of distinct pulse positions. */
    int positions;
    /** The total number of pulses. */
    int pulses;
    /** The number of pulses in each subframe. */
    final short[] subframePulses = new short[4];
    /** The two high-band indices of a frame of the 32 kHz layout. */
    final int[] highband = new int[2];

    /**
     * Clears every field, as the module clears the parameter record before each frame.
     */
    void clear() {
        type = 0;
        Arrays.fill(gainIndex, (short) 0);
        Arrays.fill(ltpIndex, (short) 0);
        Arrays.fill(lsfIndex, (byte) 0);
        interpolation = 0;
        contour = 0;
        Arrays.fill(lag, 0);
        energyIndex = 0;
        energyShape = 0;
        Arrays.fill(gain, 0);
        Arrays.fill(position, (short) 0);
        Arrays.fill(amplitude, (short) 0);
        positions = 0;
        pulses = 0;
        Arrays.fill(subframePulses, (short) 0);
        highband[0] = 0;
        highband[1] = 0;
    }

    /**
     * Copies every field of another record.
     *
     * @param other the record to copy
     */
    void copyFrom(FrameParameters other) {
        type = other.type;
        System.arraycopy(other.gainIndex, 0, gainIndex, 0, gainIndex.length);
        System.arraycopy(other.ltpIndex, 0, ltpIndex, 0, ltpIndex.length);
        System.arraycopy(other.lsfIndex, 0, lsfIndex, 0, lsfIndex.length);
        interpolation = other.interpolation;
        contour = other.contour;
        System.arraycopy(other.lag, 0, lag, 0, lag.length);
        energyIndex = other.energyIndex;
        energyShape = other.energyShape;
        System.arraycopy(other.gain, 0, gain, 0, gain.length);
        System.arraycopy(other.position, 0, position, 0, position.length);
        System.arraycopy(other.amplitude, 0, amplitude, 0, amplitude.length);
        positions = other.positions;
        pulses = other.pulses;
        System.arraycopy(other.subframePulses, 0, subframePulses, 0, subframePulses.length);
        highband[0] = other.highband[0];
        highband[1] = other.highband[1];
    }
}
