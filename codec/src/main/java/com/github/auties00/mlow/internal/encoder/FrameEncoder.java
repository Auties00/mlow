/* Implements MLow per spec/encoder/frame.md. */
package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.internal.bitstream.RangeEncoder;
import com.github.auties00.mlow.internal.decoder.Filters;
import com.github.auties00.mlow.internal.math.Musl;
import com.github.auties00.mlow.internal.resampler.Resampler;
import com.github.auties00.mlow.internal.resampler.ResamplerState;

import java.util.Arrays;

/**
 * The frame encoder of one MLow channel ({@code mlow_encode_frame}): the input's conversion to the internal rate and
 * its high-pass, then per frame of the packet (20 ms, or one 10 ms frame) the LPC analysis of the frame and its
 * subframes, the residual through the analysis filters, the pitch search, the voicing measure, the excitation search
 * and quantization, the store of the frame for in-band redundancy and for comfort noise, the parameter coding and the
 * bit-rate feedback. In-band redundancy of the previous packet's frames is coded first.
 *
 * <p>The fields hold the channel's state from packet to packet and the values of the packet being coded that the
 * stages read; each documents the module's place of it ({@code +N}: offset in the channel state; {@code local +N}:
 * offset in the frame encoder's stack frame). Instances are not thread-safe.
 */
final class FrameEncoder {
    /** The most frames of one packet (120 ms of 20 ms frames). */
    static final int MAX_FRAMES = 6;
    /** The analysis buffer's history before the packet, in samples at 16 kHz. */
    static final int HISTORY = 144;
    /** The most samples of one packet at the internal rate (120 ms at 32 kHz). */
    static final int MAX_PACKET = 3840;
    /** The residual buffer: the pitch search's history, a frame and the lookahead. */
    static final int RESIDUAL = 659;
    /** The index in {@link #residual} where the lookahead of the last frame starts. */
    static final int RESIDUAL_END = 652;
    /** The function-table element of the analysis filter with a given number of taps. */
    static final int KERNEL_FIR = AnalysisFilters.KERNEL_FIR;
    /** The function-table element of the seventeen-tap analysis filter. */
    static final int KERNEL_FIR17 = AnalysisFilters.KERNEL_FIR17;
    /** The bandwidth expansion of the frame's LPC filter, per order. */
    private static final float EXPANSION = 0x1.ff3b64p-1f;
    /** The white-noise correction of the frame's LPC analysis. */
    private static final float NOISE = 0x1.0c6f7ap-21f;
    /** The emphasis of the subframe LPC analysis. */
    private static final float EMPHASIS = -0x1.a3d70ap-1f;
    /** The normalized cutoff of a new channel's input high-pass: 35 Hz over 16000. */
    private static final float INITIAL_W = 0x1.1eb852p-9f;
    /** The high-pass design's two pole pairs, as the module builds them. */
    private static final float[] DESIGN_A = {0x1.74ff08p-1f, 0x1.e776fep-2f};
    private static final float[] DESIGN_B = {-0x1.17489p+2f, 0x1.0e23acp+3f};

    /**
     * The subframe encoder ({@code mlow_encode_subframes}): LSF quantization, the excitation search and the gains of
     * one frame, writing {@link #record} and {@link #highband}.
     */
    interface Subframes {
        void encode(FrameEncoder encoder, EncoderControl control, Vad vad, int frame, boolean continues);

        void reset();

        void copyFrom(Subframes other);
    }

    final Subframes subframes;
    /** The LPC analysis's scratch space. */
    private final LpcAnalysis lpcAnalysis = new LpcAnalysis();
    /** The high band's analysis: its band split here, its indices in the subframe encoder. */
    final HighbandAnalysis band = new HighbandAnalysis();

    // State kept from packet to packet.

