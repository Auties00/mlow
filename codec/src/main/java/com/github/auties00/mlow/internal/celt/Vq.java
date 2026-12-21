/* Ports libopus 1.6.1 (celt/vq.c, with and without ENABLE_QEXT). Copyright Xiph.Org Foundation, CSIRO and Jean-Marc
   Valin; BSD 3-Clause License. Through Smalt 1.0.0 (Vq.java), copyright Smalt authors; MIT. Modified for mlow. */
package com.github.auties00.mlow.internal.celt;

import com.github.auties00.mlow.internal.bitstream.RangeDecoder;
import com.github.auties00.mlow.internal.bitstream.RangeEncoder;
import com.github.auties00.mlow.internal.bitstream.EntropyCoder;

/**
 * Quantizes and reconstructs unit-norm band shapes with pyramid vector quantization (RFC 6716
 * section 4.3.4), including the spreading rotation and the stereo angle estimate, and the two quantizers of the
 * libopus 1.6 quality extension: the refinement of the PVQ pulses by the extension payload and the cubic quantizer
 * of the extra bands.
 *
 * @implNote This implementation takes the scratch arrays the reference allocates on the stack from the caller.
 */
public final class Vq {
    /**
     * The spreading strength of each spreading decision ({@code SPREAD_FACTOR}).
     */
    private static final int[] SPREAD_FACTOR = {15, 10, 5};

    private Vq() {
        throw new AssertionError();
    }

    /**
     * Holds the scratch arrays of the extension refinement.
     */
    static final class Scratch {
        /**
         * The refined pulse vector ({@code up_iy}).
         */
        final int[] upIy;

        /**
         * The refinement of each pulse ({@code refine}).
         */
        final int[] refine;

        /**
         * The normalized absolute shape ({@code Xn}).
         */
        final float[] xn;

        /**
         * The rounding residue of each pulse ({@code rounding}).
         */
        final float[] rounding;

        /**
         * Creates the scratch for vectors of up to {@code n} samples.
         *
         * @param n the largest vector length
         */
        Scratch(int n) {
            upIy = new int[n];
            refine = new int[n];
            xn = new float[n];
            rounding = new float[n];
        }
    }

    /**
     * Spreads (or, with {@code dir < 0}, un-spreads) the energy of a band shape to avoid tonal
     * artifacts from sparse pulses ({@code exp_rotation}).
     *
     * @param X      the vector
     * @param xOff   the index of the first sample
     * @param len    the vector length
     * @param dir    1 to spread, -1 to undo
     * @param stride the number of interleaved short blocks
     * @param K      the number of pulses
     * @param spread the spreading decision
     */
    public static void expRotation(float[] X, int xOff, int len, int dir, int stride, int K, int spread) {
        if (2 * K >= len || spread == Celt.SPREAD_NONE) {
            return;
        }
        var factor = SPREAD_FACTOR[spread - 1];
        var gain = (1.0f * len) / (float) (len + factor * K);
        var theta = .5f * (gain * gain);
        var c = MathOps.celtCosNorm(theta);
        var s = MathOps.celtCosNorm(1.0f - theta);
        var stride2 = 0;
        if (len >= 8 * stride) {
            stride2 = 1;
            while ((stride2 * stride2 + stride2) * stride + (stride >> 2) < len) {
                stride2++;
            }
        }
        len = Integer.divideUnsigned(len, stride);
        for (var i = 0; i < stride; i++) {
            if (dir < 0) {
                if (stride2 != 0) {
                    CeltKernels.INSTANCE.expRotation1(X, xOff + i * len, len, stride2, s, c);
                }
                CeltKernels.INSTANCE.expRotation1(X, xOff + i * len, len, 1, c, s);
            } else {
                CeltKernels.INSTANCE.expRotation1(X, xOff + i * len, len, 1, c, -s);
                if (stride2 != 0) {
                    CeltKernels.INSTANCE.expRotation1(X, xOff + i * len, len, stride2, s, -c);
                }
            }
        }
    }

