/* Implements MLow per spec/decoder/frame.md, spec/decoder/excitation.md, spec/decoder/synthesis.md,
   spec/decoder/concealment.md and spec/decoder/highband.md. */
package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.internal.bitstream.RangeDecoder;
import com.github.auties00.mlow.internal.math.Libm;
import com.github.auties00.mlow.internal.math.Musl;
import com.github.auties00.mlow.internal.resampler.Resampler;
import com.github.auties00.mlow.internal.resampler.ResamplerState;
import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;
import com.github.auties00.smalt.exception.MediaException;

import java.util.Arrays;

/**
 * Decodes the MLow frames of one coded channel: each payload's parameters, then per frame the line spectral
 * frequencies and filters, the excitation (pulses, adaptive codebook, noise), the synthesis and the output
 * high-pass, then per packet the harmonic postfilter, the background noise and the conversion to 16-bit samples. A
 * lost packet is concealed from the state the decoded ones left.
 *
 * <p>The state carries across packets; {@link #copyFrom(FrameDecoder)} checkpoints it and {@link #reset()} returns it
 * to the state of a new decoder. Instances are not thread-safe.
 */
final class FrameDecoder {
    /** A packet decoded from its payload. */
    static final int NORMAL = 0;
    /** A lost packet, concealed. */
    static final int LOST = 1;
    /** A packet recovered from the redundant frames of the next one. */
    static final int RECOVER = 2;

    private static final int HISTORY = 648;
    private static final int MAX_SAMPLES = 1920;
    /** The samples before a packet's first in {@link #out}: the synthesis memory, and one the postfilter saves. */
    private static final int HEAD = 17;

    final ParameterDecoder.State params = new ParameterDecoder.State();
    final float[] previousLsf = new float[16];
    final float[] startLsf = new float[16];
    /** The memories of the unvoiced pulse emphasis: its FIR, then its IIR. */
    final float[] emphasis = new float[2];
    /** The excitation history: 648 samples, then room for the subframe being built. */
    final float[] history = new float[HISTORY + 160];
    final Excitation excitation = new Excitation();
    final float[] synthesisMemory = new float[16];
    final float[] postfilterMemory = new float[16];
    final float[] postfilterCopy = new float[16];
    final float[] tiltMemory = new float[1];
    final Highpass highpass = new Highpass();
    final HarmonicPostfilter harmonic = new HarmonicPostfilter();
    final Concealment plc = new Concealment();

    /** The LPC postfilter mode (request 4058); 3 turns it off on every layout. */
    int postfilterMode = 3;
    /** The low-pass cutoff of the 32 kHz layout's high band (request 4074): 8000, 12000, 16000 or 24000 Hz. */
    int cutoff = 24000;
    /** Mode 7's activating bitrate (request 4096), in bits per second, non-negative. */
    int neuralBitrate = 15000;
    /** Mode 7's hysteresis margin (request 4098), in bits per second, non-negative. */
    int neuralMargin = 2000;

    final Highband highband = new Highband();
    final Upsampler upsampler = new Upsampler();
    /** The internal rate of the last packet, 16000 or 32000; 0 before the first. */
    int internalRate;
    /** Whether the neural postfilter of mode 7 is on, by its bitrate hysteresis. */
    boolean neuralOn;
    /** The measured bitrate of active packets, in bits per second; 0 before the first measure. */
    float meterRate;
    /** The measure's estimate variance. */
    float meterVariance = 0x1.dcd65p+29f;
    /** The measure's noise variance. */
    float meterNoise = 0x1.312dp+25f;
    /** Whether a bitrate was measured. */
    boolean meterStarted;
    /** The consecutive measures far below the estimate. */
    int meterLow;

    final FrameParser parser = new FrameParser();
    private final Toc toc = new Toc();
    private final FrameParameters rec = new FrameParameters();
    private final Lsf lsf = new Lsf();
    private final float[] frameLsf = new float[16];
    private final float[] exc = new float[320];
    /** The packet's output: {@link #HEAD} samples of memory, then up to 120 ms. */
    private final float[] out = new float[HEAD + MAX_SAMPLES];
    private final float[] pitch = new float[48];
    private final float[] taps = new float[8];
    private final float[] filters = new float[4 * 17];
    private final float[] subframeLsf = new float[4 * 16];
    private final float[] subframeGain = new float[4];
    private final float[] pulseGain = new float[4];
    private final float[] saved = new float[16];
    private final float[] acb = new float[320];
    private final float[] work = new float[160];
    private final float[] noise = new float[160];
    private final float[] noise2 = new float[160];
    private final float[] magnitudes = new float[160];
    private final float[] tmp = new float[1];
    private final float[] impulse = new float[28];
    private final Pffft pffft = new Pffft(32);
    private final float[] numerator = new float[17];
    private final float[] denominator = new float[17];
    private final float[] response = new float[16 + 32];
    private final float[] spectrum = new float[32];
    private final float[] filtered = new float[160];
    private final float[] before = new float[17];

    /** The output rate: 8000, 16000, 24000 or 48000. */
    final int sampleRate;
    /** SILK's resampler from the internal rate to the output rate, initialized when first needed. */
    final ResamplerState resampler = new ResamplerState();
    /** The input and output rates {@link #resampler} was initialized for, in hertz; 0 before. */
    int resamplerIn;
    int resamplerOut;
    private final short[] chunk = new short[160];
    /** The packet's high band: the previous packet's last 48 samples, then the packet's. */
    private final float[] band = new float[Highband.DELAY + MAX_SAMPLES];
    /** The packet at 32 kHz. */
    private final float[] wide = new float[2 * MAX_SAMPLES];
    private final float[] flushIn = new float[320];
    private final short[] flush = new short[480];

