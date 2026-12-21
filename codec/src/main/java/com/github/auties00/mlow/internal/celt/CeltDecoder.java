/* Ports libopus 1.6.1 (celt/celt_decoder.c) through Smalt 1.0.0 (CeltDecoder.java). Copyright Xiph.Org
   Foundation, CSIRO and Jean-Marc Valin; BSD 3-Clause License. Copyright Smalt authors; MIT. Modified for mlow: per
   spec/decoder/celt.md, the concealment, the history shift and the concealment's state follow the CELT decoder of
   the WhatsApp Web voip module (the libopus 1.4 shape: no deep concealment, no quality extension, the concealed
   overlap filtered and folded at the loss, the energy safety after a loss absent). */
package com.github.auties00.mlow.internal.celt;

import com.github.auties00.mlow.internal.bitstream.RangeDecoder;
import com.github.auties00.mlow.internal.bitstream.EntropyCoder;

import java.util.Arrays;

/**
 * Decodes CELT frames (RFC 6716 section 4.3) at the 48 kHz mode, decimated to the output rate, with the pitch-based
 * and noise-based concealment, as the CELT decoder of the module does.
 *
 * <p>Output samples are floats nominally in {@code [-1, 1]}. Any byte sequence decodes without failing. Instances
 * are not thread-safe.
 */
public final class CeltDecoder {
    /** The length of the decoded history kept per channel. */
    static final int DECODE_BUFFER_SIZE = 2048;
    private static final int PLC_PITCH_LAG_MAX = 720;
    private static final int PLC_PITCH_LAG_MIN = 100;
    private static final float VERY_SMALL = 1e-30f;
    private static final float SCALEOUT = 1 / MathOps.CELT_SIG_SCALE;
    private static final int LPC_ORDER = CeltLpc.CELT_LPC_ORDER;
    private static final int MAX_PERIOD = Celt.MAX_PERIOD;

    private final CeltMode mode = CeltMode.MODE_48000_960;
    private final int overlap = mode.overlap;
    private final int channels;
    private int streamChannels;
    private final int downsample;
    private int start;
    private int end;
    private int disableInv;

    private int rng;
    private int lastPitchIndex;
    private int lossDuration;
    private int skipPlc;
    private int postfilterPeriod;
    private int postfilterPeriodOld;
    private float postfilterGain;
    private float postfilterGainOld;
    private int postfilterTapset;
    private int postfilterTapsetOld;
    private final float[] preemphMem = new float[2];
    private final float[] decodeMem;
    private final float[] lpc;
    private final float[] oldBandE;
    private final float[] oldLogE;
    private final float[] oldLogE2;
    private final float[] backgroundLogE;

    private final RangeDecoder ownDec = new RangeDecoder();
    private final Bands bands = new Bands(mode);
    private final Pitch.Scratch pitchScratch = new Pitch.Scratch();
    private final float[] x;
    private final float[] freq;
    private final float[] mdctScratch;
    private final float[] deemphScratch;
    private final int[] fineQuant;
    private final int[] pulses;
    private final int[] cap;
    private final int[] offsets;
    private final int[] finePriority;
    private final int[] tfRes;
    private final int[] collapseMasks;
    private final int[][] allocScratch;
    private final int[] intensityOut = new int[1];
    private final int[] dualStereoOut = new int[1];
    private final int[] balanceOut = new int[1];
    private final float[] lpPitchBuf = new float[DECODE_BUFFER_SIZE >> 1];
    private final float[] exc = new float[MAX_PERIOD + LPC_ORDER];
    private final float[] firTmp = new float[MAX_PERIOD];
    private final float[] ac = new float[LPC_ORDER + 1];
    private final float[] lpcMem = new float[LPC_ORDER];
    private final float[] etmp;
    private final float[] firNum = new float[LPC_ORDER];
    private final float[] firSum = new float[4];
    private final float[] iirDen = new float[LPC_ORDER];
    private final float[] iirY = new float[(mode.shortMdctSize << mode.maxLM) + mode.overlap + LPC_ORDER];
    private final float[] autocorrScratch = new float[MAX_PERIOD];