    /**
     * Scales the decoded pulses to the unit-norm shape times {@code gain}
     * ({@code normalise_residual}).
     *
     * @param iy   the pulse vector
     * @param X    receives the shape
     * @param xOff the index of the first sample
     * @param N    the vector length
     * @param Ryy  the squared norm of the pulses
     * @param gain the target norm
     */
    private static void normalizeResidual(int[] iy, float[] X, int xOff, int N, float Ryy, float gain) {
        var g = MathOps.celtRsqrt(Ryy) * gain;
        var i = 0;
        do {
            X[xOff + i] = g * iy[i];
        } while (++i < N);
    }

    /**
     * Returns a bit mask of the short blocks that received at least one pulse
     * ({@code extract_collapse_mask}).
     *
     * @param iy the pulse vector
     * @param N  the vector length
     * @param B  the number of interleaved short blocks
     * @return the collapse mask
     */
    private static int extractCollapseMask(int[] iy, int N, int B) {
        if (B <= 1) {
            return 1;
        }
        var N0 = Integer.divideUnsigned(N, B);
        var collapseMask = 0;
        var i = 0;
        do {
            var tmp = 0;
            var j = 0;
            do {
                tmp |= iy[i * N0 + j];
            } while (++j < N0);
            collapseMask |= (tmp != 0 ? 1 : 0) << i;
        } while (++i < B);
        return collapseMask;
    }

    /**
     * Finds the pulse vector with {@code K} pulses closest in angle to {@code X}
     * ({@code op_pvq_search_c}).
     *
     * <p>{@code X} is replaced by its absolute value.
     *
     * @param X     the target shape; overwritten with its absolute values
     * @param xOff  the index of the first sample
     * @param iy    receives the signed pulse vector
     * @param K     the number of pulses
     * @param N     the vector length
     * @param y     scratch of at least {@code N} floats
     * @param signx scratch of at least {@code N} ints
     * @return the squared norm of the pulse vector
     */
    public static float opPvqSearch(float[] X, int xOff, int[] iy, int K, int N, float[] y, int[] signx) {
        int i, j;
        int pulsesLeft;
        float sum;
        float xy;
        float yy;
        sum = 0;
        j = 0;
        do {
            signx[j] = X[xOff + j] < 0 ? 1 : 0;
            X[xOff + j] = Math.abs(X[xOff + j]);
            iy[j] = 0;
            y[j] = 0;
        } while (++j < N);
        xy = yy = 0;
        pulsesLeft = K;
        if (K > (N >> 1)) {
            float rcp;
            j = 0;
            do {
                sum += X[xOff + j];
            } while (++j < N);
            if (!(sum > MathOps.EPSILON && sum < 64)) {
                X[xOff] = 1.f;
                j = 1;
                do {
                    X[xOff + j] = 0;
                } while (++j < N);
                sum = 1.f;
            }
            rcp = (K + 0.8f) * MathOps.celtRcp(sum);
            j = 0;
            do {
                iy[j] = (int) Math.floor(rcp * X[xOff + j]);
                y[j] = (float) iy[j];
                yy = yy + y[j] * y[j];
                xy = xy + X[xOff + j] * y[j];
                y[j] *= 2;
                pulsesLeft -= iy[j];
            } while (++j < N);
        }
        if (pulsesLeft > N + 3) {
            var tmp = (float) pulsesLeft;
            yy = yy + tmp * tmp;
            yy = yy + tmp * y[0];
            iy[0] += pulsesLeft;
            pulsesLeft = 0;
        }
        for (i = 0; i < pulsesLeft; i++) {
            int bestId;
            yy = yy + 1;
            bestId = CeltKernels.INSTANCE.pvqSearchBest(X, xOff, y, N, xy, yy);
            xy = xy + X[xOff + bestId];
            yy = yy + y[bestId];
            y[bestId] += 2;
            iy[bestId]++;
        }
        j = 0;
        do {
            iy[j] = (iy[j] ^ -signx[j]) + signx[j];
        } while (++j < N);
        return yy;
    }

