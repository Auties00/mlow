/* Implements MLow per spec/decoder/lpc.md and spec/decoder/highband.md (order 4). */
package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.internal.math.Libm;
import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;

/**
 * Rebuilds a frame's line spectral frequencies from its indices, interpolates them over the subframes and turns them
 * into stable order-16 prediction filters.
 *
 * <p>Frequencies are in radians, in {@code (0, pi)}. A filter is held as seventeen floats, {@code 1} then the
 * sixteen coefficients {@code a[k]} of {@code 1 + sum a[k] z^-k}.
 */
public final class Lsf {
    static final int ORDER = 16;

    private static final int T_LSF = TableRoles.LSF;
    private static final int PREDICTION_MEAN_VOICED = TableRoles.LSF_PREDICTION_MEAN_VOICED;
    private static final int PREDICTION_MEAN = TableRoles.LSF_PREDICTION_MEAN;
    private static final int PREDICTION_WEIGHT = TableRoles.LSF_PREDICTION_WEIGHT;
    private static final int MIN_DISTANCE_VOICED = TableRoles.LSF_MIN_DISTANCE_VOICED;
    private static final int MIN_DISTANCE = TableRoles.LSF_MIN_DISTANCE;
    /** The first-stage index that predicts from the previous frame rather than from a codebook mean. */
    private static final int PREDICTIVE = 16;
    private static final float PI = 0x1.921fb6p+1f;
    /** {@code 2^15 / pi}: frequencies in radians to the Q15 scale the conversion takes. */
    private static final float TO_Q15 = 0x1.45f306p+13f;

    private final float[] residual = new float[ORDER];
    private final float[] base = new float[ORDER];
    private final float[] weights = new float[ORDER];
    private final float[] detail = new float[ORDER];
    private final float[] distance = new float[ORDER + 1];
    private final float[] interpolated = new float[ORDER];
    private final short[] nlsf = new short[ORDER];
    private final int[] q17 = new int[ORDER];
    private final double[] stepA = new double[ORDER];
    private final double[] stepB = new double[ORDER];
    private final Nlsf2A nlsf2a = new Nlsf2A();

    /**
     * Creates the scratch state of the conversions.
     */
    public Lsf() {
    }

    /**
     * Rebuilds the frequencies of a frame.
     *
     * @param params the frame's parameters
     * @param lowBitrate whether the frame uses the low-bitrate layout
     * @param previous the previous frame's frequencies, the prediction source; replaced by the result
     * @param out receives the frequencies
     */
    void decode(FrameParameters params, boolean lowBitrate, float[] previous, float[] out) {
        var type = params.type;
        var low = lowBitrate ? 1 : 0;
        int first = params.lsfIndex[0];
        var residuals = T_LSF + type * 8704 + low * 4352 + (first << 8);
        for (var k = 0; k < ORDER; k++) {
            residual[k] = Tables.f32(Tables.i32(residuals + 76104 + 4 * k) + 4 * params.lsfIndex[k + 1]);
        }
        if (first == PREDICTIVE) {
            var mean = type != 0 ? PREDICTION_MEAN_VOICED : PREDICTION_MEAN;
            var alpha = Tables.f32(PREDICTION_WEIGHT + 4 * type);
            for (var k = 0; k < ORDER; k++) {
                var p = previous[k];
                base[k] = alpha * (Tables.f32(mean + 4 * k) - p) + p;
            }
            weights(base, weights);
            for (var k = 0; k < ORDER; k++) {
                weights[k] = (float) Math.sqrt(weights[k]);
            }
            transform(T_LSF + type * 38020 + low * 1024 + 2116, residual, detail);
            for (var k = 0; k < ORDER; k++) {
                detail[k] = detail[k] / weights[k];
            }
        } else {
            var means = T_LSF + type * 38020 + first * 64;
            for (var k = 0; k < ORDER; k++) {
                var m = Tables.f32(means + 4 * k);
                base[k] = m + m;
            }
            transform(T_LSF + type * 38020 + first * 1024 + 5188, residual, detail);
        }
        for (var k = 0; k < ORDER; k++) {
            out[k] = base[k] + detail[k];
        }
        stabilize(out, type != 0 ? MIN_DISTANCE_VOICED : MIN_DISTANCE);
        System.arraycopy(out, 0, previous, 0, ORDER);
    }

    /**
     * Computes the weights of a set of frequencies: the sum of the inverse distances to each neighbour (the first to
     * zero, the last to pi), each inverse at most {@code 1 / 0.001}.
     *
     * @param lsf the sixteen frequencies, in radians
     * @param out receives the sixteen weights
     */
    public static void weights(float[] lsf, float[] out) {
        var inverse = inverseDistance(lsf[0]);
        var previous = lsf[0];
        for (var k = 1; k <= ORDER; k++) {
            float next;
            if (k < ORDER) {
                var current = lsf[k];
                next = inverseDistance(current - previous);
                previous = current;
            } else {
                next = inverseDistance(PI - lsf[ORDER - 1]);
            }
            out[k - 1] = inverse + next;
            inverse = next;
        }
    }