    FrameDecoder() {
        this(16000);
    }

    FrameDecoder(int sampleRate) {
        this.sampleRate = sampleRate;
        reset();
    }

    /**
     * Returns the state to that of a new decoder, keeping the postfilter mode.
     */
    void reset() {
        params.reset();
        Arrays.fill(previousLsf, 0.0f);
        Arrays.fill(startLsf, 0.0f);
        Arrays.fill(emphasis, 0.0f);
        Arrays.fill(history, 0.0f);
        excitation.reset();
        Arrays.fill(synthesisMemory, 0.0f);
        Arrays.fill(postfilterMemory, 0.0f);
        Arrays.fill(postfilterCopy, 0.0f);
        tiltMemory[0] = 0.0f;
        highpass.reset();
        harmonic.reset();
        plc.reset();
        resampler.clear();
        resamplerIn = 0;
        resamplerOut = 0;
        highband.reset();
        upsampler.reset();
        internalRate = 0;
        neuralOn = false;
        meterRate = 0.0f;
        meterVariance = 0x1.dcd65p+29f;
        meterNoise = 0x1.312dp+25f;
        meterStarted = false;
        meterLow = 0;
    }

    /**
     * Copies the state of another decoder.
     *
     * @param o the decoder to copy
     */
    void copyFrom(FrameDecoder o) {
        params.copyFrom(o.params);
        System.arraycopy(o.previousLsf, 0, previousLsf, 0, 16);
        System.arraycopy(o.startLsf, 0, startLsf, 0, 16);
        System.arraycopy(o.emphasis, 0, emphasis, 0, 2);
        System.arraycopy(o.history, 0, history, 0, history.length);
        excitation.copyFrom(o.excitation);
        System.arraycopy(o.synthesisMemory, 0, synthesisMemory, 0, 16);
        System.arraycopy(o.postfilterMemory, 0, postfilterMemory, 0, 16);
        System.arraycopy(o.postfilterCopy, 0, postfilterCopy, 0, 16);
        tiltMemory[0] = o.tiltMemory[0];
        highpass.copyFrom(o.highpass);
        harmonic.copyFrom(o.harmonic);
        plc.copyFrom(o.plc);
        resampler.copyFrom(o.resampler);
        resamplerIn = o.resamplerIn;
        resamplerOut = o.resamplerOut;
        postfilterMode = o.postfilterMode;
        cutoff = o.cutoff;
        neuralBitrate = o.neuralBitrate;
        neuralMargin = o.neuralMargin;
        highband.copyFrom(o.highband);
        upsampler.copyFrom(o.upsampler);
        internalRate = o.internalRate;
        neuralOn = o.neuralOn;
        meterRate = o.meterRate;
        meterVariance = o.meterVariance;
        meterNoise = o.meterNoise;
        meterStarted = o.meterStarted;
        meterLow = o.meterLow;
    }

    /**
     * Parses a payload's parameters, before any state that synthesis uses changes.
     *
     * @param packetToc the packet's table of contents
     * @param ec the range decoder, on the payload
     * @param mode {@link #NORMAL} or {@link #RECOVER}
     * @param checkLength whether the payload must be consumed exactly (a single coded channel)
     * @throws MediaException.Malformed if a symbol falls in a range of no frequency
     */
    void parse(Toc packetToc, RangeDecoder ec, int mode, boolean checkLength) throws MediaException.Malformed {
        parser.parse(params, ec, packetToc, mode == RECOVER, checkLength);
    }

    /**
     * Synthesizes a packet: the frames {@link #parse} decoded, or a concealed packet. A lost packet of less than
     * 10 ms, and a decoded payload that its frames did not consume to within 0 to 4 bytes past its end, give
     * silence.
     *
     * @param packetToc the packet's table of contents; ignored for a lost packet
     * @param mode {@link #NORMAL}, {@link #LOST} or {@link #RECOVER}
     * @param lostSamples the duration of a lost packet, in samples at the output rate
     * @param pcm receives the samples at the output rate
     * @param pcmOffset the index of the first sample
     * @return the number of samples written
     */
    int synthesize(Toc packetToc, int mode, int lostSamples, short[] pcm, int pcmOffset) {
        if (postfilterMode == 7) {
            // The module's MLow call evaluates mode 7's hysteresis before its frame decode evaluates it again, lost
            // spans below 10 ms included; the second evaluation repeats the first unless the threshold sum wraps.
            hysteresis();
        }
        return synthesizeFrames(packetToc, mode, lostSamples, pcm, pcmOffset);
    }