    /**
     * Creates a decoder.
     *
     * @param rate the output rate: 8000, 12000, 16000, 24000 or 48000
     * @param channels the output channels, 1 or 2
     */
    public CeltDecoder(int rate, int channels) {
        this.channels = channels;
        this.streamChannels = channels;
        this.downsample = Celt.resamplingFactor(rate);
        this.start = 0;
        this.end = mode.effEBands;
        this.disableInv = channels == 1 ? 1 : 0;
        var nb = mode.nbEBands;
        var maxN = mode.shortMdctSize << mode.maxLM;
        decodeMem = new float[channels * (DECODE_BUFFER_SIZE + overlap)];
        lpc = new float[channels * LPC_ORDER];
        oldBandE = new float[2 * nb];
        oldLogE = new float[2 * nb];
        oldLogE2 = new float[2 * nb];
        backgroundLogE = new float[2 * nb];
        x = new float[2 * maxN];
        freq = new float[maxN];
        deemphScratch = new float[maxN];
        mdctScratch = new float[maxN];
        fineQuant = new int[nb];
        pulses = new int[nb];
        cap = new int[nb];
        offsets = new int[nb];
        finePriority = new int[nb];
        tfRes = new int[nb];
        collapseMasks = new int[2 * nb];
        allocScratch = new int[][]{new int[nb], new int[nb], new int[nb], new int[nb]};
        etmp = new float[overlap];
        resetState();
    }

    private int memOffset(int c) {
        return c * (DECODE_BUFFER_SIZE + overlap);
    }

    /**
     * Clears the decoder's history ({@code OPUS_RESET_STATE}): everything from the range coder state on, the
     * previous energies at -28, and the pitch-based concealment skipped until a frame decodes.
     */
    public void resetState() {
        rng = 0;
        lastPitchIndex = 0;
        lossDuration = 0;
        postfilterPeriod = 0;
        postfilterPeriodOld = 0;
        postfilterGain = 0;
        postfilterGainOld = 0;
        postfilterTapset = 0;
        postfilterTapsetOld = 0;
        preemphMem[0] = 0;
        preemphMem[1] = 0;
        Arrays.fill(decodeMem, 0);
        Arrays.fill(lpc, 0);
        Arrays.fill(oldBandE, 0);
        Arrays.fill(backgroundLogE, 0);
        for (var i = 0; i < 2 * mode.nbEBands; i++) {
            oldLogE[i] = -28.f;
            oldLogE2[i] = -28.f;
        }
        skipPlc = 1;
    }

    /**
     * Copies the state of another decoder of the same rate and channels.
     *
     * @param o the decoder to copy
     */
    public void copyFrom(CeltDecoder o) {
        streamChannels = o.streamChannels;
        start = o.start;
        end = o.end;
        disableInv = o.disableInv;
        rng = o.rng;
        lastPitchIndex = o.lastPitchIndex;
        lossDuration = o.lossDuration;
        skipPlc = o.skipPlc;
        postfilterPeriod = o.postfilterPeriod;
        postfilterPeriodOld = o.postfilterPeriodOld;
        postfilterGain = o.postfilterGain;
        postfilterGainOld = o.postfilterGainOld;
        postfilterTapset = o.postfilterTapset;
        postfilterTapsetOld = o.postfilterTapsetOld;
        System.arraycopy(o.preemphMem, 0, preemphMem, 0, 2);
        System.arraycopy(o.decodeMem, 0, decodeMem, 0, decodeMem.length);
        System.arraycopy(o.lpc, 0, lpc, 0, lpc.length);
        System.arraycopy(o.oldBandE, 0, oldBandE, 0, oldBandE.length);
        System.arraycopy(o.oldLogE, 0, oldLogE, 0, oldLogE.length);
        System.arraycopy(o.oldLogE2, 0, oldLogE2, 0, oldLogE2.length);
        System.arraycopy(o.backgroundLogE, 0, backgroundLogE, 0, backgroundLogE.length);
    }

    /**
     * Sets the first coded band ({@code CELT_SET_START_BAND}).
     *
     * @param value the band
     */
    public void setStartBand(int value) {
        start = value;
    }