    private static float inverseDistance(float d) {
        return d > 0x1.0624dep-10f ? 1.0f / d : 0x1.f3fffep+9f;
    }

    /**
     * Multiplies sixteen residuals by a 16 x 16 matrix held row by row in the tables.
     */
    private static void transform(int matrix, float[] in, float[] out) {
        var r = in[0];
        for (var j = 0; j < ORDER; j++) {
            out[j] = r * Tables.f32(matrix + 4 * j);
        }
        for (var k = 1; k < ORDER; k++) {
            r = in[k];
            for (var j = 0; j < ORDER; j++) {
                out[j] = Tables.f32(matrix + 4 * (16 * k + j)) * r + out[j];
            }
        }
    }

    /**
     * Pushes the frequencies apart until each distance (to zero, between neighbours, to pi) is at least its minimum,
     * moving the worst distance up by a growing amount and its neighbours down, at most 1000 times; after 1000 tries
     * the frequencies are left unchanged.
     *
     * @param lsf the sixteen frequencies; updated
     * @param minimum the arena address of the seventeen minimum distances
     */
    public void stabilize(float[] lsf, int minimum) {
        var d = distance;
        var previous = lsf[0];
        var first = Tables.f32(minimum);
        var worst = previous - first;
        d[0] = worst;
        for (var k = 1; k < ORDER; k++) {
            var current = lsf[k];
            d[k] = (current - previous) - Tables.f32(minimum + 4 * k);
            previous = current;
        }
        d[ORDER] = (PI - lsf[ORDER - 1]) - Tables.f32(minimum + 4 * ORDER);
        var at = 0;
        for (var k = 1; k <= ORDER; k++) {
            var v = d[k];
            if (worst > v) {
                worst = v;
                at = k;
            }
        }
        if (worst > 0.0f) {
            return;
        }
        var tries = 0;
        float d0;
        while (true) {
            var delta = (tries * 0x1.0c6f7ap-20f) - worst;
            d[at] = delta + d[at];
            if (at == 0) {
                d[1] = d[1] - delta;
            } else if (at == ORDER) {
                d[ORDER - 1] = d[ORDER - 1] - delta;
            } else {
                var half = delta * 0.5f;
                d[at - 1] = d[at - 1] - half;
                d[at + 1] = d[at + 1] - half;
            }
            d0 = d[0];
            worst = d0;
            at = 0;
            for (var k = 1; k <= ORDER; k++) {
                var v = d[k];
                if (worst > v) {
                    worst = v;
                    at = k;
                }
            }
            if (worst >= 0.0f) {
                break;
            }
            if (++tries == 1000) {
                return;
            }
        }
        var acc = first + d0;
        lsf[0] = acc;
        for (var k = 1; k < ORDER; k++) {
            acc = acc + (d[k] + Tables.f32(minimum + 4 * k));
            lsf[k] = acc;
        }
    }

    /**
     * Interpolates the frequencies over the subframes and converts each set to a stable order-16 filter.
     *
     * @param lsf the frame's frequencies
     * @param previous the frequencies the interpolation starts from; zero in its last entry means none, which takes
     *                 the frame's; replaced by the last subframe's set
     * @param weightTable the arena address of the subframes' interpolation weights
     * @param subframes the number of subframes
     * @param filters receives one filter per subframe, seventeen floats each
     * @param subframeLsf receives each subframe's frequencies, or {@code null}
     */
    public void interpolate(float[] lsf, float[] previous, int weightTable, int subframes, float[] filters,
                            float[] subframeLsf) {
        interpolate(lsf, previous, weightTable, subframes, filters, subframeLsf, ORDER);
    }

    /**
     * Interpolates the frequencies of a given order over the subframes and converts each set to a stable filter of
     * {@code order + 1} floats.
     *
     * @param lsf the frame's frequencies
     * @param previous the frequencies the interpolation starts from; zero in its last entry means none, which takes
     *                 the frame's; replaced by the last subframe's set
     * @param weightTable the arena address of the subframes' interpolation weights
     * @param subframes the number of subframes
     * @param filters receives one filter per subframe, {@code order + 1} floats each
     * @param subframeLsf receives each subframe's frequencies, or {@code null}
     * @param order the number of frequencies: 16, or 4 for the high band
     */
    void interpolate(float[] lsf, float[] previous, int weightTable, int subframes, float[] filters,
                     float[] subframeLsf, int order) {
        if (previous[order - 1] == 0.0f) {
            System.arraycopy(lsf, 0, previous, 0, order);
        }
        var last = -1.0f;
        for (var s = 0; s < subframes; s++) {
            var w = Tables.f32(weightTable + 4 * s);
            if (last == w) {
                System.arraycopy(filters, (s - 1) * (order + 1), filters, s * (order + 1), order + 1);
            } else {
                if (w == 1.0f) {
                    System.arraycopy(lsf, 0, interpolated, 0, order);
                } else {
                    var complement = 1.0f - w;
                    for (var k = 0; k < order; k++) {
                        interpolated[k] = complement * previous[k];
                    }
                    for (var k = 0; k < order; k++) {
                        interpolated[k] = w * lsf[k] + interpolated[k];
                    }
                }
                toFilter(interpolated, 0, filters, s * (order + 1), order);
                stabilizeFilter(filters, s * (order + 1), order);
            }
            last = w;
            if (subframeLsf != null) {
                System.arraycopy(interpolated, 0, subframeLsf, s * order, order);
            }
        }
        System.arraycopy(interpolated, 0, previous, 0, order);
    }

