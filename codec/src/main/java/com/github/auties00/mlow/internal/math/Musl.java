/* Ports musl 1.2.6 (src/math/exp.c, exp_data.c, expf.c, exp2f_data.c, logf.c, logf_data.c, log2f.c, log2f_data.c,
   powf.c, powf_data.c, log10f.c, cos.c, __cos.c, __sin.c, __rem_pio2.c, sinf.c, cosf.c, __sindf.c, __cosdf.c,
   __rem_pio2f.c, tanhf.c, expm1f.c), as linked into the WhatsApp Web voip module (read from its code; exp's table
   read from its static data). Copyright 2005-2020 Rich Felker et al.; MIT. exp, expf, logf, log2f, powf and their
   data: Copyright 2017-2018 Arm Limited; MIT. log10f, expm1f, __cos, __sin, __rem_pio2, sinf, cosf, __sindf,
   __cosdf, __rem_pio2f, tanhf: Copyright 1993 Sun Microsystems, Inc. (FreeBSD msun), freely granted with this
   notice. Modified for mlow. */
package com.github.auties00.mlow.internal.math;

import com.github.auties00.mlow.internal.tables.Tables;

/**
 * The transcendental functions of musl's libm that the codec calls, with musl's exact results: {@code expf},
 * {@code logf}, {@code log2f} and {@code powf} (Arm's optimized routines, evaluated in double precision from small
 * tables), {@code log10f} (the fdlibm algorithm in single precision), {@code sinf} and {@code cosf} (FreeBSD's
 * kernels in double precision), {@code tanhf} and {@code expm1f} (single precision), and the double-precision
 * {@code exp} (Arm's optimized routine with its 128-entry table) and {@code cos}.
 *
 * <p>Each function is the round-to-nearest build of musl without the toint intrinsics, which is the build the module
 * links; special values (zeros, infinities, NaN, negative arguments) give musl's results.
 */
public final class Musl {
    /** {@code 2^(i/32)} as bits, minus {@code i << 47}, for {@code i} in {@code [0, 32)}. */
    private static final long[] EXP2F_TABLE = {
            0x3ff0000000000000L, 0x3fefd9b0d3158574L, 0x3fefb5586cf9890fL, 0x3fef9301d0125b51L,
            0x3fef72b83c7d517bL, 0x3fef54873168b9aaL, 0x3fef387a6e756238L, 0x3fef1e9df51fdee1L,
            0x3fef06fe0a31b715L, 0x3feef1a7373aa9cbL, 0x3feedea64c123422L, 0x3feece086061892dL,
            0x3feebfdad5362a27L, 0x3feeb42b569d4f82L, 0x3feeab07dd485429L, 0x3feea47eb03a5585L,
            0x3feea09e667f3bcdL, 0x3fee9f75e8ec5f74L, 0x3feea11473eb0187L, 0x3feea589994cce13L,
            0x3feeace5422aa0dbL, 0x3feeb737b0cdc5e5L, 0x3feec49182a3f090L, 0x3feed503b23e255dL,
            0x3feee89f995ad3adL, 0x3feeff76f2fb5e47L, 0x3fef199bdd85529cL, 0x3fef3720dcef9069L,
            0x3fef5818dcfba487L, 0x3fef7c97337b9b5fL, 0x3fefa4afa2a490daL, 0x3fefd0765b6e4540L,
    };
    private static final double EXP2F_SHIFT_SCALED = 0x1.8p+52 / 32;
    private static final double EXP2F_C0 = 0x1.c6af84b912394p-5;
    private static final double EXP2F_C1 = 0x1.ebfce50fac4f3p-3;
    private static final double EXP2F_C2 = 0x1.62e42ff0c52d6p-1;
    private static final double EXP2F_SHIFT = 0x1.8p+52;
    private static final double EXPF_INV_LN2_N = 0x1.71547652b82fep+0 * 32;
    private static final double EXPF_C0 = 0x1.c6af84b912394p-5 / 32 / 32 / 32;
    private static final double EXPF_C1 = 0x1.ebfce50fac4f3p-3 / 32 / 32;
    private static final double EXPF_C2 = 0x1.62e42ff0c52d6p-1 / 32;

