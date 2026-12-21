/* Implements MLow per spec/encoder/vad.md. The filter bank, the square-root and logarithm approximations and the
   sigmoid follow libopus 1.6.1 (silk/ana_filt_bank_1.c, silk/lin2log.c, silk/sigm_Q15.c, silk/SigProc_FIX.h) through
   Smalt 1.0.0 (AnaFiltBank1.java, LinLog.java, SigmQ15.java, SigProcFix.java). Copyright Skype Limited; BSD
   3-Clause License. Copyright Smalt authors; MIT. Modified for mlow. */
package com.github.auties00.mlow.internal.encoder;

import java.util.Arrays;

/**
 * The encoder's voice activity detector and discontinuous-transmission state: per 20 ms chunk (10 ms frames are one
 * chunk), a four-band analysis of the 16 kHz input gives a speech activity level, which against the activity
 * threshold marks the chunk active (2), in hangover (1) or inactive (0); with discontinuous transmission on, a frame
 * with no active or hangover chunk is a DTX frame, and the state schedules its comfort-noise updates.
 *
 * <p>Fixed point as SILK's detector, with the module's filter-bank coefficients, its three tuning settings (requests
 * 4064, 4066 and 4068, each 0 to 100) and a sigmoid, rather than SILK's smoothing, for the activity level.
 */
final class Vad {
    /** The most samples of one chunk at 16 kHz. */
    private static final int MAX_CHUNK = 320;
    /** The tilt weights of the four bands. */
    private static final int[] TILT_WEIGHTS = {30000, 6000, -12000, -12000};
    /** The sigmoid's slopes, Q10, and its values below and above zero, Q15. */
    private static final int[] SIGMOID_SLOPE = {237, 153, 73, 30, 12, 7};
    private static final int[] SIGMOID_POSITIVE = {16384, 23955, 28861, 31213, 32178, 32548};
    private static final int[] SIGMOID_NEGATIVE = {16384, 8812, 3906, 1554, 589, 219};

    /** The filter bank's three stages, two words each. */
    final int[] analysis = new int[6];
    /** The lowest band's high-pass memory. */
    int highpass;
    /** The energy of the last subframe of each band. */
    final int[] lastEnergy = new int[4];
    /** The noise level of each band. */
    final int[] noise = new int[4];
    /** The inverse noise level of each band. */
    final int[] inverseNoise = new int[4];
    /** The noise level bias of each band. */
    final int[] bias = new int[4];
    /** The frames counted for the noise adaptation's floor, up to 1000. */
    int counter;
    /** The speech activity level of the last chunk, 0 to 255. */
    int activity;
    /** The spectral tilt of the last chunk. */
    int tilt;
    /** The hangover left, in milliseconds. */
    int hangover;
    /** Whether the last frame was a DTX frame. */
    boolean dtx;
    /** Whether the last DTX frame carries a comfort-noise update. */
    boolean update;
    /** The comfort-noise update interval, in milliseconds. */
    int updateInterval;
    /** The time to the next comfort-noise update, in milliseconds. */
    int updateLeft;

    // The comfort-noise store, kept with the DTX state (DTX state +20 on) and shared by both coded channels.

    /** The slot of the last comfort-noise update, or -1 (DTX state +20). */
    int sidSlot;
    /** The slot the last store went to, 0 to 2 (DTX state +24). */
    int storeSlot;
    /** The energy of each stored frame (DTX state +28). */
    final float[] storeEnergy = new float[3];
    /** The low-bitrate flag each frame was stored with (DTX state +40). */
    final int[] storeLowBitrate = new int[3];
    /** The stored frames (DTX state +52). */
    final ParameterRecord[] storeRecords = {new ParameterRecord(), new ParameterRecord(), new ParameterRecord()};
    /** The stored high-band indices, two per slot (DTX state +4300). */
    final int[] storeHighband = new int[6];

    /** Per chunk of the last frame: 2 active, 1 hangover, 0 inactive. */
    final int[] chunkState = new int[6];
    /** Per chunk of the last frame: the activity level over 256. */
    final float[] chunkActivity = new float[6];
    /** Whether a chunk of the last frame was active. */
    boolean anyActive;
    /** Whether a chunk of the last frame was active or in hangover. */
    boolean anySpeech;
    /** The chunks of the last frame. */
    int chunks;

