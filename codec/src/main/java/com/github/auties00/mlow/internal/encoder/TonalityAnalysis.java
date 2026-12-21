/* Ports libopus 1.6.1 (src/analysis.c) through Smalt 1.0.0 (TonalityAnalysis.java). Copyright Xiph.Org Foundation
   and contributors; BSD 3-Clause. Copyright Smalt authors; MIT. Modified for mlow: the analysis of the module per
   spec/encoder/tonality.md (libopus 1.3's shape, unit-scale input), with its network layers (opus_analysis_mlp and
   the inlined recurrent layer) implemented from the module's code and its window and tables extracted from the module
   (recipe rodata). */
package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.internal.celt.CeltMode;
import com.github.auties00.mlow.internal.celt.KissFft;
import com.github.auties00.mlow.internal.celt.KissFftState;
import com.github.auties00.mlow.internal.math.Libm;
import com.github.auties00.mlow.internal.math.MuslLog;
import com.github.auties00.mlow.internal.tables.Tables;

import java.util.Arrays;

/**
 * The Opus layer's tonality analysis: on 20 ms windows of the input brought to 24 kHz, the tonality, noisiness and
 * spectral activity, the effective bandwidth and, from a small recurrent network, the probabilities of activity and
 * of music. A ring of {@value #DETECT_SIZE} window results is read back per encoded frame by
 * {@link #analyse(short[], int, int, int, int, int, int, Info)}.
 *
 * <p>The analysis runs at input rates 16000, 24000 and 48000; 16 kHz input is repeated three times and decimated by
 * two, 48 kHz input decimated by two (its energy above 12 kHz kept for the bandwidth decision).
 *
 * @implNote This implementation holds every scratch array in the state and allocates nothing per call.
 */
final class TonalityAnalysis {
    /** The number of window results kept. */
    static final int DETECT_SIZE = 100;
    /** The number of tonality bands. */
    private static final int BANDS = 18;
    /** The number of past windows kept for the stationarity and variability features. */
    private static final int FRAMES = 8;
    /** The size of the 24 kHz input buffer, 30 ms. */
    private static final int BUFFER = 720;
    /** The number of leakage bands of a result. */
    static final int LEAK_BANDS = 19;
    /** The most neurons of a network layer. */
    private static final int MAX_NEURONS = 32;

    /** {@code 1 / (2 pi)} in single precision. */
    private static final float INV_TWO_PI = 0x1.45f306p-3f;
    /** {@code pi / 2} in single precision. */
    private static final float HALF_PI = 0x1.921fb6p+0f;
    /** The arctangent approximation's coefficients. */
    private static final float ATAN_A = 0x1.b9f00ap-2f;
    private static final float ATAN_B = 0x1.5b6242p-1f;
    private static final float ATAN_C = 0x1.6012cap-4f;
    /** {@code 40 * 16 * pi^4} in single precision. */
    private static final float PI4_SCALE = 0x1.e70ba2p+15f;

    /** The first FFT bin of each tonality band, and the end of the last. */
    private static final int[] TBANDS = new int[BANDS + 1];
    /** The first half of the 480-point analysis window. */
    private static final float[] WINDOW = new float[240];
    /** The 8 x 16 DCT of the band cepstrum. */
    private static final float[] DCT = new float[128];
    /** The means subtracted from the feature deviations. */
    private static final float[] STD_BIAS = new float[9];
    /** The hyperbolic tangent at steps of 0.04 from 0 to 8. */
    private static final float[] TANSIG = new float[201];
    /** The 480-point FFT of the CELT mode with the module's scale, {@code 0x1.11110ep-9}. */
    private static final KissFftState FFT;

    static {
        var tbands = Tables.rodata(1242896);
        for (var i = 0; i <= BANDS; i++) {
            TBANDS[i] = Tables.i32(tbands + 4 * i);
        }
        Tables.floats(Tables.rodata(1241936), WINDOW, 0, WINDOW.length);
        Tables.floats(Tables.rodata(1242976), DCT, 0, DCT.length);
        Tables.floats(Tables.rodata(1243488), STD_BIAS, 0, STD_BIAS.length);
        Tables.floats(Tables.rodata(1236032), TANSIG, 0, TANSIG.length);
        var mode = CeltMode.MODE_48000_960.mdct.kfft[0];
        FFT = KissFftState.of(mode.nfft, 0x1.11110ep-9f, mode.factors, mode.bitrev, mode.twiddles);
    }

    /** The input rate. */
    final int rate;

    /** The phase of each bin in the previous window, in turns. */
    final float[] angle = new float[240];
    /** The phase increment of each bin. */
    final float[] dAngle = new float[240];
    /** The fourth power of the phase acceleration of each bin. */
    final float[] d2Angle = new float[240];
    /** The buffered 24 kHz input. */
    final float[] inmem = new float[BUFFER];
    /** The number of usable samples in {@link #inmem}. */
    int memFill;
    /** The tonality of each band in the previous window. */
    final float[] prevBandTonality = new float[BANDS];
    /** The frame tonality of the previous window. */
    float prevTonality;
    /** The bandwidth of the previous window. */
    int prevBandwidth;
    /** The band energies of the last eight windows, row-major. */
    final float[] energy = new float[FRAMES * BANDS];
    /** The natural-log band energies of the last eight windows, row-major. */
    final float[] logEnergy = new float[FRAMES * BANDS];
    /** The tracked low log energy of each band. */
    final float[] lowE = new float[BANDS];
    /** The tracked high log energy of each band. */
    final float[] highE = new float[BANDS];
    /** The decaying mean energy of each band, plus the band above 12 kHz. */
    final float[] meanE = new float[BANDS + 1];
    /** The cepstra of the last four windows. */
    final float[] mem = new float[32];
    /** The running mean of the cepstrum. */
    final float[] cmean = new float[8];
    /** The running variance of the features. */
    final float[] std = new float[9];
    /** The tracked loudness peak in dB. */
    float eTracker;
    /** The smoothed proportion of quiet windows. */
    float lowECount;
    /** The ring index of the next row of {@link #energy} and {@link #logEnergy}. */
    int eCount;
    /** The number of windows analysed, up to 10000. */
    int count;
    /** The offset of the input not yet analysed within the current frame. */
    int analysisOffset;
    /** The ring index of the next result to write. */
    int writePos;
    /** The ring index of the next result to read. */
    int readPos;
    /** The 2.5 ms subframes already read from the result at {@link #readPos}. */
    int readSubframe;
    /** The accumulated energy above 12 kHz of the buffered input (48 kHz input only). */
    float hpEnerAccum;
    /** Whether the analysis has started. */
    boolean initialized;
    /** The state of the recurrent layer. */
    final float[] rnnState = new float[MAX_NEURONS];
    /** The state of the half-band decimator. */
    final float[] downmixState = new float[3];
    /** The ring of window results. */
    final Info[] infos = new Info[DETECT_SIZE];