    /** {@code 1/c} for the sixteen subintervals of {@code [0x3f330000, 2 * 0x3f330000]}; shared by the logarithms. */
    private static final double[] LOG_INVC = {
            0x1.661ec79f8f3bep+0, 0x1.571ed4aaf883dp+0, 0x1.49539f0f010bp+0, 0x1.3c995b0b80385p+0,
            0x1.30d190c8864a5p+0, 0x1.25e227b0b8eap+0, 0x1.1bb4a4a1a343fp+0, 0x1.12358f08ae5bap+0,
            0x1.0953f419900a7p+0, 0x1p+0, 0x1.e608cfd9a47acp-1, 0x1.ca4b31f026aap-1,
            0x1.b2036576afce6p-1, 0x1.9c2d163a1aa2dp-1, 0x1.886e6037841edp-1, 0x1.767dcf5534862p-1,
    };
    /** {@code log(c)} for {@code logf}. */
    private static final double[] LOGF_LOGC = {
            -0x1.57bf7808caadep-2, -0x1.2bef0a7c06ddbp-2, -0x1.01eae7f513a67p-2, -0x1.b31d8a68224e9p-3,
            -0x1.6574f0ac07758p-3, -0x1.1aa2bc79c81p-3, -0x1.a4e76ce8c0e5ep-4, -0x1.1973c5a611cccp-4,
            -0x1.252f438e10c1ep-5, 0x0p+0, 0x1.aa5aa5df25984p-5, 0x1.c5e53aa362eb4p-4,
            0x1.526e57720db08p-3, 0x1.bc2860d22477p-3, 0x1.1058bc8a07ee1p-2, 0x1.4043057b6ee09p-2,
    };
    private static final double LOGF_LN2 = 0x1.62e42fefa39efp-1;
    private static final double LOGF_A0 = -0x1.00ea348b88334p-2;
    private static final double LOGF_A1 = 0x1.5575b0be00b6ap-2;
    private static final double LOGF_A2 = -0x1.ffffef20a4123p-2;
    /** {@code log2(c)} for {@code log2f} and {@code powf}. */
    private static final double[] LOG2F_LOGC = {
            -0x1.efec65b963019p-2, -0x1.b0b6832d4fca4p-2, -0x1.7418b0a1fb77bp-2, -0x1.39de91a6dcf7bp-2,
            -0x1.01d9bf3f2b631p-2, -0x1.97c1d1b3b7afp-3, -0x1.2f9e393af3c9fp-3, -0x1.960cbbf788d5cp-4,
            -0x1.a6f9db6475fcep-5, 0x0p+0, 0x1.338ca9f24f53dp-4, 0x1.476a9543891bap-3,
            0x1.e840b4ac4e4d2p-3, 0x1.40645f0c6651cp-2, 0x1.88e9c2c1b9ff8p-2, 0x1.ce0a44eb17bccp-2,
    };
    private static final double LOG2F_A0 = -0x1.712b6f70a7e4dp-2;
    private static final double LOG2F_A1 = 0x1.ecabf496832ep-2;
    private static final double LOG2F_A2 = -0x1.715479ffae3dep-1;
    private static final double LOG2F_A3 = 0x1.715475f35c8b8p0;
    private static final double POWF_A0 = 0x1.27616c9496e0bp-2;
    private static final double POWF_A1 = -0x1.71969a075c67ap-2;
    private static final double POWF_A2 = 0x1.ec70a6ca7baddp-2;
    private static final double POWF_A3 = -0x1.7154748bef6c8p-1;
    private static final double POWF_A4 = 0x1.71547652ab82bp0;
    private static final int POWF_SIGN_BIAS = 1 << 16;

    private static final int OFF = 0x3f330000;

    private static final float LOG10_IVLN10HI = 0x1.bccp-2f;
    private static final float LOG10_IVLN10LO = -0x1.09d5b2p-15f;
    private static final float LOG10_2HI = 0x1.3441p-2f;
    private static final float LOG10_2LO = 0x1.a84fb6p-21f;
    private static final float LG1 = 0x1.555554p-1f;
    private static final float LG2 = 0x1.999c26p-2f;
    private static final float LG3 = 0x1.23d3dcp-2f;
    private static final float LG4 = 0x1.f13c4cp-3f;

    private Musl() {
    }

    /** {@code N / ln 2} with {@code N = 128}. */
    private static final double EXP_INV_LN2_N = Double.longBitsToDouble(0x40671547652b82feL);
    /** {@code 0x1.8p52}, the rounding shift. */
    private static final double EXP_SHIFT = Double.longBitsToDouble(0x4338000000000000L);
    /** The high part of {@code -ln 2 / N}. */
    private static final double EXP_NEG_LN2_HI_N = Double.longBitsToDouble(0xbf762e42fefa0000L);
    /** The low part of {@code -ln 2 / N}. */
    private static final double EXP_NEG_LN2_LO_N = Double.longBitsToDouble(0xbd0cf79abc9e3b3aL);
    /** The polynomial and table of {@code exp}, at their address in the module's static data. */
    private static final int EXP_DATA = Tables.rodata(1092160);

    private static final double PIO2_1 = 0x1.921fb544p+0;
    private static final double PIO2_1T = 0x1.0b4611a626331p-34;
    private static final double PIO2_2 = 0x1.0b4611a6p-34;
    private static final double PIO2_2T = 0x1.3198a2e037073p-69;
    private static final double PIO2_3 = 0x1.3198a2ep-69;
    private static final double PIO2_3T = 0x1.b839a252049c1p-104;
    private static final double INV_PIO2 = 0x1.45f306dc9c883p-1;
    private static final double PIO4 = 0x1.921fb54442d18p-1;