    private final short[] bands = new short[MAX_CHUNK + MAX_CHUNK / 4];
    private final int[] energy = new int[4];

    Vad() {
        reset();
    }

    /**
     * Returns the detector to the state of a new encoder.
     */
    void reset() {
        Arrays.fill(analysis, 0);
        highpass = 0;
        Arrays.fill(lastEnergy, 0);
        for (var b = 0; b < 4; b++) {
            bias[b] = StrictMath.max(50 / (b + 1), 1);
            noise[b] = 100 * bias[b];
            inverseNoise[b] = Integer.MAX_VALUE / noise[b];
        }
        counter = 15;
        activity = 0;
        tilt = 0;
        hangover = 60;
        dtx = false;
        update = false;
        updateInterval = 400;
        updateLeft = 0;
        sidSlot = 0;
        storeSlot = 0;
        Arrays.fill(storeEnergy, Float.MAX_VALUE);
        Arrays.fill(storeLowBitrate, 0);
        for (var r : storeRecords) {
            r.clear();
        }
        Arrays.fill(storeHighband, 0);
        Arrays.fill(chunkState, 0);
        Arrays.fill(chunkActivity, 0.0f);
        anyActive = false;
        anySpeech = false;
        chunks = 0;
    }

    /**
     * Copies the state of another detector.
     *
     * @param other the detector to copy
     */
    void copyFrom(Vad other) {
        System.arraycopy(other.analysis, 0, analysis, 0, analysis.length);
        highpass = other.highpass;
        System.arraycopy(other.lastEnergy, 0, lastEnergy, 0, 4);
        System.arraycopy(other.noise, 0, noise, 0, 4);
        System.arraycopy(other.inverseNoise, 0, inverseNoise, 0, 4);
        System.arraycopy(other.bias, 0, bias, 0, 4);
        counter = other.counter;
        activity = other.activity;
        tilt = other.tilt;
        hangover = other.hangover;
        dtx = other.dtx;
        update = other.update;
        updateInterval = other.updateInterval;
        updateLeft = other.updateLeft;
        sidSlot = other.sidSlot;
        storeSlot = other.storeSlot;
        System.arraycopy(other.storeEnergy, 0, storeEnergy, 0, 3);
        System.arraycopy(other.storeLowBitrate, 0, storeLowBitrate, 0, 3);
        for (var i = 0; i < 3; i++) {
            storeRecords[i].copyFrom(other.storeRecords[i]);
        }
        System.arraycopy(other.storeHighband, 0, storeHighband, 0, 6);
        System.arraycopy(other.chunkState, 0, chunkState, 0, chunkState.length);
        System.arraycopy(other.chunkActivity, 0, chunkActivity, 0, chunkActivity.length);
        anyActive = other.anyActive;
        anySpeech = other.anySpeech;
        chunks = other.chunks;
    }

    /**
     * Analyses one frame of 16 kHz input chunk by chunk and updates the DTX state.
     *
     * @param pcm the frame's samples at 16 kHz
     * @param offset the index of the first sample
     * @param chunkLength the samples of one chunk
     * @param chunkCount the chunks of the frame, 1 to 6
     * @param frameMillis the frame's duration in milliseconds
     * @param noiseAdaptation request 4064, the noise level adaptation's tuning
     * @param snrScale request 4066, the activity slope's tuning
     * @param lowCut request 4068, the lowest band's high-pass tuning
     * @param threshold the activity threshold (request 4090 over 100)
     * @param analysisActivity the tonality analysis's verdict: 1 active, 0 inactive, -1 none
     * @param hangoverMillis request 4080, the hangover in milliseconds
     * @param discontinuous whether discontinuous transmission is on
     */
    void analyse(short[] pcm, int offset, int chunkLength, int chunkCount, int frameMillis, int noiseAdaptation,
                 int snrScale, int lowCut, float threshold, int analysisActivity, int hangoverMillis,
                 boolean discontinuous) {
        anyActive = false;
        anySpeech = false;
        chunks = chunkCount;
        var adapt = clampPercent(noiseAdaptation);
        var scale = clampPercent(snrScale);
        var cut = clampPercent(lowCut);
        for (var c = 0; c < chunkCount; c++) {
            chunk(pcm, offset + c * chunkLength, chunkLength, adapt, scale, cut);
            var level = activity * 0x1p-8f;
            if (analysisActivity == 0) {
                var limit = trunc((double) (threshold * 256.0f) + 0.5);
                if (activity >= limit) {
                    activity = limit - 1;
                    level = activity * 0x1p-8f;
                }
            }
            chunkActivity[c] = level;
            chunkState[c] = threshold < level ? 2 : 0;
        }
        for (var c = 0; c < chunkCount; c++) {
            if (chunkState[c] == 2) {
                hangover = hangoverMillis;
                anyActive = true;
            } else if (hangover > 0) {
                chunkState[c] = 1;
                hangover -= frameMillis / chunkCount;
            }
            if (chunkState[c] != 0) {
                anySpeech = true;
            }
        }
        if (discontinuous) {
            dtx = !anySpeech;
            if (anySpeech) {
                updateLeft = 0;
            } else {
                update = true;
                if (updateInterval > frameMillis) {
                    if (frameMillis <= updateLeft) {
                        update = false;
                        updateLeft -= frameMillis;
                    } else {
                        updateLeft = updateInterval;
                    }
                }
            }
        } else {
            dtx = false;
            updateLeft = 0;
        }
    }

