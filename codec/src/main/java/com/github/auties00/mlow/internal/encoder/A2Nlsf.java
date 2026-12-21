/* Ports libopus 1.6.1 (silk/A2NLSF.c, silk/bwexpander_32.c) through Smalt 1.0.0 (A2Nlsf.java, Bwexpander.java).
   Copyright Skype Limited; BSD 3-Clause License. Copyright Smalt authors; MIT. Modified for mlow per
   spec/encoder/lsf.md: the module's 32-bit forms of SMLAWW and SMULWW, its cosine table. */
package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;

/**
 * Converts the Q16 coefficients of a monic prediction filter to normalized line spectral frequencies in Q15, as
 * SILK's fixed-point {@code A2NLSF} does: the roots of the symmetric and antisymmetric polynomials are searched on a
 * 128-interval cosine grid, refined by three bisections and a linear interpolation; when not every root is found the
 * coefficients are bandwidth expanded, at most sixteen times, before evenly spaced frequencies are returned.
 *
 * <p>An instance holds the scratch polynomials of one conversion at a time; instances are not thread-safe.
 */
final class A2Nlsf {
    /** The number of grid intervals. */
    private static final int GRID = 128;
    /** The number of bisections of each interval. */
    private static final int BISECTIONS = 3;
    /** The number of bandwidth expansions before giving up. */
    private static final int MAX_EXPANSIONS = 16;
    /** The cosine grid, {@code 2 cos(pi k / 128)} in Q12, 129 signed 16-bit entries. */
    private static final int COS_TABLE = TableRoles.NLSF_COS;

    private final int[] p = new int[9];
    private final int[] q = new int[9];

    /**
     * Converts a filter to frequencies.
     *
     * @param nlsf receives {@code order} frequencies in Q15
     * @param a the coefficients in Q16, {@code order} of them without the leading one; bandwidth expanded in place
     *          when the roots cannot all be found
     * @param order the filter order, even and at most 16
     */
    void convert(short[] nlsf, int[] a, int order) {
        var dd = order >> 1;
        init(a, dd);
        var poly = p;
        var xlo = cos(0);
        var ylo = eval(poly, xlo, dd);
        int root;
        if (ylo < 0) {
            nlsf[0] = 0;
            poly = q;
            ylo = eval(poly, xlo, dd);
            root = 1;
        } else {
            root = 0;
        }
        var k = 1;
        var expansions = 0;
        var thr = 0;
        while (true) {
            var xhi = cos(k);
            var yhi = eval(poly, xhi, dd);
            if ((ylo <= 0 && yhi >= thr) || (ylo >= 0 && yhi <= -thr)) {
                thr = yhi == 0 ? 1 : 0;
                var ffrac = -256;
                for (var m = 0; m < BISECTIONS; m++) {
                    var sum = xlo + xhi;
                    var xmid = (sum >> 1) + (sum & 1);
                    var ymid = eval(poly, xmid, dd);
                    if ((ylo <= 0 && ymid >= 0) || (ylo >= 0 && ymid <= 0)) {
                        xhi = xmid;
                        yhi = ymid;
                    } else {
                        xlo = xmid;
                        ylo = ymid;
                        ffrac = ffrac + (128 >>> m);
                    }
                }
                if (Integer.compareUnsigned(Math.abs(ylo), 65536) < 0) {
                    if (ylo != yhi) {
                        var den = ylo - yhi;
                        ffrac += ((ylo << (8 - BISECTIONS)) + (den >> 1)) / den;
                    }
                } else {
                    ffrac += ylo / ((ylo - yhi) >> (8 - BISECTIONS));
                }
                nlsf[root] = (short) Math.min((k << 8) + ffrac, Short.MAX_VALUE);
                root++;
                if (root >= order) {
                    return;
                }
                poly = (root & 1) == 0 ? p : q;
                xlo = cos(k - 1);
                ylo = (1 - (root & 2)) << 12;
            } else {
                k++;
                xlo = xhi;
                ylo = yhi;
                thr = 0;
                if (k > GRID) {
                    expansions++;
                    if (expansions > MAX_EXPANSIONS) {
                        nlsf[0] = (short) ((1 << 15) / (order + 1));
                        for (k = 1; k < order; k++) {
                            nlsf[k] = (short) (nlsf[k - 1] + nlsf[0]);
                        }
                        return;
                    }
                    expand(a, order, 65536 - (1 << expansions));
                    init(a, dd);
                    poly = p;
                    xlo = cos(0);
                    ylo = eval(poly, xlo, dd);
                    if (ylo < 0) {
                        nlsf[0] = 0;
                        poly = q;
                        ylo = eval(poly, xlo, dd);
                        root = 1;
                    } else {
                        root = 0;
                    }
                    k = 1;
                }
            }
        }
    }

    private static int cos(int k) {
        return Tables.s16(COS_TABLE + 2 * k);
    }

    /** Builds the even and odd polynomials and moves them to the {@code cos(f)^n} basis. */
    private void init(int[] a, int dd) {
        p[dd] = 1 << 16;
        q[dd] = 1 << 16;
        for (var k = 0; k < dd; k++) {
            p[k] = -(a[dd - k - 1] + a[dd + k]);
            q[k] = a[dd + k] - a[dd - k - 1];
        }
        for (var k = dd; k > 0; k--) {
            p[k - 1] -= p[k];
            q[k - 1] += q[k];
        }
        transform(p, dd);
        transform(q, dd);
    }

    private static void transform(int[] poly, int dd) {
        for (var k = 2; k <= dd; k++) {
            for (var n = dd; n > k; n--) {
                poly[n - 2] -= poly[n];
            }
            poly[k - 2] -= poly[k] << 1;
        }
    }

    /** Evaluates a Q16 polynomial at a Q12 point by Horner's rule with the 32-bit {@code SMLAWW}. */
    private static int eval(int[] poly, int x, int dd) {
        var x16 = x << 4;
        var low = (short) x16;
        var high = ((x16 >> 15) + 1) >> 1;
        var y = poly[dd];
        for (var n = dd - 1; n >= 0; n--) {
            y = poly[n] + ((y >> 16) * low + y * high) + (((y & 0xffff) * low) >> 16);
        }
        return y;
    }

    /** Chirps the coefficients by powers of {@code chirp} (Q16) with the 32-bit {@code SMULWW}. */
    private static void expand(int[] a, int order, int chirp) {
        var minusOne = chirp - 65536;
        for (var i = 0; i < order - 1; i++) {
            a[i] = multiply(chirp, a[i]);
            chirp = (((chirp * minusOne) >> 15) + 1 >> 1) + chirp;
        }
        a[order - 1] = multiply(chirp, a[order - 1]);
    }

    private static int multiply(int chirp, int x) {
        var low = (short) x;
        return ((low * (chirp & 0xffff)) >> 16) + low * (chirp >> 16) + (((x >> 15) + 1) >> 1) * chirp;
    }
}
