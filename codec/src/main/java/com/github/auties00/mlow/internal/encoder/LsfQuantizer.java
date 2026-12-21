/* Implements MLow per spec/encoder/lsf.md. */
package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.internal.decoder.Lsf;
import com.github.auties00.mlow.internal.math.Libm;
import com.github.auties00.mlow.internal.math.Musl;
import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;

/**
 * Quantizes a frame's prediction filter to the indices of its line spectral frequencies, as the MLow encoder does:
 * the filter's frequencies by SILK's fixed-point conversion, perceptual weights from the filter's spectrum at those
 * frequencies, a preselection of first-stage candidates (the sixteen codebook means, and the prediction from the
 * previous frame when there is one), and for each candidate a scaled, rounded and clamped second stage refined by
 * moving one index at a time along the largest rounding errors, each trial stabilized and scored by its weighted
 * error in the log domain plus its rate.
 *
 * <p>Frequencies are in radians. An instance holds the scratch state of one quantization at a time; instances are
 * not thread-safe and allocate nothing once constructed.
 */
public final class LsfQuantizer {
    /** The number of frequencies. */
    public static final int ORDER = 16;
    /** The size of a prediction record, in floats: see {@link #predict}. */
    public static final int PREDICTION_SIZE = 544;
    /** The first-stage index of the prediction from the previous frame. */
    public static final int PREDICTIVE = 16;

    private static final int LSF = TableRoles.LSF;
    private static final int LOWER = TableRoles.LSF_INDEX_LOWER;
    private static final int UPPER = TableRoles.LSF_INDEX_UPPER;
    private static final int SCALE = TableRoles.LSF_RESIDUAL_SCALE;

    private final A2Nlsf a2nlsf = new A2Nlsf();
    private final Lsf lsf = new Lsf();
    private final Tournament tournament = new Tournament();
    private final int[] q16 = new int[ORDER];
    private final short[] nlsf = new short[ORDER];
    private final float[] target = new float[ORDER];
    private final float[] scores = new float[ORDER + 1];
    private final int[] candidates = new int[ORDER + 1];
    private final float[] base = new float[ORDER];
    private final float[] residual = new float[ORDER];
    private final float[] matrix = new float[ORDER * ORDER];
    private final float[] values = new float[ORDER];
    private final float[] errors = new float[ORDER];
    private final int[] signs = new int[ORDER];
    private final byte[] trial = new byte[ORDER];
    private final int[] order = new int[ORDER];
    private final float[] start = new float[ORDER];
    private final float[] current = new float[ORDER];
    private final float[] weights = new float[ORDER];
    private final float[] roots = new float[ORDER];
    private final float[] inverse = new float[ORDER];
    private final float[] predicted = new float[ORDER];

    /**
     * Creates the scratch state of the quantization.
     */
    public LsfQuantizer() {
    }

    /**
     * Builds the prediction record of a frame from the previous frame's frequencies: the prediction
     * {@code p = w (mean - previous) + previous} by the type's mean and weight, then its record (see
     * {@link #record}).
     *
     * @param type the frame type, 0 or 1
     * @param lowBitrate whether the frame uses the low-bitrate layout
     * @param previous the previous frame's sixteen frequencies
     * @param out receives the record, {@link #PREDICTION_SIZE} floats
     */
    public void predict(int type, boolean lowBitrate, float[] previous, float[] out) {
        var weight = Tables.f32(TableRoles.LSF_PREDICTION_WEIGHT + 4 * type);
        var mean = type != 0 ? TableRoles.LSF_PREDICTION_MEAN_VOICED : TableRoles.LSF_PREDICTION_MEAN;
        for (var k = 0; k < ORDER; k++) {
            var p = previous[k];
            predicted[k] = weight * (Tables.f32(mean + 4 * k) - p) + p;
        }
        record(type, lowBitrate, predicted, out);
    }

