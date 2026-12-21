/* Implements MLow per spec/encoder/opus-layer.md. */
package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.internal.bitstream.RangeEncoder;
import com.github.auties00.mlow.internal.math.Libm;

/**
 * The Opus layer of the MLow encoder ({@code opus_encode} and {@code opus_encode_native} in their MLow mode): the
 * input's conversion, the bitrate, the encoder control of each packet, the MLow encoder, and the packet's finish (the
 * range coder's flush, the trailing zero bytes dropped, the one-byte packet of a DTX frame without payload).
 *
 * <p>The settings keep the Opus layer in MLow mode: the voice signal type and the VoIP application, frames of 10, 20,
 * 60 or 120 ms, and a bitrate of at most {@link #MAX_BITRATE} or the automatic one (at most 54000 for mono input, at
 * 48 kHz in 10 ms frames; for two input channels, not at 48 kHz). libopus's mode decision then always picks MLow: its
 * equivalent rate, at most 51000 after the frame-rate correction, stays below its MLow threshold, 71159 for mono input
 * and at least 51470 for two channels. Two input channels are coded as two channels, as the module's request 4022
 * forcing two coded channels gives them (the MLow encoder may still mix them down). Each setter takes the value the
 * corresponding request takes and stores it as the module's control function does; {@link #reset()} keeps them, as
 * {@code OPUS_RESET_STATE} does. Instances are not thread-safe.
 */
public final class PacketEncoder {
    /** A bad argument (OPUS_BAD_ARG). */
    public static final int BAD_ARG = -1;
    /** An output buffer too small (OPUS_BUFFER_TOO_SMALL). */
    public static final int BUFFER_TOO_SMALL = -2;
    /** An internal error (OPUS_INTERNAL_ERROR): the MLow encoder refused the packet. */
    public static final int INTERNAL_ERROR = -3;
    /** The bitrate setting that selects the automatic bitrate (OPUS_AUTO). */
    public static final int AUTO = -1000;
    /** The highest explicit bitrate: the ceiling WhatsApp's wrapper applies, well inside the MLow mode. */
    public static final int MAX_BITRATE = 51000;
    /** The most bytes of one packet. */
    public static final int MAX_PACKET = 1276;

    private final int rate;
    /** The input channels, 1 or 2. */
    private final int channels;
    private final EncoderControl control;
    private final ChannelEncoder channel;
    private final RangeEncoder ec = new RangeEncoder();
    /** The tonality analysis, for input rates of 16000 and up (+76524). */
    private final TonalityAnalysis analysis;
    private final TonalityAnalysis.Info info = new TonalityAnalysis.Info();
    private final float[] frameFloat;
    private final short[] frameShort;
    private final short[] floatInput;

    private int userBitrate;
    /** The input's effective bit depth, 8 to 24 (request 4036, +76500). */
    private int lsbDepth;
    /** The smoothed peak energy of the frames the analysis found active (+94464). */
    private float peakEnergy;
    private int finalRange;
    private int previousMode;

    /**
     * Creates a mono encoder.
     *
     * @param rate the input rate: 8000, 12000, 16000, 24000 or 48000
     */
    public PacketEncoder(int rate) {
        this(rate, 1);
    }

    /**
     * Creates an encoder.
     *
     * @param rate the input rate: 8000, 12000, 16000, 24000 or 48000
     * @param channels the input channels, 1 or 2
     */
    public PacketEncoder(int rate, int channels) {
        this(rate, channels, new ExcitationStage());
    }

    /**
     * Creates a mono encoder with a given subframe encoder.
     *
     * @param rate the input rate: 8000, 12000, 16000, 24000 or 48000
     * @param subframes the subframe encoder
     */
    PacketEncoder(int rate, FrameEncoder.Subframes subframes) {
        this(rate, 1, subframes);
    }

    /**
     * Creates an encoder with a given subframe encoder for the first coded channel.
     *
     * @param rate the input rate: 8000, 12000, 16000, 24000 or 48000
     * @param channels the input channels, 1 or 2
     * @param subframes the subframe encoder
     */
    PacketEncoder(int rate, int channels, FrameEncoder.Subframes subframes) {
        this(rate, channels, subframes, channels != 2 ? null
                : subframes instanceof ExcitationStage first ? new ExcitationStage(first) : new ExcitationStage());
    }

