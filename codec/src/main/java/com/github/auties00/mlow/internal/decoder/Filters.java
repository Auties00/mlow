/* Implements MLow per spec/decoder/synthesis.md and spec/decoder/highband.md (the order-4 synthesis). */
package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;

/**
 * The small signal kernels of the MLow decoder, each with the module's order of operations: the order-16 synthesis
 * filter, a first-order FIR and IIR filter, the noise generator and the conversion to 16-bit samples.
 */
public final class Filters {
    private static final int HALF_SAMPLE = TableRoles.HALF_SAMPLE;

    private Filters() {
    }

    /**
     * Runs the order-16 all-pole synthesis filter {@code y[n] = x[n] - sum a[k] y[n - k]}, summed from {@code k = 16}
     * down to {@code k = 1}.
     *
     * @param x the excitation
     * @param xOffset the index of its first sample
     * @param length the number of samples
     * @param a the filter, seventeen floats from {@code a[0] = 1}
     * @param aOffset the index of {@code a[0]}
     * @param y the output; the sixteen samples before {@code yOffset} are the filter's memory
     * @param yOffset the index of the first output sample
     */
    public static void synthesis16(float[] x, int xOffset, int length, float[] a, int aOffset, float[] y,
                                   int yOffset) {
        for (var n = 0; n < length; n++) {
            var acc = x[xOffset + n];
            var base = yOffset + n - 16;
            for (var j = 0; j < 16; j++) {
                acc = acc - a[aOffset + 16 - j] * y[base + j];
            }
            y[yOffset + n] = acc;
        }
    }

    /**
     * Runs the order-4 all-pole synthesis filter {@code y[n] = x[n] - sum a[k] y[n - k]} two samples at a time, the
     * second sample from the first's expansion: {@code y[n + 1] = (a1^2 - a2) y[n - 1] + (a1 a2 - a3) y[n - 2] +
     * (a1 a3 - a4) y[n - 3] + a1 a4 y[n - 4] + (x[n + 1] - a1 x[n])}; an odd last sample is summed from
     * {@code k = 4} down to {@code k = 1}.
     *
     * @param x the excitation
     * @param xOffset the index of its first sample
     * @param length the number of samples
     * @param a the filter, five floats from {@code a[0] = 1}
     * @param aOffset the index of {@code a[0]}
     * @param y the output, which may be {@code x} at the same offset; the four samples before {@code yOffset} are the
     *          filter's memory
     * @param yOffset the index of the first output sample
     */
    static void synthesis4(float[] x, int xOffset, int length, float[] a, int aOffset, float[] y, int yOffset) {
        var n = 0;
        if (length >= 2) {
            var a1 = a[aOffset + 1];
            var a2 = a[aOffset + 2];
            var a3 = a[aOffset + 3];
            var a4 = a[aOffset + 4];
            var c4 = a1 * a4;
            var y2 = y[yOffset - 2];
            var y1 = y[yOffset - 1];
            var c1 = -(a2 - (a1 * a1));
            var c2 = -(a3 - (a1 * a2));
            var c3 = -(a4 - (a1 * a3));
            for (; n < length - 1; n += 2) {
                var x1 = x[xOffset + n + 1];
                var x0 = x[xOffset + n];
                var y4 = y[yOffset + n - 4];
                var y3 = y[yOffset + n - 3];
                var first = (((x0 - (a4 * y4)) - (a3 * y3)) - (a2 * y2)) - (a1 * y1);
                y[yOffset + n] = first;
                y1 = (c1 * y1) + ((c2 * y2) + ((c3 * y3) + ((c4 * y4) + (x1 - (a1 * x0)))));
                y[yOffset + n + 1] = y1;
                y2 = first;
            }
        }
        for (; n < length; n++) {
            var acc = x[xOffset + n];
            for (var k = 0; k < 4; k++) {
                acc = acc - a[aOffset + 4 - k] * y[yOffset + n - 4 + k];
            }
            y[yOffset + n] = acc;
        }
    }