    /**
     * Sets the end band ({@code CELT_SET_END_BAND}).
     *
     * @param value the band
     */
    public void setEndBand(int value) {
        end = value;
    }

    /**
     * Sets the number of coded channels ({@code CELT_SET_CHANNELS}).
     *
     * @param value 1 or 2
     */
    public void setChannels(int value) {
        streamChannels = value;
    }

    /**
     * Returns the range coder state after the last frame ({@code OPUS_GET_FINAL_RANGE}).
     *
     * @return the final range
     */
    public int finalRange() {
        return rng;
    }

    /**
     * Returns the overlap window of the 48 kHz mode.
     *
     * @return the window, 120 floats
     */
    public float[] window() {
        return mode.window;
    }

    private void deemphasis(int in0, int in1, float[] pcm, int pcmOff, int N, int C) {
        var coef0 = mode.preemph[0];
        var ds = downsample;
        if (ds == 1 && C == 2) {
            var m0 = preemphMem[0];
            var m1 = preemphMem[1];
            for (var j = 0; j < N; j++) {
                var tmp0 = decodeMem[in0 + j] + VERY_SMALL + m0;
                var tmp1 = decodeMem[in1 + j] + VERY_SMALL + m1;
                m0 = coef0 * tmp0;
                m1 = coef0 * tmp1;
                pcm[pcmOff + 2 * j] = tmp0 * SCALEOUT;
                pcm[pcmOff + 2 * j + 1] = tmp1 * SCALEOUT;
            }
            preemphMem[0] = m0;
            preemphMem[1] = m1;
            return;
        }
        var nd = N / ds;
        var c = 0;
        do {
            var m = preemphMem[c];
            var in = c == 0 ? in0 : in1;
            var y = pcmOff + c;
            if (ds > 1) {
                for (var j = 0; j < N; j++) {
                    var tmp = decodeMem[in + j] + VERY_SMALL + m;
                    m = coef0 * tmp;
                    deemphScratch[j] = tmp;
                }
                preemphMem[c] = m;
                for (var j = 0; j < nd; j++) {
                    pcm[y + j * C] = deemphScratch[j * ds] * SCALEOUT;
                }
            } else {
                for (var j = 0; j < N; j++) {
                    var tmp = decodeMem[in + j] + VERY_SMALL + m;
                    m = coef0 * tmp;
                    pcm[y + j * C] = tmp * SCALEOUT;
                }
                preemphMem[c] = m;
            }
        } while (++c < C);
    }

    private void synthesis(int outSyn0, int outSyn1, int start, int effEnd, int C, int CC, int isTransient, int LM,
                           int silence) {
        var nbEBands = mode.nbEBands;
        var N = mode.shortMdctSize << LM;
        var out = decodeMem;
        var M = 1 << LM;
        int B;
        int NB;
        int shift;
        if (isTransient != 0) {
            B = M;
            NB = mode.shortMdctSize;
            shift = mode.maxLM;
        } else {
            B = 1;
            NB = mode.shortMdctSize << LM;
            shift = mode.maxLM - LM;
        }
        if (CC == 2 && C == 1) {
            Bands.denormalizeBands(mode, x, 0, freq, 0, oldBandE, 0, start, effEnd, M, downsample, silence);
            var freq2 = outSyn1 + overlap / 2;
            System.arraycopy(freq, 0, out, freq2, N);
            for (var b = 0; b < B; b++) {
                Mdct.cltMdctBackward(mode.mdct, out, freq2 + b, out, outSyn0 + NB * b, mode.window, overlap, shift, B,
                        mdctScratch);
            }
            for (var b = 0; b < B; b++) {
                Mdct.cltMdctBackward(mode.mdct, freq, b, out, outSyn1 + NB * b, mode.window, overlap, shift, B,
                        mdctScratch);
            }
        } else if (CC == 1 && C == 2) {
            var freq2 = outSyn0 + overlap / 2;
            Bands.denormalizeBands(mode, x, 0, freq, 0, oldBandE, 0, start, effEnd, M, downsample, silence);
            Bands.denormalizeBands(mode, x, N, out, freq2, oldBandE, nbEBands, start, effEnd, M, downsample,
                    silence);
            for (var i = 0; i < N; i++) {
                freq[i] = .5f * freq[i] + .5f * out[freq2 + i];
            }
            for (var b = 0; b < B; b++) {
                Mdct.cltMdctBackward(mode.mdct, freq, b, out, outSyn0 + NB * b, mode.window, overlap, shift, B,
                        mdctScratch);
            }
        } else {
            var c = 0;
            do {
                Bands.denormalizeBands(mode, x, c * N, freq, 0, oldBandE, c * nbEBands, start, effEnd, M, downsample,
                        silence);
                var outSyn = c == 0 ? outSyn0 : outSyn1;
                for (var b = 0; b < B; b++) {
                    Mdct.cltMdctBackward(mode.mdct, freq, b, out, outSyn + NB * b, mode.window, overlap, shift, B,
                            mdctScratch);
                }
            } while (++c < CC);
        }
    }

