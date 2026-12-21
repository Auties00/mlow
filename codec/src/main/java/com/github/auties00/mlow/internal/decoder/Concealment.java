/* Implements MLow per spec/decoder/concealment.md and spec/decoder/highband.md (the high band's fields). */
package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.internal.math.Libm;
import com.github.auties00.mlow.internal.math.Musl;

import java.util.Arrays;

/**
 * What the decoder keeps of past frames to conceal lost ones and to fill silences: the last frame's parameters and
 * filter, the long-term gains, energies and pitches of recent subframes, and a short history of quiet frames
 * (their spectrum and level) from which background noise is generated while packets are missing. Instances are
 * not thread-safe.
 */
final class Concealment {
    /** The background-noise history holds this many frames at most. */
    static final int SLOTS = 8;

    /** The number of frames concealed since the last decoded one. */
    int concealed;
    /** The table of contents of the last decoded packet. */
    final Toc lastToc = new Toc();
    /** Whether background noise was added to the last packet. */
    boolean noiseActive;
    /** The noise generator of active concealment. */
    final int[] seed = new int[1];
    /** The magnitude smoother's state of active concealment, one entry. */
    final float[] magnitude = new float[1];
    /** The long-term gain of recent subframes, one per subframe of 20 ms. */
    final float[] ltpGain = new float[4];
    /** The energy of recent subframes, one per subframe of 20 ms. */
    final float[] energy = new float[4];
    /** The pitch of the last 16 blocks of 40 samples. */
    final float[] pitches = new float[16];
    /** The milliseconds missed since the last decoded packet. */
    int lostMs;
    /** The level of the background noise relative to the signal it was added to. */
    float noiseRatio;
    /** The number of milliseconds since concealment ended, while its filter is faded back. */
    int recovery;
    /** The filter of the last concealed frame. */
    final float[] concealedFilter = new float[17];
    /** The signal type of the last concealed frame. */
    int concealedType;
    /** The energy of the last concealed frame's filter response. */
    float concealedEnergy;
    /** The last frame's signal type. */
    int lastType;
    /** The last subframe's log gain, Q14. */
    int lastGain;
    /** The last subframe's pulse count. */
    int lastPulses;
    /** The last subframe's gain or shape index. */
    int lastGainIndex;
    /** The last subframe's frequencies. */
    final float[] lastLsf = new float[16];
    /** The last subframe's filter. */
    final float[] lastFilter = new float[17];
    /** The last block's pitch. */
    float lastPitch;
    /** The decay of active concealment's level. */
    float decay;
    /** The background noise's synthesis memory. */
    final float[] noiseMemory = new float[16];
    /** Each history slot's frequencies, 16 per slot. */
    final float[] slotLsf = new float[16 * SLOTS];
    /** Each history slot's gain per sample. */
    final float[] slotGain = new float[SLOTS];
    /** Each history slot's frame energy. */
    final float[] slotEnergy = new float[SLOTS];
    /** The slot the next quiet frame goes to. */
    int slotNext;
    /** The number of slots filled. */
    int slotCount;
    /** The quietest slot. */
    int slotBest;
    /** The background noise generator. */
    final int[] noiseSeed = new int[1];
    /** The last 48 samples of the background noise, overlapped into the next packet. */
    final float[] noiseTail = new float[48];
    /** The last decoded sample, also the memory of the comfort weighting filter. */
    final float[] lastSample = new float[1];
    /** The smoothed gain of unvoiced subframes. */
    float smoothedGain;
    /** Each history slot's high-band envelope filter, five floats per slot (32 kHz layout; zero otherwise). */
    final float[] slotHighFilter = new float[5 * SLOTS];
    /** Each history slot's high-band energy per block of 80 samples (32 kHz layout; zero otherwise). */
    final float[] slotHighEnergy = new float[SLOTS];
    /** The high band's background noise synthesis memory. */
    final float[] highNoiseMemory = new float[4];
    /** The last 48 samples of the high band's background noise. */
    final float[] highNoiseTail = new float[48];