    /** The input resampler to the internal rate (+0; its rates in kHz at +284 and +288). */
    final ResamplerState resampler = new ResamplerState();
    /** The input high-pass's numerator, three taps (+312). */
    final float[] highpassB = new float[3];
    /** The input high-pass's denominator, three taps, the first 1 (+300). */
    final float[] highpassA = new float[3];
    /** The cutoff the input high-pass was designed for, in Hz (+324). */
    int highpassCutoff;
    /** The input high-pass's numerator memory (+328) and denominator memory (+336). */
    final float[] highpassMemory = new float[4];
    /** The last 64 input samples of the previous packet at 32 kHz, for the band split (+344). */
    final float[] splitHistory = new float[64];
    /**
     * The high band at 16 kHz of the 32 kHz layout (+9112): 32 samples of the previous packet, then the packet but
     * its last 32 samples.
     */
    final float[] high = new float[32 + MAX_PACKET / 2];
    /**
     * The analysis buffer at 16 kHz (+600): {@link #HISTORY} samples of the previous packet, then the packet (+1176
     * is the packet's first sample).
     */
    final float[] signal = new float[HISTORY + MAX_PACKET / 2 + 64];
    /** The analysis buffer's history for the next packet (+16792). */
    final float[] signalHistory = new float[HISTORY];
    /** The subframe autocorrelation's signal state (+17368). */
    final float[] subframeState = new float[576];
    /**
     * The residual (+21976): the pitch search's history, the current frame ending at {@link #RESIDUAL_END} (+24584),
     * and the seven samples of lookahead.
     */
    final float[] residual = new float[RESIDUAL];
    /** The last odd subframe's autocorrelation, for the interpolation of the even ones (+24612). */
    final float[] previousAutocorrelation = new float[33];
    /** The pitch search and its state (+24744). */
    final PitchAnalysis pitch = new PitchAnalysis();
    /** The voicing measure's state (+24784): the smoothed measure, the last lag, two smoothed band energies. */
    final float[] voicingState = new float[4];
    /** The LPC filter of each frame of the packet, 17 floats each (+25056). */
    final float[] lpc = new float[MAX_FRAMES * 17];
    /** The autocorrelation of each subframe of each frame, 34 floats per subframe, 4 subframes per frame (+25464). */
    final float[] subframeAutocorrelation = new float[MAX_FRAMES * 4 * 34];
    /** The lag of each 2.5 ms segment of each frame, in samples, 8 per frame (+28728). */
    final float[] lagValues = new float[MAX_FRAMES * 8];
    /** The coded lag of each segment of each frame, 8 per frame (+28920). */
    final int[] lags = new int[MAX_FRAMES * 8];
    /** The pitch contour of each frame (+29112). */
    final int[] contour = new int[MAX_FRAMES];
    /** The voicing measure of each frame (+29136). */
    final float[] voicing = new float[MAX_FRAMES];
    /** Whether each frame is voiced, 0 or 1 (+29160). */
    final int[] voiced = new int[MAX_FRAMES];
    /** The residual energy of each subframe of each frame, 4 per frame (+29184). */
    final float[] residualEnergy = new float[MAX_FRAMES * 4];
    /** The bit-rate feedback (+29320). */
    final RateFeedback rate = new RateFeedback();
    /** The parameter coder's prediction state (+41512, and +37800 for the high band). */
    final ParameterEncoder parameters = new ParameterEncoder();
    /** The stored frames of the packet for in-band redundancy in the next packet (+41544). */
    final ParameterRecord[] fecRecords = new ParameterRecord[MAX_FRAMES];
    /** The high band's redundancy store of each frame, {@link HighbandAnalysis#STORE} floats each (+50120). */
    final float[] highbandStore = new float[MAX_FRAMES * HighbandAnalysis.STORE];
    /** The stored high-band indices, two per frame (+50040). */
    final int[] fecHighband = new int[MAX_FRAMES * 2];
    /** Whether the stored frames are to be coded as redundancy in the next packet (+50088). */
    boolean fecPending;
    /** The low-bitrate flag (+50092), internal rate (+50096) and duration in ms (+50100) of the last packet. */
    int lastLowBitrate;
    int lastRate;
    int lastMillis;
    /** Whether the last frame of the last packet was voiced (+50104). */
    int lastVoiced;
    /** The redundancy's bytes (+50112) and the main frames' bytes (+50116) of the last packet. */
    int lastFecBytes;
    int lastMainBytes;

    // The comfort-noise store, kept with the DTX state (from +100812 + 20).

    /** The slot of the last comfort-noise update, or -1 (DTX state +20). */
    int sidSlot;
    /** The slot the last store went to, 0 to 2 (DTX state +24). */
    int storeSlot;
    /** The energy of each stored frame (DTX state +28). */
    final float[] storeEnergy = new float[3];
    /** The low-bitrate flag each frame was stored with (DTX state +40). */
    final int[] storeLowBitrate = new int[3];
    /** The stored frames (DTX state +52). */
    final ParameterRecord[] storeRecords = new ParameterRecord[3];
    /** The stored high-band indices, two per slot (DTX state +4300). */
    final int[] storeHighband = new int[6];

    // Values of the packet being coded.

    /** The complexity's parameter block (local +13004): six words. */
    final int[] complexityBlock = new int[6];
    /** The order of the subframe autocorrelation (local +13028). */
    int analysisOrder;
    /** The taps of the analysis filters (local +13032). */
    int taps;
    /** The analysis filter's function-table element (local +13036). */
    int kernel;
    /** The bits of redundancy per frame (local +13040), then the bits of the frame (local +13044). */
    final float[] bits = new float[2];
    /** The high-band indices of the frame (local +13048). */
    final int[] highband = new int[2];
    /** The frame's parameters (local +13056). */
    final ParameterRecord record = new ParameterRecord();
    /** The packet's duration in ms (local +14476). */
    int packetMs;
    /** The frames of the packet (local +14480). */
    int frames;
    /** The duration of a frame in ms, 10 or 20 (local +14484). */
    int frameMs;
    /** The samples of a frame at 16 kHz, 160 or 320 (local +14488). */
    int frameLength;
    /** The samples of a subframe, 80, or 160 in the low-bitrate layout (local +14492). */
    int subframeLength;
    /** The subframes of a frame (local +14496). */
    int subframeCount;
    /** The 5 ms units of a frame (local +14500). */
    int units;
    /** The 2.5 ms segments of a subframe (local +14504). */
    int segmentsPerSubframe;
    /** The low-bitrate flag of the packet, 0 or 1 (local +14508). */
    int lowBitrate;
    /** The LPC filter of each subframe of the current frame, 17 floats each (local +16). */
    final float[] subframeLpc = new float[4 * 17];
    /** The power spectrum of the current frame, 257 bins (local +288). */
    final float[] spectrum = new float[257];
    /** The autocorrelation of the current frame (local +1328). */
    final double[] autocorrelation = new double[17];
    /** The quantized LSFs of the current frame (7721 local +6432). */
    final float[] quantizedLsf = new float[LsfQuantizer.ORDER];
    /** The LSF quantizer's perceptual weights of the current frame (7721 local +6368). */
    final float[] lsfWeights = new float[LsfQuantizer.ORDER];
    /** The rate (7721 local +6364) and the cost (local +6360) of the current frame's LSF indices. */
    final float[] lsfResult = new float[2];
    /** The index in {@link #signal} of the current frame's first sample. */
    int frameStart;
    /** The index in {@link #residual} of the current frame's first sample. */
    int residualStart;