    /**
     * Returns the cosine in double precision, as musl's {@code cos} computes it: FreeBSD's kernels {@code __cos} and
     * {@code __sin} after {@code __rem_pio2}'s reductions for arguments of magnitude up to {@code 5 pi / 4}; larger
     * arguments, which no caller passes (the codec's are at most {@code pi / 2}), go through the medium reduction
     * without musl's extra cases near {@code 3 pi / 2} and {@code 2 pi}, or give {@link StrictMath#cos(double)}.
     *
     * @param x the angle in radians
     * @return the cosine
     */
    public static double cos(double x) {
        var bits = Double.doubleToRawLongBits(x);
        var ix = (int) (bits >>> 32) & 0x7fffffff;
        if (ix <= 0x3fe921fb) {
            return ix < 0x3e46a09e ? 1.0 : kernelCos(x, 0.0);
        }
        if (ix >= 0x7ff00000) {
            return x - x;
        }
        double y0;
        double y1;
        int n;
        var medium = false;
        if (ix <= 0x400f6a7a) {
            if ((ix & 0xfffff) == 0x921fb) {
                medium = true;
                n = 0;
                y0 = 0;
                y1 = 0;
            } else if (ix <= 0x4002d97c) {
                var sign = bits >= 0 ? 1.0 : -1.0;
                var z = x + -sign * PIO2_1;
                y0 = z + -sign * PIO2_1T;
                y1 = (z - y0) + -sign * PIO2_1T;
                n = bits >= 0 ? 1 : -1;
            } else {
                var sign = bits >= 0 ? 1.0 : -1.0;
                var z = x + -sign * 2 * PIO2_1;
                y0 = z + -sign * 2 * PIO2_1T;
                y1 = (z - y0) + -sign * 2 * PIO2_1T;
                n = bits >= 0 ? 2 : -2;
            }
        } else if (ix <= 0x413921fb) {
            medium = true;
            n = 0;
            y0 = 0;
            y1 = 0;
        } else {
            return StrictMath.cos(x);
        }
        if (medium) {
            var fn = ((x * INV_PIO2) + 0x1.8p+52) + -0x1.8p+52;
            var r = x + (fn * -PIO2_1);
            var w = fn * PIO2_1T;
            var low = (r - w) < -PIO4;
            n = Math.abs(fn) < 0x1p+31 ? (int) fn : Integer.MIN_VALUE;
            if (low) {
                n = n - 1;
                fn = fn + -1.0;
                w = fn * PIO2_1T;
                r = x + (fn * -PIO2_1);
            } else if ((r - w) > PIO4) {
                n = n + 1;
                fn = fn + 1.0;
                w = fn * PIO2_1T;
                r = x + (fn * -PIO2_1);
            }
            y0 = r - w;
            var ex = ix >>> 20;
            if (ex - ((int) (Double.doubleToRawLongBits(y0) >>> 52) & 0x7ff) >= 17) {
                var t = r;
                var p = fn * PIO2_2;
                r = t - p;
                w = (fn * PIO2_2T) - ((t - r) - p);
                y0 = r - w;
                if (ex - ((int) (Double.doubleToRawLongBits(y0) >>> 52) & 0x7ff) >= 50) {
                    t = r;
                    p = fn * PIO2_3;
                    r = t - p;
                    w = (fn * PIO2_3T) - ((t - r) - p);
                    y0 = r - w;
                }
            }
            y1 = (r - y0) - w;
        }
        return switch (n & 3) {
            case 0 -> kernelCos(y0, y1);
            case 1 -> -kernelSin(y0, y1);
            case 2 -> -kernelCos(y0, y1);
            default -> kernelSin(y0, y1);
        };
    }

    private static final double S1_PIO2 = 0x1.921fb54442d18p+0;
    private static final double S2_PIO2 = 0x1.921fb54442d18p+1;
    private static final double S3_PIO2 = 0x1.2d97c7f3321d2p+2;
    private static final double S4_PIO2 = 0x1.921fb54442d18p+2;

