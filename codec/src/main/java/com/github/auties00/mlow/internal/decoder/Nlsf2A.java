/* Ports libopus 1.6.1 (silk/NLSF2A.c) through Smalt 1.0.0 (Nlsf2A.java). Copyright Skype Limited; BSD 3-Clause
   License. Copyright Smalt authors; MIT. Modified for mlow: per spec/decoder/lpc.md, the module keeps the Q17
   coefficients and runs neither the fit to Q12 nor the stabilization; any even order, its cosines ordered by the
   module's tables (spec/decoder/highband.md). */
package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;

/**
 * Converts normalized line spectral frequencies to the Q17 coefficients of the prediction polynomial, as SILK does
 * before it fits them to Q12. The order is even and at most 16; the module orders the cosines of orders 16 and 10 as
 * SILK does and those of any other order by a third table (the high band's order 4 uses it).
 */
final class Nlsf2A {
    private static final int QA = 16;
    private static final int COS_TABLE = TableRoles.NLSF_COS;
    private static final int ORDERING16 = TableRoles.NLSF_ORDERING16;
    private static final int ORDERING10 = TableRoles.NLSF_ORDERING10;
    private static final int ORDERING_OTHER = TableRoles.NLSF_ORDERING4;

    private final int[] cos = new int[16];
    private final int[] p = new int[9];
    private final int[] q = new int[9];

    /**
     * Converts Q15 frequencies.
     *
     * @param a receives the {@code d} Q17 coefficients
     * @param nlsf the frequencies, Q15
     * @param d the order, even, from 2 to 16
     */
    void convert(int[] a, short[] nlsf, int d) {
        var ordering = d == 16 ? ORDERING16 : d == 10 ? ORDERING10 : ORDERING_OTHER;
        for (var k = 0; k < d; k++) {
            var f = nlsf[k];
            // A frequency outside [0, pi) (left by a stabilization that gave up) gives a negative index: the module
            // then reads the bytes before its cosine table, which differ between builds; this reads the arena's.
            var index = f >> 8;
            var value = Tables.s16(COS_TABLE + 2 * index);
            var delta = Tables.s16(COS_TABLE + 2 * index + 2) - value;
            cos[Tables.u8(ordering + k)] = ((((delta * (f & 255)) + (value << 8)) >> 3) + 1) >> 1;
        }
        var dd = d >> 1;
        findPoly(p, 0, dd);
        findPoly(q, 1, dd);
        for (var k = 0; k < dd; k++) {
            var pSum = p[k + 1] + p[k];
            var qDiff = q[k + 1] - q[k];
            a[k] = -qDiff - pSum;
            a[d - k - 1] = qDiff - pSum;
        }
    }

    private void findPoly(int[] out, int offset, int dd) {
        out[0] = 1 << QA;
        out[1] = -cos[offset];
        for (var k = 1; k < dd; k++) {
            var f = cos[offset + 2 * k];
            out[k + 1] = (out[k - 1] << 1) - (int) ((((long) f * out[k] >> 15) + 1) >> 1);
            for (var n = k; n > 1; n--) {
                out[n] += out[n - 2] - (int) ((((long) f * out[n - 1] >> 15) + 1) >> 1);
            }
            out[1] -= f;
        }
    }
}