    /**
     * Finds the pulses of a two-sample band and their refinement to {@code up} times the resolution
     * ({@code op_pvq_search_N2}).
     *
     * @param X      the shape
     * @param xOff   the index of the first sample
     * @param iy     receives the two pulses
     * @param upIy   receives the refined pulses
     * @param K      the number of pulses
     * @param up     the refinement factor, {@code 2^extra_bits - 1}
     * @param refine receives the refinement in its first entry
     * @return the squared norm of the refined pulses
     */
    private static float opPvqSearchN2(float[] X, int xOff, int[] iy, int[] upIy, int K, int up, int[] refine) {
        var sum = Math.abs(X[xOff]) + Math.abs(X[xOff + 1]);
        if (sum < MathOps.EPSILON) {
            iy[0] = K;
            upIy[0] = up * K;
            iy[1] = upIy[1] = 0;
            refine[0] = 0;
            return K * (float) K * up * up;
        }
        var rcpSum = 1.f / sum;
        iy[0] = (int) Math.floor(.5f + K * X[xOff] * rcpSum);
        upIy[0] = (int) Math.floor(.5f + up * K * X[xOff] * rcpSum);
        upIy[0] = Math.max(up * iy[0] - (up - 1) / 2, Math.min(up * iy[0] + (up - 1) / 2, upIy[0]));
        var offset = upIy[0] - up * iy[0];
        iy[1] = K - Math.abs(iy[0]);
        upIy[1] = up * K - Math.abs(upIy[0]);
        if (X[xOff + 1] < 0) {
            iy[1] = -iy[1];
            upIy[1] = -upIy[1];
            offset = -offset;
        }
        refine[0] = offset;
        return upIy[0] * (float) upIy[0] + upIy[1] * (float) upIy[1];
    }

    /**
     * Rounds {@code K} times the normalized shape to integers summing to {@code K}, each within {@code margin - 1}
     * of {@code up} times the coarse pulses ({@code op_pvq_refine}).
     *
     * @param Xn       the normalized absolute shape
     * @param iy       receives the pulses
     * @param iy0      the coarse pulses, or {@code iy} itself for the coarse search
     * @param K        the number of pulses
     * @param up       the refinement factor
     * @param margin   the allowed distance from the coarse pulses
     * @param N        the vector length
     * @param rounding scratch of at least {@code N} floats
     * @return {@code true} if the search failed
     */
    private static boolean opPvqRefine(float[] Xn, int[] iy, int[] iy0, int K, int up, int margin, int N,
                                       float[] rounding) {
        var iysum = 0;
        for (var i = 0; i < N; i++) {
            var tmp = K * Xn[i];
            iy[i] = (int) Math.floor(.5 + tmp);
            rounding[i] = tmp - iy[i];
        }
        if (iy != iy0) {
            for (var i = 0; i < N; i++) {
                iy[i] = Math.min(up * iy0[i] + up - 1, Math.max(up * iy0[i] - up + 1, iy[i]));
            }
        }
        for (var i = 0; i < N; i++) {
            iysum += iy[i];
        }
        if (Math.abs(iysum - K) > 32) {
            return true;
        }
        var dir = iysum < K ? 1 : -1;
        while (iysum != K) {
            float roundval = -1000000 * dir;
            var roundpos = 0;
            for (var i = 0; i < N; i++) {
                if ((rounding[i] - roundval) * dir > 0 && Math.abs(iy[i] - up * iy0[i]) < margin - 1
                        && !(dir == -1 && iy[i] == 0)) {
                    roundval = rounding[i];
                    roundpos = i;
                }
            }
            iy[roundpos] += dir;
            rounding[roundpos] -= dir;
            iysum += dir;
        }
        return false;
    }