    /**
     * Returns the sine in single precision, as musl's {@code sinf} computes it: FreeBSD's kernels {@code __sindf} and
     * {@code __cosdf} in double precision after a reduction by multiples of {@code pi / 2}. Arguments of magnitude
     * {@code 2^28 pi / 2} and more, which no caller passes (the codec's are below {@code 2 pi}), give
     * {@link StrictMath#sin(double)} rounded to float instead of musl's large reduction.
     *
     * @param x the angle in radians
     * @return the sine
     */
    public static float sinf(float x) {
        var bits = Float.floatToRawIntBits(x);
        var ix = bits & 0x7fffffff;
        var negative = bits < 0;
        if (ix <= 0x3f490fda) {
            return ix < 0x39800000 ? x : sindf(x);
        }
        if (ix <= 0x407b53d1) {
            if (ix <= 0x4016cbe3) {
                return negative ? -cosdf((double) x + S1_PIO2) : cosdf((double) x + -S1_PIO2);
            }
            return sindf(-((negative ? S2_PIO2 : -S2_PIO2) + (double) x));
        }
        if (ix <= 0x40e231d5) {
            if (ix <= 0x40afeddf) {
                return negative ? cosdf((double) x + S3_PIO2) : -cosdf((double) x + -S3_PIO2);
            }
            return sindf((negative ? S4_PIO2 : -S4_PIO2) + (double) x);
        }
        if (ix >= 0x7f800000) {
            return x - x;
        }
        if (ix > 0x4dc90fda) {
            return (float) StrictMath.sin(x);
        }
        var fn = quadrantPio2f(x);
        var n = (int) fn;
        var y = remainderPio2f(x, fn);
        return switch (n & 3) {
            case 0 -> sindf(y);
            case 1 -> cosdf(y);
            case 2 -> sindf(-y);
            default -> -cosdf(y);
        };
    }

    /**
     * Returns the cosine in single precision, as musl's {@code cosf} computes it (see {@link #sinf(float)}).
     *
     * @param x the angle in radians
     * @return the cosine
     */
    public static float cosf(float x) {
        var bits = Float.floatToRawIntBits(x);
        var ix = bits & 0x7fffffff;
        var negative = bits < 0;
        if (ix <= 0x3f490fda) {
            return ix < 0x39800000 ? 1.0f : cosdf(x);
        }
        if (ix <= 0x407b53d1) {
            if (ix >= 0x4016cbe4) {
                return -cosdf((negative ? S2_PIO2 : -S2_PIO2) + (double) x);
            }
            return negative ? sindf((double) x + S1_PIO2) : sindf(S1_PIO2 - (double) x);
        }
        if (ix <= 0x40e231d5) {
            if (ix >= 0x40afede0) {
                return cosdf((negative ? S4_PIO2 : -S4_PIO2) + (double) x);
            }
            return negative ? sindf(-S3_PIO2 - (double) x) : sindf((double) x + -S3_PIO2);
        }
        if (ix >= 0x7f800000) {
            return x - x;
        }
        if (ix > 0x4dc90fda) {
            return (float) StrictMath.cos(x);
        }
        var fn = quadrantPio2f(x);
        var n = (int) fn;
        var y = remainderPio2f(x, fn);
        return switch (n & 3) {
            case 0 -> cosdf(y);
            case 1 -> sindf(-y);
            case 2 -> -cosdf(y);
            default -> sindf(y);
        };
    }

    /** musl's {@code __sindf}. */
    private static float sindf(double x) {
        var z = x * x;
        var s = z * x;
        return (float) (((s * (z * z)) * ((z * 0x1.6cd878c3b46a7p-19) + -0x1.a00f9e2cae774p-13))
                + ((s * ((z * 0x1.11110896efbb2p-7) + -0x1.5555554cbac77p-3)) + x));
    }

    /** musl's {@code __cosdf}. */
    private static float cosdf(double x) {
        var z = x * x;
        var w = z * z;
        return (float) (((z * w) * ((z * 0x1.99342e0ee5069p-16) + -0x1.6c087e80f1e27p-10))
                + ((w * 0x1.55553e1053a42p-5) + ((z * -0x1.ffffffd0c5e81p-2) + 1.0)));
    }

    /**
     * musl's {@code __rem_pio2f} for magnitudes below {@code 2^28 pi / 2}: the multiple of {@code pi / 2} nearest to
     * {@code x}, moved by one when the remainder falls outside {@code [-pi / 4, pi / 4]}; the octant is its integer
     * value and the remainder {@link #remainderPio2f(float, double)}.
     */
    private static double quadrantPio2f(float x) {
        var xd = (double) x;
        var fn = ((xd * INV_PIO2) + 0x1.8p+52) + -0x1.8p+52;
        var y = remainderPio2f(x, fn);
        if (y < -0x1.921fb6p-1) {
            fn = fn + -1.0;
        } else if (y > 0x1.921fb6p-1) {
            fn = fn + 1.0;
        }
        return fn;
    }

    /** The remainder {@code x - fn pi / 2} with {@code pi / 2} in two parts, as {@code __rem_pio2f} computes it. */
    private static double remainderPio2f(float x, double fn) {
        return ((double) x + (fn * -0x1.921fb5p+0)) + (fn * -0x1.110b4611a6263p-26);
    }