    /**
     * Fills a buffer with the decoder's uniform noise: SILK's linear congruential generator
     * {@code s = 196314165 s + 907633515}, scaled by {@code 0x1.bd4d5ep-31}. In blocks of four, one step yields four
     * values: the state and the state shifted left by 8, 16 and 24 bits.
     *
     * @param out receives the noise
     * @param offset the index of the first value
     * @param length the number of values
     * @param seed the generator state, one entry; updated
     */
    static void noise(float[] out, int offset, int length, int[] seed) {
        var n = 0;
        if (length >= 4) {
            var s = seed[0];
            var limit = length - 3;
            do {
                s = s * 196314165 + 907633515;
                out[offset + n] = s * 0x1.bd4d5ep-31f;
                out[offset + n + 1] = (s << 8) * 0x1.bd4d5ep-31f;
                out[offset + n + 2] = (s << 16) * 0x1.bd4d5ep-31f;
                out[offset + n + 3] = (s << 24) * 0x1.bd4d5ep-31f;
                n += 4;
            } while (n < limit);
            seed[0] = s;
        }
        if (length > n) {
            var s = seed[0];
            for (; n < length; n++) {
                s = s * 196314165 + 907633515;
                out[offset + n] = s * 0x1.bd4d5ep-31f;
            }
            seed[0] = s;
        }
    }

    /**
     * Runs a first-order FIR filter {@code y[n] = c0 x[n] + c1 x[n - 1]} with one sample of memory; with
     * {@code c0 == 1} the first term is the sample itself.
     *
     * @param x the input
     * @param xOffset the index of its first sample
     * @param length the number of samples
     * @param c0 the current-sample coefficient
     * @param c1 the previous-sample coefficient
     * @param memory the previous block's last sample, one entry; updated
     * @param memoryOffset the index of the memory entry
     * @param y the output; not overlapping the input
     * @param yOffset the index of the first output sample
     */
    public static void fir1(float[] x, int xOffset, int length, float c0, float c1, float[] memory, int memoryOffset,
                     float[] y, int yOffset) {
        if (length <= 0) {
            // The module reads the sample before the block here; no caller passes an empty block.
            return;
        }
        if (c0 == 1.0f) {
            for (var n = 0; n < length - 1; n++) {
                y[yOffset + 1 + n] = c1 * x[xOffset + n] + x[xOffset + n + 1];
            }
        } else {
            for (var n = 0; n < length; n++) {
                y[yOffset + n] = c0 * x[xOffset + n];
            }
            for (var n = 0; n < length - 1; n++) {
                y[yOffset + 1 + n] = c1 * x[xOffset + n] + y[yOffset + 1 + n];
            }
        }
        var first = x[xOffset];
        y[yOffset] = c0 * first + c1 * memory[memoryOffset];
        memory[memoryOffset] = x[xOffset + length - 1];
    }

    /**
     * Runs a first-order IIR filter {@code y[n] = x[n] - c1 y[n - 1]} with one sample of memory, in blocks of five
     * with the module's expansion of the recursion.
     *
     * @param x the input
     * @param xOffset the index of its first sample
     * @param length the number of samples
     * @param c1 the feedback coefficient
     * @param memory the previous output, one entry; updated
     * @param memoryOffset the index of the memory entry
     * @param y the output; may be {@code x} at the same offset
     * @param yOffset the index of the first output sample
     */
    public static void iir1(float[] x, int xOffset, int length, float c1, float[] memory, int memoryOffset, float[] y,
                     int yOffset) {
        var k1 = -c1;
        var state = memory[memoryOffset];
        var n = 0;
        if (length > 4) {
            var k2 = c1 * c1;
            var k3 = k2 * k1;
            var k4 = k3 * k1;
            var k5 = k4 * k1;
            var limit = length - 4;
            do {
                var x0 = x[xOffset + n];
                var x1 = x[xOffset + n + 1];
                var x2 = x[xOffset + n + 2];
                var x3 = x[xOffset + n + 3];
                var x4 = x[xOffset + n + 4];
                y[yOffset + n] = k1 * state + x0;
                y[yOffset + n + 1] = k2 * state + (x1 + k1 * x0);
                y[yOffset + n + 2] = k3 * state + (k2 * x0 + (x2 + k1 * x1));
                y[yOffset + n + 3] = k4 * state + (k3 * x0 + (k2 * x1 + (x3 + k1 * x2)));
                state = k5 * state + (k4 * x0 + (k3 * x1 + (k2 * x2 + (x4 + k1 * x3))));
                y[yOffset + n + 4] = state;
                n += 5;
            } while (n < limit);
        }
        for (; n < length; n++) {
            state = state * k1 + x[xOffset + n];
            y[yOffset + n] = state;
        }
        memory[memoryOffset] = state;
    }