    /**
     * Builds the prediction record of a predicted set of frequencies: at {@code out[0..16)}, half the prediction; at
     * {@code [16..32)}, the prediction through the type's 16 x 16 matrix that weighs the candidate's score; at
     * {@code [32..288)} and {@code [288..544)}, the layout's second-stage matrix scaled by the prediction's weights
     * (see {@link #weights}).
     *
     * @param type the frame type, 0 or 1
     * @param lowBitrate whether the frame uses the low-bitrate layout
     * @param prediction the sixteen predicted frequencies
     * @param out receives the record, {@link #PREDICTION_SIZE} floats
     */
    public void record(int type, boolean lowBitrate, float[] prediction, float[] out) {
        for (var k = 0; k < ORDER; k++) {
            out[k] = prediction[k] * 0.5f;
        }
        var codebook = LSF + type * 38020;
        load(codebook + 1024);
        transform(matrix, prediction, out, ORDER);
        weights(codebook + (lowBitrate ? 1 : 0) * 1024 + 2116, prediction, out, 2 * ORDER, out,
                2 * ORDER + ORDER * ORDER);
    }

    /**
     * Scales a 16 x 16 matrix of the tables by the weights of a set of frequencies: {@code a[i][j] = m[i][j] / s[j]}
     * and {@code b[j][i] = m[i][j] s[j]}, {@code s} the square roots of the weights.
     *
     * @param matrix the arena address of the matrix, row by row
     * @param lsf the sixteen frequencies
     * @param a receives {@code a}, row by row
     * @param aOffset the index of its first float
     * @param b receives {@code b}, row by row
     * @param bOffset the index of its first float
     */
    public void weights(int matrix, float[] lsf, float[] a, int aOffset, float[] b, int bOffset) {
        Lsf.weights(lsf, roots);
        for (var k = 0; k < ORDER; k++) {
            roots[k] = (float) Math.sqrt(roots[k]);
        }
        for (var k = 0; k < ORDER; k++) {
            inverse[k] = 1.0f / roots[k];
        }
        for (var i = 0; i < ORDER; i++) {
            for (var j = 0; j < ORDER; j++) {
                var m = Tables.f32(matrix + 4 * (16 * i + j));
                a[aOffset + 16 * i + j] = m * inverse[j];
                b[bOffset + 16 * j + i] = m * roots[j];
            }
        }
    }

