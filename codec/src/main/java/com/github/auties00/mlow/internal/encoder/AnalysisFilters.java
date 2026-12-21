/* Implements MLow per spec/encoder/lpc.md. */
package com.github.auties00.mlow.internal.encoder;

/**
 * The FIR analysis filters of the MLow encoder, {@code y[n] = sum c[k] x[n - k]}, in the three forms the module
 * selects through its function table: ten fixed taps, seventeen fixed taps with {@code c[0] = 1}, and a given number
 * of taps built tap by tap. The samples before the input's offset are the filter's history.
 */
public final class AnalysisFilters {
    /** The module's function-table element of {@link #fir10}. */
    public static final int KERNEL_FIR10 = 5644;
    /** The module's function-table element of {@link #fir}. */
    public static final int KERNEL_FIR = 5645;
    /** The module's function-table element of {@link #fir17}. */
    public static final int KERNEL_FIR17 = 5646;

    private AnalysisFilters() {
    }

    /**
     * Filters with ten taps, each output summed from {@code k = 0} up from zero.
     *
     * @param x the input; the nine samples before {@code xOffset} are the history
     * @param xOffset the index of the first input sample
     * @param length the number of samples
     * @param c the ten taps
     * @param cOffset the index of {@code c[0]}
     * @param y the output, not overlapping the input
     * @param yOffset the index of the first output sample
     */
    public static void fir10(float[] x, int xOffset, int length, float[] c, int cOffset, float[] y, int yOffset) {
        for (var n = 0; n < length; n++) {
            var acc = 0.0f;
            for (var k = 0; k < 10; k++) {
                acc = c[cOffset + k] * x[xOffset + n - k] + acc;
            }
            y[yOffset + n] = acc;
        }
    }

    /**
     * Filters with seventeen taps and {@code c[0] = 1}: each output starts from the sample and adds
     * {@code c[k] x[n - k]} from {@code k = 1} up; {@code c[0]} is not read.
     *
     * @param x the input; the sixteen samples before {@code xOffset} are the history
     * @param xOffset the index of the first input sample
     * @param length the number of samples
     * @param c the seventeen taps
     * @param cOffset the index of {@code c[0]}
     * @param y the output, not overlapping the input
     * @param yOffset the index of the first output sample
     */
    public static void fir17(float[] x, int xOffset, int length, float[] c, int cOffset, float[] y, int yOffset) {
        for (var n = 0; n < length; n++) {
            var acc = x[xOffset + n];
            for (var k = 1; k < 17; k++) {
                acc = c[cOffset + k] * x[xOffset + n - k] + acc;
            }
            y[yOffset + n] = acc;
        }
    }

    /**
     * Filters with a given number of taps, built tap by tap over the whole block: {@code c0 x[n]} (or, with
     * {@code c0 == 1}, {@code c1 x[n - 1] + x[n]}), then {@code c[k] x[n - k] + y[n]} for each further tap.
     *
     * @param x the input; the {@code taps - 1} samples before {@code xOffset} are the history
     * @param xOffset the index of the first input sample
     * @param length the number of samples
     * @param c the taps
     * @param cOffset the index of {@code c[0]}
     * @param taps the number of taps
     * @param y the output, not overlapping the input
     * @param yOffset the index of the first output sample
     */
    public static void fir(float[] x, int xOffset, int length, float[] c, int cOffset, int taps, float[] y,
                           int yOffset) {
        int first;
        var c0 = c[cOffset];
        if (c0 == 1.0f) {
            first = 2;
            if (length > 0) {
                var c1 = c[cOffset + 1];
                for (var n = 0; n < length; n++) {
                    y[yOffset + n] = c1 * x[xOffset + n - 1] + x[xOffset + n];
                }
            }
        } else {
            first = 1;
            for (var n = 0; n < length; n++) {
                y[yOffset + n] = c0 * x[xOffset + n];
            }
        }
        for (var k = first; k < taps; k++) {
            if (length > 0) {
                var ck = c[cOffset + k];
                for (var n = 0; n < length; n++) {
                    y[yOffset + n] = ck * x[xOffset + n - k] + y[yOffset + n];
                }
            }
        }
    }

    /**
     * Runs the filter a function-table element selects, as the module's indirect calls do.
     *
     * @param kernel {@link #KERNEL_FIR10}, {@link #KERNEL_FIR} or {@link #KERNEL_FIR17}
     * @param x the input, with its history before {@code xOffset}
     * @param xOffset the index of the first input sample
     * @param length the number of samples
     * @param c the taps
     * @param cOffset the index of {@code c[0]}
     * @param taps the number of taps (read by {@link #KERNEL_FIR} only)
     * @param y the output, not overlapping the input
     * @param yOffset the index of the first output sample
     */
    public static void run(int kernel, float[] x, int xOffset, int length, float[] c, int cOffset, int taps,
                           float[] y, int yOffset) {
        switch (kernel) {
            case KERNEL_FIR10 -> fir10(x, xOffset, length, c, cOffset, y, yOffset);
            case KERNEL_FIR17 -> fir17(x, xOffset, length, c, cOffset, y, yOffset);
            default -> fir(x, xOffset, length, c, cOffset, taps, y, yOffset);
        }
    }
}