    /**
     * Synthesizes a packet as {@link #synthesize} does, without the MLow call's first evaluation of mode 7's
     * hysteresis, which the caller made ({@link #hysteresis()}).
     *
     * @param packetToc the packet's table of contents; ignored for a lost packet
     * @param mode {@link #NORMAL}, {@link #LOST} or {@link #RECOVER}
     * @param lostSamples the duration of a lost packet, in samples at the output rate
     * @param pcm receives the samples at the output rate
     * @param pcmOffset the index of the first sample
     * @return the number of samples written
     */
    int synthesizeFrames(Toc packetToc, int mode, int lostSamples, short[] pcm, int pcmOffset) {
        var lost = mode == LOST;
        var t = toc;
        if (!lost) {
            t.copyFrom(packetToc);
            plc.concealed = 0;
            plc.lastToc.copyFrom(t);
            highband.decay = 1.0f;
        } else {
            var durationMs = lostSamples * 1000 / sampleRate;
            if (durationMs <= 9) {
                Arrays.fill(pcm, pcmOffset, pcmOffset + lostSamples, (short) 0);
                return lostSamples;
            }
            t.copyFrom(plc.lastToc);
            t.durationMs = durationMs;
        }
        var concealing = lost;
        var low = t.lowBitrate ? 1 : 0;
        var duration = t.durationMs;
        var postfilter = postfilterGate(t);
        var neural = neuralMode(t);
        var wide32 = t.rate > 16000;
        rec.clear();
        var longFrames = duration > 10 ? 1 : 0;
        var neuralLong = longFrames != 0 && neural;
        var log2 = longFrames - low + 1;
        var frameLength = longFrames != 0 ? 320 : 160;
        var frames = (duration + 10) / 20;
        var total = frameLength * frames;
        var length = low * 80 + 80;
        var units = length / 40;
        var blocks = frameLength / 40;
        var subframes = 1 << log2;
        var interpolation = log2 == 2 ? TableRoles.INTERPOLATION_4
                : low == longFrames ? TableRoles.INTERPOLATION_2 : TableRoles.INTERPOLATION_1;
        var comfortInterpolation = log2 == 2 ? TableRoles.COMFORT_INTERPOLATION_4
                : low == longFrames ? TableRoles.COMFORT_INTERPOLATION_2 : TableRoles.COMFORT_INTERPOLATION_1;
        var voicingSum = 0.0f;
        var base = HEAD;
        if (wide32) {
            System.arraycopy(highband.tail, 0, band, 0, Highband.DELAY);
        }
        for (var f = 0; f < Math.max(frames, 1); f++) {
            Arrays.fill(taps, 0.0f);
            var pitchOffset = f * blocks;
            var fromParameters = false;
            if (!concealing && !(t.comfortNoise && f != 0)) {
                // The module conceals a frame whose parse leaves the range decoder in error; no MLow symbol sets
                // that error, so every parsed frame decodes.
                rec.copyFrom(parser.frames[f]);
                fromParameters = true;
            } else if (plc.lastToc.comfortNoise) {
                lsf.interpolate(plc.lastLsf, startLsf, comfortInterpolation, subframes, filters, subframeLsf);
                for (var s = 0; s < subframes; s++) {
                    rec.gain[s] = plc.lastGain;
                    rec.gainIndex[s] = 0;
                    rec.subframePulses[s] = 0;
                }
                rec.pulses = 0;
                Arrays.fill(pitch, pitchOffset, pitchOffset + blocks, 0.0f);
            } else {
                concealFrame(subframes, length, pitchOffset);
            }
            if (fromParameters) {
                frameParameters(t, f, low, log2, subframes, length, blocks, frameLength, frames, total, pitchOffset,
                        interpolation, comfortInterpolation);
            }
            var voicing = excite(t, f, concealing, low, subframes, length, units, frameLength, pitchOffset, base,
                    postfilter);
            for (var s = 0; s < subframes; s++) {
                Filters.synthesis16(exc, s * length, length, filters, 17 * s, out, base + s * length);
            }
            if (f > 0) {
                System.arraycopy(saved, 0, out, base - 16, 16);
            }
            System.arraycopy(out, base + frameLength - 16, synthesisMemory, 0, 16);
            // The high band's gain: lowered on long low-bitrate frames while a neural postfilter mode is on, then
            // scaled by the LPC postfilter's spectral sum.
            var bandGain = !concealing && neuralLong && t.lowBitrate ? 0x1.99999ap-1f : 1.0f;
            if (postfilter) {
                var sum = postfilter(rec.type, low, base, subframes, length);
                bandGain = bandGain * (sum / (float) subframes);
            } else {
                System.arraycopy(out, base + frameLength - 16, postfilterMemory, 0, 16);
                System.arraycopy(out, base + frameLength - 16, postfilterCopy, 0, 16);
            }
            highpass.filter(out, base, frameLength, pitch, pitchOffset, blocks);
            highband.clearFrame();
            if (wide32) {
                var decoded = !concealing && !(f > 0 && t.comfortNoise);
                highband.frame(out, base, frameLength, exc, rec, decoded, plc.lastToc.comfortNoise, t.lowBitrate,
                        t.active, subframes, log2, interpolation, bandGain, band,
                        Highband.DELAY + f * frameLength);
            }
            if (concealing && !t.comfortNoise) {
                plc.lastSample[0] = out[base + frameLength - 1];
            } else {
                plc.remember(rec, subframeGain, out, base, subframes, length, subframeLsf, t.active,
                        highband.filters, highband.blockEnergy);
            }
            voicingSum = voicingSum + voicing;
            base += frameLength;
        }
        if (wide32) {
            System.arraycopy(band, total, highband.tail, 0, Highband.DELAY);
        }
        if (!lost) {
            meter(t, mode);
        }
        var outTotal = total * sampleRate / 16000;
        if (!concealing && !parser.consumed) {
            // A payload not consumed exactly gives silence, and the packet-level state stays as it was.
            Arrays.fill(pcm, pcmOffset, pcmOffset + outTotal, (short) 0);
            return outTotal;
        }
        var units40 = (units << log2) * frames;
        if (units40 > 0) {
            harmonic.filter(out, HEAD, total, pitch, units40,
                    ((voicingSum / (float) frames) * -0x1.99999ap-2f) + 1.0f);
        }
        plc.comfortNoise(out, HEAD, total, concealing);
        if (wide32 && cutoff != 8000) {
            plc.comfortNoise(band, 0, total, concealing, true);
        }
        if (concealing && !plc.lastToc.comfortNoise) {
            plc.lostMs += t.durationMs;
        } else {
            plc.lostMs = 0;
        }
        var rate = t.rate;
        var flushed = flush(rate);
        if (wide32) {
            highband.cutoff(band, total, cutoff);
            highband.merge(out, HEAD, band, total, wide);
            output(wide, 2 * total, 32000, pcm, pcmOffset);
        } else {
            output(out, HEAD, total, 16000, pcm, pcmOffset);
        }
        for (var n = 0; n < flushed; n++) {
            var v = pcm[pcmOffset + n] + flush[n];
            pcm[pcmOffset + n] = (short) (v >= 32767 ? 32767 : v <= -32768 ? -32768 : v);
        }
        internalRate = rate;
        return outTotal;
    }