    /**
     * Finds the pulses of a band and their refinement to {@code up} times the resolution
     * ({@code op_pvq_search_extra}).
     *
     * @param X       the shape
     * @param xOff    the index of the first sample
     * @param iy      receives the pulses
     * @param K       the number of pulses
     * @param up      the refinement factor
     * @param N       the vector length
     * @param scratch the refined pulses and their refinements, and the search scratch
     * @return the squared norm of the refined pulses
     */
    private static float opPvqSearchExtra(float[] X, int xOff, int[] iy, int K, int up, int N, Scratch scratch) {
        var upIy = scratch.upIy;
        var refine = scratch.refine;
        var Xn = scratch.xn;
        var sum = 0f;
        var failed = false;
        float yy = 0;
        for (var i = 0; i < N; i++) {
            sum += Math.abs(X[xOff + i]);
        }
        if (sum < MathOps.EPSILON) {
            failed = true;
        } else {
            var rcpSum = 1.f / sum;
            for (var i = 0; i < N; i++) {
                Xn[i] = Math.abs(X[xOff + i]) * rcpSum;
            }
        }
        failed = failed || opPvqRefine(Xn, iy, iy, K, 1, K + 1, N, scratch.rounding);
        failed = failed || opPvqRefine(Xn, upIy, iy, up * K, up, up, N, scratch.rounding);
        if (failed) {
            iy[0] = K;
            for (var i = 1; i < N; i++) {
                iy[i] = 0;
            }
            upIy[0] = up * K;
            for (var i = 1; i < N; i++) {
                upIy[i] = 0;
            }
        }
        for (var i = 0; i < N; i++) {
            yy += upIy[i] * (float) upIy[i];
            if (X[xOff + i] < 0) {
                iy[i] = -iy[i];
                upIy[i] = -upIy[i];
            }
            refine[i] = upIy[i] - up * iy[i];
        }
        return yy;
    }

    /**
     * Encodes a pulse refinement, cheaper for the small values that are more likely ({@code ec_enc_refine}).
     *
     * @param enc        the extension coder
     * @param refine     the refinement
     * @param up         the refinement factor
     * @param extraBits  the refinement resolution
     * @param useEntropy whether to code the size flag with a skewed probability
     */
    private static void encRefine(RangeEncoder enc, int refine, int up, int extraBits, boolean useEntropy) {
        var large = Math.abs(refine) > up / 2 ? 1 : 0;
        enc.encBitLogp(large, useEntropy ? 3 : 1);
        if (large != 0) {
            enc.encBits(refine < 0 ? 1 : 0, 1);
            enc.encBits(Math.abs(refine) - up / 2 - 1, extraBits - 1);
        } else {
            enc.encBits(refine + up / 2, extraBits);
        }
    }

    /**
     * Decodes a pulse refinement ({@code ec_dec_refine}).
     *
     * @param dec        the extension decoder
     * @param up         the refinement factor
     * @param extraBits  the refinement resolution
     * @param useEntropy whether the size flag has a skewed probability
     * @return the refinement
     */
    private static int decRefine(RangeDecoder dec, int up, int extraBits, boolean useEntropy) {
        int refine;
        var large = dec.decBitLogp(useEntropy ? 3 : 1);
        if (large != 0) {
            var sign = dec.decBits(1);
            refine = dec.decBits(extraBits - 1) + up / 2 + 1;
            if (sign != 0) {
                refine = -refine;
            }
        } else {
            refine = dec.decBits(extraBits) - up / 2;
        }
        return refine;
    }

    /**
     * Returns whether the extension payload has room to code the refinements with entropy
     * ({@code use_entropy}).
     *
     * @param ec        the extension coder
     * @param N         the vector length
     * @param extraBits the refinement resolution
     * @return {@code true} to code the size flags with a skewed probability
     */
    private static boolean useEntropy(EntropyCoder ec, int N, int extraBits) {
        return Integer.compareUnsigned(ec.storage * 8 - ec.tell(), (N - 1) * (extraBits + 3) + 1) > 0;
    }

