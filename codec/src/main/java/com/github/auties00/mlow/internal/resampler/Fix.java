/* Ports libopus 1.6.1 (silk/macros.h, silk/SigProc_FIX.h, silk/define.h, the parts the resampler uses) through
   Smalt 1.0.0 (audio/opus/internal/silk/SigProcFix.java, Define.java). Copyright Skype Limited; BSD 3-Clause License.
   Copyright Smalt authors; MIT. Modified for mlow. */
package com.github.auties00.mlow.internal.resampler;

/**
 * The fixed-point helpers and sizes of SILK that its resampler uses.
 */
final class Fix {
    /** The most taps of the resampler's FIR filters. */
    static final int SILK_RESAMPLER_MAX_FIR_ORDER = 36;
    /** The most taps of the resampler's IIR filters. */
    static final int SILK_RESAMPLER_MAX_IIR_ORDER = 6;

    private Fix() {
    }

    /** {@code (a32 * (short) b32) >> 16}. */
    static int smulwb(int a32, int b32) {
        return (int) ((a32 * (long) (short) b32) >> 16);
    }

    /** {@code a32 + ((b32 * (short) c32) >> 16)}. */
    static int smlawb(int a32, int b32, int c32) {
        return a32 + (int) ((b32 * (long) (short) c32) >> 16);
    }

    /** {@code (a32 * b32) >> 16} in 64 bits. */
    static int smulww(int a32, int b32) {
        return (int) (((long) a32 * b32) >> 16);
    }

    /** Saturates to the 16-bit range. */
    static int sat16(int a) {
        return Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, a));
    }

    /** Divides by {@code 2^shift}, rounding half up. */
    static int rshiftRound(int a, int shift) {
        return shift == 1 ? (a >> 1) + (a & 1) : ((a >> (shift - 1)) + 1) >> 1;
    }
}