    /**
     * Converts a packet at the internal rate to 16-bit samples at the output rate: the 32-to-48 kHz upsampler when
     * the cutoff is 24000 Hz, SILK's resampler (initialized whenever its rates change) between other rates, a plain
     * conversion at equal rates.
     */
    private void output(float[] x, int length, int rate, short[] pcm, int pcmOffset) {
        output(x, 0, length, rate, pcm, pcmOffset);
    }

    private void output(float[] x, int offset, int length, int rate, short[] pcm, int pcmOffset) {
        if (rate == sampleRate) {
            Filters.toShorts(x, offset, pcm, pcmOffset, length);
            return;
        }
        if (rate == 32000 && sampleRate == 48000 && cutoff == 24000) {
            upsampler.process(x, length, pcm, pcmOffset);
            return;
        }
        if (resamplerIn != rate || resamplerOut != sampleRate) {
            Resampler.resamplerInit(resampler, rate, sampleRate, 0);
            resamplerIn = rate;
            resamplerOut = sampleRate;
        }
        resample(x, offset, length, pcm, pcmOffset, length * sampleRate / rate);
    }

    /** SILK's resampler on blocks of 160 samples, each converted to 16-bit samples first. */
    private void resample(float[] x, int offset, int length, short[] pcm, int pcmOffset, int outLength) {
        var chunks = length / 160;
        var step = outLength / chunks;
        for (var k = 0; k < chunks; k++) {
            Filters.toShorts(x, offset + 160 * k, chunk, 0, 160);
            Resampler.resampler(resampler, pcm, pcmOffset + step * k, chunk, 0, 160);
        }
    }

    /**
     * When the internal rate changes, the 10 ms the previous rate's filters still hold: the band merge's ringing
     * after a 32 kHz packet (zeros after a 16 kHz one), through the previous output path. The result is added to
     * the start of the packet.
     *
     * @return the number of samples in {@link #flush}
     */
    private int flush(int rate) {
        var previous = internalRate;
        if (previous == rate || previous <= 0) {
            return 0;
        }
        int count;
        if (previous >= 16001) {
            Arrays.fill(flushIn, 0, 160, 0.0f);
            highband.merge(flushIn, 0, flushIn, 160, wide);
            count = 320;
        } else {
            Arrays.fill(highband.lowpassMemory, 0.0f);
            Arrays.fill(wide, 0, 160, 0.0f);
            count = 160;
        }
        if (sampleRate == previous) {
            Filters.toShorts(wide, 0, flush, 0, count);
            return count;
        }
        if (previous == 32000 && sampleRate == 48000 && cutoff == 24000) {
            upsampler.process(wide, count, flush, 0);
            return count * 3 / 2;
        }
        // The previous packets went through the resampler, so it is initialized for the previous rate.
        var in = resamplerIn / 100;
        var out = resamplerOut / 100;
        resample(wide, 0, in, flush, 0, out);
        return out;
    }

    /**
     * Tells whether a neural postfilter mode is on for this packet: mode 5 on the low-bitrate layout, mode 6 always,
     * mode 7 by a hysteresis on the measured bitrate (on below {@link #neuralBitrate}, off above the 32-bit sum of
     * {@link #neuralBitrate} and {@link #neuralMargin}: 15000 and 17000 bit/s by default). The module has no network
     * weights, so the mode only lowers the high band's gain.
     */
    private boolean neuralMode(Toc t) {
        switch (postfilterMode) {
            case 5:
                return t.lowBitrate;
            case 6:
                return true;
            case 7:
                return hysteresis();
            default:
                return false;
        }
    }

    /**
     * Evaluates mode 7's hysteresis on the measured bitrate: once the meter has started with a positive estimate, an
     * on state turns off above the 32-bit sum of {@link #neuralMargin} and {@link #neuralBitrate}, and an off state
     * turns on below {@link #neuralBitrate}.
     *
     * @return whether the mode is on
     */
    boolean hysteresis() {
        if (meterStarted && meterRate > 0.0f) {
            if (neuralOn) {
                if (meterRate > (float) (neuralMargin + neuralBitrate)) {
                    neuralOn = false;
                }
            } else if (meterRate < (float) neuralBitrate) {
                neuralOn = true;
            }
        }
        return neuralOn;
    }