    private static void tfDecode(int start, int end, int isTransient, int[] tfRes, int LM, RangeDecoder dec) {
        var budget = dec.storage * 8;
        var tell = dec.tell();
        var logp = isTransient != 0 ? 2 : 4;
        var tfSelectRsv = LM > 0 && Integer.compareUnsigned(tell + logp + 1, budget) <= 0 ? 1 : 0;
        budget -= tfSelectRsv;
        var tfChanged = 0;
        var curr = 0;
        for (var i = start; i < end; i++) {
            if (Integer.compareUnsigned(tell + logp, budget) <= 0) {
                curr ^= dec.decBitLogp(logp);
                tell = dec.tell();
                tfChanged |= curr;
            }
            tfRes[i] = curr;
            logp = isTransient != 0 ? 4 : 5;
        }
        var tfSelect = 0;
        if (tfSelectRsv != 0 && Celt.TF_SELECT_TABLE[LM][4 * isTransient + tfChanged]
                != Celt.TF_SELECT_TABLE[LM][4 * isTransient + 2 + tfChanged]) {
            tfSelect = dec.decBitLogp(1);
        }
        for (var i = start; i < end; i++) {
            tfRes[i] = Celt.TF_SELECT_TABLE[LM][4 * isTransient + 2 * tfSelect + tfRes[i]];
        }
    }