    private static int clampPercent(int value) {
        var v = StrictMath.max(value, 0);
        return Integer.compareUnsigned(v, 100) >= 0 ? 100 : v;
    }

    private static int trunc(double x) {
        return StrictMath.abs(x) < 0x1p31 ? (int) x : Integer.MIN_VALUE;
    }

    /**
     * Updates the activity level and the tilt from one chunk.
     */
    private void chunk(short[] pcm, int offset, int n, int adapt, int scale, int cut) {
        var eighth = n >> 3;
        var quarter = n >> 2;
        var half = n >> 1;
        var x1 = eighth + quarter;
        var x2 = eighth + x1;
        var x3 = quarter + x2;
        filterBank(pcm, offset, 0, bands, 0, bands, x3, n);
        filterBank(bands, 0, 2, bands, 0, bands, x2, half);
        filterBank(bands, 0, 4, bands, 0, bands, x1, quarter);
        if (n >= 8) {
            var a = (100 - cut) * 53084 / 100;
            var aLow = a & 0xFFFF;
            var aHigh = a >> 16;
            var b = (a + 65536) / 2;
            var bLow = b & 0xFFFF;
            var bHigh = b >> 16;
            var state = highpass;
            for (var i = 0; i < eighth; i++) {
                int x = bands[i];
                var t = ((bLow * x) >> 16) + x * bHigh;
                var y = state - t;
                y = y <= -32768 ? -32768 : y;
                y = y >= 32767 ? 32767 : y;
                bands[i] = (short) y;
                state = y * aHigh + t + ((y * aLow) >> 16);
            }
            highpass = state;
        }
        for (var b = 0; b < 4; b++) {
            var length = n >> StrictMath.min(4 - b, 3);
            var sub = length >> 2;
            var count = StrictMath.max(sub, 1);
            var start = b == 0 ? 0 : b == 1 ? x1 : b == 2 ? x2 : x3;
            var total = lastEnergy[b];
            var sum = 0;
            var at = 0;
            for (var s = 0; s < 4; s++) {
                sum = 0;
                if (length >= 4) {
                    for (var i = 0; i < count; i++) {
                        var v = bands[start + at + i] >> 3;
                        sum += v * v;
                    }
                }
                var add = (sum >>> (s > 2 ? 1 : 0)) + total;
                total = add < 0 ? Integer.MAX_VALUE : add;
                at += sub;
            }
            energy[b] = total;
            lastEnergy[b] = sum;
        }
        var floor = 0;
        if (counter <= 999) {
            floor = 32767 / ((counter >> 4) + 1);
            counter++;
        }
        for (var b = 0; b < 4; b++) {
            var e = inverseNoise[b];
            var nrg = bias[b] + energy[b];
            nrg = nrg < 0 ? Integer.MAX_VALUE : nrg;
            var inv = Integer.MAX_VALUE / nrg;
            var nl = noise[b];
            int coef;
            if (nrg > nl << 3) {
                coef = 128;
            } else if (nl > nrg) {
                coef = 1024;
            } else {
                var v = smulww(inv, nl);
                coef = ((v >> 5) & -2048) | ((v >>> 5) & 2047);
            }
            coef = coef * (adapt + 100) / 100;
            coef = (short) (floor < coef ? coef : floor);
            var next = smlawb(e, inv - e, coef);
            inverseNoise[b] = next;
            var level = Integer.MAX_VALUE / next;
            noise[b] = level >= 0xFFFFFF ? 0xFFFFFF : level;
        }
        var sumSquared = 0;
        var tiltSum = 0;
        for (var b = 0; b < 4; b++) {
            var e = energy[b];
            var nl = noise[b];
            var speech = e - nl;
            if (speech > 0) {
                var ratio = Integer.compareUnsigned(e, 8388608) < 0 ? (e << 8) / (nl + 1) : e / ((nl >> 8) + 1);
                int snr = (short) (lin2log(ratio) - 1024);
                sumSquared += snr * snr;
                if (Integer.compareUnsigned(speech, 1048575) <= 0) {
                    snr = ((sqrtApprox(speech) << 6) & 0xFFC0) * snr >> 16;
                }
                tiltSum = smlawb(tiltSum, TILT_WEIGHTS[b], snr);
            }
        }
        var mean = sumSquared / 4;
        var snrDb = 0;
        if (sumSquared >= 4) {
            snrDb = (short) (sqrtApprox(mean) * 3);
        }
        var k = (150 - scale) * 300;
        var level = sigmoid(smulwb(k, snrDb) - 128) >> 7;
        activity = level >= 255 ? 255 : level;
        tilt = (sigmoid(tiltSum) << 1) - 32768;
    }