    /**
     * Updates the measured bitrate from a decoded active packet: the payload's bytes after its redundancy, over the
     * packet's duration, between 4000 and 30000 bit/s, through a scalar Kalman filter that ignores a few measures far
     * below the estimate.
     */
    private void meter(Toc t, int mode) {
        if (mode != NORMAL || !t.active) {
            return;
        }
        var bytes = parser.payloadBytes - parser.redundancyBytes;
        var duration = t.durationMs;
        if (bytes == 0 || duration <= 0) {
            return;
        }
        var rate = (((float) Integer.toUnsignedLong(bytes) * 8.0f) * 1000.0f) / (float) duration;
        if (rate < 0x1.f4p+11f || rate > 0x1.d4cp+14f) {
            return;
        }
        if (!meterStarted) {
            meterStarted = true;
            meterVariance = 0x1.312dp+25f;
            meterNoise = 0x1.312dp+25f;
            meterRate = rate;
            return;
        }
        var estimate = meterRate;
        if (estimate * 0x1.333334p-2f > rate) {
            var before = meterLow;
            meterLow = before + 1;
            if (before < 2) {
                return;
            }
        } else {
            meterLow = 0;
        }
        var d = rate - estimate;
        var d2 = d * d;
        var q = ((float) duration * 0x1.d4cp+13f) / 0x1.4p+4f;
        var p = meterVariance;
        var predicted = q + p;
        var r = d2 - predicted;
        var noise = (meterNoise * 0x1.fae148p-1f) + (r > 0x1.e848p+21f ? r * 0x1.47ae14p-7f : 0x1.388p+15f);
        noise = noise < 0x1.e848p+21f ? 0x1.e848p+21f : noise;
        noise = noise > 0x1.7d784p+28f ? 0x1.7d784p+28f : noise;
        var q5 = q * 0x1.4p+2f;
        var variance = d2 > ((predicted + noise) * 0x1.4p+2f)
                ? (q5 > 0x1.e848p+19f ? 0x1.e848p+19f : q5) + p : predicted;
        var sum = noise + variance;
        meterNoise = noise;
        if (d2 > sum * 0x1.2p+3f) {
            meterVariance = variance;
            return;
        }
        var k = variance / sum;
        meterVariance = variance * (1.0f - k);
        meterRate = (k * d) + estimate;
    }

    /** Conceals one frame from the last decoded one. */
    private void concealFrame(int subframes, int length, int pitchOffset) {
        plc.conceal(rec, taps, filters, subframeLsf, subframes, length, pitch, pitchOffset);
        plc.extendPitch(history, pitch[0]);
        System.arraycopy(plc.lastFilter, 0, plc.concealedFilter, 0, 17);
        plc.recovery = 0;
        plc.concealedType = rec.type;
    }

    /** Turns a decoded frame's parameters into its frequencies, filters, pitch and long-term taps. */
    private void frameParameters(Toc t, int f, int low, int log2, int subframes, int length, int blocks,
                                 int frameLength, int frames, int total, int pitchOffset, int interpolation,
                                 int comfortInterpolation) {
        lsf.decode(rec, t.lowBitrate, previousLsf, frameLsf);
        for (var k = 0; k < blocks; k++) {
            pitch[pitchOffset + k] = rec.type != 0 ? ((float) rec.lag[k] * 0.5f) + 32.0f : 0.0f;
        }
        var ltp = low != 0 ? TableRoles.LTP_TAPS_LOW : TableRoles.LTP_TAPS;
        for (var s = 0; s < Math.max(subframes, 1); s++) {
            var entry = ltp + 4 * rec.ltpIndex[s];
            taps[2 * s] = (float) Tables.s16(entry) * 0x1p-14f;
            taps[2 * s + 1] = (float) Tables.s16(entry + 2) * 0x1p-14f;
        }
        if (f == 0 && plc.lostMs > 0) {
            if (plc.noiseRatio > 100.0f) {
                System.arraycopy(plc.slotLsf, 16 * plc.slotBest, startLsf, 0, 16);
            } else {
                System.arraycopy(plc.lastLsf, 0, startLsf, 0, 16);
            }
        }
        var weights = t.comfortNoise ? comfortInterpolation : interpolation + 4 * (rec.interpolation << log2);
        lsf.interpolate(frameLsf, startLsf, weights, subframes, filters, subframeLsf);
        var frameMs = (t.durationMs * frameLength) / total;
        if (rec.type != 0 && plc.concealedType != 0) {
            var measure = true;
            if (plc.lostMs > 0) {
                plc.concealedEnergy = impulseEnergy(plc.concealedFilter, 0);
            } else if (Integer.compareUnsigned(plc.recovery - 1, 58) > 0) {
                measure = false;
            }
            if (measure) {
                var ratio = Musl.log10f(impulseEnergy(filters, 17 * (subframes - 1))
                        / (plc.concealedEnergy + 0x1.197998p-40f));
                if (subframes > 0) {
                    var h = ratio * 0.5f;
                    h = h < 1.0f ? h : 1.0f;
                    h = h > 0.0f ? h : 0.0f;
                    var g = (h * -0x1.9999ap-5f) + 1.0f;
                    for (var s = 0; s < subframes; s++) {
                        var a = 17 * s;
                        if (g <= 0.0f) {
                            Arrays.fill(filters, a + 1, a + 17, 0.0f);
                        } else {
                            var c = g;
                            for (var k = 1; k <= 16; k++) {
                                filters[a + k] = c * filters[a + k];
                                c = g * c;
                            }
                        }
                    }
                }
                plc.recovery += frameMs;
            }
        }
        var last = subframes - 1;
        plc.lastType = rec.type;
        plc.lastGain = rec.gain[last];
        plc.lastPulses = rec.subframePulses[last];
        plc.lastGainIndex = rec.gainIndex[last];
        System.arraycopy(subframeLsf, 16 * last, plc.lastLsf, 0, 16);
        System.arraycopy(filters, 17 * last, plc.lastFilter, 0, 17);
        plc.lastPitch = pitch[pitchOffset + blocks - 1];
        var history = 320 / length;
        if (plc.concealed > 0 || plc.lastToc.comfortNoise) {
            Arrays.fill(plc.ltpGain, 0, history, 0.0f);
            Arrays.fill(plc.energy, 0, history, 0.0f);
            Arrays.fill(plc.pitches, 0, 2 * history, 0.0f);
        }
        System.arraycopy(plc.pitches, blocks, plc.pitches, 0, 16 - blocks);
        System.arraycopy(pitch, pitchOffset, plc.pitches, 16 - blocks, blocks);
        var n = Math.min(history, subframes);
        var kept = history - n;
        System.arraycopy(plc.ltpGain, n, plc.ltpGain, 0, kept);
        if (n > 0) {
            var lengthF = (float) length;
            var scale = (lengthF / 80.0f) * lengthF;
            for (var s = 0; s < n; s++) {
                var v = taps[2 * s] * 1.0f + 0.0f;
                v = taps[2 * s + 1] * 2.0f + v;
                var g = Musl.powf(v < 0.0f ? -v : v, plc.lastPitch / scale);
                g = g > 0x1.666666p-1f ? g : 0x1.666666p-1f;
                plc.ltpGain[s + kept] = g < 0x1.e66666p-1f ? g : 0x1.e66666p-1f;
            }
        }
    }