    /**
     * Conceals a lost frame: noise at the decaying band energies after 40 short blocks of loss, in a hybrid frame,
     * before any frame has decoded since a reset, or when only one frame decoded since the last loss; otherwise the
     * last pitch period extrapolated through the history's LPC filter and faded, with the overlap pre-filtered and
     * folded for the next frame.
     */
    private void decodeLost(int N, int LM) {
        var C = channels;
        var nbEBands = mode.nbEBands;
        var eBands = mode.eBands;
        var outSyn0 = memOffset(0) + DECODE_BUFFER_SIZE - N;
        var outSyn1 = memOffset(C > 1 ? 1 : 0) + DECODE_BUFFER_SIZE - N;
        var st = start;
        if (st != 0 || lossDuration >= 40 || skipPlc != 0) {
            var effEnd = Math.max(st, Math.min(end, mode.effEBands));
            var c = 0;
            do {
                var dm = memOffset(c);
                System.arraycopy(decodeMem, dm + N, decodeMem, dm, DECODE_BUFFER_SIZE - N + (overlap >> 1));
            } while (++c < C);
            var decay = lossDuration == 0 ? 1.5f : .5f;
            c = 0;
            do {
                for (var i = st; i < end; i++) {
                    var idx = c * nbEBands + i;
                    var e = oldBandE[idx] - decay;
                    oldBandE[idx] = e < backgroundLogE[idx] ? backgroundLogE[idx] : e;
                }
            } while (++c < C);
            var seed = rng;
            for (c = 0; c < C; c++) {
                for (var i = st; i < effEnd; i++) {
                    var boffs = N * c + (eBands[i] << LM);
                    var blen = (eBands[i + 1] - eBands[i]) << LM;
                    for (var j = 0; j < blen; j++) {
                        seed = Bands.celtLcgRand(seed);
                        x[boffs + j] = (float) (seed >> 20);
                    }
                    Vq.renormalizeVector(x, boffs, blen, 1.0f);
                }
            }
            rng = seed;
            synthesis(outSyn0, outSyn1, st, effEnd, C, C, 0, LM, 0);
        } else {
            var window = mode.window;
            float fade;
            int pitchIndex;
            if (lossDuration == 0) {
                Pitch.pitchDownsample(decodeMem, memOffset(0), memOffset(C > 1 ? 1 : 0), lpPitchBuf,
                        DECODE_BUFFER_SIZE, C, pitchScratch);
                pitchIndex = PLC_PITCH_LAG_MAX - Pitch.pitchSearch(lpPitchBuf, PLC_PITCH_LAG_MAX >> 1, lpPitchBuf, 0,
                        DECODE_BUFFER_SIZE - PLC_PITCH_LAG_MAX, PLC_PITCH_LAG_MAX - PLC_PITCH_LAG_MIN, pitchScratch);
                lastPitchIndex = pitchIndex;
                fade = 1.0f;
            } else {
                pitchIndex = lastPitchIndex;
                fade = .8f;
            }
            var excLength = Math.min(2 * pitchIndex, MAX_PERIOD);
            var decayLength = excLength >> 1;
            var extrapolationLen = N + overlap;
            var c = 0;
            do {
                var buf = memOffset(c);
                System.arraycopy(decodeMem, buf + DECODE_BUFFER_SIZE - MAX_PERIOD - LPC_ORDER, exc, 0,
                        MAX_PERIOD + LPC_ORDER);
                if (lossDuration == 0) {
                    CeltLpc.celtAutocorr(exc, LPC_ORDER, ac, window, overlap, LPC_ORDER, MAX_PERIOD,
                            autocorrScratch);
                    ac[0] *= 1.0001f;
                    for (var i = 1; i <= LPC_ORDER; i++) {
                        ac[i] -= ac[i] * (0.008f * 0.008f) * i * i;
                    }
                    CeltLpc.celtLpc(lpc, c * LPC_ORDER, ac, LPC_ORDER);
                }
                CeltLpc.celtFir(exc, LPC_ORDER + MAX_PERIOD - excLength, lpc, c * LPC_ORDER, firTmp, 0, excLength,
                        LPC_ORDER, firNum, firSum);
                System.arraycopy(firTmp, 0, exc, LPC_ORDER + MAX_PERIOD - excLength, excLength);
                var e1 = 1f;
                var e2 = 1f;
                for (var i = 0; i < Math.max(1, decayLength); i++) {
                    var e = exc[LPC_ORDER + MAX_PERIOD - excLength + i];
                    e2 += e * e;
                    e = exc[LPC_ORDER + MAX_PERIOD - decayLength + i];
                    e1 += e * e;
                }
                var decay = MathOps.celtSqrt((e1 < e2 ? e1 : e2) / e2);
                System.arraycopy(decodeMem, buf + N, decodeMem, buf, DECODE_BUFFER_SIZE - N);
                var extrapolationOffset = MAX_PERIOD - pitchIndex;
                var attenuation = fade * decay;
                var s1 = 0f;
                for (int i = 0, j = 0; i < extrapolationLen; i++, j++) {
                    if (j >= pitchIndex) {
                        j -= pitchIndex;
                        attenuation = attenuation * decay;
                    }
                    decodeMem[buf + DECODE_BUFFER_SIZE - N + i] = attenuation
                            * exc[LPC_ORDER + extrapolationOffset + j];
                    var tmp = decodeMem[buf + DECODE_BUFFER_SIZE - MAX_PERIOD - N + extrapolationOffset + j];
                    s1 += tmp * tmp;
                }
                for (var i = 0; i < LPC_ORDER; i++) {
                    lpcMem[i] = decodeMem[buf + DECODE_BUFFER_SIZE - N - 1 - i];
                }
                CeltLpc.celtIir(decodeMem, buf + DECODE_BUFFER_SIZE - N, lpc, c * LPC_ORDER, decodeMem,
                        buf + DECODE_BUFFER_SIZE - N, extrapolationLen, LPC_ORDER, lpcMem, iirDen, iirY, firSum);
                var s2 = 0f;
                for (var i = 0; i < extrapolationLen; i++) {
                    var tmp = decodeMem[buf + DECODE_BUFFER_SIZE - N + i];
                    s2 += tmp * tmp;
                }
                if (!(s1 > 0.2f * s2)) {
                    for (var i = 0; i < extrapolationLen; i++) {
                        decodeMem[buf + DECODE_BUFFER_SIZE - N + i] = 0;
                    }
                } else if (s1 < s2) {
                    var ratio = MathOps.celtSqrt((s1 + 1) / (s2 + 1));
                    var at = buf + DECODE_BUFFER_SIZE - N;
                    for (var i = 0; i < overlap; i++) {
                        var tmpG = 1.0f - window[i] * (1.0f - ratio);
                        decodeMem[at + i] = tmpG * decodeMem[at + i];
                    }
                    for (var i = overlap; i < extrapolationLen; i++) {
                        decodeMem[at + i] = ratio * decodeMem[at + i];
                    }
                }
                // The overlap of the next frame: the concealed signal pre-filtered (the post-filter runs again after
                // the next frame's overlap-add), then folded as the MDCT would fold it.
                Celt.combFilter(etmp, 0, decodeMem, buf + DECODE_BUFFER_SIZE, postfilterPeriod, postfilterPeriod,
                        overlap, -postfilterGain, -postfilterGain, postfilterTapset, postfilterTapset, null, 0);
                for (var i = 0; i < overlap / 2; i++) {
                    decodeMem[buf + DECODE_BUFFER_SIZE + i] = window[i] * etmp[overlap - 1 - i]
                            + window[overlap - i - 1] * etmp[i];
                }
            } while (++c < C);
        }
        lossDuration = Math.min(10000, lossDuration + (1 << LM));
    }