    private final float[] downmixed = new float[960];
    private final float[] repeated = new float[960];
    private final float[] fftIn = new float[960];
    private final float[] fftOut = new float[960];
    private final float[] fftScratch = new float[960];
    private final float[] tonality = new float[240];
    private final float[] noisiness = new float[240];
    private final float[] tonality2 = new float[240];
    private final float[] bandLog2 = new float[BANDS + 1];
    private final float[] leakFrom = new float[BANDS + 1];
    private final float[] leakTo = new float[BANDS + 1];
    private final float[] bandLogE = new float[BANDS];
    private final float[] bandTonality = new float[BANDS];
    private final boolean[] masked = new boolean[BANDS + 1];
    private final float[] bfcc = new float[8];
    private final float[] midE = new float[8];
    private final float[] features = new float[25];
    private final float[] layerOut = new float[MAX_NEURONS];
    private final float[] probs = new float[2];
    private final float[] gateZ = new float[MAX_NEURONS];
    private final float[] gateR = new float[MAX_NEURONS];
    private final float[] gateH = new float[MAX_NEURONS];
    private final float[] resetState = new float[MAX_NEURONS];

    /**
     * Creates the analysis of a new encoder.
     *
     * @param rate the input rate: 16000, 24000 or 48000
     * @throws IllegalArgumentException if {@code rate} is not one of those
     */
    TonalityAnalysis(int rate) {
        if (rate != 16000 && rate != 24000 && rate != 48000) {
            throw new IllegalArgumentException("analysis rate " + rate);
        }
        this.rate = rate;
        for (var i = 0; i < DETECT_SIZE; i++) {
            infos[i] = new Info();
        }
    }

    /**
     * Returns the analysis to the state of a new encoder.
     */
    void reset() {
        Arrays.fill(angle, 0);
        Arrays.fill(dAngle, 0);
        Arrays.fill(d2Angle, 0);
        Arrays.fill(inmem, 0);
        memFill = 0;
        Arrays.fill(prevBandTonality, 0);
        prevTonality = 0;
        prevBandwidth = 0;
        Arrays.fill(energy, 0);
        Arrays.fill(logEnergy, 0);
        Arrays.fill(lowE, 0);
        Arrays.fill(highE, 0);
        Arrays.fill(meanE, 0);
        Arrays.fill(mem, 0);
        Arrays.fill(cmean, 0);
        Arrays.fill(std, 0);
        eTracker = 0;
        lowECount = 0;
        eCount = 0;
        count = 0;
        analysisOffset = 0;
        writePos = 0;
        readPos = 0;
        readSubframe = 0;
        hpEnerAccum = 0;
        initialized = false;
        Arrays.fill(rnnState, 0);
        Arrays.fill(downmixState, 0);
        for (var info : infos) {
            info.clear();
        }
    }

    /**
     * Copies the state of another analysis of the same input rate.
     *
     * @param other the analysis to copy
     * @throws IllegalArgumentException if {@code other} runs at another input rate
     */
    void copyFrom(TonalityAnalysis other) {
        if (other.rate != rate) {
            throw new IllegalArgumentException("analysis rate " + other.rate + ", not " + rate);
        }
        System.arraycopy(other.angle, 0, angle, 0, angle.length);
        System.arraycopy(other.dAngle, 0, dAngle, 0, dAngle.length);
        System.arraycopy(other.d2Angle, 0, d2Angle, 0, d2Angle.length);
        System.arraycopy(other.inmem, 0, inmem, 0, inmem.length);
        memFill = other.memFill;
        System.arraycopy(other.prevBandTonality, 0, prevBandTonality, 0, BANDS);
        prevTonality = other.prevTonality;
        prevBandwidth = other.prevBandwidth;
        System.arraycopy(other.energy, 0, energy, 0, energy.length);
        System.arraycopy(other.logEnergy, 0, logEnergy, 0, logEnergy.length);
        System.arraycopy(other.lowE, 0, lowE, 0, BANDS);
        System.arraycopy(other.highE, 0, highE, 0, BANDS);
        System.arraycopy(other.meanE, 0, meanE, 0, meanE.length);
        System.arraycopy(other.mem, 0, mem, 0, mem.length);
        System.arraycopy(other.cmean, 0, cmean, 0, cmean.length);
        System.arraycopy(other.std, 0, std, 0, std.length);
        eTracker = other.eTracker;
        lowECount = other.lowECount;
        eCount = other.eCount;
        count = other.count;
        analysisOffset = other.analysisOffset;
        writePos = other.writePos;
        readPos = other.readPos;
        readSubframe = other.readSubframe;
        hpEnerAccum = other.hpEnerAccum;
        initialized = other.initialized;
        System.arraycopy(other.rnnState, 0, rnnState, 0, rnnState.length);
        System.arraycopy(other.downmixState, 0, downmixState, 0, 3);
        for (var i = 0; i < DETECT_SIZE; i++) {
            infos[i].copyFrom(other.infos[i]);
        }
    }

