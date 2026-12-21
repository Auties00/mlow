/* Implements MLow per spec/math.md: the module's own rounding and conversion helpers. */
package com.github.auties00.mlow.internal.math;

/**
 * The rounding and conversion functions of the module, with the module's exact results: its {@code roundf}, its
 * {@code fmaxf}, its {@code lrintf} and its checked float-to-integer conversion.
 */
public final class Libm {
    /** {@code 0.5 - 2^-25}, the largest float below one half. */
    private static final float JUST_BELOW_HALF = 0x1.fffffep-2f;

    private Libm() {
    }

    /**
     * Rounds half away from zero, as the module's {@code roundf}: adds {@code copysign(0.5 - 2^-25, x)} in float
     * arithmetic, then truncates toward zero by clearing the fraction bits, keeping the sign of a zero.
     *
     * @param x the value
     * @return the rounded value
     */
    public static float roundf(float x) {
        var y = x + Math.copySign(JUST_BELOW_HALF, x);
        var bits = Float.floatToRawIntBits(y);
        var exponent = ((bits >>> 23) & 0xFF) - 127;
        if (exponent > 22) {
            return y;
        }
        return Float.intBitsToFloat(bits & (exponent < 0 ? 0x80000000 : -8388608 >> exponent));
    }

    /**
     * Returns the larger of two floats, the second when the first is NaN, as the module's {@code fmaxf}.
     *
     * @param a the first value
     * @param b the second value
     * @return the larger value
     */
    public static float fmaxf(float a, float b) {
        return a != a ? b : a < b ? b : a;
    }

    /**
     * Rounds to the nearest integer, ties to even, as the module's {@code lrintf}; out of the {@code int} range,
     * including NaN, the result is {@link Integer#MIN_VALUE}.
     *
     * @param x the value
     * @return the rounded integer
     */
    public static int lrintf(float x) {
        return truncate((float) Math.rint(x));
    }

    /**
     * Converts a float to an integer by truncation toward zero, as the module's checked conversions do: a value
     * whose magnitude is below {@code 2^31} is truncated, any other (NaN included) gives {@link Integer#MIN_VALUE}.
     *
     * @param x the value
     * @return the truncated integer
     */
    public static int truncate(float x) {
        return Math.abs(x) < 0x1p31f ? (int) x : Integer.MIN_VALUE;
    }

    /**
     * Converts a double to an integer as {@link #truncate(float)} does.
     *
     * @param x the value
     * @return the truncated integer
     */
    public static int truncate(double x) {
        return Math.abs(x) < 0x1p31 ? (int) x : Integer.MIN_VALUE;
    }
}