    /** The spectrum of the quiet frame a new decoder remembers. */
    private static final float[] INITIAL_LSF = {
            0x1.0e2d4ep-4f, 0x1.c10d2ap-3f, 0x1.9e9792p-2f, 0x1.31dd0ep-1f, 0x1.9511b2p-1f, 0x1.f90f64p-1f,
            0x1.2e931cp+0f, 0x1.60a4d0p+0f, 0x1.92c312p+0f, 0x1.c4ede8p+0f, 0x1.f70c2cp+0f, 0x1.149ea4p+1f,
            0x1.2dbd7cp+1f, 0x1.46cfc2p+1f, 0x1.5ff1bcp+1f, 0x1.7916dcp+1f,
    };

    private final float[] noise = new float[16 + 1920];
    private final float[] mixed = new float[1920];
    private final float[] noiseFilter = new float[17];
    private final Lsf lsf = new Lsf();
    private final float[] extension = new float[320];
    private final float[] highFilter = new float[5];

    void reset() {
        concealed = 0;
        lastToc.clear();
        noiseActive = false;
        seed[0] = 0;
        magnitude[0] = 0.0f;
        Arrays.fill(ltpGain, 0.0f);
        Arrays.fill(energy, 0.0f);
        Arrays.fill(pitches, 0.0f);
        lostMs = 0;
        noiseRatio = 0.0f;
        recovery = 0;
        Arrays.fill(concealedFilter, 0.0f);
        concealedType = 0;
        concealedEnergy = 0.0f;
        lastType = 0;
        lastGain = 0;
        lastPulses = 0;
        lastGainIndex = 0;
        Arrays.fill(lastLsf, 0.0f);
        Arrays.fill(lastFilter, 0.0f);
        lastPitch = 0.0f;
        decay = 0.0f;
        Arrays.fill(noiseMemory, 0.0f);
        Arrays.fill(slotLsf, 0.0f);
        Arrays.fill(slotGain, 0.0f);
        Arrays.fill(slotEnergy, 0.0f);
        slotNext = 0;
        slotCount = 0;
        slotBest = 0;
        noiseSeed[0] = 0;
        Arrays.fill(noiseTail, 0.0f);
        lastSample[0] = 0.0f;
        smoothedGain = 0.0f;
        Arrays.fill(slotHighFilter, 0.0f);
        Arrays.fill(slotHighEnergy, 0.0f);
        Arrays.fill(highNoiseMemory, 0.0f);
        Arrays.fill(highNoiseTail, 0.0f);
        // A new decoder's state: a 20 ms wideband table of contents, a very low last gain, and one remembered
        // quiet frame with a flat spectrum.
        lastToc.rate = 16000;
        lastToc.durationMs = 20;
        lastGain = -1474560;
        System.arraycopy(INITIAL_LSF, 0, slotLsf, 0, 16);
        slotGain[0] = 0x1.b7cdfep-34f;
        slotEnergy[0] = 0x1.5798eep-27f;
        slotNext = 1;
        slotCount = 1;
    }

    void copyFrom(Concealment o) {
        concealed = o.concealed;
        lastToc.copyFrom(o.lastToc);
        noiseActive = o.noiseActive;
        seed[0] = o.seed[0];
        magnitude[0] = o.magnitude[0];
        System.arraycopy(o.ltpGain, 0, ltpGain, 0, ltpGain.length);
        System.arraycopy(o.energy, 0, energy, 0, energy.length);
        System.arraycopy(o.pitches, 0, pitches, 0, pitches.length);
        lostMs = o.lostMs;
        noiseRatio = o.noiseRatio;
        recovery = o.recovery;
        System.arraycopy(o.concealedFilter, 0, concealedFilter, 0, 17);
        concealedType = o.concealedType;
        concealedEnergy = o.concealedEnergy;
        lastType = o.lastType;
        lastGain = o.lastGain;
        lastPulses = o.lastPulses;
        lastGainIndex = o.lastGainIndex;
        System.arraycopy(o.lastLsf, 0, lastLsf, 0, 16);
        System.arraycopy(o.lastFilter, 0, lastFilter, 0, 17);
        lastPitch = o.lastPitch;
        decay = o.decay;
        System.arraycopy(o.noiseMemory, 0, noiseMemory, 0, 16);
        System.arraycopy(o.slotLsf, 0, slotLsf, 0, slotLsf.length);
        System.arraycopy(o.slotGain, 0, slotGain, 0, SLOTS);
        System.arraycopy(o.slotEnergy, 0, slotEnergy, 0, SLOTS);
        slotNext = o.slotNext;
        slotCount = o.slotCount;
        slotBest = o.slotBest;
        noiseSeed[0] = o.noiseSeed[0];
        System.arraycopy(o.noiseTail, 0, noiseTail, 0, 48);
        lastSample[0] = o.lastSample[0];
        smoothedGain = o.smoothedGain;
        System.arraycopy(o.slotHighFilter, 0, slotHighFilter, 0, slotHighFilter.length);
        System.arraycopy(o.slotHighEnergy, 0, slotHighEnergy, 0, SLOTS);
        System.arraycopy(o.highNoiseMemory, 0, highNoiseMemory, 0, 4);
        System.arraycopy(o.highNoiseTail, 0, highNoiseTail, 0, 48);
    }