    /**
     * Analyses the new input of a frame, in 20 ms windows, and returns the result for the frame, smoothed over the
     * results available after it.
     *
     * @param pcm the interleaved 16-bit input, or {@code null} to only read a result back
     * @param offset the index in {@code pcm} of the frame's first sample
     * @param analysisSize the samples per channel of input available from {@code offset} (lowered to even and to 95
     *                     windows)
     * @param frameSize the samples per channel of the frame being encoded
     * @param second the channel mixed with channel 0, or {@code -1} for none and {@code -2} for all others
     * @param channels the number of interleaved channels
     * @param lsbDepth the effective bit depth of the input, 8 to 24
     * @param out receives the result
     * @throws IllegalArgumentException if {@code analysisSize} is below {@code frameSize}, {@code second} is not below
     * {@code channels}, or {@code lsbDepth} is outside {@code [8, 24]}
     */
    void analyse(short[] pcm, int offset, int analysisSize, int frameSize, int second, int channels, int lsbDepth,
                 Info out) {
        if (analysisSize < frameSize || second >= channels || second < -2 || channels < 1 || lsbDepth < 8
                || lsbDepth > 24) {
            throw new IllegalArgumentException("analysis of " + analysisSize + " samples for a frame of " + frameSize
                    + ", channels " + channels + ", second " + second + ", depth " + lsbDepth);
        }
        if (pcm != null) {
            var limit = rate * 95 / 50;
            var size = analysisSize & -2;
            if (size > limit) {
                size = limit;
            }
            var remaining = size - analysisOffset;
            if (remaining > 0) {
                var step = rate / 50;
                var at = analysisOffset;
                var invLsb = 1.0f / (float) (1 << lsbDepth);
                var floor = 0x1.2ad81ap-11f / (float) (1 << ((lsbDepth <= 8 ? 8 : lsbDepth) - 8));
                var noiseFloor = floor * floor;
                do {
                    window(pcm, offset, remaining > step ? step : remaining, at, second, channels, invLsb,
                            noiseFloor);
                    at += step;
                    remaining -= step;
                } while (remaining > 0);
            }
            analysisOffset = size - frameSize;
        }
        result(out, frameSize);
    }

    /**
     * Buffers up to one window of input and, once a window is complete, analyses it into the next ring result.
     */
    private void window(short[] pcm, int pcmOffset, int len, int offset, int second, int channels, float invLsb,
                        float noiseFloor) {
        if (!initialized) {
            initialized = true;
            memFill = 240;
        }
        var count0 = count;
        int len24;
        int offset24;
        if (rate == 16000) {
            len24 = len * 3 / 2;
            offset24 = offset * 3 / 2;
        } else if (rate == 48000) {
            len24 = len / 2;
            offset24 = offset / 2;
        } else {
            len24 = len;
            offset24 = offset;
        }
        var fill = memFill;
        hpEnerAccum = downmixAndResample(pcm, pcmOffset, inmem, fill, len24 < BUFFER - fill ? len24 : BUFFER - fill,
                offset24, second, channels) + hpEnerAccum;
        var hpEner = hpEnerAccum;
        var end = fill + len24;
        if (end <= BUFFER - 1) {
            memFill = end;
            return;
        }
        var alphaE = 1.0f / (float) (count0 >= 25 ? 25 : count0 + 1);
        var slot = writePos;
        writePos = slot > DETECT_SIZE - 2 ? slot - (DETECT_SIZE - 1) : slot + 1;
        var min = 0.0f;
        var max = 0.0f;
        for (var i = 0; i < BUFFER; i++) {
            var v = inmem[i];
            min = v > min ? min : v;
            max = v < max ? max : v;
        }
        var maxAbs = -min < max ? max : -min;
        for (var i = 0; i < 240; i++) {
            var w = WINDOW[i];
            fftIn[2 * i] = w * inmem[i];
            fftIn[2 * i + 1] = w * inmem[240 + i];
            fftIn[2 * (479 - i)] = w * inmem[479 - i];
            fftIn[2 * (479 - i) + 1] = w * inmem[719 - i];
        }
        System.arraycopy(inmem, 480, inmem, 0, 240);
        hpEnerAccum = downmixAndResample(pcm, pcmOffset, inmem, 240, end - BUFFER, offset24 - fill + BUFFER, second,
                channels);
        memFill = end - 480;
        var info = infos[slot];
        if (maxAbs <= invLsb) {
            var previous = writePos < 2 ? writePos + DETECT_SIZE - 2 : writePos - 2;
            info.copyFrom(infos[previous]);
            return;
        }
        KissFft.opusFft(FFT, fftIn, fftOut, fftScratch);
        if (!spectrum(info, count0, hpEner, noiseFloor, alphaE)) {
            info.valid = false;
        }
    }