    /**
     * Quantizes a band shape with {@code K} pulses and encodes it ({@code alg_quant}); with at least two extra bits
     * the extension coder refines the pulses to {@code 2^extraBits - 1} times the resolution.
     *
     * @param X         the unit-norm shape; replaced by its reconstruction when {@code resynth}
     * @param xOff      the index of the first sample
     * @param N         the vector length, at least 2
     * @param K         the number of pulses, positive
     * @param spread    the spreading decision
     * @param B         the number of interleaved short blocks
     * @param enc       the range encoder
     * @param gain      the reconstruction norm
     * @param resynth   nonzero to reconstruct the quantized shape in {@code X}
     * @param extEnc    the extension encoder, used when {@code extraBits >= 2}
     * @param extraBits the refinement resolution, 0 without the extension
     * @param iy        scratch of at least {@code N + 3} ints
     * @param y         scratch of at least {@code N} floats
     * @param signx     scratch of at least {@code N} ints
     * @param scratch   the refinement scratch
     * @return the collapse mask of the short blocks
     */
    public static int algQuant(float[] X, int xOff, int N, int K, int spread, int B, RangeEncoder enc, float gain,
                               int resynth, RangeEncoder extEnc, int extraBits, int[] iy, float[] y, int[] signx,
                               Scratch scratch) {
        expRotation(X, xOff, N, 1, B, K, spread);
        int collapseMask;
        if (N == 2 && extraBits >= 2) {
            var upIy = scratch.upIy;
            var up = (1 << extraBits) - 1;
            var yy = opPvqSearchN2(X, xOff, iy, upIy, K, up, scratch.refine);
            collapseMask = extractCollapseMask(upIy, N, B);
            Cwrs.encodePulses(iy, 0, N, K, enc);
            extEnc.encUint(scratch.refine[0] + (up - 1) / 2, up);
            if (resynth != 0) {
                normalizeResidual(upIy, X, xOff, N, yy, gain);
            }
        } else if (extraBits >= 2) {
            var upIy = scratch.upIy;
            var up = (1 << extraBits) - 1;
            var yy = opPvqSearchExtra(X, xOff, iy, K, up, N, scratch);
            collapseMask = extractCollapseMask(upIy, N, B);
            Cwrs.encodePulses(iy, 0, N, K, enc);
            var entropy = useEntropy(extEnc, N, extraBits);
            for (var i = 0; i < N - 1; i++) {
                encRefine(extEnc, scratch.refine[i], up, extraBits, entropy);
            }
            if (iy[N - 1] == 0) {
                extEnc.encBits(upIy[N - 1] < 0 ? 1 : 0, 1);
            }
            if (resynth != 0) {
                normalizeResidual(upIy, X, xOff, N, yy, gain);
            }
        } else {
            var yy = opPvqSearch(X, xOff, iy, K, N, y, signx);
            collapseMask = extractCollapseMask(iy, N, B);
            Cwrs.encodePulses(iy, 0, N, K, enc);
            if (resynth != 0) {
                normalizeResidual(iy, X, xOff, N, yy, gain);
            }
        }
        if (resynth != 0) {
            expRotation(X, xOff, N, -1, B, K, spread);
        }
        return collapseMask;
    }