    private final LsfQuantizer lsfQuantizer = new LsfQuantizer();
    private final float[] prediction = new float[LsfQuantizer.PREDICTION_SIZE];
    private final float[] input = new float[MAX_PACKET];
    private final float[] reversed = new float[320];
    private final float[] splitMemory = new float[8];
    private final float[] splitHigh = new float[32];
    private final float[] lookaheadMemory = new float[4];
    private final short[] resampled = new short[MAX_PACKET];
    private final float[] windowed = new float[448];
    private final float[] bitsScratch = new float[2];
    private final int[] contourScratch = new int[1];
    private static final ParameterRecord EMPTY = new ParameterRecord();

    FrameEncoder(Subframes subframes) {
        this.subframes = subframes;
        for (var i = 0; i < MAX_FRAMES; i++) {
            fecRecords[i] = new ParameterRecord();
        }
        for (var i = 0; i < 3; i++) {
            storeRecords[i] = new ParameterRecord();
        }
        reset();
    }

    /**
     * Returns the encoder to the state of a new channel.
     */
    void reset() {
        resampler.clear();
        Arrays.fill(highpassMemory, 0.0f);
        Arrays.fill(splitHistory, 0.0f);
        Arrays.fill(high, 0.0f);
        design(INITIAL_W);
        highpassCutoff = 35;
        Arrays.fill(signal, 0.0f);
        Arrays.fill(signalHistory, 0.0f);
        Arrays.fill(subframeState, 0.0f);
        Arrays.fill(residual, 0.0f);
        Arrays.fill(previousAutocorrelation, 0.0f);
        pitch.reset();
        Arrays.fill(voicingState, 0.0f);
        Arrays.fill(lpc, 0.0f);
        Arrays.fill(subframeAutocorrelation, 0.0f);
        Arrays.fill(lagValues, 0.0f);
        Arrays.fill(lags, 0);
        Arrays.fill(contour, 0);
        Arrays.fill(voicing, 0.0f);
        Arrays.fill(voiced, 0);
        Arrays.fill(residualEnergy, 0.0f);
        rate.reset();
        parameters.reset();
        for (var r : fecRecords) {
            r.clear();
        }
        Arrays.fill(fecHighband, 0);
        Arrays.fill(highbandStore, 0.0f);
        band.reset();
        fecPending = false;
        lastLowBitrate = 0;
        lastRate = 0;
        lastMillis = 0;
        lastVoiced = 0;
        lastFecBytes = 0;
        lastMainBytes = 0;
        sidSlot = 0;
        storeSlot = 0;
        Arrays.fill(storeEnergy, Float.MAX_VALUE);
        Arrays.fill(storeLowBitrate, 0);
        for (var r : storeRecords) {
            r.clear();
        }
        Arrays.fill(storeHighband, 0);
        subframes.reset();
    }