    /**
     * Analyses the spectrum of a complete window into a ring result.
     *
     * @return whether the window gave a valid result
     */
    private boolean spectrum(Info info, int count0, float hpEner, float noiseFloor, float alphaE) {
        var out = fftOut;
        var out0 = out[0];
        if (out0 != out0) {
            return false;
        }
        for (var i = 1; i < 240; i++) {
            var xr = out[2 * i];
            var xi = out[2 * i + 1];
            var yr = out[2 * (480 - i)];
            var yi = out[2 * (480 - i) + 1];
            var angle1 = atan2(xi - yi, xr + yr) * INV_TWO_PI;
            var dAngle1 = angle1 - angle[i];
            var d2Angle1 = dAngle1 - dAngle[i];
            var angle2 = atan2(yr - xr, xi + yi) * INV_TWO_PI;
            var dAngle2 = angle2 - angle1;
            var d2Angle2 = dAngle2 - dAngle1;
            var mod2 = d2Angle2 - (float) Libm.lrintf(d2Angle2);
            var mod1 = d2Angle1 - (float) Libm.lrintf(d2Angle1);
            noisiness[i] = Math.abs(mod1) + Math.abs(mod2);
            var mod2Squared = mod2 * mod2;
            var mod2Fourth = mod2Squared * mod2Squared;
            var mod1Squared = mod1 * mod1;
            tonality2[i] = 1.0f / (mod2Fourth * PI4_SCALE + 1.0f) + -0x1.eb851ep-7f;
            tonality[i] = 1.0f / (((mod2Fourth + mod2Fourth) + (d2Angle[i] + mod1Squared * mod1Squared)) * 0.25f
                    * PI4_SCALE + 1.0f) + -0x1.eb851ep-7f;
            angle[i] = angle2;
            dAngle[i] = dAngle2;
            d2Angle[i] = mod2Fourth;
        }
        var next = tonality2[2];
        for (var i = 2; i < 239; i++) {
            var t = tonality[i];
            var left = tonality2[i - 1];
            var right = tonality2[i + 1];
            var neighbour = right < left ? left : right;
            var tt = (next < neighbour ? next : neighbour) + -0x1.99999ap-4f;
            tonality[i] = (tt < t ? t : tt) * 0x1.ccccccp-1f;
            next = right;
        }
        info.activity = 0;
        if (count0 == 0) {
            Arrays.fill(lowE, 1e10f);
            Arrays.fill(highE, -1e10f);
        }
        var dcRe = out0 + out0;
        var dcIm = out[1] + out[1];
        var e0 = dcRe * dcRe + dcIm * dcIm;
        for (var i = 1; i < 4; i++) {
            e0 = e0 + binEnergy(i);
        }
        bandLog2[0] = (float) MuslLog.log(e0 + 0x1.b7cdfep-34f) * 0x1.715476p-1f;
        var frameLoudness = 0.0f;
        var frameNoisiness = 0.0f;
        var relativeE = 0.0f;
        var frameStationarity = 0.0f;
        var slope = 0.0f;
        var frameTonality = 0.0f;
        var maxFrameTonality = 0.0f;
        var row = eCount * BANDS;
        var lo = TBANDS[0];
        for (var b = 0; b < BANDS; b++) {
            var hi = TBANDS[b + 1];
            var nE = 0.0f;
            var tE = 0.0f;
            var e = 0.0f;
            for (var i = lo; i < hi; i++) {
                var binE = binEnergy(i);
                var t = tonality[i];
                tE = binE * (t < 0 ? 0.0f : t) + tE;
                e = e + binE;
                nE = (binE + binE) * (0.5f - noisiness[i]) + nE;
            }
            if (!(e < 0x1.dcd65p+29f) || e != e) {
                return false;
            }
            energy[row + b] = e;
            var biased = e + 0x1.b7cdfep-34f;
            var ln = (float) MuslLog.log(biased);
            bandLog2[b + 1] = ln * 0x1.715476p-1f;
            bandLogE[b] = ln;
            logEnergy[row + b] = ln;
            var floored = e + 0x1.203afap-50f;
            float low;
            float high;
            if (count0 != 0) {
                low = lowE[b];
                high = highE[b];
            } else {
                highE[b] = ln;
                lowE[b] = ln;
                low = ln;
                high = ln;
            }
            if ((double) high > (double) low + 7.5) {
                if (high - ln > ln - low) {
                    high = high + -0x1.47ae14p-7f;
                    highE[b] = high;
                } else {
                    low = low + 0x1.47ae14p-7f;
                    lowE[b] = low;
                }
            }
            var loudness = (float) Math.sqrt(biased);
            var noise = nE / floored;
            if (ln > high) {
                highE[b] = ln;
                var c = ln + -15.0f;
                low = c > low ? c : low;
                lowE[b] = low;
                high = ln;
            } else if (ln < low) {
                lowE[b] = ln;
                var c = ln + 15.0f;
                high = high > c ? c : high;
                highE[b] = high;
                low = ln;
            }
            frameLoudness = frameLoudness + loudness;
            frameNoisiness = frameNoisiness + noise;
            var span = high - low;
            var l2 = 0.0f;
            var l1 = 0.0f;
            for (var k = 0; k < FRAMES; k++) {
                var v = energy[k * BANDS + b];
                l2 = l2 + v;
                l1 = l1 + (float) Math.sqrt(v);
            }
            var stationarity = l1 / (float) Math.sqrt((double) (l2 * 8.0f) + 0x1.203af9ee75616p-50);
            stationarity = stationarity > 0x1.fae148p-1f ? 0x1.fae148p-1f : stationarity;
            stationarity = stationarity * stationarity;
            stationarity = stationarity * stationarity;
            var direct = tE / floored;
            var held = stationarity * prevBandTonality[b];
            var bt = held < direct ? direct : held;
            bandTonality[b] = bt;
            frameTonality = frameTonality + bt;
            if (b >= 9) {
                frameTonality = frameTonality - bandTonality[b - 9];
            }
            relativeE = relativeE + (ln - low) / (span + 0x1.4f8b58p-17f);
            frameStationarity = frameStationarity + stationarity;
            prevBandTonality[b] = bt;
            var weighted = ((float) (b - 18) * 0x1.eb851ep-6f + 1.0f) * frameTonality;
            maxFrameTonality = weighted < maxFrameTonality ? maxFrameTonality : weighted;
            slope = bt * (float) (b - 8) + slope;
            lo = hi;
        }
        leakage(info);
        var specVariability = 0.0f;
        for (var i = 0; i < FRAMES; i++) {
            var minDist = 0x1.c6bf52p+49f;
            for (var j = 0; j < FRAMES; j++) {
                var dist = 0.0f;
                for (var k = 0; k < BANDS; k++) {
                    var d = logEnergy[i * BANDS + k] - logEnergy[j * BANDS + k];
                    dist = d * d + dist;
                }
                minDist = j == i ? minDist : dist > minDist ? minDist : dist;
            }
            specVariability = specVariability + minDist;
        }
        var bandwidth = bandwidth(info, count0, hpEner, noiseFloor);
        var loudness = (float) MuslLog.log10(frameLoudness) * 20.0f;
        var tracker = eTracker + -0x1.89374cp-9f;
        tracker = tracker > loudness ? tracker : loudness;
        eTracker = tracker;
        lowECount = (1.0f - alphaE) * lowECount + (loudness < tracker + -30.0f ? alphaE : -0.0f);
        for (var i = 0; i < 8; i++) {
            var sum = 0.0f;
            for (var b = 0; b < 16; b++) {
                sum = DCT[16 * i + b] * bandLogE[b] + sum;
            }
            bfcc[i] = sum;
        }
        for (var i = 0; i < 8; i++) {
            var sum = 0.0f;
            for (var b = 0; b < 16; b++) {
                sum = DCT[16 * i + b] * 0.5f * (highE[b] + lowE[b]) + sum;
            }
            midE[i] = sum;
        }
        var noisy = frameNoisiness / 18.0f;
        info.activity = (1.0f - noisy) * (count0 < 10 ? 0.5f : relativeE / 18.0f) + noisy;
        var ft = maxFrameTonality / 9.0f;
        var decayed = prevTonality * 0x1.99999ap-1f;
        ft = decayed < ft ? ft : decayed;
        prevTonality = ft;
        info.tonalitySlope = slope * 0x1p-6f;
        var counted = count0 >= 9999 ? 10000 : count0 + 1;
        count = counted;
        eCount = (eCount + 1) % FRAMES;
        info.tonality = ft;
        features(counted, count0, specVariability, frameStationarity, info);
        dense(AnalysisMlpData.LAYER0_BIAS, AnalysisMlpData.LAYER0_WEIGHTS, 25, 32, false, features, layerOut);
        gru(layerOut);
        dense(AnalysisMlpData.LAYER2_BIAS, AnalysisMlpData.LAYER2_WEIGHTS, 24, 2, true, rnnState, probs);
        info.activityProbability = probs[1];
        info.musicProb = probs[0];
        var reported = count0 < 3 ? 20 : bandwidth;
        info.bandwidth = reported;
        prevBandwidth = reported;
        info.noisiness = noisy;
        info.valid = true;
        return true;
    }