    /**
     * One stage of the analysis filter bank: splits {@code n} samples into a low and a high half-band.
     */
    private void filterBank(short[] in, int inOffset, int stage, short[] low, int lowOffset, short[] high,
                            int highOffset, int n) {
        var s0 = analysis[stage];
        var s1 = analysis[stage + 1];
        for (var k = 0; k < n >> 1; k++) {
            var odd = in[inOffset + 2 * k + 1] << 10;
            var y = odd - s1;
            var x = smulwb(y, 7788);
            var out2 = s1 + x;
            s1 = odd + x;
            var even = in[inOffset + 2 * k] << 10;
            y = even - s0;
            x = smlawb(y, y, -29322);
            var out1 = s0 + x;
            s0 = even + x;
            low[lowOffset + k] = sat16Round(out2 + out1);
            high[highOffset + k] = sat16Round(out2 - out1);
        }
        analysis[stage] = s0;
        analysis[stage + 1] = s1;
    }

    private static short sat16Round(int v) {
        if (v > 67107839) {
            return 32767;
        }
        if (v < -67109888) {
            return -32768;
        }
        return (short) (((v >> 10) + 1) >> 1);
    }

    private static int smulwb(int a, int b) {
        var s = (short) b;
        return (a >> 16) * s + (((a & 0xFFFF) * s) >> 16);
    }

    private static int smlawb(int a, int b, int c) {
        return a + smulwb(b, c);
    }

    private static int smulww(int a, int b) {
        return smulwb(a, b) + a * (((b >> 15) + 1) >> 1);
    }

    private static int lin2log(int x) {
        var lz = Integer.numberOfLeadingZeros(x);
        var frac = Integer.rotateRight(x, 24 - lz) & 0x7F;
        return frac - (lz << 7) + ((frac * (128 - frac) * 179) >>> 16) + 3968;
    }

    private static int sqrtApprox(int x) {
        if (x <= 0) {
            return 0;
        }
        var lz = Integer.numberOfLeadingZeros(x);
        var frac = Integer.rotateRight(x, 24 - lz) & 0x7F;
        var y = ((lz & 1) != 0 ? 32768 : 46214) >>> (lz >>> 1);
        return ((frac * 213 * y) >>> 16) + y;
    }

    private static int sigmoid(int x) {
        if (x < 0) {
            if (Integer.compareUnsigned(x, -191) < 0) {
                return 0;
            }
            var v = -x;
            var i = v >>> 5;
            return SIGMOID_NEGATIVE[i] - SIGMOID_SLOPE[i] * (v & 31);
        }
        if (x > 191) {
            return 32767;
        }
        var i = x >>> 5;
        return SIGMOID_SLOPE[i] * (x & 31) + SIGMOID_POSITIVE[i];
    }
}