    /** musl's {@code __cos}. */
    private static double kernelCos(double x, double y) {
        var z = x * x;
        var hz = z * 0.5;
        var w = 1.0 - hz;
        var p = (z * 0x1.a01a019cb159p-16) + -0x1.6c16c16c15177p-10;
        var q = (z * p) + 0x1.555555555554cp-5;
        var t = (z * ((z * -0x1.8fae9be8838d4p-37) + 0x1.1ee9ebdb4b1c4p-29)) + -0x1.27e4f809c52adp-22;
        var zz = z * z;
        var r = z * ((z * q) + ((zz * zz) * t));
        return w + (((1.0 - w) - hz) + (r - (x * y)));
    }

    /** musl's {@code __sin} with its tail. */
    private static double kernelSin(double x, double y) {
        var z = x * x;
        var r = (((z * (z * z)) * ((z * 0x1.5d93a5acfd57cp-33) + -0x1.ae5e68a2b9cebp-26))
                + ((z * ((z * 0x1.71de357b1fe7dp-19) + -0x1.a01a019c161d5p-13)) + 0x1.111111110f8a6p-7));
        var v = z * x;
        return x - (((z * ((y * 0.5) - (r * v))) - y) + (v * 0x1.5555555555549p-3));
    }

    /**
     * Returns {@code e^x} in double precision, as musl's {@code exp} (Arm's optimized routine with a 128-entry
     * table) computes it.
     *
     * @param x the argument
     * @return {@code e^x}
     */
    public static double exp(double x) {
        var abstop = (int) (Double.doubleToRawLongBits(x) >>> 52) & 0x7ff;
        if (Integer.compareUnsigned(abstop - 0x3c9, 0x408 - 0x3c9) >= 0) {
            if (abstop - 0x3c9 < 0) {
                return x + 1.0;
            }
            if (abstop >= 0x409) {
                var bits = Double.doubleToRawLongBits(x);
                if (bits == 0xfff0000000000000L) {
                    return 0.0;
                }
                if (abstop >= 0x7ff) {
                    return x + 1.0;
                }
                return bits < 0 ? 0x1p-767 * 0x1p-767 : 0x1p769 * 0x1p769;
            }
            abstop = 0;
        }
        var c2 = Tables.f64(EXP_DATA);
        var c3 = Tables.f64(EXP_DATA + 8);
        var c4 = Tables.f64(EXP_DATA + 16);
        var c5 = Tables.f64(EXP_DATA + 24);
        var kd0 = (EXP_INV_LN2_N * x) + EXP_SHIFT;
        var ki = Double.doubleToRawLongBits(kd0);
        var kd = kd0 - EXP_SHIFT;
        var r = (kd * EXP_NEG_LN2_LO_N) + ((kd * EXP_NEG_LN2_HI_N) + x);
        var idx = ((int) ki << 4) & 2032;
        var tail = Tables.f64(EXP_DATA + 80 + idx);
        var sbits = Tables.i64(EXP_DATA + 88 + idx) + (ki << 45);
        var r2 = r * r;
        var tmp = ((r2 * r2) * ((r * c5) + c4)) + ((r2 * ((r * c3) + c2)) + (tail + r));
        if (abstop == 0) {
            if ((ki & 0x80000000L) == 0) {
                var scale = Double.longBitsToDouble(sbits - 0x3f10000000000000L);
                return ((scale * tmp) + scale) * 0x1p1009;
            }
            var scale = Double.longBitsToDouble(sbits + 0x3fe0000000000000L);
            var lo = scale * tmp;
            var y = lo + scale;
            if (y < 1.0) {
                var hi = y + 1.0;
                y = (hi + ((lo + (scale - y)) + (y + (1.0 - hi)))) + -1.0;
                y = y == 0.0 ? 0.0 : y;
            }
            return y * 0x1p-1022;
        }
        var scale = Double.longBitsToDouble(sbits);
        return (scale * tmp) + scale;
    }

    /**
     * Returns {@code e^x}, as musl's {@code expf}.
     *
     * @param x the exponent
     * @return {@code e^x}
     */
    public static float expf(float x) {
        var abstop = (Float.floatToRawIntBits(x) >>> 20) & 0x7ff;
        if (abstop >= (Float.floatToRawIntBits(88.0f) >>> 20)) {
            if (Float.floatToRawIntBits(x) == Float.floatToRawIntBits(Float.NEGATIVE_INFINITY)) {
                return 0.0f;
            }
            if (abstop >= (Float.floatToRawIntBits(Float.POSITIVE_INFINITY) >>> 20)) {
                return x + x;
            }
            if (x > 0x1.62e42ep6f) {
                return overflow(0);
            }
            if (x < -0x1.9fe368p6f) {
                return underflow(0);
            }
        }
        var z = EXPF_INV_LN2_N * (double) x;
        var kd = z + EXP2F_SHIFT;
        var ki = Double.doubleToRawLongBits(kd);
        kd -= EXP2F_SHIFT;
        var r = z - kd;
        var t = EXP2F_TABLE[(int) (ki & 31)] + (ki << 47);
        var s = Double.longBitsToDouble(t);
        z = EXPF_C0 * r + EXPF_C1;
        var r2 = r * r;
        var y = EXPF_C2 * r + 1;
        y = z * r2 + y;
        y = y * s;
        return (float) y;
    }