    /**
     * Runs a three-tap FIR filter {@code y[n] = c0 x[n] + c1 x[n - 1] + c2 x[n - 2]} with two samples of memory; with
     * {@code c0 == 1} the first term is the sample itself. The input must hold at least three samples.
     *
     * @param x the input
     * @param xOffset the index of its first sample
     * @param length the number of samples, at least 3
     * @param c0 the current-sample coefficient
     * @param c1 the previous-sample coefficient
     * @param c2 the coefficient of the sample before
     * @param memory the previous block's last sample, then the one before; updated
     * @param memoryOffset the index of the first memory entry
     * @param y the output, not overlapping the input
     * @param yOffset the index of the first output sample
     */
    public static void fir2(float[] x, int xOffset, int length, float c0, float c1, float c2, float[] memory,
                     int memoryOffset, float[] y, int yOffset) {
        if (c0 == 1.0f) {
            for (var n = 0; n < length - 1; n++) {
                y[yOffset + 1 + n] = c1 * x[xOffset + n] + x[xOffset + n + 1];
            }
        } else {
            for (var n = 0; n < length; n++) {
                y[yOffset + n] = c0 * x[xOffset + n];
            }
            for (var n = 0; n < length - 1; n++) {
                y[yOffset + 1 + n] = c1 * x[xOffset + n] + y[yOffset + 1 + n];
            }
        }
        for (var n = 0; n < length - 2; n++) {
            y[yOffset + 2 + n] = c2 * x[xOffset + n] + y[yOffset + 2 + n];
        }
        var m0 = memory[memoryOffset];
        var m1 = memory[memoryOffset + 1];
        y[yOffset] = c2 * m1 + (c0 * x[xOffset] + c1 * m0);
        y[yOffset + 1] = c2 * m0 + y[yOffset + 1];
        memory[memoryOffset] = x[xOffset + length - 1];
        memory[memoryOffset + 1] = x[xOffset + length - 2];
    }

    /**
     * Runs a second-order all-pole filter {@code y[n] = x[n] - a1 y[n - 1] - a2 y[n - 2]} with two samples of
     * memory, in blocks of four with the module's expansion of the recursion.
     *
     * @param x the input
     * @param xOffset the index of its first sample
     * @param length the number of samples
     * @param a1 the first feedback coefficient
     * @param a2 the second feedback coefficient
     * @param memory the last output, then the one before; updated
     * @param memoryOffset the index of the first memory entry
     * @param y the output; may be {@code x} at the same offset
     * @param yOffset the index of the first output sample
     */
    public static void iir2(float[] x, int xOffset, int length, float a1, float a2, float[] memory, int memoryOffset,
                     float[] y, int yOffset) {
        var l8 = -a1;
        var l12 = -a2;
        var l7 = memory[memoryOffset];
        var l9 = memory[memoryOffset + 1];
        float l5;
        float l6;
        var n = 0;
        if (length <= 3) {
            l6 = l9;
            l5 = l7;
        } else {
            var l10 = a1 * a1;
            var l11 = l10 * l8;
            var l13 = l11 + ((a1 + a1) * a2);
            var l15 = l13 * l12;
            var l16 = ((a2 * a2) - (l11 * a1)) + ((l10 * -3.0f) * a2);
            var l17 = a1 * a2;
            l10 = l10 - a2;
            var l18 = l10 * l12;
            l6 = 0.0f;
            l5 = 0.0f;
            var limit = length - 3;
            do {
                var x0 = x[xOffset + n];
                var x1 = x[xOffset + n + 1];
                var x2 = x[xOffset + n + 2];
                var x3 = x[xOffset + n + 3];
                l6 = (l18 * l9) + ((l13 * l7) + ((l10 * x0) + ((l8 * x1) + x2)));
                l5 = (l15 * l9) + ((l16 * l7) + ((l13 * x0) + ((l10 * x1) + ((l8 * x2) + x3))));
                y[yOffset + n] = (l12 * l9) + (x0 + (l8 * l7));
                y[yOffset + n + 1] = (l17 * l9) + ((l10 * l7) + (x1 + (l8 * x0)));
                y[yOffset + n + 2] = l6;
                y[yOffset + n + 3] = l5;
                l7 = l5;
                l9 = l6;
                n += 4;
            } while (n < limit);
        }
        if (length <= n) {
            l7 = l6;
        } else {
            for (; n < length; n++) {
                l7 = l5;
                l5 = (l12 * l6) + ((l8 * l7) + x[xOffset + n]);
                y[yOffset + n] = l5;
                l6 = l7;
            }
        }
        memory[memoryOffset] = l5;
        memory[memoryOffset + 1] = l7;
    }

