/* Implements MLow per spec/encoder/highband.md. */
package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.internal.decoder.Filters;
import com.github.auties00.mlow.internal.math.Libm;
import com.github.auties00.mlow.internal.math.Musl;
import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;

import java.util.Arrays;

/**
 * The high band of the MLow encoder's 32 kHz layout: the split of a 32 kHz block into a low and a high band by two
 * allpass sections, and the analysis that chooses the high band's two indices, its order-4 envelope (by the
 * autocorrelation of the windowed band, scored against the codebook's entries) and its per-block levels (the band's
 * energy against the low band's, both measured through short FIR filters).
 *
 * <p>An instance holds one analysis state, the band's recent samples and the previous envelope index; instances are
 * not thread-safe and allocate nothing once constructed.
 */
public final class HighbandAnalysis {
    /** The length of the signal state, in samples. */
    public static final int SIGNAL = 448;
    /** The size of a frame's redundancy store, in floats: five lags, then four levels. */
    public static final int STORE = 9;

    private static final int SECOND = TableRoles.HIGHBAND_SECOND;
    private static final int FIRST = TableRoles.HIGHBAND_FIRST;

    /** The band's recent samples (the module's record +0). */
    public final float[] signal = new float[SIGNAL];
    /** The previous envelope index, the context of the predicted envelope's weights (+1792). */
    public int context;

    private final LpcAnalysis lpc = new LpcAnalysis(false);
    private final float[] windowed = new float[SIGNAL];
    private final double[] autocorrelation = new double[5];
    private final float[] power = new float[LpcAnalysis.FRAME_FFT / 2 + 1];
    private final float[] lags = new float[5];
    private final float[] levels = new float[4];
    private final float[] lowEnergy = new float[4];
    private final float[] highEnergy = new float[4];
    private final float[] filtered = new float[80];
    private final float[] even = new float[320];
    private final float[] odd = new float[320];

    /**
     * Creates a cleared analysis state.
     */
    public HighbandAnalysis() {
    }

    /**
     * Clears the analysis state, as a new encoder holds it: the signal silent, the previous envelope index zero.
     */
    public void reset() {
        Arrays.fill(signal, 0.0f);
        context = 0;
    }

    /**
     * Copies another analysis state into this one.
     *
     * @param o the state to copy
     */
    public void copyFrom(HighbandAnalysis o) {
        System.arraycopy(o.signal, 0, signal, 0, SIGNAL);
        context = o.context;
    }

    /**
     * Splits a 32 kHz block into its low and high bands at 16 kHz: the odd samples through the first allpass section
     * and the even samples through the second, then their half sum (the low band) and half difference (the high
     * band).
     *
     * @param x the block
     * @param xOffset the index of its first sample
     * @param length the block length, even, at least 4 and at most 640
     * @param low receives {@code length / 2} low-band samples
     * @param lowOffset the index of the first
     * @param high receives {@code length / 2} high-band samples
     * @param highOffset the index of the first
     * @param memory the sections' memories, eight floats; updated
     */
    public void split(float[] x, int xOffset, int length, float[] low, int lowOffset, float[] high, int highOffset,
                      float[] memory) {
        var half = length / 2;
        for (var i = 0; i < half; i++) {
            odd[i] = x[xOffset + 2 * i + 1];
            even[i] = x[xOffset + 2 * i];
        }
        allpass(odd, half, TableRoles.MERGE_ALLPASS_EVEN, memory, 0, low, lowOffset);
        allpass(even, half, TableRoles.MERGE_ALLPASS_ODD, memory, 4, high, highOffset);
        for (var i = 0; i < half; i++) {
            var a = low[lowOffset + i];
            var b = high[highOffset + i];
            low[lowOffset + i] = (a + b) * 0.5f;
            high[highOffset + i] = (a - b) * 0.5f;
        }
    }

