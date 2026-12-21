/* Ports musl 1.2.6 (src/math/log10.c, origin FreeBSD msun e_log10.c) and musl 1.1.19 (src/math/log.c, origin FreeBSD
   msun e_log.c; read from the kraj/musl mirror's tag v1.1.19), as linked into the WhatsApp Web voip module (checked
   against its code). Copyright 2005-2020 Rich Felker et al.; MIT. Copyright 1993 Sun Microsystems, Inc. (FreeBSD
   msun): permission to use, copy, modify, and distribute this software is freely granted, provided that this notice
   is preserved. Modified for mlow. */
package com.github.auties00.mlow.internal.math;

/**
 * Two double-precision logarithms of musl's libm, with musl's exact results: {@code log} and {@code log10}, both
 * reducing the argument to {@code 2^k (1 + f)} with {@code 1 + f} in {@code [sqrt(2) / 2, sqrt(2)]} and evaluating
 * the same degree-14 polynomial in {@code s = f / (2 + f)}.
 *
 * <p>Special values give musl's results: a zero gives negative infinity, a negative argument NaN, infinity and NaN
 * themselves.
 */
public final class MuslLog {
    /** The high part of {@code ln(2)}, with 32 trailing zero bits. */
    private static final double LN2_HI = 0x1.62e42feep-1;
    /** The low part of {@code ln(2)}. */
    private static final double LN2_LO = 0x1.a39ef35793c76p-33;
    /** The high part of {@code 1 / ln(10)}. */
    private static final double IVLN10_HI = 0x1.bcb7b152p-2;
    /** The low part of {@code 1 / ln(10)}. */
    private static final double IVLN10_LO = 0x1.b9438ca9aadd5p-36;
    /** The high part of {@code log10(2)}. */
    private static final double LOG10_2_HI = 0x1.34413509f6p-2;
    /** The low part of {@code log10(2)}. */
    private static final double LOG10_2_LO = 0x1.9fef311f12b36p-42;
    private static final double LG1 = 0x1.5555555555593p-1;
    private static final double LG2 = 0x1.999999997fa04p-2;
    private static final double LG3 = 0x1.2492494229359p-2;
    private static final double LG4 = 0x1.c71c51d8e78afp-3;
    private static final double LG5 = 0x1.7466496cb03dep-3;
    private static final double LG6 = 0x1.39a09d078c69fp-3;
    private static final double LG7 = 0x1.2f112df3e5244p-3;

    private MuslLog() {
    }

    /**
     * Returns the natural logarithm, as musl's {@code log}.
     *
     * @param x the argument
     * @return {@code ln(x)}
     */
    public static double log(double x) {
        var u = Double.doubleToRawLongBits(x);
        var hx = (int) (u >>> 32);
        var k = 0;
        if (Integer.compareUnsigned(hx, 0x00100000) < 0 || hx < 0) {
            if (u << 1 == 0) {
                return -1 / (x * x);
            }
            if (hx < 0) {
                return (x - x) / 0.0;
            }
            k -= 54;
            x *= 0x1p54;
            u = Double.doubleToRawLongBits(x);
            hx = (int) (u >>> 32);
        } else if (Integer.compareUnsigned(hx, 0x7ff00000) >= 0) {
            return x;
        } else if (hx == 0x3ff00000 && (int) u == 0) {
            return 0;
        }
        hx += 0x3ff00000 - 0x3fe6a09e;
        k += (hx >>> 20) - 0x3ff;
        hx = (hx & 0x000fffff) + 0x3fe6a09e;
        x = Double.longBitsToDouble((long) hx << 32 | (u & 0xffffffffL));
        var f = x - 1.0;
        var hfsq = 0.5 * f * f;
        var s = f / (2.0 + f);
        var z = s * s;
        var w = z * z;
        var t1 = w * (LG2 + w * (LG4 + w * LG6));
        var t2 = z * (LG1 + w * (LG3 + w * (LG5 + w * LG7)));
        var r = t2 + t1;
        double dk = k;
        return s * (hfsq + r) + dk * LN2_LO - hfsq + f + dk * LN2_HI;
    }

    /**
     * Returns the base-10 logarithm, as musl's {@code log10}.
     *
     * @param x the argument
     * @return {@code log10(x)}
     */
    public static double log10(double x) {
        var u = Double.doubleToRawLongBits(x);
        var hx = (int) (u >>> 32);
        var k = 0;
        if (Integer.compareUnsigned(hx, 0x00100000) < 0 || hx < 0) {
            if (u << 1 == 0) {
                return -1 / (x * x);
            }
            if (hx < 0) {
                return (x - x) / 0.0;
            }
            k -= 54;
            x *= 0x1p54;
            u = Double.doubleToRawLongBits(x);
            hx = (int) (u >>> 32);
        } else if (Integer.compareUnsigned(hx, 0x7ff00000) >= 0) {
            return x;
        } else if (hx == 0x3ff00000 && (int) u == 0) {
            return 0;
        }
        hx += 0x3ff00000 - 0x3fe6a09e;
        k += (hx >>> 20) - 0x3ff;
        hx = (hx & 0x000fffff) + 0x3fe6a09e;
        x = Double.longBitsToDouble((long) hx << 32 | (u & 0xffffffffL));
        var f = x - 1.0;
        var hfsq = 0.5 * f * f;
        var s = f / (2.0 + f);
        var z = s * s;
        var w = z * z;
        var t1 = w * (LG2 + w * (LG4 + w * LG6));
        var t2 = z * (LG1 + w * (LG3 + w * (LG5 + w * LG7)));
        var r = t2 + t1;
        var hi = Double.longBitsToDouble(Double.doubleToRawLongBits(f - hfsq) & 0xffffffff00000000L);
        var lo = f - hi - hfsq + s * (hfsq + r);
        var valHi = hi * IVLN10_HI;
        double dk = k;
        var y = dk * LOG10_2_HI;
        var valLo = dk * LOG10_2_LO + (lo + hi) * IVLN10_LO + lo * IVLN10_HI;
        w = y + valHi;
        valLo += (y - w) + valHi;
        valHi = w;
        return valLo + valHi;
    }
}