    /**
     * Fills the parameters of a lost frame from the last decoded one: its type, gains and pulse counts, its
     * frequencies, its filter faded a little more each subframe, a pitch that drifts up, and long-term gains that
     * decay with the number of lost frames.
     *
     * @param rec receives the frame's parameters
     * @param taps receives two long-term taps per subframe
     * @param filters receives one filter per subframe, 17 floats each
     * @param subframeLsf receives each subframe's frequencies, 16 each
     * @param subframes the number of subframes
     * @param length the subframe length
     * @param pitch receives one pitch per 40 samples
     * @param pitchOffset the index of the frame's first pitch
     */
    void conceal(FrameParameters rec, float[] taps, float[] filters, float[] subframeLsf, int subframes, int length,
                 float[] pitch, int pitchOffset) {
        rec.pulses = lastPulses * subframes;
        rec.type = lastType;
        var history = 320 / length;
        if (subframes <= 0) {
            return;
        }
        var blocks = length / 40;
        var lengthF = (float) length;
        var scale = lengthF / 80.0f;
        var ltpDecay = Musl.powf(0x1.fae148p-1f, scale);
        var pitchGrowth = Musl.powf(0x1.028f5cp+0f, scale);
        for (var s = 0; s < subframes; s++) {
            concealed++;
            rec.gain[s] = lastGain;
            rec.subframePulses[s] = (short) lastPulses;
            rec.gainIndex[s] = (short) lastGainIndex;
            var g = Musl.powf(lastType != 0 ? 0x1.fd70a4p-1f : 0x1.e66666p-1f, scale);
            if (g <= 0.0f) {
                Arrays.fill(lastFilter, 1, 17, 0.0f);
            } else {
                var c = g;
                for (var k = 1; k <= 16; k++) {
                    lastFilter[k] = c * lastFilter[k];
                    c = g * c;
                }
            }
            System.arraycopy(lastFilter, 1, filters, 17 * s + 1, 16);
            filters[17 * s] = 1.0f;
            System.arraycopy(lastLsf, 0, subframeLsf, 16 * s, 16);
            var p = pitchGrowth * lastPitch;
            lastPitch = p < 320.0f ? p : 320.0f;
            var rounded = Libm.roundf(lastPitch + lastPitch);
            if (length >= 40) {
                var v = (rounded * 0.5f) + 0.0f;
                for (var k = 0; k < blocks; k++) {
                    pitch[pitchOffset + s * blocks + k] = v;
                }
            }
            if (lastType != 0) {
                var periods = Libm.truncate((float) Math.ceil(lastPitch / lengthF));
                int best;
                if (periods <= 0) {
                    best = 0;
                } else {
                    best = 0;
                    var max = -1.0f;
                    for (var k = history - periods; k < history; k++) {
                        var e = energy[k];
                        if (max < e) {
                            max = e;
                            best = k;
                        }
                    }
                }
                var x = (10.0f - (float) concealed) * 0.5f;
                float logistic;
                if (x > 80.0f) {
                    logistic = 1.0f;
                } else if (x < -80.0f) {
                    logistic = 0.0f;
                } else {
                    logistic = 1.0f / (Musl.expf(-x) + 1.0f);
                }
                var gain = ltpGain[best] * Musl.powf(logistic, scale);
                if (640 / length >= concealed) {
                    var w = Musl.powf((float) (length * concealed) / 640.0f, 3.0f);
                    taps[2 * s] = (ltpDecay * (1.0f - w)) + (w * gain);
                } else {
                    taps[2 * s] = gain;
                }
                taps[2 * s + 1] = 0.0f;
            }
        }
    }