    /**
     * Returns the energy of FFT bin {@code i} and its mirror {@code 480 - i}.
     */
    private float binEnergy(int i) {
        var out = fftOut;
        var a = out[2 * i];
        var b = out[2 * (480 - i)];
        var c = out[2 * i + 1];
        var d = out[2 * (480 - i) + 1];
        return a * a + b * b + c * c + d * d;
    }

    /**
     * Spreads the band levels up and down the spectrum and records, per band, how far it stands out of the
     * leakage of its neighbours.
     */
    private void leakage(Info info) {
        var from = bandLog2[0];
        var to = from + -2.5f;
        leakFrom[0] = from;
        leakTo[0] = to;
        var previous = TBANDS[0];
        for (var b = 1; b <= BANDS; b++) {
            var t = TBANDS[b];
            var width = (float) (t - previous);
            var leak = (width + width) * 0.25f;
            var level = bandLog2[b];
            var up = from + leak;
            from = up < level ? up : level;
            leakFrom[b] = from;
            var down = to - leak;
            var floor = level + -2.5f;
            to = floor < down ? down : floor;
            leakTo[b] = to;
            previous = t;
        }
        from = leakFrom[BANDS - 1];
        to = leakTo[BANDS - 1];
        var nextStart = TBANDS[BANDS - 1];
        for (var b = BANDS - 2; b >= 0; b--) {
            var t = TBANDS[b];
            var width = (float) (nextStart - t);
            var leak = (width + width) * 0.25f;
            var up = from + leak;
            var current = leakFrom[b];
            from = current > up ? up : current;
            leakFrom[b] = from;
            var down = to - leak;
            var currentTo = leakTo[b];
            to = currentTo < down ? down : currentTo;
            leakTo[b] = to;
            nextStart = t;
        }
        for (var b = 0; b <= BANDS; b++) {
            var level = bandLog2[b];
            var below = leakTo[b] - level;
            var above = level - (leakFrom[b] + 2.5f);
            var boost = (below < 0 ? 0.0f : below) + (above < 0 ? 0.0f : above);
            var steps = Libm.truncate(Math.floor((double) (boost * 64.0f) + 0.5));
            info.leakBoost[b] = (byte) (steps >= 255 ? 255 : steps);
        }
    }

    /**
     * Finds the highest band above the noise floor and not masked by the bands below it, and the share of the energy
     * below the highest pitch.
     *
     * @return the bandwidth, 0 to 20, before the start-up override
     */
    private int bandwidth(Info info, int count0, float hpEner, float noiseFloor) {
        var decay = count0 < 2 ? 0.0f : 1.0f - 1.0f / (float) (count0 >= 100 ? 100 : count0 + 1);
        var mask = 0.0f;
        var previous = prevBandwidth;
        var bandwidth = 0;
        var maxE = 0.0f;
        var below = 0.0f;
        var above = 0.0f;
        var noiseFloor3 = noiseFloor * 3.0f;
        var lo = TBANDS[0];
        for (var b = 0; b < BANDS; b++) {
            var hi = TBANDS[b + 1];
            var e = 0.0f;
            for (var i = lo; i < hi; i++) {
                e = e + binEnergy(i);
            }
            var decayed = decay * meanE[b];
            var mean = e < decayed ? decayed : e;
            meanE[b] = mean;
            var low = b < 11;
            maxE = maxE > e ? maxE : e;
            if (maxE < e * 1e9f) {
                var width = (float) (hi - lo);
                var peak = e > mean ? e : mean;
                bandwidth = noiseFloor3 * width < peak || e > noiseFloor * width ? b + 1 : bandwidth;
            }
            below = below + (low ? e : -0.0f);
            above = above + (low ? -0.0f : e);
            masked[b] = e < mask * (b < previous ? 0x1.47ae14p-7f : 0x1.99999ap-5f);
            var spread = mask * 0x1.99999ap-5f;
            mask = e < spread ? spread : e;
            lo = hi;
        }
        var maskedTop = false;
        if (rate == 48000) {
            var e = hpEner * 0x1.234568p-12f;
            var decayed = decay * meanE[BANDS];
            var mean = decayed > e ? decayed : e;
            meanE[BANDS] = mean;
            var wide = previous == 20;
            var ratio = wide ? 10.0f : 30.0f;
            var peak = mean < e ? e : mean;
            if (noiseFloor * (ratio * 3.0f) * 160.0f < peak | e > noiseFloor * ratio * 160.0f) {
                bandwidth = 20;
            }
            above = e + above;
            maskedTop = e < (wide ? 0x1.47ae14p-7f : 0x1.99999ap-5f) * mask;
        }
        info.maxPitchRatio = above > below ? below / above : 1.0f;
        if (bandwidth == 20 && maskedTop) {
            return 18;
        }
        var lower = bandwidth - 1;
        if (lower < 0 || lower > BANDS - 1) {
            return bandwidth;
        }
        return masked[lower] ? lower : bandwidth;
    }