    /**
     * Converts frequencies to a filter through SILK's fixed-point conversion.
     *
     * @param lsf the frequencies, in radians
     * @param out receives the filter
     * @param offset the index of the filter's first float in {@code out}
     */
    void toFilter(float[] lsf, float[] out, int offset) {
        toFilter(lsf, 0, out, offset);
    }

    /**
     * Converts frequencies to a filter through SILK's fixed-point conversion.
     *
     * @param lsf the frequencies, in radians
     * @param lsfOffset the index of the first frequency
     * @param out receives the filter
     * @param offset the index of the filter's first float in {@code out}
     */
    void toFilter(float[] lsf, int lsfOffset, float[] out, int offset) {
        toFilter(lsf, lsfOffset, out, offset, ORDER);
    }

    /**
     * Converts frequencies of a given order to a filter through SILK's fixed-point conversion.
     *
     * @param lsf the frequencies, in radians
     * @param lsfOffset the index of the first frequency
     * @param out receives the filter, {@code order + 1} floats
     * @param offset the index of the filter's first float in {@code out}
     * @param order the number of frequencies: 16, or 4 for the high band
     */
    void toFilter(float[] lsf, int lsfOffset, float[] out, int offset, int order) {
        for (var k = 0; k < order; k++) {
            nlsf[k] = (short) Libm.truncate(Libm.roundf(lsf[lsfOffset + k] * TO_Q15));
        }
        nlsf2a.convert(q17, nlsf, order);
        out[offset] = 1.0f;
        for (var k = 0; k < order; k++) {
            out[offset + k + 1] = (float) (-q17[k]) * 0x1p-17f;
        }
    }

    /**
     * Makes a filter stable: while it is not, multiplies its coefficients by {@code g^k} with {@code g} lowered by
     * 0.001 each try, or clears them once {@code g} reaches zero.
     */
    void stabilizeFilter(float[] a, int offset) {
        stabilizeFilter(a, offset, ORDER);
    }

    /**
     * Makes a filter of a given order stable, as {@link #stabilizeFilter(float[], int)} does.
     *
     * @param a the filter, {@code order + 1} floats
     * @param offset the index of its first float
     * @param order the filter's order: 16, or 4 for the high band
     */
    void stabilizeFilter(float[] a, int offset, int order) {
        var tries = 0;
        while (!isStable(a, offset, order)) {
            tries++;
            var g = (tries * -0x1.0624dep-10f) + 1.0f;
            if (!(g <= 0.0f)) {
                var c = g;
                for (var k = 1; k <= order; k++) {
                    a[offset + k] = c * a[offset + k];
                    c = g * c;
                }
            } else {
                for (var k = 1; k <= order; k++) {
                    a[offset + k] = 0.0f;
                }
            }
        }
    }

    /**
     * Tells whether a filter is stable by stepping its reflection coefficients down in double precision, each
     * squared at most 0.9999.
     */
    private boolean isStable(float[] a, int offset, int order) {
        var top = a[offset + order];
        if (top * top > 0x1.ffbe76p-1f) {
            return false;
        }
        var x = stepA;
        var y = stepB;
        for (var i = 0; i < order; i++) {
            x[i] = a[offset + i + 1];
        }
        var m = order - 1;
        var k = x[m];
        while (true) {
            var e = 1.0 - k * k;
            if (e == 0.0) {
                return false;
            }
            if (m > 0) {
                k = -k;
                e = 1.0 / e;
                for (var i = 0; i < m; i++) {
                    y[i] = e * (k * x[m - 1 - i] + x[i]);
                }
            }
            k = y[m - 1];
            e = k * k;
            if (e > 0x1.ffbe76p-1) {
                return false;
            }
            if (m - 1 == 0) {
                return true;
            }
            e = 1.0 - e;
            if (e == 0.0) {
                return false;
            }
            if (m > 1) {
                k = -k;
                e = 1.0 / e;
                for (var i = 0; i < m - 1; i++) {
                    x[i] = e * (k * y[m - 2 - i] + y[i]);
                }
            }
            m -= 2;
            k = x[m];
            if (k * k > 0x1.ffbe76p-1) {
                return false;
            }
            if (m == 0) {
                return true;
            }
        }
    }
}