    /** The energy of the first 12 samples of a filter's impulse response. */
    private float impulseEnergy(float[] a, int offset) {
        var h = impulse;
        Arrays.fill(h, 0.0f);
        h[16] = 1.0f;
        for (var n = 0; n < 12; n++) {
            var acc = h[16 + n];
            for (var k = 0; k < 16; k++) {
                acc = acc - a[offset + 16 - k] * h[16 + n - 16 + k];
            }
            h[16 + n] = acc;
        }
        var e = 0.0f;
        for (var n = 0; n < 12; n++) {
            var v = h[16 + n];
            e = v * v + e;
        }
        return e;
    }

    /**
     * Builds a frame's excitation: the pulses, then per subframe the adaptive codebook, the gain, the noise
     * excitation and the emphasis filters.
     *
     * @return the frame's voicing weight
     */
    private float excite(Toc t, int f, boolean concealing, int low, int subframes, int length, int units,
                         int frameLength, int pitchOffset, int base, boolean postfilter) {
        float voicing;
        var x = ((Musl.log2f(((float) (rec.pulses * frameLength) / 320.0f) + 1.0f)) * 0x1.666666p+0f) + -6.5f;
        if (x > 80.0f) {
            voicing = 1.0f;
        } else if (x < -80.0f) {
            voicing = 0.0f;
        } else {
            voicing = 1.0f / (Musl.expf(-x) + 1.0f);
        }
        var gains = rec.type != 0 ? TableRoles.PULSE_GAIN_VOICED : TableRoles.PULSE_GAIN;
        for (var s = 0; s < subframes; s++) {
            pulseGain[s] = Tables.f32(gains + 4 * rec.gainIndex[s]);
        }
        var samples = length * subframes;
        Arrays.fill(exc, 0, samples, 0.0f);
        var shift = length == 80 ? 4 : 5;
        for (var k = 0; k < rec.positions; k++) {
            var position = rec.position[k];
            exc[position] = pulseGain[Tables.s8(TableRoles.PULSE_SUBFRAME + (position >> shift))]
                    * (float) rec.amplitude[k];
        }
        if (f > 0) {
            System.arraycopy(out, base - 16, saved, 0, 16);
        }
        System.arraycopy(synthesisMemory, 0, out, base - 16, 16);
        var span = length + HISTORY;
        for (var s = 0; s < Math.max(subframes, 1); s++) {
            var voiced = rec.type;
            var e = s * length;
            var pp = s * units + pitchOffset;
            if (voiced != 0) {
                var smoothing = (voicing * -0x1.5c28f4p-3f) + 0x1.666666p-2f;
                if (low != 0) {
                    var lag = Libm.truncate(pitch[pp + units - 1]);
                    if (lag < length) {
                        for (var n = lag; n < length; n++) {
                            exc[e + n] = exc[e + n - lag] * 0x1.e66666p-1f + exc[e + n];
                        }
                    }
                }
                adaptiveCodebook(pp, units, span);
                smoothGains(length, 2 * s, smoothing);
                for (var n = 0; n < length; n++) {
                    exc[e + n] = work[n] + exc[e + n];
                }
            }
            System.arraycopy(history, length, history, 0, span - 2 * length);
            System.arraycopy(exc, e, history, span - 2 * length, length);
            var v = ((((float) rec.gain[s] * 0x1p-14f) * 0x1.99999ap-4f) * 0x1.a76c0cp+24f) + 0x1.fbc4ap+29f;
            var g = Float.intBitsToFloat(Libm.truncate(v)) + -0x1.b29ecp-29f;
            g = (g > 0.0f ? g : 0.0f) * (float) length;
            if (t.comfortNoise || (concealing && plc.lastToc.comfortNoise)) {
                g = (g * 0x1.99999ap-3f) + (plc.smoothedGain * 0x1.99999ap-1f);
            }
            if (rec.type == 0) {
                plc.smoothedGain = g;
            }
            subframeGain[s] = g;
            excitation.subframe(exc, e, length, rec.type == 1, rec.subframePulses[s], g, rec.gainIndex[s],
                    subframeLsf, 16 * s, voicing, noise);
            var emphasisRow = TableRoles.PULSE_EMPHASIS + 16 * low;
            if (rec.type == 0 && rec.subframePulses[s] > 0 && Tables.f32(emphasisRow) < 1.0f) {
                Filters.fir1(exc, e, length, Tables.f32(emphasisRow), Tables.f32(emphasisRow + 4), emphasis, 0,
                        work, 0);
                Filters.iir1(work, 0, length, Tables.f32(emphasisRow + 12), emphasis, 1, exc, e);
            } else {
                emphasis[0] = 0.0f;
                emphasis[1] = 0.0f;
            }
            for (var n = 0; n < length; n++) {
                exc[e + n] = noise[n] + exc[e + n];
            }
            if (!postfilter) {
                var tiltRow = TableRoles.LOW_RATE_TILT + 8 * rec.type;
                if (low != 0 && t.rate == 16000 && Tables.f32(tiltRow) < 1.0f) {
                    Filters.fir1(exc, e, length, Tables.f32(tiltRow), Tables.f32(tiltRow + 4), tiltMemory, 0, out,
                            base + e);
                    System.arraycopy(out, base + e, exc, e, length);
                } else {
                    tiltMemory[0] = exc[e + length - 1];
                }
            }
            if (!(concealing && t.active)) {
                plc.decay = 1.0f;
            } else if (rec.type != 0) {
                var energy = 0.0f;
                for (var n = 0; n < length; n++) {
                    var y = exc[e + n];
                    energy = y * y + energy;
                }
                Filters.noise(noise2, 0, length, plc.seed);
                Filters.magnitudes(exc, e, length, 0x1.ff7ceep-1f, plc.magnitude, 0, magnitudes);
                for (var n = 0; n < length; n++) {
                    magnitudes[n] = noise2[n] * magnitudes[n];
                }
                tmp[0] = 0.0f;
                Filters.fir1(magnitudes, 0, length, Tables.f32(TableRoles.NOISE_DECORRELATION),
                        Tables.f32(TableRoles.NOISE_DECORRELATION + 4), tmp, 0, noise2, 0);
                var noiseEnergy = 0.0f;
                for (var n = 0; n < length; n++) {
                    var y = noise2[n];
                    noiseEnergy = y * y + noiseEnergy;
                }
                var scale = (float) Math.sqrt(energy / (noiseEnergy + 0x1.4484cp-100f)) * 0x1.99999ap-1f;
                for (var n = 0; n < length; n++) {
                    noise2[n] = scale * noise2[n];
                }
                for (var n = 0; n < length; n++) {
                    exc[e + n] = noise2[n] + exc[e + n];
                }
            } else {
                plc.decay = (length == 80 ? 0x1.ccccccp-1f : 0x1.9eb85p-1f) * plc.decay;
                for (var n = 0; n < length; n++) {
                    exc[e + n] = plc.decay * exc[e + n];
                }
            }
            var energy = 0.0f;
            for (var n = 0; n < length; n++) {
                var y = exc[e + n];
                energy = y * y + energy;
            }
            var h = 320 / length;
            System.arraycopy(plc.energy, 1, plc.energy, 0, h - 1);
            plc.energy[h - 1] = energy;
        }
        return voicing;
    }