    /**
     * Copies the state of another frame encoder.
     *
     * @param o the encoder to copy
     */
    void copyFrom(FrameEncoder o) {
        resampler.copyFrom(o.resampler);
        System.arraycopy(o.highpassB, 0, highpassB, 0, 3);
        System.arraycopy(o.highpassA, 0, highpassA, 0, 3);
        highpassCutoff = o.highpassCutoff;
        System.arraycopy(o.highpassMemory, 0, highpassMemory, 0, 4);
        System.arraycopy(o.splitHistory, 0, splitHistory, 0, 64);
        System.arraycopy(o.high, 0, high, 0, high.length);
        System.arraycopy(o.signal, 0, signal, 0, signal.length);
        System.arraycopy(o.signalHistory, 0, signalHistory, 0, HISTORY);
        System.arraycopy(o.subframeState, 0, subframeState, 0, subframeState.length);
        System.arraycopy(o.residual, 0, residual, 0, RESIDUAL);
        System.arraycopy(o.previousAutocorrelation, 0, previousAutocorrelation, 0, 33);
        pitch.copyFrom(o.pitch);
        System.arraycopy(o.voicingState, 0, voicingState, 0, 4);
        System.arraycopy(o.lpc, 0, lpc, 0, lpc.length);
        System.arraycopy(o.subframeAutocorrelation, 0, subframeAutocorrelation, 0, subframeAutocorrelation.length);
        System.arraycopy(o.lagValues, 0, lagValues, 0, lagValues.length);
        System.arraycopy(o.lags, 0, lags, 0, lags.length);
        System.arraycopy(o.contour, 0, contour, 0, MAX_FRAMES);
        System.arraycopy(o.voicing, 0, voicing, 0, MAX_FRAMES);
        System.arraycopy(o.voiced, 0, voiced, 0, MAX_FRAMES);
        System.arraycopy(o.residualEnergy, 0, residualEnergy, 0, residualEnergy.length);
        rate.copyFrom(o.rate);
        parameters.copyFrom(o.parameters);
        for (var i = 0; i < MAX_FRAMES; i++) {
            fecRecords[i].copyFrom(o.fecRecords[i]);
        }
        System.arraycopy(o.fecHighband, 0, fecHighband, 0, fecHighband.length);
        System.arraycopy(o.highbandStore, 0, highbandStore, 0, highbandStore.length);
        band.copyFrom(o.band);
        fecPending = o.fecPending;
        lastLowBitrate = o.lastLowBitrate;
        lastRate = o.lastRate;
        lastMillis = o.lastMillis;
        lastVoiced = o.lastVoiced;
        lastFecBytes = o.lastFecBytes;
        lastMainBytes = o.lastMainBytes;
        sidSlot = o.sidSlot;
        storeSlot = o.storeSlot;
        System.arraycopy(o.storeEnergy, 0, storeEnergy, 0, 3);
        System.arraycopy(o.storeLowBitrate, 0, storeLowBitrate, 0, 3);
        for (var i = 0; i < 3; i++) {
            storeRecords[i].copyFrom(o.storeRecords[i]);
        }
        System.arraycopy(o.storeHighband, 0, storeHighband, 0, 6);
        subframes.copyFrom(o.subframes);
    }

    /**
     * Encodes one packet of the channel.
     *
     * @param c the encoder control
     * @param ec the range encoder, or {@code null} to run the analysis alone
     * @param pcm the packet's samples at the input rate
     * @param offset the index of the first sample
     * @param length the samples of the packet at the input rate
     * @param vad the voice detector, after its analysis of the packet (results and DTX state)
     * @param low the low-bitrate flag, 0 or 1
     */
    void encode(EncoderControl c, RangeEncoder ec, short[] pcm, int offset, int length, Vad vad, int low) {
        var apiRate = c.apiRate;
        var internal = c.internalRate;
        frames = vad.chunks;
        lowBitrate = low;
        subframeLength = low == 1 ? 160 : 80;
        segmentsPerSubframe = subframeLength / 40;
        var samples = length * internal / apiRate;
        packetMs = samples * 1000 / internal;
        frameMs = packetMs == 10 ? 10 : 20;
        frameLength = frameMs << 4;
        units = frameLength / 80;
        subframeCount = frameLength / subframeLength;
        var samples16 = length * 16000 / apiRate;
        var startBits = ec != null ? ec.tell() : 0;
        complexity(c.complexity);
        c.redundancy = false;
        var fecBytes = 0;
        if (fecPending && vad.anyActive && lastLowBitrate == low && lastRate == internal
                && lastMillis == packetMs) {
            var count = packetMs / frameMs;
            var previousType = 0;
            for (var f = 0; f < count; f++) {
                var r = fecRecords[f];
                var continues = r.type == previousType && f != 0;
                parameters.encode(ec, r, frameLength, frameLength / (low == 1 ? 160 : 80), 1, continues, low == 1,
                        f != 0, previousType != 0, false);
                if (c.internalRate >= 16001) {
                    parameters.encodeHighband(ec, fecHighband[2 * f], fecHighband[2 * f + 1], frameLength, r.type,
                            continues, low == 1);
                }
                previousType = r.type;
            }
            c.redundancy = true;
            fecBytes = (ec.nbitsTotal + Integer.numberOfLeadingZeros(ec.rng) - 25) >>> 3;
            bits[0] = ((float) (ec.tell()) - (float) startBits) / (float) frames;
        } else {
            bits[0] = ec != null ? ((float) ec.tell() - (float) startBits) / (float) frames : 0.0f;
        }
        pitch.configure(c.complexity, low == 1);
        var cutoff = c.highpassCutoff;
        if (cutoff > 0 && highpassCutoff != cutoff) {
            var hz = (float) cutoff;
            hz = hz > 5.0f ? hz : 5.0f;
            design(hz / 16000.0f);
        }
        highpassCutoff = cutoff;
        convert(c, pcm, offset, length, samples);
        System.arraycopy(signalHistory, 0, signal, 0, HISTORY);
        var lookahead = 0;
        if (internal >= 16001) {
            lookahead = splitBands(c, samples);
        } else if (highpassCutoff > 0) {
            Filters.fir2(input, 0, samples, highpassB[0], highpassB[1], highpassB[2], highpassMemory, 0, signal,
                    HISTORY);
            Filters.iir2(signal, HISTORY, samples, highpassA[1], highpassA[2], highpassMemory, 2, signal, HISTORY);
        } else {
            System.arraycopy(input, 0, signal, HISTORY, samples);
        }
        c.previousInternalRate = internal;
        var encodeParameters = !vad.dtx || vad.update;
        fecPending = false;
        var last = frames - 1;
        var previousVoiced = 0;
        for (var f = 0; f < frames; f++) {
            frame(c, ec, vad, f, last, lookahead, samples16, encodeParameters, previousVoiced);
            previousVoiced = voiced[f];
        }
        lastMillis = packetMs;
        lastRate = internal;
        lastLowBitrate = low;
        lastVoiced = voiced[last];
        if (ec != null) {
            lastFecBytes = encodeParameters ? fecBytes : 0;
            lastMainBytes = encodeParameters
                    ? ((ec.nbitsTotal + Integer.numberOfLeadingZeros(ec.rng) - 25) / 8) - fecBytes : 0;
        }
    }