    /**
     * Blends the end of the excitation history with a copy one pitch period back, by a weight that falls as the
     * recent pitch varies, so that a concealed voiced frame continues the last period smoothly.
     *
     * @param history the excitation history, 648 samples before the frame
     * @param pitch the packet's first pitch value, positive after a voiced frame
     */
    void extendPitch(float[] history, float pitch) {
        if (lastType == 0) {
            return;
        }
        var end = 648;
        var twice = pitch + pitch;
        var from = end - Libm.truncate(twice);
        var count = Libm.truncate((float) Math.ceil(pitch));
        if (pitch == (float) Math.floor(pitch)) {
            System.arraycopy(history, from, extension, 0, Libm.truncate(pitch));
        } else {
            Filters.halfSample(history, from - 7, extension, 0, count);
        }
        var spread = 0.0f;
        var periods = twice / 40.0f;
        var whole = (float) Math.floor(periods);
        var full = Libm.truncate(whole);
        for (var k = 0; k < full; k++) {
            var d = pitches[15 - k] - pitch;
            spread = spread + (d < 0.0f ? -d : d);
        }
        var partial = Libm.truncate((float) Math.ceil(periods));
        var d = pitches[16 - partial] - pitch;
        var x = (((d < 0.0f ? -d : d) * (periods - whole)) + spread + -0x1.ep+0f) * -8.0f;
        float weight;
        if (x > 80.0f) {
            weight = 0.5f;
        } else if (x < -80.0f) {
            weight = 0.0f;
        } else {
            weight = (1.0f / (Musl.expf(-x) + 1.0f)) * 0.5f;
        }
        if (count <= 0) {
            return;
        }
        var keep = 1.0f - weight;
        for (var k = 0; k < count; k++) {
            var at = end - count + k;
            history[at] = (weight * extension[k]) + (keep * history[at]);
        }
    }

    /**
     * Adds background noise to a packet: while packets are missing after speech, noise shaped by the quietest
     * remembered frame; otherwise the tail of the noise added before, faded out.
     *
     * @param out the packet's samples; the noise is added in place
     * @param offset the index of the first sample
     * @param length the number of samples, at least 48
     * @param lost whether the packet was lost
     */
    void comfortNoise(float[] out, int offset, int length, boolean lost) {
        comfortNoise(out, offset, length, lost, false);
    }

    /**
     * Adds background noise to a packet's low band or, in the 32 kHz layout, to its high band after the low band:
     * as {@link #comfortNoise(float[], int, int, boolean)}, with the remembered high-band envelope and energy, its
     * own synthesis memory and tail, and no update of the noise ratio. The high band's call follows the low band's,
     * whose result decides whether noise is active.
     *
     * @param out the samples; the noise is added in place
     * @param offset the index of the first sample
     * @param length the number of samples, at least 48
     * @param lost whether the packet was lost
     * @param high whether this is the high band
     */
    void comfortNoise(float[] out, int offset, int length, boolean lost, boolean high) {
        boolean generate;
        if (lost && !lastToc.comfortNoise) {
            generate = true;
        } else if (!noiseActive) {
            if (!high) {
                noiseRatio = 0.0f;
            }
            noiseActive = false;
            return;
        } else {
            generate = false;
        }
        var buffer = noise;
        var tail = high ? highNoiseTail : noiseTail;
        if (generate) {
            var slot = slotBest;
            float gain;
            if (high) {
                highFilter[0] = 1.0f;
                System.arraycopy(slotHighFilter, 5 * slot + 1, highFilter, 1, 4);
                gain = slotHighEnergy[slot];
            } else {
                lsf.toFilter(slotLsf, 16 * slot, noiseFilter, 0);
                lsf.stabilizeFilter(noiseFilter, 0);
                gain = slotGain[slot];
            }
            Filters.noise(buffer, 16, length, noiseSeed);
            if (length > 0) {
                var g = (float) Math.sqrt(gain + 0x1.4484cp-100f);
                for (var i = 0; i < length; i++) {
                    buffer[16 + i] = g * buffer[16 + i];
                }
            }
            if (high) {
                System.arraycopy(highNoiseMemory, 0, buffer, 12, 4);
                Filters.synthesis4(buffer, 16, length, highFilter, 0, buffer, 16);
                System.arraycopy(buffer, 12 + length, highNoiseMemory, 0, 4);
            } else {
                System.arraycopy(noiseMemory, 0, buffer, 0, 16);
                Filters.synthesis16(buffer, 16, length, noiseFilter, 0, buffer, 16);
                System.arraycopy(buffer, length, noiseMemory, 0, 16);
            }
        } else {
            Arrays.fill(buffer, 16, 16 + length, 0.0f);
        }
        System.arraycopy(tail, 0, mixed, 0, 48);
        System.arraycopy(buffer, 16, mixed, 48, length - 48);
        System.arraycopy(buffer, 16 + length - 48, tail, 0, 48);
        if (lostMs == 0) {
            for (var k = 0; k < 48; k++) {
                mixed[48 + k] = mixed[48 + k] * ((float) k * 0x1.555556p-6f);
            }
        }
        if (lostMs > 0 && !(lost && !lastToc.comfortNoise)) {
            for (var k = 0; k < 48; k++) {
                mixed[k] = mixed[k] * (((float) k * -0x1.555556p-6f) + 1.0f);
            }
        }
        if (!high) {
            if (length > 0) {
                var noiseEnergy = 0.0f;
                for (var i = 0; i < length; i++) {
                    var v = mixed[i];
                    noiseEnergy = v * v + noiseEnergy;
                }
                var signal = 0.0f;
                for (var i = 0; i < length; i++) {
                    var v = out[offset + i];
                    signal = v * v + signal;
                }
                noiseRatio = noiseEnergy / (signal + 0x1.197998p-40f);
            } else {
                noiseRatio = 0.0f;
            }
        }
        for (var i = 0; i < length; i++) {
            out[offset + i] = mixed[i] + out[offset + i];
        }
        noiseActive = generate;
    }

