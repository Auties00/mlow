/* Implements MLow per spec/encoder/lpc.md. */
package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.internal.decoder.Filters;
import com.github.auties00.mlow.internal.decoder.Pffft;
import com.github.auties00.mlow.internal.tables.Tables;

import java.util.Arrays;

/**
 * The linear prediction analysis of the MLow encoder: the analysis windows, the autocorrelation of a windowed block
 * through the power spectrum of a 512-point FFT and fixed cosine tables (in double precision), the Schur recursion
 * to reflection coefficients and the step-up to a prediction filter, the smoothed-spectrum autocorrelation of each
 * subframe through a 576-point FFT, and the filter of an autocorrelation after a first-order emphasis.
 *
 * <p>A filter is held as {@code order + 1} floats, {@code 1} then the coefficients {@code a[k]} of
 * {@code 1 + sum a[k] z^-k}. An instance holds the scratch buffers of one analysis at a time; instances are not
 * thread-safe and allocate nothing once constructed.
 */
public final class LpcAnalysis {
    /** The largest prediction order. */
    public static final int MAX_ORDER = 32;
    /** The size of the frame analysis FFT. */
    public static final int FRAME_FFT = 512;
    /** The size of the subframe analysis FFT and of its signal state. */
    public static final int SUBFRAME_FFT = 576;

    /** The cosine tables of the autocorrelation: a pointer, then three sets of eight rows of 128 doubles. */
    private static final int COSINES = Tables.heap(21) + 8;
    private static final int WINDOW_SHORT_10 = Tables.heap(31);
    private static final int WINDOW_SHORT_20 = Tables.heap(32);
    private static final int WINDOW_LONG_10 = Tables.heap(33);
    private static final int WINDOW_LONG_20 = Tables.heap(34);
    private static final int WINDOW_TAIL_LAST = Tables.heap(35);
    private static final int WINDOW_TAIL = Tables.heap(36);
    /** The smoothing coefficients of the subframe spectrum, 289 floats after a pointer. */
    private static final int SMOOTHING = Tables.heap(37) + 4;

    private final Pffft frameFft = new Pffft(FRAME_FFT);
    private final Pffft subframeFft;
    private final float[] block;
    private final float[] spectrum;
    private final double[] power = new double[FRAME_FFT / 2 + 1];
    private final double[] difference = new double[FRAME_FFT / 4];
    private final double[] evenSum = new double[FRAME_FFT / 4];
    private final double[] oddSum = new double[FRAME_FFT / 4];
    private final double[] schurX = new double[MAX_ORDER + 1];
    private final double[] schurY = new double[MAX_ORDER + 1];
    private final float[] reflection = new float[MAX_ORDER];
    private final float[] emphasized = new float[MAX_ORDER + 1];
    private final float[] emphasisMemory = new float[2];

    /**
     * Creates the scratch state of every analysis.
     */
    public LpcAnalysis() {
        this(true);
    }

    /**
     * Creates the scratch state of the analyses, without the subframe transform when it is not needed.
     *
     * @param subframes whether {@link #subframeAutocorrelation} will be called
     */
    LpcAnalysis(boolean subframes) {
        var size = subframes ? SUBFRAME_FFT : FRAME_FFT;
        subframeFft = subframes ? new Pffft(SUBFRAME_FFT) : null;
        block = new float[size];
        spectrum = new float[size];
    }

    /**
     * Applies an analysis window: a rising table to the first samples, a falling tail of 64 samples (or of 32,
     * without lookahead) from 64 samples before the end, and the middle copied. Without lookahead the last 32
     * samples are cleared.
     *
     * @param x the block
     * @param xOffset the index of its first sample
     * @param out receives the windowed block; not overlapping the block
     * @param outOffset the index of its first sample
     * @param length the block length
     * @param frameMs the frame duration, 10 or 20 (any other value is taken as 20)
     * @param more whether the block's last 32 samples are lookahead the window keeps (a 64-sample tail), rather than
     *             cleared (a 32-sample tail)
     * @param shortRise whether to take the shorter rising window (120 samples at 10 ms, 264 at 20 ms, rather than 192
     *                  and 352)
     */
    public static void window(float[] x, int xOffset, float[] out, int outOffset, int length, int frameMs,
                              boolean more, boolean shortRise) {
        var ten = frameMs == 10;
        var rise = ten ? (shortRise ? WINDOW_SHORT_10 : WINDOW_LONG_10)
                : (shortRise ? WINDOW_SHORT_20 : WINDOW_LONG_20);
        var count = shortRise ? (ten ? 120 : 264) : (ten ? 192 : 352);
        for (var i = 0; i < count; i++) {
            out[outOffset + i] = Tables.f32(rise + 4 * i) * x[xOffset + i];
        }
        System.arraycopy(x, xOffset + count, out, outOffset + count, length - count - 64);
        var tail = more ? WINDOW_TAIL : WINDOW_TAIL_LAST;
        var tailLength = more ? 64 : 32;
        var at = length - 64;
        for (var i = 0; i < tailLength; i++) {
            out[outOffset + at + i] = Tables.f32(tail + 4 * i) * x[xOffset + at + i];
        }
        if (!more) {
            Arrays.fill(out, outOffset + length - 32, outOffset + length, 0.0f);
        }
    }