    private void frame(EncoderControl c, RangeEncoder ec, Vad vad, int f, int last, int lookahead, int samples16,
                       boolean encodeParameters, int previousVoiced) {
        var n = frameLength;
        var sub = subframeLength;
        var subs = subframeCount;
        bits[1] = ec != null ? (float) ec.tell() : 0.0f;
        record.clear();
        highband[0] = 0;
        highband[1] = 0;
        if (c.fecBitrate > 0 && c.fecBitrate != c.primaryBitrate) {
            fecRecords[f].clear();
            fecHighband[2 * f] = 0;
            fecHighband[2 * f + 1] = 0;
        }
        var start = 112 + lookahead + f * n;
        frameStart = start;
        var energy = 0.0f;
        for (var i = 0; i < n; i++) {
            var x = signal[start + i];
            energy = x * x + energy;
        }
        var windowLength = packetMs == 10 ? 304 : 448;
        var windowStart = start + n + 64 - windowLength;
        LpcAnalysis.window(signal, windowStart, windowed, 0, windowLength, frameMs, last > f, true);
        var lpcAt = f * 17;
        lpcAnalysis.analyze(windowed, 0, windowLength, NOISE, lpc, lpcAt, autocorrelation, 16, spectrum);
        var g = EXPANSION;
        for (var k = 1; k <= 16; k++) {
            lpc[lpcAt + k] = g * lpc[lpcAt + k];
            g = g * EXPANSION;
        }
        var lastSubframe = subs - 1;
        var lag0 = windowLength - n - 32;
        var rBase = f * 136;
        if (lowBitrate == 1) {
            var count = subs <= 1 ? 1 : subs;
            for (var s = 0; s < count; s++) {
                lpcAnalysis.subframeAutocorrelation(subframeState, signal, windowStart + s * sub + lag0, sub + 32,
                        frameMs, last == f && s == lastSubframe, subframeAutocorrelation, rBase + s * 34, 33);
            }
        } else if (subs >= 2) {
            var order = analysisOrder | 1;
            for (var s = 1; s < subs; s += 2) {
                var even = s - 1;
                lpcAnalysis.subframeAutocorrelation(subframeState, signal, windowStart + even * 80 + lag0, 192,
                        frameMs, last == f && s == lastSubframe, subframeAutocorrelation, rBase + s * 34, order);
                for (var k = 0; k < order; k++) {
                    subframeAutocorrelation[rBase + even * 34 + k] =
                            (subframeAutocorrelation[rBase + s * 34 + k] + previousAutocorrelation[k]) * 0.5f;
                }
                System.arraycopy(subframeAutocorrelation, rBase + s * 34, previousAutocorrelation, 0,
                        analysisOrder + 1);
            }
        }
        for (var s = 0; s < subs; s++) {
            lpcAnalysis.emphasizedLpc(subframeAutocorrelation, rBase + s * 34, EMPHASIS, subframeLpc, s * 17, taps);
        }
        System.arraycopy(residual, n, residual, 0, RESIDUAL_END - n);
        var rStart = RESIDUAL_END - n;
        residualStart = rStart;
        for (var s = 0; s < subs; s++) {
            AnalysisFilters.run(kernel, signal, start + s * sub, sub, subframeLpc, s * 17, taps, residual,
                    rStart + s * sub);
        }
        AnalysisFilters.run(kernel, signal, start + n, 7, subframeLpc, lastSubframe * 17, taps, residual, RESIDUAL_END);
        var segments = n / 40;
        Arrays.fill(lagValues, f * 8, f * 8 + 8, 0.0f);
        var active = vad.anySpeech;
        pitch.analyze(residual, RESIDUAL_END - n - PitchAnalysis.HISTORY, n, spectrum, 0, active, lagValues,
                f * 8, lags, f * 8, contourScratch, 0);
        contour[f] = contourScratch[0];
        voicing(vad, f, segments, active);
        for (var s = 0; s < subs; s++) {
            var e = 0.0f;
            var at = rStart + s * sub;
            for (var i = 0; i < sub; i++) {
                var x = residual[at + i];
                e = x * x + e;
            }
            residualEnergy[f * 4 + s] = e;
        }
        var continues = voiced[f] == previousVoiced && f != 0;
        subframes.encode(this, c, vad, f, continues);
        if (!(last != f && voiced[f] != 0)) {
            pitch.previousCoarse = -1;
            pitch.previousLag = -1;
        }
        if (Integer.compareUnsigned(vad.chunkState[f], 1) <= 0 && voiced[f] == 0 && f == 0) {
            var slot = (storeSlot + 1) % 3;
            storeSlot = slot;
            storeLowBitrate[slot] = lowBitrate;
            storeEnergy[slot] = energy;
            storeRecords[slot].copyFrom(record);
            storeHighband[2 * slot] = highband[0];
            storeHighband[2 * slot + 1] = highband[1];
        }
        var coded = false;
        if (encodeParameters && !vad.dtx && ec != null) {
            parameters.encode(ec, record, n, subs, active ? 1 : 0, continues, lowBitrate == 1, f != 0,
                    previousVoiced != 0, false);
            if (c.internalRate >= 16001) {
                parameters.encodeHighband(ec, highband[0], highband[1], n, voiced[f], continues, lowBitrate == 1);
            }
            if (c.fecBitrate > 0 && active) {
                var d = fecRecords[f];
                if (c.primaryBitrate == c.fecBitrate) {
                    d.copyFrom(record);
                } else {
                    d.type = record.type;
                    System.arraycopy(record.lsfIndex, 0, d.lsfIndex, 0, 17);
                    d.interpolation = record.interpolation;
                    d.contour = record.contour;
                    System.arraycopy(record.lag, 0, d.lag, 0, 10);
                    System.arraycopy(record.gain, 0, d.gain, 0, subs);
                }
                if (c.internalRate >= 16001) {
                    fecHighband[2 * f] = highband[0];
                    fecHighband[2 * f + 1] = highband[1];
                }
                fecPending = true;
            }
            coded = true;
        } else if (encodeParameters && vad.dtx && f == 0) {
            var best = Float.MAX_VALUE;
            var slot = -1;
            for (var k = 0; k < 3; k++) {
                if (best > storeEnergy[k]) {
                    var same = storeLowBitrate[k] == lowBitrate;
                    slot = same ? k : slot;
                    best = same ? storeEnergy[k] : best;
                }
            }
            sidSlot = slot;
            // No slot matches only when the store's energies are not finite: a DTX packet has no speech, so its first
            // frame (not voiced, its chunk inactive) was stored just above with this packet's low-bitrate flag and a
            // finite energy of 16-bit input. The module would then read the memory before the slots, which is zero
            // in a mono encoder: an empty record.
            var r = slot >= 0 ? storeRecords[slot] : EMPTY;
            parameters.encode(ec, r, n, subs, 0, false, lowBitrate == 1, false, previousVoiced != 0, true);
            if (c.internalRate > 16000) {
                parameters.encodeHighband(ec, slot >= 0 ? storeHighband[2 * slot] : 0,
                        slot >= 0 ? storeHighband[2 * slot + 1] : 0, n, 0, false, lowBitrate == 1);
            }
            coded = ec != null;
        } else {
            parameters.highband = highband[1];
            coded = ec != null;
        }
        if (coded) {
            bits[1] = (float) ec.tell() - bits[1];
            bitsScratch[0] = bits[0];
            bitsScratch[1] = bits[1];
            rate.update(c.primaryBitrate, c.fecBitrate, c.constrained, frameMs, frames, bitsScratch, active);
        }
        System.arraycopy(signal, samples16, signalHistory, 0, HISTORY);
    }