    /**
     * Updates the cepstral memories and fills the network's 25 features.
     */
    private void features(int counted, int count0, float specVariability, float frameStationarity, Info info) {
        var f = features;
        for (var i = 0; i < 4; i++) {
            f[i] = cmean[i] * -0x1.6f559cp+0f + (mem[8 + i] * 0x1.64d402p-1f + ((bfcc[i] + mem[24 + i])
                    * -0x1.f7c45cp-4f + (mem[i] + mem[16 + i]) * 0x1.f7c1bep-2f));
        }
        var alpha = 1.0f / (float) (count0 >= 10 ? 10 : count0 + 1);
        var keep = 1.0f - alpha;
        for (var i = 0; i < 4; i++) {
            cmean[i] = keep * cmean[i] + alpha * bfcc[i];
        }
        for (var i = 0; i < 4; i++) {
            f[4 + i] = (bfcc[i] - mem[24 + i]) * 0x1.43d1ccp-1f + (mem[i] - mem[16 + i]) * 0x1.43d1ccp-2f;
        }
        for (var i = 0; i < 3; i++) {
            f[8 + i] = mem[8 + i] * -0x1.11ac9ap-1f + ((bfcc[i] + mem[24 + i]) * 0x1.11ac9ap-1f
                    + (mem[i] + mem[16 + i]) * -0x1.11ac9ap-2f);
        }
        if (counted >= 6) {
            for (var i = 0; i < 9; i++) {
                var v = f[i];
                std[i] = keep * std[i] + v * (alpha * v);
            }
        }
        var variability = (float) Math.sqrt(specVariability * 0.125f / 18.0f);
        var stationarity = frameStationarity / 18.0f;
        for (var i = 0; i < 4; i++) {
            f[i] = bfcc[i] - midE[i];
        }
        for (var i = 0; i < 8; i++) {
            mem[24 + i] = mem[16 + i];
            mem[16 + i] = mem[8 + i];
            mem[8 + i] = mem[i];
            mem[i] = bfcc[i];
        }
        for (var i = 0; i < 9; i++) {
            f[11 + i] = (float) Math.sqrt(std[i]) - STD_BIAS[i];
        }
        f[18] = variability + -0x1.8f5c28p-1f;
        f[20] = info.tonality + -0x1.3cdf6ap-3f;
        f[22] = stationarity + -0x1.7cc87ap-1f;
        f[21] = info.activity + -0x1.730468p-1f;
        f[23] = info.tonalitySlope + 0x1.1b823cp-4f;
        f[24] = lowECount + -0x1.163dc4p-4f;
    }

    /**
     * Runs a dense layer of int8 weights scaled by {@code 2^-7}, with the hyperbolic tangent or the logistic.
     */
    private static void dense(byte[] biases, byte[] weights, int inputs, int neurons, boolean sigmoid, float[] in,
                              float[] out) {
        for (var i = 0; i < neurons; i++) {
            out[i] = biases[i];
        }
        for (var i = 0; i < neurons; i++) {
            var sum = out[i];
            for (var j = 0; j < inputs; j++) {
                sum = (float) weights[j * neurons + i] * in[j] + sum;
            }
            out[i] = sum;
        }
        for (var i = 0; i < neurons; i++) {
            out[i] = out[i] * 0x1p-7f;
        }
        for (var i = 0; i < neurons; i++) {
            out[i] = sigmoid ? tansig(out[i] * 0.5f) * 0.5f + 0.5f : tansig(out[i]);
        }
    }

    /**
     * Runs the recurrent layer on {@link #rnnState}: update gate, reset gate, then the candidate state from the input
     * and the reset state.
     */
    private void gru(float[] in) {
        var n = 24;
        var m = 32;
        var stride = 3 * n;
        gate(0, n, m, stride, in, rnnState, gateZ);
        for (var i = 0; i < n; i++) {
            gateZ[i] = tansig(gateZ[i] * 0x1p-7f * 0.5f) * 0.5f + 0.5f;
        }
        gate(n, n, m, stride, in, rnnState, gateR);
        for (var i = 0; i < n; i++) {
            gateR[i] = tansig(gateR[i] * 0x1p-7f * 0.5f) * 0.5f + 0.5f;
        }
        for (var j = 0; j < n; j++) {
            resetState[j] = rnnState[j] * gateR[j];
        }
        gate(2 * n, n, m, stride, in, resetState, gateH);
        for (var i = 0; i < n; i++) {
            var z = gateZ[i];
            gateH[i] = z * rnnState[i] + (1.0f - z) * tansig(gateH[i] * 0x1p-7f);
        }
        System.arraycopy(gateH, 0, rnnState, 0, n);
    }

    /**
     * Sums one gate's bias, input weights and recurrent weights.
     */
    private static void gate(int column, int n, int m, int stride, float[] in, float[] state, float[] out) {
        for (var i = 0; i < n; i++) {
            out[i] = AnalysisMlpData.LAYER1_BIAS[column + i];
        }
        for (var i = 0; i < n; i++) {
            var sum = out[i];
            for (var j = 0; j < m; j++) {
                sum = (float) AnalysisMlpData.LAYER1_WEIGHTS[column + j * stride + i] * in[j] + sum;
            }
            out[i] = sum;
        }
        for (var i = 0; i < n; i++) {
            var sum = out[i];
            for (var j = 0; j < n; j++) {
                sum = (float) AnalysisMlpData.LAYER1_RECURRENT_WEIGHTS[column + j * stride + i] * state[j] + sum;
            }
            out[i] = sum;
        }
    }