    /**
     * Decodes a band shape with {@code K} pulses ({@code alg_unquant}); with at least two extra bits the extension
     * decoder refines the pulses.
     *
     * @param X         receives the shape
     * @param xOff      the index of the first sample
     * @param N         the vector length, at least 2
     * @param K         the number of pulses, positive
     * @param spread    the spreading decision
     * @param B         the number of interleaved short blocks
     * @param dec       the range decoder
     * @param gain      the reconstruction norm
     * @param extDec    the extension decoder, used when {@code extraBits >= 2}
     * @param extraBits the refinement resolution, 0 without the extension
     * @param iy        scratch of at least {@code N} ints
     * @param scratch   the refinement scratch
     * @return the collapse mask of the short blocks
     */
    public static int algUnquant(float[] X, int xOff, int N, int K, int spread, int B, RangeDecoder dec, float gain,
                                 RangeDecoder extDec, int extraBits, int[] iy, Scratch scratch) {
        var Ryy = Cwrs.decodePulses(iy, 0, N, K, dec);
        if (N == 2 && extraBits >= 2) {
            var up = (1 << extraBits) - 1;
            var refine = extDec.decUint(up) - (up - 1) / 2;
            iy[0] *= up;
            iy[1] *= up;
            if (iy[1] == 0) {
                iy[1] = iy[0] > 0 ? -refine : refine;
                iy[0] += refine * (long) iy[0] > 0 ? -refine : refine;
            } else if (iy[1] > 0) {
                iy[0] += refine;
                iy[1] -= refine * (iy[0] > 0 ? 1 : -1);
            } else {
                iy[0] -= refine;
                iy[1] -= refine * (iy[0] > 0 ? 1 : -1);
            }
            Ryy = iy[0] * (float) iy[0] + iy[1] * (float) iy[1];
        } else if (extraBits >= 2) {
            var refine = scratch.refine;
            var up = (1 << extraBits) - 1;
            var entropy = useEntropy(extDec, N, extraBits);
            for (var i = 0; i < N - 1; i++) {
                refine[i] = decRefine(extDec, up, extraBits, entropy);
            }
            var sign = iy[N - 1] == 0 ? extDec.decBits(1) != 0 : iy[N - 1] < 0;
            for (var i = 0; i < N - 1; i++) {
                iy[i] = iy[i] * up + refine[i];
            }
            iy[N - 1] = up * K;
            for (var i = 0; i < N - 1; i++) {
                iy[N - 1] -= Math.abs(iy[i]);
            }
            if (sign) {
                iy[N - 1] = -iy[N - 1];
            }
            float yy64 = 0;
            for (var i = 0; i < N; i++) {
                yy64 += iy[i] * (float) iy[i];
            }
            Ryy = yy64;
        }
        normalizeResidual(iy, X, xOff, N, Ryy, gain);
        expRotation(X, xOff, N, -1, B, K, spread);
        return extractCollapseMask(iy, N, B);
    }

    /**
     * Rebuilds a band from the cube-face coordinates of the cubic quantizer, scaled to norm {@code gain}
     * ({@code cubic_synthesis}).
     *
     * @param X    receives the shape
     * @param xOff the index of the first sample
     * @param iy   the coordinates
     * @param N    the vector length
     * @param K    the number of levels per coordinate
     * @param face the coordinate on the cube face
     * @param sign whether the face is the negative one
     * @param gain the reconstruction norm
     */
    private static void cubicSynthesis(float[] X, int xOff, int[] iy, int N, int K, int face, boolean sign,
                                       float gain) {
        var sum = 0f;
        for (var i = 0; i < N; i++) {
            X[xOff + i] = (1 + 2 * iy[i]) - K;
        }
        X[xOff + face] = sign ? -K : K;
        for (var i = 0; i < N; i++) {
            sum += X[xOff + i] * X[xOff + i];
        }
        var mag = (float) (1.f / Math.sqrt(sum));
        for (var i = 0; i < N; i++) {
            X[xOff + i] *= mag * gain;
        }
    }

    /**
     * Quantizes an extra band of the quality extension on the surface of a cube with {@code 2^res} levels per
     * coordinate and encodes it ({@code cubic_quant}).
     *
     * @param X       the unit-norm shape; replaced by its reconstruction when {@code resynth}
     * @param xOff    the index of the first sample
     * @param N       the vector length
     * @param res     the resolution in bits
     * @param B       the number of interleaved short blocks
     * @param enc     the range encoder
     * @param gain    the reconstruction norm
     * @param resynth nonzero to reconstruct the quantized shape in {@code X}
     * @param iy      scratch of at least {@code N} ints
     * @return the collapse mask of the short blocks
     */
    public static int cubicQuant(float[] X, int xOff, int N, int res, int B, RangeEncoder enc, float gain, int resynth,
                                 int[] iy) {
        var face = 0;
        var K = 1 << res;
        if (B != 1) {
            K = Math.max(1, K - 1);
        }
        if (K == 1) {
            if (resynth != 0) {
                java.util.Arrays.fill(X, xOff, xOff + N, 0);
            }
            return 0;
        }
        float faceval = -1;
        for (var i = 0; i < N; i++) {
            if (Math.abs(X[xOff + i]) > faceval) {
                faceval = Math.abs(X[xOff + i]);
                face = i;
            }
        }
        var sign = X[xOff + face] < 0;
        enc.encUint(face, N);
        enc.encBits(sign ? 1 : 0, 1);
        var norm = .5f * K / (faceval + 1e-15f);
        for (var i = 0; i < N; i++) {
            iy[i] = Math.min(K - 1, (int) Math.floor((X[xOff + i] + faceval) * norm));
        }
        for (var i = 0; i < N; i++) {
            if (i != face) {
                enc.encBits(iy[i], res);
            }
        }
        if (resynth != 0) {
            cubicSynthesis(X, xOff, iy, N, K, face, sign, gain);
        }
        return (1 << B) - 1;
    }