    /**
     * Creates an encoder with given subframe encoders.
     *
     * @param rate the input rate: 8000, 12000, 16000, 24000 or 48000
     * @param channels the input channels, 1 or 2
     * @param subframes the subframe encoder of the first coded channel
     * @param second the subframe encoder of the second coded channel; {@code null} for mono input
     */
    PacketEncoder(int rate, int channels, FrameEncoder.Subframes subframes, FrameEncoder.Subframes second) {
        if (rate != 8000 && rate != 12000 && rate != 16000 && rate != 24000 && rate != 48000) {
            throw new IllegalArgumentException("rate " + rate);
        }
        if (channels != 1 && channels != 2) {
            throw new IllegalArgumentException("channels " + channels);
        }
        this.rate = rate;
        this.channels = channels;
        this.analysis = rate >= 16000 ? new TonalityAnalysis(rate) : null;
        this.control = new EncoderControl(rate, channels);
        this.channel = new ChannelEncoder(new FrameEncoder(subframes),
                channels == 2 ? new FrameEncoder(second) : null);
        this.frameFloat = new float[rate * 120 / 1000 * channels];
        this.frameShort = new short[rate * 120 / 1000 * channels];
        this.floatInput = new short[rate * 120 / 1000 * channels];
        control.reset();
        userBitrate = AUTO;
        lsbDepth = 24;
        reset();
    }

    /**
     * Returns the encoder's state to that of a new encoder, keeping its settings ({@code OPUS_RESET_STATE}).
     */
    public void reset() {
        channel.reset();
        if (analysis != null) {
            analysis.reset();
        }
        peakEnergy = 0.0f;
        finalRange = 0;
        previousMode = 0;
    }

    /**
     * Copies the complete state of another encoder of the same rate and channels, settings included.
     *
     * @param other the encoder to copy
     * @throws IllegalArgumentException if the other encoder's input rate or channels differ
     */
    public void copyFrom(PacketEncoder other) {
        if (other.rate != rate || other.channels != channels) {
            throw new IllegalArgumentException("copy of a " + other.rate + " Hz, " + other.channels + "-channel"
                    + " encoder into a " + rate + " Hz, " + channels + "-channel one");
        }
        control.copyFrom(other.control);
        channel.copyFrom(other.channel);
        if (analysis != null) {
            analysis.copyFrom(other.analysis);
        }
        userBitrate = other.userBitrate;
        lsbDepth = other.lsbDepth;
        peakEnergy = other.peakEnergy;
        finalRange = other.finalRange;
        previousMode = other.previousMode;
    }

    /**
     * Sets the bitrate (request 4002): {@link #AUTO}, or 1 to {@link #MAX_BITRATE} bits per second (values up to 500
     * are taken as 500).
     *
     * @param bitrate the bitrate
     * @throws IllegalArgumentException if the bitrate is neither {@link #AUTO} nor 1 to {@link #MAX_BITRATE}
     */
    public void bitrate(int bitrate) {
        if (bitrate != AUTO && (bitrate <= 0 || bitrate > MAX_BITRATE)) {
            throw new IllegalArgumentException("bitrate " + bitrate);
        }
        userBitrate = bitrate != AUTO && bitrate <= 500 ? 500 : bitrate;
    }

    /**
     * Sets the input's effective bit depth (request 4036), 8 to 24; the tonality analysis and its digital-silence test
     * take at most 16.
     *
     * @param bits the depth
     * @throws IllegalArgumentException if the depth is outside 8 to 24
     */
    public void lsbDepth(int bits) {
        check(bits, 8, 24, "LSB depth");
        lsbDepth = bits;
    }

    /**
     * Sets the complexity (request 4010), 0 to 10.
     *
     * @param complexity the complexity
     * @throws IllegalArgumentException if the complexity is outside 0 to 10
     */
    public void complexity(int complexity) {
        check(complexity, 0, 10, "complexity");
        control.complexity = complexity;
    }

    /**
     * Sets in-band redundancy (request 4012).
     *
     * @param on whether in-band redundancy is on
     */
    public void inbandFec(boolean on) {
        control.inbandFec = on;
    }

    /**
     * Sets the expected packet loss (request 4014), 0 to 100 percent.
     *
     * @param percent the loss
     * @throws IllegalArgumentException if the loss is outside 0 to 100
     */
    public void packetLoss(int percent) {
        check(percent, 0, 100, "loss");
        control.loss = percent;
    }