    /**
     * Decodes one frame, or conceals one when {@code data} is {@code null} or at most one byte long.
     *
     * @param data the buffer holding the frame, or {@code null}
     * @param dataOff the index of its first byte
     * @param len its length
     * @param pcm receives the samples, interleaved
     * @param pcmOff the index of the first sample
     * @param frameSize the frame size at the output rate
     * @param dec the range decoder already reading the frame, or {@code null} to start one on {@code data}
     * @return the number of samples per channel, or {@link Celt#OPUS_INTERNAL_ERROR} when the frame used more bits
     * than it holds, or {@link Celt#OPUS_BAD_ARG} for an invalid frame size or length
     */
    public int decode(byte[] data, int dataOff, int len, float[] pcm, int pcmOff, int frameSize, RangeDecoder dec) {
        var CC = channels;
        var C = streamChannels;
        var nbEBands = mode.nbEBands;
        var eBands = mode.eBands;
        var st = start;
        var en = end;
        frameSize *= downsample;
        int LM;
        for (LM = 0; LM <= mode.maxLM; LM++) {
            if (mode.shortMdctSize << LM == frameSize) {
                break;
            }
        }
        if (LM > mode.maxLM) {
            return Celt.OPUS_BAD_ARG;
        }
        var M = 1 << LM;
        if (len < 0 || len > 1275 || pcm == null) {
            return Celt.OPUS_BAD_ARG;
        }
        var N = M * mode.shortMdctSize;
        var outSyn0 = memOffset(0) + DECODE_BUFFER_SIZE - N;
        var outSyn1 = memOffset(CC > 1 ? 1 : 0) + DECODE_BUFFER_SIZE - N;
        var effEnd = Math.min(en, mode.effEBands);
        if (data == null || len <= 1) {
            decodeLost(N, LM);
            deemphasis(outSyn0, outSyn1, pcm, pcmOff, N, CC);
            return frameSize / downsample;
        }
        // After a loss, the pitch-based concealment needs two frames decoded in a row.
        skipPlc = lossDuration != 0 ? 1 : 0;
        if (dec == null) {
            ownDec.init(data, dataOff, len);
            dec = ownDec;
        }
        if (C == 1) {
            for (var i = 0; i < nbEBands; i++) {
                oldBandE[i] = MathOps.max(oldBandE[i], oldBandE[nbEBands + i]);
            }
        }
        var totalBits = len * 8;
        var tell = dec.tell();
        int silence;
        if (tell >= totalBits) {
            silence = 1;
        } else if (tell == 1) {
            silence = dec.decBitLogp(15);
        } else {
            silence = 0;
        }
        if (silence != 0) {
            tell = len * 8;
            dec.nbitsTotal += tell - dec.tell();
        }
        var postfilterGainNew = 0f;
        var postfilterPitchNew = 0;
        var postfilterTapsetNew = 0;
        if (st == 0 && tell + 16 <= totalBits) {
            if (dec.decBitLogp(1) != 0) {
                var octave = dec.decUint(6);
                postfilterPitchNew = (16 << octave) + dec.decBits(4 + octave) - 1;
                var qg = dec.decBits(3);
                if (dec.tell() + 2 <= totalBits) {
                    postfilterTapsetNew = dec.decIcdf(Celt.TAPSET_ICDF, 2);
                }
                postfilterGainNew = .09375f * (qg + 1);
            }
            tell = dec.tell();
        }
        int isTransient;
        if (LM > 0 && tell + 3 <= totalBits) {
            isTransient = dec.decBitLogp(3);
            tell = dec.tell();
        } else {
            isTransient = 0;
        }
        var shortBlocks = isTransient != 0 ? M : 0;
        var intraEner = tell + 3 <= totalBits ? dec.decBitLogp(3) : 0;
        QuantBands.unquantCoarseEnergy(mode, st, en, oldBandE, intraEner, dec, C, LM);
        tfDecode(st, en, isTransient, tfRes, LM, dec);
        tell = dec.tell();
        var spreadDecision = Celt.SPREAD_NORMAL;
        if (tell + 4 <= totalBits) {
            spreadDecision = dec.decIcdf(Celt.SPREAD_ICDF, 5);
        }
        Celt.initCaps(mode, cap, LM, C);
        var dynallocLogp = 6;
        totalBits <<= EntropyCoder.BITRES;
        tell = dec.tellFrac();
        for (var i = st; i < en; i++) {
            var width = C * (eBands[i + 1] - eBands[i]) << LM;
            var quanta = Math.min(width << EntropyCoder.BITRES, Math.max(6 << EntropyCoder.BITRES, width));
            var dynallocLoopLogp = dynallocLogp;
            var boost = 0;
            while (tell + (dynallocLoopLogp << EntropyCoder.BITRES) < totalBits && boost < cap[i]) {
                var flag = dec.decBitLogp(dynallocLoopLogp);
                tell = dec.tellFrac();
                if (flag == 0) {
                    break;
                }
                boost += quanta;
                totalBits -= quanta;
                dynallocLoopLogp = 1;
            }
            offsets[i] = boost;
            if (boost > 0) {
                dynallocLogp = Math.max(2, dynallocLogp - 1);
            }
        }
        var allocTrim = tell + (6 << EntropyCoder.BITRES) <= totalBits ? dec.decIcdf(Celt.TRIM_ICDF, 7) : 5;
        var bits = ((len * 8) << EntropyCoder.BITRES) - dec.tellFrac() - 1;
        var antiCollapseRsv = isTransient != 0 && LM >= 2 && bits >= ((LM + 2) << EntropyCoder.BITRES)
                ? (1 << EntropyCoder.BITRES) : 0;
        bits -= antiCollapseRsv;
        intensityOut[0] = 0;
        dualStereoOut[0] = 0;
        var codedBands = Rate.cltComputeAllocation(mode, st, en, offsets, cap, allocTrim, intensityOut,
                dualStereoOut, bits, balanceOut, pulses, fineQuant, finePriority, C, LM, dec, 0, 0, 0, allocScratch);
        QuantBands.unquantFineEnergy(mode, st, en, oldBandE, fineQuant, dec, C);
        var c = 0;
        do {
            var dm = memOffset(c);
            System.arraycopy(decodeMem, dm + N, decodeMem, dm, DECODE_BUFFER_SIZE - N + (overlap >> 1));
        } while (++c < CC);
        rng = bands.quantAllBands(0, mode, st, en, x, C == 2 ? N : -1, collapseMasks, null, pulses, shortBlocks,
                spreadDecision, dualStereoOut[0], intensityOut[0], tfRes,
                len * (8 << EntropyCoder.BITRES) - antiCollapseRsv, balanceOut[0], dec, LM, codedBands, rng, 0,
                disableInv);
        var antiCollapseOn = 0;
        if (antiCollapseRsv > 0) {
            antiCollapseOn = dec.decBits(1);
        }
        QuantBands.unquantEnergyFinalize(mode, st, en, oldBandE, fineQuant, finePriority, len * 8 - dec.tell(), dec,
                C);
        if (antiCollapseOn != 0) {
            Bands.antiCollapse(mode, x, collapseMasks, LM, C, N, st, en, oldBandE, oldLogE, oldLogE2, pulses, rng);
        }
        if (silence != 0) {
            for (var i = 0; i < C * nbEBands; i++) {
                oldBandE[i] = -28.f;
            }
        }
        synthesis(outSyn0, outSyn1, st, effEnd, C, CC, isTransient, LM, silence);
        c = 0;
        do {
            var outSyn = c == 0 ? outSyn0 : outSyn1;
            postfilterPeriod = Math.max(postfilterPeriod, Celt.COMBFILTER_MINPERIOD);
            postfilterPeriodOld = Math.max(postfilterPeriodOld, Celt.COMBFILTER_MINPERIOD);
            Celt.combFilter(decodeMem, outSyn, decodeMem, outSyn, postfilterPeriodOld, postfilterPeriod,
                    mode.shortMdctSize, postfilterGainOld, postfilterGain, postfilterTapsetOld, postfilterTapset,
                    mode.window, overlap);
            if (LM != 0) {
                Celt.combFilter(decodeMem, outSyn + mode.shortMdctSize, decodeMem, outSyn + mode.shortMdctSize,
                        postfilterPeriod, postfilterPitchNew, N - mode.shortMdctSize, postfilterGain,
                        postfilterGainNew, postfilterTapset, postfilterTapsetNew, mode.window, overlap);
            }
        } while (++c < CC);
        postfilterPeriodOld = postfilterPeriod;
        postfilterGainOld = postfilterGain;
        postfilterTapsetOld = postfilterTapset;
        postfilterPeriod = postfilterPitchNew;
        postfilterGain = postfilterGainNew;
        postfilterTapset = postfilterTapsetNew;
        if (LM != 0) {
            postfilterPeriodOld = postfilterPeriod;
            postfilterGainOld = postfilterGain;
            postfilterTapsetOld = postfilterTapset;
        }
        if (C == 1) {
            System.arraycopy(oldBandE, 0, oldBandE, nbEBands, nbEBands);
        }
        if (isTransient == 0) {
            System.arraycopy(oldLogE, 0, oldLogE2, 0, 2 * nbEBands);
            System.arraycopy(oldBandE, 0, oldLogE, 0, 2 * nbEBands);
        } else {
            for (var i = 0; i < 2 * nbEBands; i++) {
                oldLogE[i] = MathOps.min(oldLogE[i], oldBandE[i]);
            }
        }
        var maxBackgroundIncrease = Math.min(160, lossDuration + M) * 0.001f;
        for (var i = 0; i < 2 * nbEBands; i++) {
            backgroundLogE[i] = MathOps.min(backgroundLogE[i] + maxBackgroundIncrease, oldBandE[i]);
        }
        c = 0;
        do {
            for (var i = 0; i < st; i++) {
                oldBandE[c * nbEBands + i] = 0;
                oldLogE[c * nbEBands + i] = -28.f;
                oldLogE2[c * nbEBands + i] = -28.f;
            }
            for (var i = en; i < nbEBands; i++) {
                oldBandE[c * nbEBands + i] = 0;
                oldLogE[c * nbEBands + i] = -28.f;
                oldLogE2[c * nbEBands + i] = -28.f;
            }
        } while (++c < 2);
        rng = dec.rng;
        deemphasis(outSyn0, outSyn1, pcm, pcmOff, N, CC);
        lossDuration = 0;
        if (dec.tell() > 8 * len) {
            return Celt.OPUS_INTERNAL_ERROR;
        }
        return frameSize / downsample;
    }
}