    /**
     * Quantizes the LPC filter of a frame into its LSFs, the head of the subframe encoder ({@code 7721} before its
     * excitation search): the rate weight {@code sqrt(primary / 5000)} (14000 outside the low-bitrate layout), the
     * frame's type its voiced flag, and for a frame that continues the previous one, the prediction from the previous
     * frame's quantized LSFs. Writes {@link #quantizedLsf}, {@link #lsfWeights}, {@link #lsfResult} and the record's
     * LSF indices.
     *
     * @param c the encoder control
     * @param f the frame
     * @param continues whether the frame continues the previous one
     * @param previousLsf the previous frame's quantized LSFs (the subframe encoder's state +24800)
     */
    void quantizeLsf(EncoderControl c, int f, boolean continues, float[] previousLsf) {
        var lambda = (float) StrictMath.sqrt((float) c.primaryBitrate / (lowBitrate != 0 ? 5000.0f : 14000.0f));
        var type = voiced[f];
        var low = lowBitrate != 0;
        float[] p = null;
        if (continues) {
            lsfQuantizer.predict(type, low, previousLsf, prediction);
            p = prediction;
        }
        lsfQuantizer.quantize(type, low, complexityBlock[0], lpc, f * 17, lambda, p, quantizedLsf, record.lsfIndex,
                lsfWeights, lsfResult);
    }