    /**
     * Sets the fixed redundancy bitrate (request 4082): 0 for the loss-dependent split, or 4500 to 30000.
     *
     * @param bitrate the bitrate
     * @throws IllegalArgumentException if the bitrate is neither 0 nor 4500 to 30000
     */
    public void fecBitrate(int bitrate) {
        if (bitrate != 0 && (bitrate < 4500 || bitrate > 30000)) {
            throw new IllegalArgumentException("FEC bitrate " + bitrate);
        }
        control.fecFixedBitrate = bitrate;
    }

    /**
     * Sets discontinuous transmission (request 4016).
     *
     * @param on whether DTX is on
     */
    public void dtx(boolean on) {
        control.dtx = on;
    }

    /**
     * Sets the DTX hangover (request 4080), 1 to 200 ms.
     *
     * @param millis the hangover
     * @throws IllegalArgumentException if the hangover is outside 1 to 200
     */
    public void dtxHangover(int millis) {
        check(millis, 1, 200, "hangover");
        control.hangover = millis;
    }

    /**
     * Sets the voice detector's activity threshold (request 4090), 0 to 100 hundredths.
     *
     * @param hundredths the threshold
     * @throws IllegalArgumentException if the threshold is outside 0 to 100
     */
    public void vadThreshold(int hundredths) {
        check(hundredths, 0, 100, "VAD threshold");
        control.vadThreshold = (float) hundredths / 100.0f;
    }

    /**
     * Sets the subframe importance factor (request 4060), 0 to 300 hundredths.
     *
     * @param hundredths the factor
     * @throws IllegalArgumentException if the factor is outside 0 to 300
     */
    public void importance(int hundredths) {
        check(hundredths, 0, 300, "importance");
        control.importance = (float) hundredths / 100.0f;
    }

    /**
     * Sets the speech activity flatness switch (request 4062).
     *
     * @param on the switch
     */
    public void flatness(boolean on) {
        control.flatness = on;
    }

    /**
     * Sets the voice detector's noise adaptation (request 4064), 0 to 100.
     *
     * @param value the setting
     * @throws IllegalArgumentException if the setting is outside 0 to 100
     */
    public void vadNoiseAdaptation(int value) {
        check(value, 0, 100, "noise adaptation");
        control.vadNoise = value;
    }

    /**
     * Sets the voice detector's activity slope (request 4066), 0 to 100.
     *
     * @param value the setting
     * @throws IllegalArgumentException if the setting is outside 0 to 100
     */
    public void vadSlope(int value) {
        check(value, 0, 100, "slope");
        control.vadSlope = value;
    }

    /**
     * Sets the voice detector's low-band high-pass (request 4068), 0 to 100.
     *
     * @param value the setting
     * @throws IllegalArgumentException if the setting is outside 0 to 100
     */
    public void vadLowCut(int value) {
        check(value, 0, 100, "low cut");
        control.vadLowCut = value;
    }

    /**
     * Sets the input high-pass cutoff (request 4052) in Hz, 0 to 250; 0 turns the high-pass off.
     *
     * @param hz the cutoff
     * @throws IllegalArgumentException if the cutoff is outside 0 to 250
     */
    public void highpass(int hz) {
        check(hz, 0, 250, "high-pass cutoff");
        control.highpassCutoff = hz;
    }

    /**
     * Sets request 4072.
     *
     * @param on the switch
     */
    public void request4072(boolean on) {
        control.request4072 = on;
    }

    /**
     * Sets the faster bit-rate feedback (request 4070).
     *
     * @param on the switch
     */
    public void constrained(boolean on) {
        control.constrained = on;
    }

    /**
     * Sets whether active packets keep the internal rate limit of the previous packets (request 4076).
     *
     * @param on the switch
     */
    public void holdRate(boolean on) {
        control.holdRate = on;
    }

    /**
     * Encodes one packet of 16-bit samples.
     *
     * <p>A length the module's Opus layer accepts but MLow does not (2.5, 5, 40, 80 and 100 ms) gives {@link #BAD_ARG}
     * here without touching the state; the module answers 2.5 and 5 ms with CELT and the others with an internal
     * error after its tonality analysis has run.
     *
     * @param pcm the samples: 10, 20, 60 or 120 ms at the encoder's rate, two channels interleaved
     * @param offset the index of the first sample
     * @param length the number of samples per channel
     * @param out receives the packet
     * @param outOffset the index of its first byte
     * @param maxBytes the most bytes the packet may take
     * @return the packet's length, or a negative error code
     */
    public int encode(short[] pcm, int offset, int length, byte[] out, int outOffset, int maxBytes) {
        if (!validLength(length)) {
            return BAD_ARG;
        }
        for (var i = 0; i < length * channels; i++) {
            frameFloat[i] = (float) pcm[offset + i] * 0x1p-15f;
        }
        return encodeNative(pcm, offset, length, out, outOffset, maxBytes);
    }