    /**
     * Analyzes a windowed block: its power spectrum by a 512-point FFT (the block zero padded), its autocorrelation
     * from the spectrum through the cosine tables in double precision, and, when a filter is asked for, the Schur
     * recursion on the autocorrelation with its first lag raised by {@code 1 + noise}, then the step-up to the filter.
     *
     * @param x the windowed block, at most 512 samples
     * @param xOffset the index of its first sample
     * @param length the block length
     * @param noise the white-noise correction of the first lag
     * @param lpc receives the filter, {@code order + 1} floats; {@code null} for none
     * @param lpcOffset the index of its first float
     * @param autocorrelation receives {@code order + 1} lags
     * @param order the prediction order, at most 16
     * @param powerSpectrum receives the 257 bins of the power spectrum
     */
    public void analyze(float[] x, int xOffset, int length, float noise, float[] lpc, int lpcOffset,
                        double[] autocorrelation, int order, float[] powerSpectrum) {
        System.arraycopy(x, xOffset, block, 0, length);
        Arrays.fill(block, length, FRAME_FFT, 0.0f);
        frameFft.forwardOrdered(block, spectrum);
        var s = spectrum[0];
        powerSpectrum[0] = s * s;
        s = spectrum[1];
        powerSpectrum[256] = s * s;
        for (var k = 1; k < 256; k++) {
            var re = spectrum[2 * k];
            var im = spectrum[2 * k + 1];
            powerSpectrum[k] = re * re + im * im;
        }
        for (var k = 0; k <= 256; k++) {
            power[k] = powerSpectrum[k];
        }
        var total = 0.0;
        for (var i = 0; i < 128; i++) {
            var a = power[i];
            var b = power[256 - i];
            difference[i] = a - b;
            var mid = power[i + 128];
            var sum = a + b;
            var quarter = power[128 - i];
            evenSum[i] = (mid + sum) + quarter;
            oddSum[i] = (sum - mid) - quarter;
            total = total + (a + mid);
        }
        difference[0] = difference[0] * 0.5;
        autocorrelation[0] = (((total + total) - power[0]) + power[256]) * 0x1p-9;
        if (order > 1) {
            var half = order / 2;
            for (var j = 0; j < half; j++) {
                autocorrelation[2 * j + 1] = dot(COSINES + j * 1024, difference);
            }
            if (order > 3) {
                var quarterCount = order / 4;
                for (var j = 0; j < quarterCount; j++) {
                    autocorrelation[4 * j + 2] = dot(COSINES + 8192 + j * 1024, oddSum);
                }
                for (var j = 0; j < quarterCount; j++) {
                    autocorrelation[4 * j + 4] = dot(COSINES + 16384 + j * 1024, evenSum);
                }
            }
        }
        if (lpc != null) {
            System.arraycopy(autocorrelation, 0, schurX, 0, order + 1);
            schurX[0] = ((double) noise + 1.0) * schurX[0];
            schur(order);
            reflectionToLpc(reflection, 0, order, lpc, lpcOffset);
        }
    }

    private static double dot(int row, double[] v) {
        var acc = 0.0;
        for (var i = 0; i < 128; i++) {
            acc = Tables.f64(row + 8 * i) * v[i] + acc;
        }
        return acc;
    }

    /**
     * Runs the Schur recursion in double precision on the lags in {@link #schurX}, writing the reflection
     * coefficients; a coefficient of magnitude one or more is clipped to one and ends the recursion, as does a zero
     * error, the remaining coefficients being zero.
     */
    private void schur(int order) {
        var x = schurX;
        var y = schurY;
        System.arraycopy(x, 0, y, 0, order + 1);
        Arrays.fill(reflection, 0, order, 0.0f);
        var remaining = order;
        for (var i = 0; i < order; i++) {
            var next = x[i + 1];
            var error = y[0];
            if (next > error) {
                reflection[i] = -1.0f;
                return;
            }
            if (-error > next) {
                reflection[i] = 1.0f;
                return;
            }
            if (error == 0.0) {
                return;
            }
            var k = -next / error;
            reflection[i] = (float) k;
            for (var j = 0; j < remaining; j++) {
                var a = y[j];
                var b = x[i + 1 + j];
                x[i + 1 + j] = a * k + b;
                y[j] = a + b * k;
            }
            remaining--;
        }
    }