    /**
     * Quantizes a filter.
     *
     * @param type the frame type, 0 or 1
     * @param lowBitrate whether the frame uses the low-bitrate layout
     * @param survivors the number of first-stage candidates kept, which also bounds the refinement steps
     * @param lpc the filter, seventeen floats
     * @param lpcOffset the index of its first float
     * @param lambda the weight of the log-domain error against the rate
     * @param prediction the frame's prediction record (see {@link #predict}), or {@code null} for none
     * @param out receives the quantized, stabilized frequencies (unchanged if no candidate scores below the float
     *            maximum)
     * @param indices receives the first-stage index then the sixteen second-stage indices, each relative to its lower
     *                bound (unchanged likewise)
     * @param weightsOut receives the perceptual weights
     * @param result receives the rate of the chosen indices at {@code result[0]} (unchanged likewise) and the best
     *               cost at {@code result[1]} (the float maximum when nothing was chosen)
     */
    public void quantize(int type, boolean lowBitrate, int survivors, float[] lpc, int lpcOffset, float lambda,
                         float[] prediction, float[] out, byte[] indices, float[] weightsOut, float[] result) {
        for (var k = 0; k < ORDER; k++) {
            q16[k] = Libm.truncate(Libm.roundf(lpc[lpcOffset + k + 1] * -0x1p+16f));
        }
        a2nlsf.convert(nlsf, q16, ORDER);
        for (var k = 0; k < ORDER; k++) {
            target[k] = (float) nlsf[k] * 0x1.921fb6p-14f;
        }
        spectralWeights(lpc, lpcOffset, weightsOut);
        var low = lowBitrate ? 1 : 0;
        var codebook = LSF + type * 38020;
        var pointers = LSF + type * 8704 + low * 4352 + 76040;
        var scale = Tables.f32(SCALE + 8 * type + 4 * low);
        for (var c = 0; c < ORDER; c++) {
            var dot = 0.0f;
            for (var k = 0; k < ORDER; k++) {
                var d = Tables.f32(codebook + 64 * c + 4 * k) - target[k];
                dot = d * Tables.f32(codebook + 4164 + 64 * c + 4 * k) + dot;
            }
            scores[c] = -dot;
        }
        var count = ORDER;
        if (prediction != null) {
            var dot = 0.0f;
            for (var k = 0; k < ORDER; k++) {
                var d = prediction[k] - target[k];
                dot = d * prediction[ORDER + k] + dot;
            }
            scores[ORDER] = -dot;
            count = ORDER + 1;
        }
        tournament.topK(scores, 0, count, candidates, 0, survivors);
        var best = Float.MAX_VALUE;
        if (survivors > 0) {
            var predictiveScale = scale * 0x1.ccccccp-1f;
            var minimum = type != 0 ? TableRoles.LSF_MIN_DISTANCE_VOICED : TableRoles.LSF_MIN_DISTANCE;
            var firstRate = codebook + (prediction != null ? 2048 : 21572);
            var bounds = type * 544 + low * 272;
            for (var s = 0; s < survivors; s++) {
                var c = candidates[s];
                var predictive = c == PREDICTIVE;
                for (var k = 0; k < ORDER; k++) {
                    var m = predictive ? prediction[k] : Tables.f32(codebook + 64 * c + 4 * k);
                    base[k] = m + m;
                }
                for (var k = 0; k < ORDER; k++) {
                    residual[k] = target[k] - base[k];
                }
                if (predictive) {
                    System.arraycopy(prediction, 288, matrix, 0, ORDER * ORDER);
                } else {
                    load(codebook + 1024 * c + 21636);
                }
                transform(matrix, residual, values, 0);
                var inverseScale = 1.0f / (c < 16 ? scale : predictiveScale);
                for (var k = 0; k < ORDER; k++) {
                    values[k] = inverseScale * values[k];
                }
                var rate = Tables.f32(firstRate + 4 * c);
                var rows = pointers + (c << 8);
                for (var k = 0; k < ORDER; k++) {
                    var at = bounds + 16 * c + k;
                    var upper = Tables.s8(UPPER + at);
                    var x = values[k];
                    var rounded = Libm.truncate(Libm.roundf(x));
                    var clipped = upper > rounded ? rounded : upper;
                    var lower = Tables.s8(LOWER + at);
                    var raised = lower < clipped;
                    var index = raised ? clipped : lower;
                    var e = x - (float) index;
                    var positive = e > 0.0f;
                    signs[k] = positive ? 1 : (e != 0.0f ? -1 : 0);
                    var blocked = !(raised || e == 0.0f || positive) || (upper == index && positive);
                    errors[k] = blocked ? -1.0f : (e < 0.0f ? -e : e);
                    var step = (index - lower) << 2;
                    var stepRate = Tables.f32(Tables.i32(rows + 4 * k + 128) + step);
                    current[k] = Tables.f32(Tables.i32(rows + 4 * k + 64) + step);
                    trial[k] = (byte) (index - lower);
                    rate = rate + stepRate;
                }
                tournament.topK(errors, 0, ORDER, order, 0, survivors);
                if (predictive) {
                    System.arraycopy(prediction, 32, matrix, 0, ORDER * ORDER);
                } else {
                    load(codebook + 1024 * c + 5188);
                }
                transform(matrix, current, values, 0);
                for (var k = 0; k < ORDER; k++) {
                    values[k] = base[k] + values[k];
                }
                System.arraycopy(values, 0, start, 0, ORDER);
                var steps = survivors - s;
                if (steps <= 0) {
                    continue;
                }
                var previousDimension = -1;
                var trialRate = rate;
                for (var step = 0; ; step++) {
                    lsf.stabilize(values, minimum);
                    var error = 0.0f;
                    for (var k = 0; k < ORDER; k++) {
                        var d = target[k] - values[k];
                        error = (weightsOut[k] * d) * d + error;
                    }
                    var cost = ((Musl.log2f(error) * 8.0f) * lambda) + trialRate;
                    if (best > cost) {
                        indices[0] = (byte) c;
                        System.arraycopy(trial, 0, indices, 1, ORDER);
                        result[0] = trialRate;
                        System.arraycopy(values, 0, out, 0, ORDER);
                        best = cost;
                    }
                    if (step == steps - 1) {
                        break;
                    }
                    var dimension = order[step];
                    if (errors[dimension] < 0.25f) {
                        break;
                    }
                    if (step != 0) {
                        trial[previousDimension] = (byte) (trial[previousDimension] - signs[previousDimension]);
                    }
                    var old = trial[dimension];
                    var moved = (byte) (old + signs[dimension]);
                    trial[dimension] = moved;
                    var valueTable = Tables.i32(rows + 4 * dimension + 64);
                    var delta = Tables.f32(valueTable + 4 * moved) - Tables.f32(valueTable + 4 * old);
                    for (var k = 0; k < ORDER; k++) {
                        values[k] = delta * matrix[16 * dimension + k] + start[k];
                    }
                    var rateTable = Tables.i32(rows + 4 * dimension + 128);
                    trialRate = (rate + Tables.f32(rateTable + 4 * moved)) - Tables.f32(rateTable + 4 * old);
                    previousDimension = dimension;
                }
            }
        }
        result[1] = best;
    }