    /**
     * Encodes one packet of float samples, full scale at 1: each sample is first converted to 16 bits as the module's
     * Opus layer converts its float frame ({@code lrintf} of {@code x * 32768} clamped to {@code [-32768, 32767]}, NaN
     * giving -32768), and the 16-bit samples are encoded. The module has no float entry point of its own; the result
     * is that of {@link #encode(short[], int, int, byte[], int, int)} on the converted samples.
     *
     * @param pcm the samples: 10, 20, 60 or 120 ms at the encoder's rate, two channels interleaved
     * @param offset the index of the first sample
     * @param length the number of samples per channel
     * @param out receives the packet
     * @param outOffset the index of its first byte
     * @param maxBytes the most bytes the packet may take
     * @return the packet's length, or a negative error code
     */
    public int encode(float[] pcm, int offset, int length, byte[] out, int outOffset, int maxBytes) {
        if (!validLength(length)) {
            return BAD_ARG;
        }
        for (var i = 0; i < length * channels; i++) {
            floatInput[i] = toShort(pcm[offset + i]);
        }
        return encode(floatInput, 0, length, out, outOffset, maxBytes);
    }

    /**
     * {@return the final range of the last packet: 0 for a packet without payload, an overflowed packet or a call that
     * failed after its length check}
     */
    public int finalRange() {
        return finalRange;
    }

    /**
     * {@return whether the last packet was a DTX packet}
     */
    public boolean dtxFrame() {
        return channel.vad.dtx;
    }

    /**
     * {@return whether a chunk of the last packet was active speech}
     */
    public boolean voiceActive() {
        return channel.vad.anyActive;
    }

    /**
     * {@return whether a chunk of the last packet was active speech or in hangover}
     */
    public boolean speech() {
        return channel.vad.anySpeech;
    }

    /**
     * Returns the voice detector's state of one chunk of the last packet: 2 active, 1 hangover, 0 inactive.
     *
     * @param chunk the 20 ms chunk (10 ms packets have one)
     * @return the state
     */
    public int chunkState(int chunk) {
        return channel.vad.chunkState[chunk];
    }

    /**
     * {@return the voice detector's chunks of the last packet}
     */
    public int chunks() {
        return channel.vad.chunks;
    }

    /**
     * {@return the encoder control, for the stages and the tests}
     */
    EncoderControl control() {
        return control;
    }

    /**
     * {@return the bytes the last packet's redundancy took}
     */
    int channelFecBytes() {
        return channel.frame.lastFecBytes;
    }

    private boolean validLength(int length) {
        return length * 100 == rate || length * 50 == rate || length * 50 == rate * 3 || length * 25 == rate * 3;
    }

    private void toShorts(int length) {
        for (var i = 0; i < length * channels; i++) {
            frameShort[i] = toShort(frameFloat[i]);
        }
    }

    /** The module's conversion of a float sample to 16 bits: {@code lrintf} of the clamped {@code x * 32768}. */
    private static short toShort(float sample) {
        var x = sample * 32768.0f;
        x = x > -32768.0f ? x : -32768.0f;
        x = x < 32767.0f ? x : 32767.0f;
        return (short) Libm.lrintf(x);
    }