    /**
     * Remembers a decoded frame for the background noise: a voiced frame only updates the last sample; an unvoiced
     * one stores its quietest subframe's spectrum and level, when it is inactive or quieter than a remembered one.
     * This is the module's behavior while request 4078 is 0, its default, which the decoder does not change.
     *
     * @param rec the frame's parameters
     * @param gains each subframe's gain
     * @param out the frame's synthesized samples
     * @param outOffset the index of the frame's first sample
     * @param subframes the number of subframes
     * @param length the subframe length
     * @param subframeLsf the subframes' frequencies
     * @param active whether the packet is coded as active
     * @param highFilters the frame's high-band envelope filters, five floats per subframe (zero at 16 kHz)
     * @param highEnergy the frame's high-band energy per block of 80 samples (zero at 16 kHz)
     */
    void remember(FrameParameters rec, float[] gains, float[] out, int outOffset, int subframes, int length,
                  float[] subframeLsf, boolean active, float[] highFilters, float[] highEnergy) {
        if (rec.type != 0) {
            lastSample[0] = out[outOffset + length * subframes - 1];
            return;
        }
        var quietest = 0;
        var sum = 0.0f;
        if (subframes > 0) {
            var min = 0x1.93e594p+99f;
            for (var s = 0; s < subframes; s++) {
                var e = 0.0f;
                for (var i = 0; i < length; i++) {
                    var v = out[outOffset + s * length + i];
                    e = v * v + e;
                }
                if (e < min) {
                    quietest = s;
                    min = e;
                }
                sum = sum + e;
            }
        }
        var max = 0.0f;
        for (var k = 0; k < slotCount; k++) {
            var e = slotEnergy[k];
            max = max < e ? e : max;
        }
        if (active && !(slotCount > 0 && max > sum)) {
            return;
        }
        var slot = slotNext;
        slotEnergy[slot] = sum;
        slotGain[slot] = gains[quietest] / (float) length;
        System.arraycopy(subframeLsf, 16 * quietest, slotLsf, 16 * slot, 16);
        System.arraycopy(highFilters, 5 * quietest, slotHighFilter, 5 * slot, 5);
        var blocks = length / 80;
        var high = highEnergy[quietest * blocks];
        if (length >= 160) {
            for (var j = 1; j < blocks; j++) {
                high = high + highEnergy[quietest * blocks + j];
            }
        }
        slotHighEnergy[slot] = high / (float) blocks;
        slotNext = (slot + 1) % SLOTS;
        var count = slotCount + 1;
        slotCount = count < SLOTS ? count : SLOTS;
        var best = 0;
        var min = 0x1.93e594p+99f;
        for (var k = 0; k < slotCount; k++) {
            var e = slotEnergy[k];
            var lower = min > e;
            min = lower ? e : min;
            best = lower ? k : best;
        }
        slotBest = best;
    }
}