    /**
     * The perceptual weights: the filter's power response {@code |A(e^{i w})|^2} at each frequency of
     * {@link #target}, by a cosine and sine recursion, then {@code 1 / sqrt(p / min p)}.
     */
    private void spectralWeights(float[] lpc, int lpcOffset, float[] out) {
        for (var f = 0; f < ORDER; f++) {
            var w = target[f];
            var s = Musl.sinf(w);
            var c = Musl.cosf(w);
            var minusS = -s;
            var imaginary = 0.0f;
            var real = 1.0f;
            var cosN = c;
            var sinN = s;
            for (var k = 1; k < ORDER; k++) {
                var a = lpc[lpcOffset + k];
                var first = s * cosN;
                imaginary = imaginary - sinN * a;
                real = cosN * a + real;
                cosN = c * cosN + sinN * minusS;
                sinN = first + c * sinN;
            }
            var a = lpc[lpcOffset + ORDER];
            real = cosN * a + real;
            imaginary = imaginary - sinN * a;
            out[f] = real * real + imaginary * imaginary;
        }
        var min = out[0];
        for (var k = 1; k < ORDER; k++) {
            var v = out[k];
            min = min > v ? v : min;
        }
        var inv = 1.0f / min;
        for (var k = 0; k < ORDER; k++) {
            out[k] = 1.0f / (float) Math.sqrt(inv * out[k]);
        }
    }

    private void load(int address) {
        for (var i = 0; i < ORDER * ORDER; i++) {
            matrix[i] = Tables.f32(address + 4 * i);
        }
    }

    /** {@code out[j] = sum_k v[k] m[16 k + j]}, the first term a product and each further one added after it. */
    private static void transform(float[] m, float[] v, float[] out, int outOffset) {
        var r = v[0];
        for (var j = 0; j < ORDER; j++) {
            out[outOffset + j] = r * m[j];
        }
        for (var k = 1; k < ORDER; k++) {
            r = v[k];
            for (var j = 0; j < ORDER; j++) {
                out[outOffset + j] = m[16 * k + j] * r + out[outOffset + j];
            }
        }
    }
}