    private int encodeNative(short[] pcm, int offset, int length, byte[] out, int outOffset, int maxBytes) {
        finalRange = 0;
        var max = maxBytes >= MAX_PACKET ? MAX_PACKET : maxBytes;
        if (max <= 0) {
            return BAD_ARG;
        }
        if (max == 1 && rate == length * 10) {
            return BUFFER_TOO_SMALL;
        }
        var activity = -1;
        if (control.complexity >= 7 && rate >= 16000) {
            activity = analysisActivity(pcm, offset, length);
        } else if (analysis != null && analysis.initialized) {
            analysis.reset();
        }
        var bitrate = userBitrate == AUTO ? rate * channels + rate * 60 / length : userBitrate;
        assert mlowMode(bitrate, length);
        var c = control;
        c.maxBits = (max - 1) << 3;
        c.bitrate = bitrate;
        c.streamChannels = channels;
        c.frameMs = length * 1000 / rate;
        toShorts(length);
        ec.init(out, outOffset + 1, max - 1);
        if (channel.encode(c, frameShort, 0, length, ec, activity) != 0) {
            return INTERNAL_ERROR;
        }
        previousMode = 1003;
        out[outOffset] = (byte) channel.toc;
        if (channel.payloadBytes == 0) {
            finalRange = 0;
            return 1;
        }
        var rng = ec.rng;
        var n = (ec.nbitsTotal + Integer.numberOfLeadingZeros(rng) - 25) >> 3;
        ec.encDone();
        finalRange = ec.rng;
        if (ec.nbitsTotal + Integer.numberOfLeadingZeros(ec.rng) - 32 > (max - 1) << 3) {
            if (max < 2) {
                return BUFFER_TOO_SMALL;
            }
            out[outOffset + 1] = 0;
            finalRange = 0;
            return 2;
        }
        if (n >= 3) {
            while (out[outOffset + n] == 0 && n > 2) {
                n--;
            }
        }
        return n + 1;
    }

    /**
     * Runs the tonality analysis on the frame (the channels' mix) and derives the voice detector's activity verdict:
     * none without a result; inactive for digital silence (no sample of any channel above {@code 2^-d} in magnitude,
     * {@code d} the bit depth up to 16); active when the activity probability exceeds 0.1 (the peak energy then
     * follows the frame's mean energy over every channel's samples, decaying by 0.999 per frame); otherwise active
     * when the peak energy is below 316.23 times the frame's mean energy.
     */
    private int analysisActivity(short[] pcm, int offset, int length) {
        var lo = 0.0f;
        var hi = 0.0f;
        for (var i = 0; i < length * channels; i++) {
            var x = frameFloat[i];
            lo = lo < x ? lo : x;
            hi = hi > x ? hi : x;
        }
        lo = -lo;
        var depth = lsbDepth < 16 ? lsbDepth : 16;
        var silent = 1.0f / (float) (1 << depth) >= (lo < hi ? hi : lo);
        analysis.analyse(pcm, offset, length, length, -2, channels, depth, info);
        var valid = info.valid;
        var probability = info.activityProbability;
        if (silent) {
            return valid ? 0 : -1;
        }
        if (probability > 0x1.99999ap-4f) {
            var decayed = peakEnergy * 0x1.ff7ceep-1f;
            var energy = meanEnergy(length);
            peakEnergy = decayed > energy ? decayed : energy;
        }
        if (!valid) {
            return -1;
        }
        if (probability >= 0x1.99999ap-4f) {
            return 1;
        }
        return peakEnergy < meanEnergy(length) * 0x1.3c3ae2p+8f ? 1 : 0;
    }

    private float meanEnergy(int length) {
        var n = length * channels;
        var energy = 0.0f;
        for (var i = 0; i < n; i++) {
            var x = frameFloat[i];
            energy = x * x + energy;
        }
        return energy / (float) n;
    }

    /**
     * Returns whether libopus's mode decision picks MLow (mode 1003) for the voice signal type and the VoIP application
     * at a bitrate and packet length.
     */
    private boolean mlowMode(int bitrate, int length) {
        var equivalent = bitrate;
        var frameRate = rate / length;
        if (frameRate >= 51) {
            equivalent = (-(40 * channels + 20) * (frameRate - 50)) + equivalent;
        }
        var cx = control.complexity;
        var rated = (cx + 90) * equivalent / 100;
        var loss = control.loss;
        var lossShare = rated * loss / (loss * 12 + 20);
        // Two channels interpolate the voice threshold between 64000 and 44000 by the stereo width: at least 44000.
        var threshold = 10000 + (((channels == 2 ? 34000 : 54000) * 127 * 127) >> 14) + 8000;
        threshold = previousMode == 1002 ? threshold - 4000 : previousMode > 0 ? threshold + 4000 : threshold;
        var mode = rated - lossShare < threshold ? 1003 : 1002;
        if (control.dtx || control.inbandFec && loss > (128 - 127) >> 4) {
            mode = 1003;
        }
        return mode == 1003 && length * 100 >= rate;
    }

    private static void check(int value, int min, int max, String what) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(what + " " + value);
        }
    }
}