    /**
     * Returns the natural logarithm of {@code x}, as musl's {@code logf}.
     *
     * @param x the argument
     * @return {@code ln x}
     */
    public static float logf(float x) {
        var ix = Float.floatToRawIntBits(x);
        if (ix == 0x3f800000) {
            return 0.0f;
        }
        if (Integer.compareUnsigned(ix - 0x00800000, 0x7f800000 - 0x00800000) >= 0) {
            if (ix * 2 == 0) {
                return Float.NEGATIVE_INFINITY;
            }
            if (ix == 0x7f800000) {
                return x;
            }
            if ((ix & 0x80000000) != 0 || Integer.compareUnsigned(ix * 2, 0xff000000) >= 0) {
                return invalid(x);
            }
            ix = Float.floatToRawIntBits(x * 0x1p23f);
            ix -= 23 << 23;
        }
        var tmp = ix - OFF;
        var i = (tmp >>> (23 - 4)) % 16;
        var k = tmp >> 23;
        var iz = ix - (tmp & 0xff800000);
        var invc = LOG_INVC[i];
        var logc = LOGF_LOGC[i];
        var z = (double) Float.intBitsToFloat(iz);
        var r = z * invc - 1;
        var y0 = logc + (double) k * LOGF_LN2;
        var r2 = r * r;
        var y = LOGF_A1 * r + LOGF_A2;
        y = LOGF_A0 * r2 + y;
        y = y * r2 + (y0 + r);
        return (float) y;
    }

    /**
     * Returns the base-2 logarithm of {@code x}, as musl's {@code log2f}.
     *
     * @param x the argument
     * @return {@code log2 x}
     */
    public static float log2f(float x) {
        var ix = Float.floatToRawIntBits(x);
        if (ix == 0x3f800000) {
            return 0.0f;
        }
        if (Integer.compareUnsigned(ix - 0x00800000, 0x7f800000 - 0x00800000) >= 0) {
            if (ix * 2 == 0) {
                return Float.NEGATIVE_INFINITY;
            }
            if (ix == 0x7f800000) {
                return x;
            }
            if ((ix & 0x80000000) != 0 || Integer.compareUnsigned(ix * 2, 0xff000000) >= 0) {
                return invalid(x);
            }
            ix = Float.floatToRawIntBits(x * 0x1p23f);
            ix -= 23 << 23;
        }
        var tmp = ix - OFF;
        var i = (tmp >>> (23 - 4)) % 16;
        var top = tmp & 0xff800000;
        var iz = ix - top;
        var k = tmp >> 23;
        var invc = LOG_INVC[i];
        var logc = LOG2F_LOGC[i];
        var z = (double) Float.intBitsToFloat(iz);
        var r = z * invc - 1;
        var y0 = logc + (double) k;
        var r2 = r * r;
        var y = LOG2F_A1 * r + LOG2F_A2;
        y = LOG2F_A0 * r2 + y;
        var p = LOG2F_A3 * r + y0;
        y = y * r2 + p;
        return (float) y;
    }

    /**
     * Returns {@code x^y}, as musl's {@code powf}.
     *
     * @param x the base
     * @param y the exponent
     * @return {@code x^y}
     */
    public static float powf(float x, float y) {
        var signBias = 0;
        var ix = Float.floatToRawIntBits(x);
        var iy = Float.floatToRawIntBits(y);
        if (Integer.compareUnsigned(ix - 0x00800000, 0x7f800000 - 0x00800000) >= 0 || zeroInfNan(iy)) {
            if (zeroInfNan(iy)) {
                if (2 * iy == 0) {
                    return 1.0f;
                }
                if (ix == 0x3f800000) {
                    return 1.0f;
                }
                if (Integer.compareUnsigned(2 * ix, 2 * 0x7f800000) > 0
                        || Integer.compareUnsigned(2 * iy, 2 * 0x7f800000) > 0) {
                    return x + y;
                }
                if (2 * ix == 2 * 0x3f800000) {
                    return 1.0f;
                }
                if ((Integer.compareUnsigned(2 * ix, 2 * 0x3f800000) < 0) == ((iy & 0x80000000) == 0)) {
                    return 0.0f;
                }
                return y * y;
            }
            if (zeroInfNan(ix)) {
                var x2 = x * x;
                if ((ix & 0x80000000) != 0 && checkInt(iy) == 1) {
                    x2 = -x2;
                }
                return (iy & 0x80000000) != 0 ? 1 / x2 : x2;
            }
            if ((ix & 0x80000000) != 0) {
                var yint = checkInt(iy);
                if (yint == 0) {
                    return invalid(x);
                }
                if (yint == 1) {
                    signBias = POWF_SIGN_BIAS;
                }
                ix &= 0x7fffffff;
            }
            if (Integer.compareUnsigned(ix, 0x00800000) < 0) {
                ix = Float.floatToRawIntBits(x * 0x1p23f);
                ix &= 0x7fffffff;
                ix -= 23 << 23;
            }
        }
        var logx = log2Inline(ix);
        var ylogx = y * logx;
        if (((Double.doubleToRawLongBits(ylogx) >>> 47) & 0xffff) >= (Double.doubleToRawLongBits(126.0) >>> 47)) {
            if (ylogx > 0x1.fffffffd1d571p+6) {
                return overflow(signBias);
            }
            if (ylogx <= -150.0) {
                return underflow(signBias);
            }
        }
        return exp2Inline(ylogx, signBias);
    }