    /**
     * Converts reflection coefficients to a prediction filter by the step-up recursion, in single precision.
     *
     * @param k the reflection coefficients
     * @param kOffset the index of the first
     * @param order their number
     * @param a receives the filter, {@code order + 1} floats
     * @param aOffset the index of its first float
     */
    public static void reflectionToLpc(float[] k, int kOffset, int order, float[] a, int aOffset) {
        Arrays.fill(a, aOffset + 1, aOffset + order + 1, 0.0f);
        a[aOffset] = 1.0f;
        for (var m = 0; m < order; m++) {
            var km = k[kOffset + m];
            if (m > 0) {
                var half = (m + 1) >>> 1;
                var steps = half <= 1 ? 1 : half;
                for (var i = 0; i < steps; i++) {
                    var low = aOffset + m - i;
                    var high = aOffset + i + 1;
                    var p = a[low];
                    var q = a[high];
                    a[high] = p * km + q;
                    a[low] = p + q * km;
                }
            }
            a[aOffset + m + 1] = km;
        }
    }

    /**
     * Computes the autocorrelation of a subframe from a smoothed power spectrum: the subframe is appended to a
     * 576-sample signal state (whose last 32 samples are lookahead the new block replaces), the newest
     * {@code 16 frameMs + 256} samples are windowed, their 576-point power spectrum is smoothed by a forward and a
     * backward first-order recursion across the bins, and its inverse transform scaled by {@code 1 / 576} gives the
     * lags.
     *
     * @param state the signal state, {@link #SUBFRAME_FFT} samples; updated
     * @param x the new block
     * @param xOffset the index of its first sample
     * @param length the block length
     * @param frameMs the frame duration, 10 or 20
     * @param last whether this is the last subframe of the packet (the window's lookahead then is cleared)
     * @param out receives the lags
     * @param outOffset the index of the first lag
     * @param count the number of lags
     * @throws IllegalStateException if this instance was created without the subframe transform
     */
    public void subframeAutocorrelation(float[] state, float[] x, int xOffset, int length, int frameMs, boolean last,
                                        float[] out, int outOffset, int count) {
        if (subframeFft == null) {
            throw new IllegalStateException("created without the subframe transform");
        }
        System.arraycopy(state, length - 32, state, 0, SUBFRAME_FFT - length);
        System.arraycopy(x, xOffset, state, SUBFRAME_FFT - length, length);
        var start = 320 - 16 * frameMs;
        Arrays.fill(block, 0, start, 0.0f);
        window(state, start, block, start, 16 * frameMs + 256, frameMs, !last, false);
        subframeFft.forwardOrdered(block, spectrum);
        var dc = spectrum[0] * spectrum[0];
        spectrum[0] = dc;
        spectrum[1] = spectrum[1] * spectrum[1];
        for (var k = 1; k < 288; k++) {
            var re = spectrum[2 * k];
            var im = spectrum[2 * k + 1];
            spectrum[2 * k + 1] = 0.0f;
            spectrum[2 * k] = re * re + im * im;
        }
        var y = dc;
        for (var k = 1; k < 288; k++) {
            var v = spectrum[2 * k];
            y = Tables.f32(SMOOTHING + 4 * k) * (y - v) + v;
            spectrum[2 * k] = y;
        }
        var v = spectrum[1];
        y = Tables.f32(SMOOTHING + 4 * 288) * (y - v) + v;
        spectrum[1] = y;
        for (var k = 287; k >= 1; k--) {
            v = spectrum[2 * k];
            y = Tables.f32(SMOOTHING + 4 * k) * (y - v) + v;
            spectrum[2 * k] = y;
        }
        spectrum[0] = Tables.f32(SMOOTHING) * (y - dc) + dc;
        subframeFft.backwardOrdered(spectrum, block);
        for (var i = 0; i < count; i++) {
            out[outOffset + i] = block[i] * 0x1.c71c72p-10f;
        }
    }

    /**
     * Computes the prediction filter of an autocorrelation after a first-order emphasis {@code 1 + c z^-1}: the lags
     * filtered by the symmetric taps {@code (c, 1 + c^2, c)}, then the Schur recursion in double precision with the
     * first lag raised by a factor 1.001, then the step-up.
     *
     * @param r the lags, {@code count + 1} of them (the last only feeds the filter)
     * @param rOffset the index of the first lag
     * @param c the emphasis coefficient
     * @param lpc receives the filter, {@code count} floats (order {@code count - 1})
     * @param lpcOffset the index of its first float
     * @param count the number of lags used, the order plus one, at most {@link #MAX_ORDER}{@code + 1}
     */
    public void emphasizedLpc(float[] r, int rOffset, float c, float[] lpc, int lpcOffset, int count) {
        emphasisMemory[0] = r[rOffset];
        emphasisMemory[1] = r[rOffset + 1];
        Filters.fir2(r, rOffset + 1, count, c, (c * c) + 1.0f, c, emphasisMemory, 0, emphasized, 0);
        var order = count - 1;
        for (var i = 0; i <= order; i++) {
            schurX[i] = emphasized[i];
        }
        schurX[0] = schurX[0] * 0x1.004189378p+0;
        schur(order);
        reflectionToLpc(reflection, 0, order, lpc, lpcOffset);
    }
}