    /**
     * Computes a smoothed magnitude envelope: in blocks of four samples, {@code e = l^2 e + (1 - l^2) p} where
     * {@code p} is the power of each pair of samples and {@code l} the leak, each pair taking the square root.
     *
     * @param x the input
     * @param xOffset the index of its first sample
     * @param length the number of samples, a multiple of four
     * @param leak the leak {@code l}
     * @param state the last magnitude of the previous block; replaced by the block's last magnitude
     * @param stateOffset the index of the state entry
     * @param out receives the envelope
     */
    static void magnitudes(float[] x, int xOffset, int length, float leak, float[] state, int stateOffset,
                           float[] out) {
        if (length >= 4) {
            var l6 = leak * leak;
            var l8 = 1.0f - l6;
            var l10 = l6 * l8;
            var l11 = l6 * l6;
            var p = state[stateOffset] + 0x1.5798eep-27f;
            p = p * p;
            for (var i = 0; i < length - 3; i += 4) {
                var x0 = x[xOffset + i];
                var x1 = x[xOffset + i + 1];
                var x2 = x[xOffset + i + 2];
                var x3 = x[xOffset + i + 3];
                var pair = x0 * x0 + x1 * x1;
                var a = (float) Math.sqrt((l8 * pair) + (l6 * p));
                out[i + 1] = a;
                out[i] = a;
                p = (l11 * p) + ((l8 * (x2 * x2 + x3 * x3)) + (l10 * pair));
                var b = (float) Math.sqrt(p);
                out[i + 3] = b;
                out[i + 2] = b;
            }
        }
        state[stateOffset] = out[length - 1];
    }

    /**
     * Interpolates a signal at half-sample positions with the symmetric 16-tap interpolator:
     * {@code y[n] = sum h[k] (x[n + k] + x[n + 15 - k])} over {@code k} in {@code [0, 8)}, written in order, so that
     * {@code y} may overlap {@code x} ahead of it.
     *
     * @param x the input array
     * @param xOffset the index of the first tap's sample
     * @param y the output array
     * @param yOffset the index of the first output sample
     * @param length the number of output samples
     */
    public static void halfSample(float[] x, int xOffset, float[] y, int yOffset, int length) {
        for (var n = 0; n < length; n++) {
            var acc = 0.0f;
            for (var k = 0; k < 8; k++) {
                acc = (x[xOffset + n + k] + x[xOffset + n + 15 - k]) * Tables.f32(HALF_SAMPLE + 4 * k) + acc;
            }
            y[yOffset + n] = acc;
        }
    }

    /**
     * Converts floats in {@code [-1, 1]} to 16-bit samples: {@code x * 32767}, clamped to {@code [-32767, 32767]},
     * truncated toward zero.
     *
     * @param x the floats
     * @param xOffset the index of the first float
     * @param out the samples
     * @param outOffset the index of the first sample
     * @param length the number of samples
     */
    static void toShorts(float[] x, int xOffset, short[] out, int outOffset, int length) {
        for (var n = 0; n < length; n++) {
            var v = x[xOffset + n] * 0x1.fffcp+14f;
            v = v < 0x1.fffcp+14f ? v : 0x1.fffcp+14f;
            v = v > -0x1.fffcp+14f ? v : -0x1.fffcp+14f;
            out[outOffset + n] = (short) (Math.abs(v) < 0x1p31f ? (int) v : Integer.MIN_VALUE);
        }
    }
}