    /**
     * Returns the base-10 logarithm of {@code x}, as musl's {@code log10f}.
     *
     * @param x the argument
     * @return {@code log10 x}
     */
    public static float log10f(float x) {
        var ix = Float.floatToRawIntBits(x);
        var k = 0;
        if (Integer.compareUnsigned(ix, 0x00800000) < 0 || (ix >>> 31) != 0) {
            if (ix << 1 == 0) {
                return -1 / (x * x);
            }
            if ((ix >>> 31) != 0) {
                return (x - x) / 0.0f;
            }
            k -= 25;
            x *= 0x1p25f;
            ix = Float.floatToRawIntBits(x);
        } else if (Integer.compareUnsigned(ix, 0x7f800000) >= 0) {
            return x;
        } else if (ix == 0x3f800000) {
            return 0.0f;
        }
        ix += 0x3f800000 - 0x3f3504f3;
        k += (ix >>> 23) - 0x7f;
        ix = (ix & 0x007fffff) + 0x3f3504f3;
        x = Float.intBitsToFloat(ix);
        var f = x - 1.0f;
        var s = f / (2.0f + f);
        var z = s * s;
        var w = z * z;
        var t1 = w * (LG2 + w * LG4);
        var t2 = z * (LG1 + w * LG3);
        var r = t2 + t1;
        var hfsq = 0.5f * f * f;
        var hi = f - hfsq;
        hi = Float.intBitsToFloat(Float.floatToRawIntBits(hi) & 0xfffff000);
        var lo = f - hi - hfsq + s * (hfsq + r);
        var dk = (float) k;
        return dk * LOG10_2LO + (lo + hi) * LOG10_IVLN10LO + lo * LOG10_IVLN10HI + hi * LOG10_IVLN10HI
                + dk * LOG10_2HI;
    }

    /**
     * Returns the hyperbolic tangent of {@code x}, as musl's {@code tanhf}.
     *
     * @param x the argument
     * @return {@code tanh x}
     */
    public static float tanhf(float x) {
        var ix = Float.floatToRawIntBits(x);
        var w = ix & 0x7fffffff;
        var a = Float.intBitsToFloat(w);
        float t;
        if (Integer.compareUnsigned(w, 0x3f0c9f55) >= 0) {
            if (Integer.compareUnsigned(w, 0x41200001) >= 0) {
                t = 0.0f / a + 1.0f;
            } else {
                t = 1.0f - 2.0f / (expm1f(a + a) + 2.0f);
            }
        } else if (Integer.compareUnsigned(w, 0x3e82c579) >= 0) {
            t = expm1f(a + a);
            t = t / (t + 2.0f);
        } else if (Integer.compareUnsigned(w, 0x00800000) >= 0) {
            t = expm1f(a * -2.0f);
            t = -t / (t + 2.0f);
        } else {
            t = a;
        }
        return ix < 0 ? -t : t;
    }