    private static void allpass(float[] x, int length, int coefficients, float[] memory, int memoryOffset, float[] y,
                                int yOffset) {
        var c1 = Tables.f32(coefficients + 4);
        var c2 = Tables.f32(coefficients + 8);
        Filters.fir2(x, 0, length, c2, c1, 1.0f, memory, memoryOffset, y, yOffset);
        Filters.iir2(y, yOffset, length, c1, c2, memory, memoryOffset + 2, y, yOffset);
    }

    /**
     * Chooses a frame's high-band indices. In the redundancy mode with a store, the lags and levels are taken from
     * the store instead of being measured, and the signal state is left as it is.
     *
     * @param indices receives the levels index at {@code indices[0]} and the envelope index at {@code indices[1]}
     * @param store the frame's redundancy store, {@link #STORE} floats, or {@code null}; written in the plain mode
     *              (with two blocks, its last two level slots take the module's scratch values: the last block's
     *              filtered high-band samples 2 and 3)
     * @param storeOffset the index of its first float
     * @param type the frame type, 0 or 1
     * @param predicted whether the envelope's weights are predicted from {@link #context} (with the low-bitrate
     *                  layout only)
     * @param lowBitrate whether the frame uses the low-bitrate layout
     * @param low the frame's low band; the nine samples before {@code lowOffset} are its history
     * @param lowOffset the index of its first sample
     * @param high the frame's high band, {@code 80 blocks} samples
     * @param highOffset the index of its first sample
     * @param blocks the number of 80-sample blocks, 2 or 4
     * @param bitrate the bitrate, in bits per second
     * @param mode 1 for the plain mode (which writes the store), 2 for the redundancy mode, any other value for a
     *             measurement that neither reads nor writes the store
     */
    public void encode(int[] indices, float[] store, int storeOffset, int type, boolean predicted,
                       boolean lowBitrate, float[] low, int lowOffset, float[] high, int highOffset, int blocks,
                       int bitrate, int mode) {
        var four = blocks == 4;
        var windowLength = blocks == 2 ? 304 : 448;
        var kept = windowLength - 80 * blocks;
        var measure = store == null || mode != 2;
        var lowRate = lowBitrate ? 1 : 0;
        if (measure) {
            System.arraycopy(signal, 80 * blocks, signal, 0, kept);
            System.arraycopy(high, highOffset, signal, kept, 80 * blocks);
            LpcAnalysis.window(signal, 0, windowed, 0, windowLength, blocks == 2 ? 10 : 20, false, true);
            lpc.analyze(windowed, 0, windowLength, 0.0f, null, 0, autocorrelation, 4, power);
            autocorrelation[0] = autocorrelation[0] * 0x1.00418ap+0;
        }
        var entries = Tables.s16(TableRoles.HIGHBAND_SECOND_ENTRIES + 4 * type + 2 * lowRate);
        int weights;
        if (predicted && lowBitrate) {
            var contexts = type != 0 ? TableRoles.HIGHBAND_CONTEXT_VOICED : TableRoles.HIGHBAND_CONTEXT_UNVOICED;
            weights = Tables.i32(SECOND + 4 * type + 96) + ((Tables.s8(contexts + context) * entries) << 2);
        } else {
            weights = Tables.i32(SECOND + 8 * type + 4 * lowRate + 76);
        }
        var keep = mode != 1 || store == null;
        var codebook = Tables.i32(SECOND + 8 * type + 4 * lowRate + 24);
        if (measure) {
            for (var i = 0; i < 5; i++) {
                lags[i] = (float) autocorrelation[i];
            }
        } else {
            System.arraycopy(store, storeOffset, lags, 0, 5);
        }
        var chosen = 0;
        if (entries > 0) {
            var best = 0x1.93e594p+99f;
            for (var e = 0; e < entries; e++) {
                var score = 0.0f;
                for (var j = 0; j < 5; j++) {
                    score = Tables.f32(codebook + 4 * (5 * e + j)) * lags[j] + score;
                }
                score = score * Tables.f32(weights + 4 * e);
                var better = best > score;
                best = better ? score : best;
                chosen = better ? e : chosen;
            }
        }
        indices[1] = chosen;
        if (!keep) {
            System.arraycopy(lags, 0, store, storeOffset, 5);
        }
        var layout = (four ? 16 : 0) + 8 * type + 4 * lowRate;
        var scale = Tables.f32(TableRoles.HIGHBAND_LEVEL_SCALE + layout);
        float slope;
        var x = (four ? 0x1.89374cp-9f : 0x1.d7dbf4p-10f) * (float) ((four ? -5000 : -8500) + bitrate);
        if (x > 0x1.4p+6f) {
            slope = 1.0f;
        } else if (x < -0x1.4p+6f) {
            slope = 0.0f;
        } else {
            slope = 1.0f / (Musl.expf(-x) + 1.0f);
        }
        if (measure) {
            if (blocks > 0) {
                var exponent = 1.0f - ((1.0f - scale) * slope);
                var lowSum = 0.0f;
                for (var b = 0; b < blocks; b++) {
                    var at = lowOffset + 80 * b;
                    for (var n = 0; n < 80; n++) {
                        var acc = 0.0f;
                        for (var k = 0; k < 10; k++) {
                            acc = Tables.f32(TableRoles.HIGHBAND_MEASURE + 4 * k) * low[at + n - k] + acc;
                        }
                        filtered[n] = acc;
                    }
                    var e = energy();
                    lowEnergy[b] = e;
                    at = kept + 80 * b;
                    for (var n = 0; n < 80; n++) {
                        var acc = 0.0f;
                        for (var k = 0; k < 4; k++) {
                            acc = Tables.f32(TableRoles.HIGHBAND_SHAPE + 4 * k) * signal[at + n - k] + acc;
                        }
                        filtered[n] = acc;
                    }
                    highEnergy[b] = energy();
                    lowSum = lowSum + e;
                }
                var mean = lowSum / (float) blocks;
                for (var b = 0; b < blocks; b++) {
                    var e = lowEnergy[b];
                    var bits = Float.floatToRawIntBits(mean / (e + 0x1.197998p-40f)) - 1064866805;
                    var power = Libm.truncate((exponent * (float) bits) + 0x1.fbc4ap+29f);
                    e = e * Float.intBitsToFloat(power);
                    lowEnergy[b] = e;
                    var ratio = highEnergy[b] / (e + 0x1.b7cdfep-34f);
                    ratio = ratio < 0x1.c9089p+2f ? ratio : 0x1.c9089p+2f;
                    levels[b] = (Musl.powf(ratio, 0x1.99999ap-3f) + -1.0f) / 0x1.99999ap-3f;
                }
                // The module keeps the levels where it filtered the blocks: the slots past the last block hold the
                // last block's filtered high band, and the store receives all four.
                for (var b = blocks; b < 4; b++) {
                    levels[b] = filtered[b];
                }
            }
        } else {
            System.arraycopy(store, storeOffset + 5, levels, 0, 4);
        }
        if (!keep) {
            System.arraycopy(levels, 0, store, storeOffset + 5, 4);
        }
        var gains = Tables.i32(FIRST + layout + 4);
        var rates = Tables.i32(FIRST + layout + 76);
        var count = Tables.i32(TableRoles.HIGHBAND_FIRST_ENTRIES + layout);
        var level = 0;
        if (count > 0) {
            var best = 0x1.93e594p+99f;
            for (var e = 0; e < count; e++) {
                var d2 = 0.0f;
                for (var b = 0; b < blocks; b++) {
                    var d = Tables.f32(gains + 4 * (e * blocks + b)) - levels[b];
                    d2 = d * d + d2;
                }
                d2 = d2 + Tables.f32(rates + 4 * e);
                var better = d2 < best;
                best = better ? d2 : best;
                level = better ? e : level;
            }
        }
        indices[0] = level;
    }

    private float energy() {
        var e = 0.0f;
        for (var n = 0; n < 80; n++) {
            var v = filtered[n];
            e = v * v + e;
        }
        return e;
    }
}