    /**
     * Returns the hyperbolic tangent by table and first-order correction: 1 at or above 8 (NaN included), -1 at or
     * below -8.
     */
    private static float tansig(float x) {
        if (!(x < 8.0f)) {
            return 1.0f;
        }
        if (!(x > -8.0f)) {
            return -1.0f;
        }
        var negative = x < 0;
        var a = negative ? -x : x;
        var i = Libm.truncate((float) Math.floor(a * 25.0f + 0.5f));
        var r = (float) i * -0x1.47ae14p-5f + a;
        var y = TANSIG[i];
        y = r * (1.0f - y * y) * (1.0f - y * r) + y;
        return negative ? -y : y;
    }

    /**
     * Returns an approximation of {@code atan2(y, x)}, zero where {@code x^2 + y^2 < 1e-18}.
     */
    private static float atan2(float y, float x) {
        var x2 = x * x;
        var y2 = y * y;
        if (x2 + y2 < 0x1.2725dep-60f) {
            return 0.0f;
        }
        var sign = y < 0 ? -HALF_PI : HALF_PI;
        if (x2 < y2) {
            return sign - y * x * (x2 * ATAN_A + y2) / ((x2 * ATAN_B + y2) * (x2 * ATAN_C + y2));
        }
        var xy = x * y;
        return sign + xy * (y2 * ATAN_A + x2) / ((y2 * ATAN_B + x2) * (y2 * ATAN_C + x2))
                - (xy < 0 ? -HALF_PI : HALF_PI);
    }

    /**
     * Downmixes {@code subframe} samples at 24 kHz to unit scale and resamples them to 24 kHz into {@code y}.
     *
     * @return the energy above 12 kHz, for 48 kHz input; 0 otherwise
     */
    private float downmixAndResample(short[] pcm, int pcmOffset, float[] y, int yOffset, int subframe, int offset,
                                     int second, int channels) {
        if (subframe == 0) {
            return 0.0f;
        }
        if (rate == 48000) {
            subframe <<= 1;
            offset <<= 1;
        } else if (rate == 16000) {
            subframe = (subframe << 1) / 3;
            offset = (offset << 1) / 3;
        }
        var tmp = downmixed;
        for (var j = 0; j < subframe; j++) {
            tmp[j] = pcm[pcmOffset + (offset + j) * channels];
        }
        if (second >= 0) {
            for (var j = 0; j < subframe; j++) {
                tmp[j] = tmp[j] + (float) pcm[pcmOffset + (offset + j) * channels + second];
            }
        } else if (second == -2) {
            for (var c = 1; c < channels; c++) {
                for (var j = 0; j < subframe; j++) {
                    tmp[j] = tmp[j] + (float) pcm[pcmOffset + (offset + j) * channels + c];
                }
            }
        }
        var scale = second == -2 ? 0x1p-15f / (float) channels : second >= 0 ? 0x1p-16f : 0x1p-15f;
        for (var j = 0; j < subframe; j++) {
            tmp[j] = scale * tmp[j];
        }
        if (rate == 48000) {
            return decimate(y, yOffset, tmp, subframe);
        }
        if (rate == 24000) {
            System.arraycopy(tmp, 0, y, yOffset, subframe);
        } else if (rate == 16000) {
            var tripled = repeated;
            for (var j = 0; j < subframe; j++) {
                var v = tmp[j];
                tripled[3 * j] = v;
                tripled[3 * j + 1] = v;
                tripled[3 * j + 2] = v;
            }
            decimate(y, yOffset, tripled, 3 * subframe);
        }
        return 0.0f;
    }

    /**
     * Decimates by two with a pair of all-pass sections and returns the energy of the high-pass output.
     */
    private float decimate(float[] out, int outOffset, float[] in, int length) {
        var s = downmixState;
        var hp = 0.0f;
        var half = length / 2;
        for (var k = 0; k < half; k++) {
            var even = in[2 * k];
            var s0 = s[0];
            var x0 = (even - s0) * 0x1.3701fep-1f;
            s[0] = even + x0;
            var odd = in[2 * k + 1];
            var s1 = s[1];
            var x1 = (odd - s1) * 0x1.347d8p-3f;
            s[1] = odd + x1;
            var s2 = s[2];
            var x2 = (-odd - s2) * 0x1.347d8p-3f;
            s[2] = x2 - odd;
            var allpass = s0 + x0;
            out[outOffset + k] = (s1 + allpass + x1) * 0.5f;
            var high = allpass + s2 + x2;
            hp = high * high + hp;
        }
        return hp;
    }