    /**
     * Returns {@code e^x - 1}, as musl's {@code expm1f}.
     *
     * @param x the argument
     * @return {@code e^x - 1}
     */
    public static float expm1f(float x) {
        var u = Float.floatToRawIntBits(x);
        var hx = u & 0x7fffffff;
        var negative = u < 0;
        if (Integer.compareUnsigned(hx, 0x4195b844) >= 0) {
            if (Integer.compareUnsigned(hx, 0x7f800000) > 0) {
                return x;
            }
            if (negative) {
                return -1.0f;
            }
            if (Integer.compareUnsigned(hx, 0x42b17218) >= 0) {
                return x * 0x1p127f;
            }
        }
        int k;
        float c;
        if (Integer.compareUnsigned(hx, 0x3eb17218) > 0) {
            float hi;
            float lo;
            if (Integer.compareUnsigned(hx, 0x3f851592) < 0) {
                if (!negative) {
                    hi = x + -0x1.62e3p-1f;
                    lo = 0x1.2fefa2p-17f;
                    k = 1;
                } else {
                    hi = x + 0x1.62e3p-1f;
                    lo = -0x1.2fefa2p-17f;
                    k = -1;
                }
            } else {
                k = Libm.truncate(x * 0x1.715476p+0f + (negative ? -0.5f : 0.5f));
                var tk = (float) k;
                hi = x + tk * -0x1.62e3p-1f;
                lo = tk * 0x1.2fefa2p-17f;
            }
            x = hi - lo;
            c = (hi - x) - lo;
        } else if (Integer.compareUnsigned(hx, 0x33000000) < 0) {
            return x;
        } else {
            k = 0;
            c = 0.0f;
        }
        var hfx = x * 0.5f;
        var hxs = x * hfx;
        var r1 = hxs * (hxs * 0x1.9e602p-10f + -0x1.1110dp-5f) + 1.0f;
        var t = 3.0f - r1 * hfx;
        var e = hxs * ((r1 - t) / (6.0f - x * t));
        if (k == 0) {
            return x - (x * e - hxs);
        }
        e = ((x * (e - c)) - c) - hxs;
        if (k == -1) {
            return (x - e) * 0.5f + -0.5f;
        }
        if (k == 1) {
            if (x < -0.25f) {
                return (e - (x + 0.5f)) * -2.0f;
            }
            var d = x - e;
            return d + d + 1.0f;
        }
        var twopk = Float.intBitsToFloat((k << 23) + 0x3f800000);
        if (Integer.compareUnsigned(k, 57) >= 0) {
            var y = (x - e) + 1.0f;
            return (k == 128 ? (y + y) * 0x1p127f : y * twopk) + -1.0f;
        }
        var twomk = Float.intBitsToFloat(0x3f800000 - (k << 23));
        if (Integer.compareUnsigned(k, 22) <= 0) {
            return ((1.0f - twomk) + (x - e)) * twopk;
        }
        return ((x - (e + twomk)) + 1.0f) * twopk;
    }

    private static double log2Inline(int ix) {
        var tmp = ix - OFF;
        var i = (tmp >>> (23 - 4)) % 16;
        var top = tmp & 0xff800000;
        var iz = ix - top;
        var k = top >> 23;
        var invc = LOG_INVC[i];
        var logc = LOG2F_LOGC[i];
        var z = (double) Float.intBitsToFloat(iz);
        var r = z * invc - 1;
        var y0 = logc + (double) k;
        var r2 = r * r;
        var y = POWF_A0 * r + POWF_A1;
        var p = POWF_A2 * r + POWF_A3;
        var r4 = r2 * r2;
        var q = POWF_A4 * r + y0;
        q = p * r2 + q;
        y = y * r4 + q;
        return y;
    }

    private static float exp2Inline(double xd, int signBias) {
        var kd = xd + EXP2F_SHIFT_SCALED;
        var ki = Double.doubleToRawLongBits(kd);
        kd -= EXP2F_SHIFT_SCALED;
        var r = xd - kd;
        var t = EXP2F_TABLE[(int) (ki & 31)];
        var ski = ki + (signBias & 0xFFFFFFFFL);
        t += ski << 47;
        var s = Double.longBitsToDouble(t);
        var z = EXP2F_C0 * r + EXP2F_C1;
        var r2 = r * r;
        var y = EXP2F_C2 * r + 1;
        y = z * r2 + y;
        y = y * s;
        return (float) y;
    }

    /** Returns 0 if not an integer, 1 if an odd integer, 2 if an even integer (nonzero finite argument bits). */
    private static int checkInt(int iy) {
        var e = iy >>> 23 & 0xff;
        if (e < 0x7f) {
            return 0;
        }
        if (e > 0x7f + 23) {
            return 2;
        }
        if ((iy & ((1 << (0x7f + 23 - e)) - 1)) != 0) {
            return 0;
        }
        if ((iy & (1 << (0x7f + 23 - e))) != 0) {
            return 1;
        }
        return 2;
    }

    private static boolean zeroInfNan(int ix) {
        return Integer.compareUnsigned(2 * ix - 1, 2 * 0x7f800000 - 1) >= 0;
    }

    private static float overflow(int sign) {
        var y = sign != 0 ? -0x1p97f : 0x1p97f;
        return y * 0x1p97f;
    }

    private static float underflow(int sign) {
        var y = sign != 0 ? -0x1p-95f : 0x1p-95f;
        return y * 0x1p-95f;
    }

    private static float invalid(float x) {
        return (x - x) / (x - x);
    }
}
