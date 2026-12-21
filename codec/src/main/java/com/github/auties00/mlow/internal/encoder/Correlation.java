/* Implements MLow per spec/encoder/excitation.md. */
package com.github.auties00.mlow.internal.encoder;

/**
 * The correlation of a signal with a symmetric kernel, as the excitation search runs it to filter its target and its
 * adaptive codebook back through the weighted synthesis filter.
 */
public final class Correlation {
    private Correlation() {
    }

    /**
     * Correlates a signal with a kernel of {@code 2 order - 1} taps centred on tap {@code order - 1}:
     * {@code out[n] = sum_j k[j] x[n - order + 1 + j]}, the sum over the taps that fall inside the signal, from the
     * first such tap up.
     *
     * @param k the kernel; tap {@code 2 order - 1} is read as well and must be zero
     * @param kOffset the index of the kernel's first tap
     * @param order the half length of the kernel
     * @param x the signal
     * @param xOffset the index of its first sample
     * @param out receives the correlation, {@code length} values
     * @param outOffset the index of the first value
     * @param length the signal length
     */
    public static void correlate(float[] k, int kOffset, int order, float[] x, int xOffset, float[] out,
                                 int outOffset, int length) {
        var n = 0;
        if (order >= 2) {
            var last = order - 1;
            var count = order;
            for (; n < last; n++) {
                var acc = 0.0f;
                var base = kOffset + last - n;
                for (var j = 0; j < count; j++) {
                    acc = k[base + j] * x[xOffset + j] + acc;
                }
                count++;
                out[outOffset + n] = acc;
            }
        }
        var taps = order << 1;
        var end = length - order;
        for (; n < end; n++) {
            var acc = 0.0f;
            if (order > 0) {
                var base = xOffset + n - order + 1;
                for (var j = 0; j < taps; j++) {
                    acc = k[kOffset + j] * x[base + j] + acc;
                }
            }
            out[outOffset + n] = acc;
        }
        for (; n < length; n++) {
            var count = taps - 1;
            var acc = 0.0f;
            if (taps >= 2) {
                var base = xOffset + n - order + 1;
                for (var j = 0; j < count; j++) {
                    acc = k[kOffset + j] * x[base + j] + acc;
                }
            }
            out[outOffset + n] = acc;
            taps = count;
        }
    }
}