    /**
     * Chooses the high-band indices of a frame of the 32 kHz layout, the tail of the subframe encoder ({@code 7702} in
     * its plain mode, which writes the frame's redundancy store): from the locally decoded low band and the frame's
     * high band, at the packet's bitrate. The envelope context is the parameter coder's last high-band index.
     *
     * @param c the encoder control
     * @param f the frame
     * @param continues whether the frame continues the previous one
     * @param type the frame's type
     * @param low the frame's locally decoded low band; the nine samples before {@code lowOffset} are its history
     * @param lowOffset the index of its first sample
     */
    void encodeHighband(EncoderControl c, int f, boolean continues, int type, float[] low, int lowOffset) {
        band.context = parameters.highband;
        band.encode(highband, highbandStore, f * HighbandAnalysis.STORE, type, continues, lowBitrate != 0, low,
                lowOffset, high, f * frameLength, units, c.bitrate, 1);
    }

    /**
     * The voicing measure of a frame from its pitch search and spectrum, and the frame's voiced flag.
     */
    private void voicing(Vad vad, int f, int segments, boolean active) {
        var correlation = pitch.correlation;
        var lagValue = pitch.lagValue;
        var harmonic = pitch.harmonic;
        var a = 0x1.0a3d7p+0f / (vad.chunkActivity[f] + 0x1.47ae14p-5f);
        var low = 0.0f;
        for (var p = 2; p < 85; p++) {
            low = ((spectrum[p] * (float) (p + 3)) * (float) (85 - p)) + low;
        }
        a = 1.0f - a;
        var high = 0.0f;
        for (var p = 85; p < 257; p++) {
            high = ((spectrum[p] * (float) (p + 3)) * (float) (p - 85)) + high;
        }
        var s = voicingState;
        var tilt = a * 0x1.47ae14p-5f;
        float smoothLow;
        float smoothHigh;
        if (!(tilt < -0x1.99999ap-4f)) {
            smoothHigh = s[3];
            smoothLow = s[2];
        } else {
            var k = tilt * -0.5f;
            smoothLow = k * (low - s[2]) + s[2];
            s[2] = smoothLow;
            smoothHigh = k * (high - s[3]) + s[3];
            s[3] = smoothHigh;
        }
        float sigmoid;
        var t = (0x1.3p+5f - lagValue) * 0.25f;
        if (t > 80.0f) {
            sigmoid = 1.0f;
        } else if (t < -80.0f) {
            sigmoid = 0.0f;
        } else {
            sigmoid = 1.0f / (Musl.expf(-t) + 1.0f);
        }
        var previous = s[0];
        float scaled;
        if (s[1] > 0.0f) {
            var lg = Musl.log2f(lagValues[f * 8] / s[1]);
            var m = lg > 0.0f ? lg * 0.5f : lg;
            scaled = previous / (m * m + 0x1.99999ap-2f);
        } else {
            scaled = previous;
        }
        var dl = low - smoothLow;
        dl = dl > 0.0f ? dl : 0.0f;
        var dh = high - smoothHigh;
        dh = dh > 0.0f ? dh : 0.0f;
        var d = (dl - dh) / ((low + high) + 0x1.12e0bep-30f);
        var cc = correlation > 0.0f ? correlation : 0.0f;
        cc = cc < 1.0f ? cc : 1.0f;
        var odds = Musl.logf(1.0f / (cc * 0x1.8p-1f + 0x1.99999ap-4f) + -1.0f);
        var x = scaled * 0x1.99999ap-5f
                + ((((harmonic * 0x1.666666p-1f) + (((d * (d * d)) * 0.5f) + ((tilt * 0.5f) - odds)))
                + (sigmoid * -0x1.333334p-2f)) / 3.0f + -0x1.0a3d7p-3f);
        s[0] = Musl.tanhf(x * 3.0f);
        s[1] = lagValues[f * 8 + segments - 1];
        voicing[f] = x;
        if (x > 0.0f) {
            voiced[f] = active ? 1 : 0;
            if (active) {
                return;
            }
        } else {
            voiced[f] = 0;
        }
        Arrays.fill(lagValues, f * 8, f * 8 + segments, 0.0f);
    }

