/* Implements MLow per spec/encoder/excitation.md. */
package com.github.auties00.mlow.internal.encoder;

/**
 * The inputs of the subframe encoder for one frame: the encoder's settings, the voice detector's results, the
 * frame's layout, the analysis the frame encoder made of it and the quantized line spectral frequencies. The caller
 * fills every field before each call; the encoder only reads them.
 */
public final class SubframeInputs {
    /** The requested frame duration in ms (10, 20, 60 or 120). */
    public int frameMillis;
    /** The main stream's bitrate in bits per second. */
    public int bitrate;
    /** The in-band redundancy's bitrate, 0 when there is none. */
    public int redundancyBitrate;
    /** The complexity, 0 to 10. */
    public int complexity;
    /** Whether discontinuous transmission is on, 0 or 1. */
    public int dtx;
    /** The subframe importance factor (request 4060 over 100). */
    public float importance;
    /** The speech activity flatness switch (request 4062), 0 or not. */
    public int flatness;
    /** Request 4072, 0 or not: the redundant copy's pulse cost follows its own curve at high bitrates. */
    public int redundancyCurve;
    /** The internal sample rate, 16000 or 32000. */
    public int internalRate;

    /** The voice detector's speech probability of the frame's chunk. */
    public float activity;
    /** Whether the voice detector found speech in the packet, 0 or 1. */
    public int anySpeech;
    /** Whether the frame is to carry no pulse when discontinuous transmission is on, 0 or 1. */
    public int silent;

    /** Whether the alternative interpolation of the frequencies is tried (complexity block, second word). */
    public int retryInterpolation;
    /** Whether the noise feedback is off (complexity block, third word). */
    public int noFeedback;
    /** The pulse budget per 320 samples, wideband then low bitrate (complexity block, fifth and sixth words). */
    public final int[] pulseBudget = new int[2];
    /** The weighting filter's length (complexity block, seventh word). */
    public int order;

    /** The packet's duration in ms. */
    public int packetMillis;
    /** The frame length in samples. */
    public int frameLength;
    /** The subframe length in samples, 80 or 160. */
    public int subframeLength;
    /** The number of subframes, 1, 2 or 4. */
    public int subframes;
    /** The number of 40-sample pitch blocks per subframe. */
    public int blocks;
    /** Whether the frame uses the low-bitrate layout, 0 or 1. */
    public int lowBitrate;

    /** The input signal; the 16 samples before {@link #signalOffset} are read too. */
    public float[] signal;
    /** The index of the frame's first sample in {@link #signal}. */
    public int signalOffset;
    /** The autocorrelation of each subframe, 34 floats per subframe. */
    public float[] autocorrelation;
    /** The index of the first subframe's lag 0 in {@link #autocorrelation}. */
    public int autocorrelationOffset;
    /** The pitch lag of each 40-sample block of the frame, in samples (0 when unvoiced). */
    public float[] pitch;
    /** The index of the first block's lag in {@link #pitch}. */
    public int pitchOffset;
    /** The coded lag of each 2.5 ms segment, 8 entries, copied to the parameter record. */
    public int[] lags;
    /** The index of the first segment's lag in {@link #lags}. */
    public int lagsOffset;
    /** The frame's pitch contour index, copied to the parameter record. */
    public int contour;
    /** The frame's voicing measure. */
    public float voicing;
    /** Whether the frame is voiced, 0 or 1. */
    public int voiced;
    /** Whether the previous frame was voiced, 0 or 1. */
    public int previousVoiced;
    /** The residual energy of each subframe. */
    public float[] residualEnergy;
    /** The index of the first subframe's energy in {@link #residualEnergy}. */
    public int residualEnergyOffset;
    /** The bit-rate feedback's factor of each budget, the redundant copy's first. */
    public final float[] rateFactor = new float[2];

    /** The frame's quantized line spectral frequencies, 16 values. */
    public final float[] lsf = new float[16];
    /** The LSF quantizer's second output, 16 values (the spectral flatness term of the transient measure). */
    public final float[] lsfShape = new float[16];
}