    /**
     * The adaptive codebook of one subframe: for each block of 40 samples, the history one pitch period back (whole
     * or half-sample lags) and the sum of its two neighbours, written to {@link #acb}.
     */
    private void adaptiveCodebook(int pitchOffset, int count, int span) {
        var cursor = span - 40 * count;
        for (var b = 0; b < count; b++) {
            var p = pitch[pitchOffset + b];
            var lag = Libm.truncate((float) Math.floor(p));
            var first = 40 * b;
            var second = 40 * (count + b);
            if ((float) lag == p) {
                for (var n = 0; n < 40; n++) {
                    history[cursor + n] = history[cursor + n - lag];
                }
                System.arraycopy(history, cursor, acb, first, 40);
                for (var n = 0; n < 40; n++) {
                    acb[second + n] = history[cursor - lag - 1 + n] + history[cursor - lag + 1 + n];
                }
            } else {
                var head = 0.0f;
                for (var k = 0; k < 16; k++) {
                    head = history[cursor - 9 - lag + k] * Tables.f32(TableRoles.HALF_SAMPLE + 4 * k) + head;
                }
                Filters.halfSample(history, cursor - lag - 8, history, cursor, 40);
                var tail = 0.0f;
                for (var k = 0; k < 16; k++) {
                    tail = history[cursor + 32 - lag + k] * Tables.f32(TableRoles.HALF_SAMPLE + 4 * k) + tail;
                }
                System.arraycopy(history, cursor, acb, first, 40);
                acb[second] = head + history[cursor + 1];
                for (var n = 0; n < 38; n++) {
                    acb[second + 1 + n] = history[cursor + n] + history[cursor + n + 2];
                }
                acb[second + 39] = tail + history[cursor + 38];
            }
            cursor += 40;
        }
    }