    /**
     * Splits the packet at 32 kHz into its bands at 16 kHz, running the split backwards in time from the packet's end
     * into the previous packet's last 64 samples: the low band gets 32 samples of the previous packet then the packet,
     * the high band 32 samples of the previous packet then the packet but its last 32 samples. The low band is then
     * high-passed frame by frame, and its 32 samples of lookahead with a copy of the filter's memory.
     *
     * @return the low band's offset of the packet in the analysis buffer past the history, 32
     */
    private int splitBands(EncoderControl c, int samples) {
        if (c.previousInternalRate != c.internalRate) {
            Arrays.fill(splitHistory, 0.0f);
        }
        Arrays.fill(splitMemory, 0.0f);
        var low = HISTORY;
        var highAt = 0;
        if (samples >= 320) {
            var blocks = samples / 320;
            var end = samples;
            for (var b = 0; b < blocks; b++) {
                end -= 320;
                for (var i = 0; i < 320; i++) {
                    reversed[i] = input[end + 319 - i];
                }
                band.split(reversed, 0, 320, signal, low, high, highAt, splitMemory);
                highAt += 160;
                low += 160;
            }
        }
        for (var i = 0; i < 64; i++) {
            reversed[i] = splitHistory[63 - i];
        }
        band.split(reversed, 0, 64, signal, low, splitHigh, 0, splitMemory);
        System.arraycopy(input, samples - 64, splitHistory, 0, 64);
        var half = samples / 2;
        var count = half + 32;
        for (var i = 0; i < count / 2; i++) {
            var t = signal[HISTORY + i];
            signal[HISTORY + i] = signal[HISTORY + count - 1 - i];
            signal[HISTORY + count - 1 - i] = t;
        }
        count = half - 32;
        if (samples >= 68) {
            for (var i = 0; i < count / 2; i++) {
                var t = high[32 + i];
                high[32 + i] = high[32 + count - 1 - i];
                high[32 + count - 1 - i] = t;
            }
        }
        for (var i = 0; i < 32; i++) {
            high[i] = splitHigh[31 - i];
        }
        if (highpassCutoff > 0) {
            for (var f = 0; f < frames; f++) {
                var at = HISTORY + f * frameLength;
                Filters.fir2(signal, at, frameLength, highpassB[0], highpassB[1], highpassB[2], highpassMemory, 0,
                        reversed, 0);
                Filters.iir2(reversed, 0, frameLength, highpassA[1], highpassA[2], highpassMemory, 2, signal, at);
            }
            System.arraycopy(highpassMemory, 0, lookaheadMemory, 0, 4);
            var at = HISTORY + samples / 2;
            Filters.fir2(signal, at, 32, highpassB[0], highpassB[1], highpassB[2], lookaheadMemory, 0, reversed, 0);
            Filters.iir2(reversed, 0, 32, highpassA[1], highpassA[2], lookaheadMemory, 2, signal, at);
        }
        return 32;
    }

    /** Converts the packet's samples to floats at the internal rate into {@link #input}. */
    private void convert(EncoderControl c, short[] pcm, int offset, int length, int samples) {
        var apiRate = c.apiRate;
        var internal = c.internalRate;
        if (internal == apiRate) {
            for (var i = 0; i < samples; i++) {
                input[i] = (float) pcm[offset + i] * 0x1p-15f;
            }
            return;
        }
        if (!(internal == resampler.Fs_out_kHz * 1000 && resampler.Fs_in_kHz * 1000 == apiRate)) {
            Resampler.resamplerInit(resampler, apiRate, internal, 1);
        }
        Resampler.resampler(resampler, resampled, 0, pcm, offset, length);
        for (var i = 0; i < samples; i++) {
            input[i] = (float) resampled[i] * 0x1p-15f;
        }
    }

    /** Designs the input high-pass for a normalized cutoff ({@code mlow_biquad_design}). */
    private void design(float w) {
        var b = highpassB;
        var a = highpassA;
        b[2] = 1.0f;
        b[0] = 1.0f;
        var u = w * 0x1.41b2f8p-1f;
        b[1] = ((u * -0.5f) * u + 1.0f) * -2.0f;
        a[0] = 1.0f;
        var q = (DESIGN_B[0] * w) + ((DESIGN_B[1] * w) * w);
        var a2 = ((q + q) + (q * q)) + 1.0f;
        a[2] = a2;
        var r = ((DESIGN_A[0] * w) + ((DESIGN_A[1] * w) * w)) * 0x1.921fb6p+2f;
        var a1 = (q + 1.0f) * (((r * -0.5f) * r + 1.0f) * -2.0f);
        a[1] = a1;
        var gain = (a2 + (1.0f - a1)) / ((1.0f - b[1]) + b[2]);
        for (var k = 0; k < 3; k++) {
            b[k] = gain * b[k];
        }
    }

    /** Sets the complexity's parameter block, the analysis order and filters. */
    private void complexity(int complexity) {
        int order;
        int filterTaps;
        int value;
        var first = 0;
        var second = 0;
        var third = 0;
        var fourth = 0;
        var filter = KERNEL_FIR;
        if (complexity <= 1) {
            first = 2;
            third = 1;
            fourth = 4;
            value = 30;
            filterTaps = 5;
            order = 10;
        } else if (complexity == 2) {
            first = 2;
            fourth = 7;
            value = 42;
            filterTaps = 8;
            order = 10;
        } else if (complexity == 3) {
            first = 3;
            fourth = 10;
            value = 60;
            filterTaps = 10;
            order = 16;
        } else if (complexity == 4) {
            first = 4;
            second = 1;
            fourth = 16;
            value = 80;
            filterTaps = 12;
            order = 24;
        } else if (complexity >= 5 && complexity <= 8) {
            first = 6;
            second = 1;
            fourth = 24;
            value = 100;
            filter = KERNEL_FIR17;
            filterTaps = 17;
            order = 32;
        } else {
            first = 8;
            second = 1;
            fourth = 30;
            value = 130;
            filter = KERNEL_FIR17;
            filterTaps = 17;
            order = 32;
        }
        complexityBlock[0] = first;
        complexityBlock[1] = second;
        complexityBlock[2] = third;
        complexityBlock[3] = fourth;
        complexityBlock[4] = value;
        complexityBlock[5] = value;
        analysisOrder = order;
        taps = filterTaps;
        kernel = filter;
    }
}
