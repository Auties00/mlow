/* Ports libopus 1.6.1 (celt/mathops.h, celt/mathops.c, celt/float_cast.h), Copyright Xiph.Org Foundation, CSIRO and
   Jean-Marc Valin, BSD 3-Clause License. Through Smalt 1.0.0 (MathOps.java), copyright Smalt authors; MIT. Modified
   for mlow: celt_exp2 and celt_cos_norm through musl's exp and cos, as the module links them, without Smalt's fdlibm
   cosine (spec/decoder/celt.md). */
package com.github.auties00.mlow.internal.celt;

import com.github.auties00.mlow.internal.math.Musl;

/**
 * Provides the scalar math helpers of the float build of Opus.
 *
 * <p>Transcendental functions go through {@link StrictMath}, so every result, and therefore every
 * encoder decision derived from it, is identical on every JVM and CPU.
 *
 * @implNote This implementation follows the float ({@code !FIXED_POINT}, {@code !FLOAT_APPROX}) branch of the
 * reference.
 */
public final class MathOps {
    /**
     * The value of pi used by CELT ({@code PI}), a double, so {@code .5f * PI} is computed in double precision.
     */
    public static final double PI = 3.1415926535897931;

    /**
     * The scale between the nominal {@code [-1, 1]} sample range and CELT's internal 16-bit
     * scaled signal ({@code CELT_SIG_SCALE}).
     */
    public static final float CELT_SIG_SCALE = 32768.f;

    /**
     * A small constant preventing divisions by zero ({@code EPSILON}).
     */
    public static final float EPSILON = 1e-15f;

    /**
     * A very small constant ({@code VERY_SMALL}).
     */
    public static final float VERY_SMALL = 1e-30f;

    private MathOps() {
        throw new AssertionError();
    }

    /**
     * Rounds a float to the nearest integer, ties to even, as the SSE {@code cvtss2si}
     * instruction behind libopus's {@code float2int} does.
     *
     * <p>Values outside the {@code int} range and NaN return {@link Integer#MIN_VALUE}, the
     * integer indefinite value of the instruction.
     *
     * @param x the value
     * @return the rounded value
     */
    public static int float2int(float x) {
        var r = Math.rint(x);
        if (!(r >= -2147483648.0 && r < 2147483648.0)) {
            return Integer.MIN_VALUE;
        }
        return (int) r;
    }

    /**
     * Returns the larger of two floats with C macro semantics ({@code MAX16}, {@code MAX32}).
     *
     * <p>Unlike {@link Math#max(float, float)}, this returns {@code b} when the values compare
     * equal (so {@code max(0f, -0f)} is {@code -0f}) or when either is NaN, exactly as the
     * reference {@code ((a) > (b) ? (a) : (b))} does.
     *
     * @param a the first value
     * @param b the second value
     * @return {@code a > b ? a : b}
     */
    public static float max(float a, float b) {
        return a > b ? a : b;
    }

    /**
     * Returns the smaller of two floats with C macro semantics ({@code MIN16}, {@code MIN32}).
     *
     * @param a the first value
     * @param b the second value
     * @return {@code a < b ? a : b}
     */
    public static float min(float a, float b) {
        return a < b ? a : b;
    }

    /**
     * Converts a nominal {@code [-1, 1]} float sample to a clamped 16-bit sample
     * ({@code FLOAT2INT16}).
     *
     * @param x the sample
     * @return the 16-bit sample
     */
    public static short float2int16(float x) {
        x = x * CELT_SIG_SCALE;
        x = max(x, -32768);
        x = min(x, 32767);
        return (short) float2int(x);
    }

    /**
     * Returns the base-2 logarithm ({@code celt_log2}).
     *
     * @param x the argument, positive
     * @return {@code log2(x)} rounded to float
     */
    public static float celtLog2(float x) {
        return (float) (1.442695040888963387 * StrictMath.log(x));
    }

    /**
     * Returns two raised to a power ({@code celt_exp2}).
     *
     * @param x the exponent
     * @return {@code 2^x} rounded to float
     */
    public static float celtExp2(float x) {
        return (float) Musl.exp((double) x * 0.6931471805599453094);
    }

    /**
     * Returns the square root ({@code celt_sqrt}).
     *
     * @param x the argument
     * @return the square root rounded to float
     */
    public static float celtSqrt(float x) {
        return (float) Math.sqrt(x);
    }

    /**
     * Returns the reciprocal square root ({@code celt_rsqrt} and {@code celt_rsqrt_norm}).
     *
     * @param x the argument, positive
     * @return {@code 1 / sqrt(x)}
     */
    public static float celtRsqrt(float x) {
        return 1.f / celtSqrt(x);
    }