    /**
     * Reads back the result for a frame of {@code len} samples per channel: the window at the read position (the
     * second one for frames longer than 20 ms), its bandwidth widened over the neighbouring windows, its tonality
     * raised by the next windows, and its music probability averaged over the windows available after it, weighted by
     * their activity.
     */
    private void result(Info out, int len) {
        var read = readPos;
        var subframes = readSubframe + len / (rate / 400);
        var advanced = read;
        while (subframes >= 8) {
            subframes -= 8;
            advanced++;
        }
        readSubframe = subframes;
        readPos = advanced >= DETECT_SIZE ? advanced - DETECT_SIZE : advanced;
        var write = writePos;
        var pos = read;
        if (rate / 50 < len && write != read) {
            pos = read + 1 == DETECT_SIZE ? 0 : read + 1;
        }
        if (pos == write) {
            pos--;
        }
        if (pos < 0) {
            pos = DETECT_SIZE - 1;
        }
        out.copyFrom(infos[pos]);
        if (!out.valid) {
            return;
        }
        var lookahead = write - read;
        if (lookahead < 0) {
            lookahead += DETECT_SIZE;
        }
        var tonalityMax = out.tonality;
        var tonalitySum = out.tonality;
        var tonalityCount = 1;
        var span = 6;
        var p = pos;
        for (var k = 0; k < 3; k++) {
            p = p + 1 == DETECT_SIZE ? 0 : p + 1;
            if (p == write) {
                break;
            }
            var t = infos[p].tonality;
            var bw = infos[p].bandwidth;
            out.bandwidth = bw < out.bandwidth ? out.bandwidth : bw;
            tonalityMax = t < tonalityMax ? tonalityMax : t;
            span--;
            tonalitySum = tonalitySum + t;
            tonalityCount++;
        }
        p = pos;
        for (var k = 0; k < span; k++) {
            p = p <= 0 ? DETECT_SIZE - 1 : p - 1;
            if (p == write) {
                break;
            }
            var bw = infos[p].bandwidth;
            out.bandwidth = bw < out.bandwidth ? out.bandwidth : bw;
        }
        var average = tonalitySum / (float) tonalityCount;
        var lowered = tonalityMax + -0x1.99999ap-3f;
        out.tonality = lowered < average ? average : lowered;
        var vpos = pos;
        var mpos = pos;
        if (lookahead >= 16) {
            vpos = vpos > DETECT_SIZE - 2 ? vpos - (DETECT_SIZE - 1) : vpos + 1;
            mpos = mpos > DETECT_SIZE - 6 ? mpos - (DETECT_SIZE - 5) : mpos + 5;
        }
        var vad = infos[vpos].activityProbability;
        var probCount = vad < 0x1.99999ap-4f ? 0x1.99999ap-4f : vad;
        var probSum = infos[mpos].musicProb * probCount;
        var probMin = 1.0f;
        var probMax = 0.0f;
        mpos = mpos + 1 == DETECT_SIZE ? 0 : mpos + 1;
        if (mpos != write) {
            while (true) {
                vpos = vpos + 1 == DETECT_SIZE ? 0 : vpos + 1;
                if (vpos == write) {
                    break;
                }
                var posVad = infos[vpos].activityProbability;
                var d = vad - posVad;
                var up = (d * 10.0f + probSum) / probCount;
                probMax = up > probMax ? up : probMax;
                var down = (d * -10.0f + probSum) / probCount;
                probMin = down < probMin ? down : probMin;
                var weight = posVad < 0x1.99999ap-4f ? 0x1.99999ap-4f : posVad;
                probCount = probCount + weight;
                probSum = weight * infos[mpos].musicProb + probSum;
                mpos = mpos + 1 == DETECT_SIZE ? 0 : mpos + 1;
                if (mpos == write) {
                    break;
                }
            }
        }
        var music = probSum / probCount;
        out.musicProb = music;
        var high = music > probMax ? music : probMax;
        probMax = high < 1.0f ? high : 1.0f;
        var low = music < probMin ? music : probMin;
        probMin = low > 0.0f ? low : 0.0f;
        if (lookahead <= 9) {
            var pastMin = probMin;
            var pastMax = probMax;
            var past = count - 1 > 15 ? 15 : count - 1;
            var q = pos;
            for (var k = 0; k < past; k++) {
                q = q <= 0 ? DETECT_SIZE - 1 : q - 1;
                var m = infos[q].musicProb;
                pastMax = m < pastMax ? pastMax : m;
                pastMin = m > pastMin ? pastMin : m;
            }
            var weight = (float) lookahead * -0x1.99999ap-4f + 1.0f;
            var top = vad * 0x1.99999ap-4f + pastMax;
            probMax = weight * ((top > 1.0f ? 1.0f : top) - probMax) + probMax;
            var bottom = vad * -0x1.99999ap-4f + pastMin;
            probMin = weight * ((bottom < 0.0f ? 0.0f : bottom) - probMin) + probMin;
        }
        out.musicProbMax = probMax;
        out.musicProbMin = probMin;
    }

    /**
     * The result of one analysis window, or of a frame read back: a 64-byte record in the module.
     */
    static final class Info {
        /** Whether the record holds a result (offset 0). */
        boolean valid;
        /** The tonality, 0 to 1 (offset 4). */
        float tonality;
        /** The tilt of the band tonalities (offset 8). */
        float tonalitySlope;
        /** The noisiness of the phase (offset 12). */
        float noisiness;
        /** The spectral activity (offset 16). */
        float activity;
        /** The probability of music (offset 20). */
        float musicProb;
        /** The lower bound of the music probability over the look-ahead (offset 24). */
        float musicProbMin;
        /** The upper bound of the music probability over the look-ahead (offset 28). */
        float musicProbMax;
        /** The bandwidth as a band count, 0 to 20 (offset 32). */
        int bandwidth;
        /** The probability of activity, speech or music (offset 36). */
        float activityProbability;
        /** The share of the energy below the highest pitch band (offset 40). */
        float maxPitchRatio;
        /** Per band, how far it stands out of its neighbours' leakage, in 1/64 of a log2 unit (offset 44). */
        final byte[] leakBoost = new byte[LEAK_BANDS];

        /**
         * Copies another record.
         *
         * @param other the record to copy
         */
        void copyFrom(Info other) {
            valid = other.valid;
            tonality = other.tonality;
            tonalitySlope = other.tonalitySlope;
            noisiness = other.noisiness;
            activity = other.activity;
            musicProb = other.musicProb;
            musicProbMin = other.musicProbMin;
            musicProbMax = other.musicProbMax;
            bandwidth = other.bandwidth;
            activityProbability = other.activityProbability;
            maxPitchRatio = other.maxPitchRatio;
            System.arraycopy(other.leakBoost, 0, leakBoost, 0, LEAK_BANDS);
        }

        /**
         * Clears the record.
         */
        void clear() {
            valid = false;
            tonality = 0;
            tonalitySlope = 0;
            noisiness = 0;
            activity = 0;
            musicProb = 0;
            musicProbMin = 0;
            musicProbMax = 0;
            bandwidth = 0;
            activityProbability = 0;
            maxPitchRatio = 0;
            Arrays.fill(leakBoost, (byte) 0);
        }
    }
}