    /**
     * Decodes an extra band of the quality extension coded by {@link #cubicQuant} ({@code cubic_unquant}).
     *
     * @param X    receives the shape
     * @param xOff the index of the first sample
     * @param N    the vector length
     * @param res  the resolution in bits
     * @param B    the number of interleaved short blocks
     * @param dec  the range decoder
     * @param gain the reconstruction norm
     * @param iy   scratch of at least {@code N} ints
     * @return the collapse mask of the short blocks
     */
    public static int cubicUnquant(float[] X, int xOff, int N, int res, int B, RangeDecoder dec, float gain, int[] iy) {
        var K = 1 << res;
        if (B != 1) {
            K = Math.max(1, K - 1);
        }
        if (K == 1) {
            java.util.Arrays.fill(X, xOff, xOff + N, 0);
            return 0;
        }
        var face = dec.decUint(N);
        var sign = dec.decBits(1) != 0;
        for (var i = 0; i < N; i++) {
            if (i != face) {
                iy[i] = dec.decBits(res);
            }
        }
        iy[face] = 0;
        cubicSynthesis(X, xOff, iy, N, K, face, sign, gain);
        return (1 << B) - 1;
    }

    /**
     * Scales a vector to norm {@code gain} ({@code renormalise_vector}).
     *
     * @param X    the vector
     * @param xOff the index of the first sample
     * @param N    the vector length
     * @param gain the target norm
     */
    public static void renormalizeVector(float[] X, int xOff, int N, float gain) {
        var E = MathOps.EPSILON + Pitch.celtInnerProd(X, xOff, X, xOff, N);
        var g = MathOps.celtRsqrt(E) * gain;
        for (var i = 0; i < N; i++) {
            X[xOff + i] = g * X[xOff + i];
        }
    }

    /**
     * Returns the angle between the mid and side (or the two halves) of a band, in Q30 units of
     * a quarter turn ({@code stereo_itheta}).
     *
     * @param X      the first vector
     * @param xOff   the index of the first sample of {@code X}
     * @param Y      the second vector
     * @param yOff   the index of the first sample of {@code Y}
     * @param stereo nonzero when {@code X} and {@code Y} are left and right channels
     * @param N      the vector length
     * @return the angle, 0 to {@code 1 << 30}
     */
    public static int stereoItheta(float[] X, int xOff, float[] Y, int yOff, int stereo, int N) {
        float mid, side;
        float Emid, Eside;
        Emid = Eside = 0;
        if (stereo != 0) {
            for (var i = 0; i < N; i++) {
                var m = X[xOff + i] + Y[yOff + i];
                var s = X[xOff + i] - Y[yOff + i];
                Emid = Emid + m * m;
                Eside = Eside + s * s;
            }
        } else {
            Emid += Pitch.celtInnerProd(X, xOff, X, xOff, N);
            Eside += Pitch.celtInnerProd(Y, yOff, Y, yOff, N);
        }
        mid = MathOps.celtSqrt(Emid);
        side = MathOps.celtSqrt(Eside);
        return (int) Math.floor(.5f + 65536.f * 16384 * MathOps.celtAtan2pNorm(side, mid));
    }
}