    /**
     * Approximates {@code atan(x) * 2 / pi} for {@code x} in {@code [-1, 1]} with an odd polynomial
     * ({@code celt_atan_norm}).
     *
     * @param x the tangent
     * @return the angle in quarter turns
     */
    public static float celtAtanNorm(float x) {
        var xSq = x * x;
        return 0.636619772367581f * (x + x * xSq * (-3.3331659436225891113281250000e-01f
                + xSq * (1.99627041816711425781250000000e-01f
                + xSq * (-1.3976582884788513183593750000e-01f
                + xSq * (9.79423448443412780761718750000e-02f
                + xSq * (-5.7773590087890625000000000000e-02f
                + xSq * (2.30401363223791122436523437500e-02f
                + xSq * -4.3554059229791164398193359375e-03f)))))));
    }

    /**
     * Approximates {@code atan2(y, x) * 2 / pi} for non-negative {@code x} and {@code y}
     * ({@code celt_atan2p_norm}).
     *
     * @param y the ordinate
     * @param x the abscissa
     * @return the angle in quarter turns, 0 to 1
     */
    public static float celtAtan2pNorm(float y, float x) {
        if (x * x + y * y < 1e-18f) {
            return 0;
        }
        if (y < x) {
            return celtAtanNorm(y / x);
        }
        return 1.f - celtAtanNorm(x / y);
    }

    /**
     * Returns the cosine of an angle normalized so that {@code 1} is a quarter turn
     * ({@code celt_cos_norm}).
     *
     * @param x the normalized angle
     * @return {@code cos(pi / 2 * x)}
     */
    public static float celtCosNorm(float x) {
        // The module multiplies in single precision by pi / 2 as a float, then takes musl's cosine.
        return (float) Musl.cos(x * 0x1.921fb6p+0f);
    }

    /**
     * Approximates {@code cos(pi / 2 * x)} with an even polynomial of degree 8 ({@code celt_cos_norm2}).
     *
     * @param x the normalized angle
     * @return the approximate cosine
     */
    public static float celtCosNorm2(float x) {
        x = (float) (x - 4 * Math.floor(.25 * (x + 1)));
        var outputSign = x > 1 ? -1 : 1;
        if (x > 1) {
            x -= 2;
        }
        var xNormSq = x * x;
        return outputSign * (9.999999403953552246093750000000e-01f + xNormSq * (-1.233698248863220214843750000000000f
                + xNormSq * (2.536507546901702880859375000000e-01f + xNormSq * (-2.08106283098459243774414062500e-02f
                + xNormSq * 8.581906440667808055877685546875e-04f))));
    }

    /**
     * Returns the reciprocal ({@code celt_rcp}).
     *
     * @param x the argument, nonzero
     * @return {@code 1 / x}
     */
    public static float celtRcp(float x) {
        return 1.f / x;
    }

    /**
     * Returns a fast approximation of {@code atan2(y, x)} ({@code fast_atan2f}).
     *
     * <p>Returns zero when both arguments are tiny.
     *
     * @param y the ordinate
     * @param x the abscissa
     * @return the approximate angle in radians
     */
    public static float fastAtan2f(float y, float x) {
        final var cA = 0.43157974f;
        final var cB = 0.67848403f;
        final var cC = 0.08595542f;
        final var cE = (float) PI / 2;
        var x2 = x * x;
        var y2 = y * y;
        if (x2 + y2 < 1e-18f) {
            return 0;
        }
        if (x2 < y2) {
            var den = (y2 + cB * x2) * (y2 + cC * x2);
            return -x * y * (y2 + cA * x2) / den + (y < 0 ? -cE : cE);
        } else {
            var den = (x2 + cB * y2) * (x2 + cC * y2);
            return x * y * (x2 + cA * y2) / den + (y < 0 ? -cE : cE) - (x * y < 0 ? -cE : cE);
        }
    }

    /**
     * Returns the largest absolute value of a run of samples ({@code celt_maxabs16}).
     *
     * @param x      the samples
     * @param offset the index of the first sample
     * @param len    the number of samples
     * @return the maximum absolute value, zero for an empty run
     */
    public static float celtMaxabs16(float[] x, int offset, int len) {
        return CeltKernels.INSTANCE.maxabs(x, offset, len);
    }

    /**
     * Returns {@code floor(sqrt(val))} computed exactly ({@code isqrt32}).
     *
     * @implNote This implementation truncates the correctly rounded double square root of the
     * unsigned argument, which is exact for every 32-bit value: when {@code val < k^2}, its root is
     * below {@code k - 2^-17}, while a double near {@code 2^16} rounds by at most {@code 2^-37}. It
     * replaces the reference's bit-by-bit loop, whose data-dependent branches the processor
     * mispredicts.
     *
     * @param val the unsigned argument, nonzero
     * @return the integer square root
     */
    public static int isqrt32(int val) {
        return (int) Math.sqrt(Integer.toUnsignedLong(val));
    }
}