    /**
     * Smooths a subframe's two long-term taps toward a symmetric shape and applies them to the codebook's two
     * vectors, writing the prediction to {@link #work}.
     */
    private void smoothGains(int length, int tap, float smoothing) {
        if (smoothing != 0.0f) {
            var t1 = taps[tap + 1];
            var t0 = taps[tap];
            var sum = (t1 + t1) + t0;
            var d = t0 - t1;
            var ad = d < 0.0f ? -d : d;
            var limit = ad + smoothing;
            var as = sum < 0.0f ? -sum : sum;
            var p = d * ((limit < as ? limit : as) / (ad + 0x1.197998p-40f));
            taps[tap + 1] = (sum - p) / 3.0f;
            taps[tap] = ((p + p) + sum) / 3.0f;
        }
        if (length > 0) {
            var g0 = taps[tap];
            for (var n = 0; n < length; n++) {
                work[n] = g0 * acb[n];
            }
            var g1 = taps[tap + 1];
            for (var n = 0; n < length; n++) {
                work[n] = g1 * acb[length + n] + work[n];
            }
        }
    }

    /**
     * The LPC postfilter of one frame, per subframe: the filter's numerator and denominator are its bandwidth-expanded
     * copies (factors by layout and type), the numerator scaled so that the peak of the 32-point spectrum of their
     * impulse response is at most 1; the subframe is filtered by the numerator, then the denominator's synthesis.
     *
     * @return the sum over the subframes of the scaled magnitude of the response's last bin
     */
    private float postfilter(int type, int low, int base, int subframes, int length) {
        var sum = 0.0f;
        var row = TableRoles.POSTFILTER_FACTORS + 16 * low + 8 * type;
        for (var s = 0; s < subframes; s++) {
            var at = base + s * length;
            System.arraycopy(filters, 17 * s, numerator, 0, 17);
            System.arraycopy(filters, 17 * s, denominator, 0, 17);
            expand(numerator, Tables.f32(row));
            expand(denominator, Tables.f32(row + 4));
            var h = response;
            Arrays.fill(h, 0, 16, 0.0f);
            System.arraycopy(numerator, 0, h, 16, 17);
            Arrays.fill(h, 33, 48, 0.0f);
            for (var n = 0; n < 32; n++) {
                var acc = h[16 + n];
                for (var k = 0; k < 16; k++) {
                    acc = acc - denominator[16 - k] * h[n + k];
                }
                h[16 + n] = acc;
            }
            System.arraycopy(h, 16, spectrum, 0, 32);
            pffft.forwardOrdered(spectrum, spectrum);
            var dc = spectrum[0] * spectrum[0];
            var nyquist = spectrum[1] * spectrum[1];
            var peak = dc > nyquist ? dc : nyquist;
            for (var k = 2; k <= 30; k += 2) {
                var p = spectrum[k] * spectrum[k] + spectrum[k + 1] * spectrum[k + 1];
                peak = peak < p ? p : peak;
            }
            System.arraycopy(out, at - 17, before, 0, 17);
            System.arraycopy(postfilterMemory, 0, out, at - 16, 16);
            var g = 1.0f / (float) Math.sqrt(peak + 0x1.4484cp-100f);
            g = g > 1.0f ? 1.0f : g;
            for (var k = 0; k < 17; k++) {
                numerator[k] = g * numerator[k];
            }
            fir17(out, at, length, numerator, filtered);
            System.arraycopy(out, at + length - 16, postfilterMemory, 0, 16);
            System.arraycopy(postfilterCopy, 0, out, at - 16, 16);
            Filters.synthesis16(filtered, 0, length, denominator, 0, out, at);
            System.arraycopy(out, at + length - 16, postfilterCopy, 0, 16);
            System.arraycopy(before, 0, out, at - 17, 17);
            sum = sum + (float) Math.sqrt(nyquist + 0x1.4484cp-100f) * g;
        }
        return sum;
    }

    /** Multiplies coefficient {@code k} of a filter by {@code f^k}, or clears them when {@code f <= 0}. */
    private static void expand(float[] a, float f) {
        if (f <= 0.0f) {
            Arrays.fill(a, 1, 17, 0.0f);
            return;
        }
        var c = f;
        for (var k = 1; k <= 16; k++) {
            a[k] = c * a[k];
            c = f * c;
        }
    }

    /**
     * The 17-tap FIR filter {@code y[n] = sum c[k] x[n - k]}, built tap by tap: {@code c0 x} (or, with
     * {@code c0 == 1}, {@code c1 x[n - 1] + x[n]}), then {@code c[k] x[n - k] + y[n]}.
     */
    private static void fir17(float[] x, int xOffset, int length, float[] c, float[] y) {
        int first;
        if (c[0] == 1.0f) {
            var c1 = c[1];
            for (var n = 0; n < length; n++) {
                y[n] = c1 * x[xOffset + n - 1] + x[xOffset + n];
            }
            first = 2;
        } else {
            var c0 = c[0];
            for (var n = 0; n < length; n++) {
                y[n] = c0 * x[xOffset + n];
            }
            first = 1;
        }
        for (var k = first; k < 17; k++) {
            var ck = c[k];
            for (var n = 0; n < length; n++) {
                y[n] = ck * x[xOffset + n - k] + y[n];
            }
        }
    }

    /** Tells whether the LPC postfilter runs on this layout in the current mode. */
    private boolean postfilterGate(Toc t) {
        var mode = postfilterMode;
        if (t.rate == 16000) {
            return Integer.compareUnsigned(mode - 1, 2) < 0 || (mode == 4 && t.lowBitrate);
        }
        return Integer.compareUnsigned(mode, 2) < 0;
    }
}
