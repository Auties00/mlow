/* Implements MLow per spec/encoder/frame.md. */
package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.internal.bitstream.RangeEncoder;
import com.github.auties00.mlow.internal.math.Libm;
import com.github.auties00.mlow.internal.resampler.Resampler;
import com.github.auties00.mlow.internal.resampler.ResamplerState;
import com.github.auties00.mlow.internal.tables.Tables;

/**
 * The MLow encoder ({@code mlow_encode}): the checks of the packet's layout, the internal rate, the coded channels, the
 * voice detector and the DTX decision, the rate split, the frame encoder of each coded channel, and the table of
 * contents.
 *
 * <p>Two input channels are coded as two channels, each by its own frame encoder at half the bitrate into the same
 * range encoder, or mixed down to one: the encoder narrows to one coded channel below 14001 bit/s, between 14001 and
 * 17999 bit/s after one frame faded toward the mix, and after one coded channel stays there up to 22000 bit/s, fading
 * back from the mix above. Two coded channels share one voice detector, on the mix, and turn DTX off.
 *
 * <p>Instances are not thread-safe.
 */
final class ChannelEncoder {
    /** A packet duration other than 10, 20, 60 or 120 ms. */
    static final int BAD_DURATION = -103;
    /** A channel layout other than one or two input channels with at most as many coded channels. */
    static final int BAD_CHANNELS = -111;
    /** A sample count that does not match the duration and the input rate. */
    static final int BAD_LENGTH = -101;

    /** The low-bitrate thresholds: per layout (16 or 32 kHz), per duration (10, 20, 60, 120 ms). */
    private static final int THRESHOLDS = Tables.rodata(1157296);

    final Vad vad = new Vad();
    final FrameEncoder frame;
    /** The frame encoder of the second coded channel, {@code null} for mono input (+50336). */
    final FrameEncoder second;
    /** The detector's resampler to 16 kHz for input above 16 kHz (+105136). */
    final ResamplerState vadResampler = new ResamplerState();
    /** The highest internal rate of the next packet (+278272). */
    int maxInternalRate;
    /** The coded channels of the last packet (+100672). */
    int lastStreamChannels;
    /** Whether the last packet of two coded channels faded toward the mix, so the next one is mixed (+100676). */
    boolean narrowed;

    /** The table-of-contents byte of the last packet. */
    int toc;
    /** The payload bytes of the last packet, 0 for a DTX packet without payload. */
    int payloadBytes;
    /** The low-bitrate flag of the last packet. */
    int lowBitrate;

    private final short[] vadInput = new short[1920];
    /** The mix of two input channels, then the input of each coded channel ({@code null} for mono input). */
    private final short[] mixed;

    ChannelEncoder(FrameEncoder frame) {
        this(frame, null);
    }

    /**
     * Creates the encoder of one or two channels.
     *
     * @param frame the frame encoder of the first coded channel
     * @param second the frame encoder of the second coded channel, or {@code null} for mono input
     */
    ChannelEncoder(FrameEncoder frame, FrameEncoder second) {
        this.frame = frame;
        this.second = second;
        this.mixed = second != null ? new short[5760] : null;
        reset();
    }

    /**
     * Returns the encoder to the state of a new encoder.
     */
    void reset() {
        vad.reset();
        frame.reset();
        if (second != null) {
            second.reset();
        }
        vadResampler.clear();
        maxInternalRate = 48000;
        lastStreamChannels = 0;
        narrowed = false;
        toc = 0;
        payloadBytes = 0;
        lowBitrate = 0;
    }

    /**
     * Copies the state of another encoder.
     *
     * @param o the encoder to copy
     */
    void copyFrom(ChannelEncoder o) {
        vad.copyFrom(o.vad);
        frame.copyFrom(o.frame);
        if (second != null) {
            second.copyFrom(o.second);
        }
        vadResampler.copyFrom(o.vadResampler);
        maxInternalRate = o.maxInternalRate;
        lastStreamChannels = o.lastStreamChannels;
        narrowed = o.narrowed;
        toc = o.toc;
        payloadBytes = o.payloadBytes;
        lowBitrate = o.lowBitrate;
    }

    /**
     * Encodes one packet: the parameters into the range encoder, the table of contents into {@link #toc} and the
     * payload size into {@link #payloadBytes}.
     *
     * @param c the encoder control
     * @param pcm the samples at the input rate, two channels interleaved
     * @param offset the index of the first sample
     * @param length the samples of the packet per channel
     * @param ec the range encoder, or {@code null} to run the analysis alone
     * @param analysisActivity the tonality analysis's activity verdict: 1 active, 0 inactive, -1 none
     * @return 0, or a negative error code
     */
    int encode(EncoderControl c, short[] pcm, int offset, int length, RangeEncoder ec, int analysisActivity) {
        var apiRate = c.apiRate;
        var limit = maxInternalRate < apiRate ? maxInternalRate : apiRate;
        c.internalRate = limit > 16000 ? 32000 : 16000;
        var ms = c.frameMs;
        if (ms != 10 && ms != 20 && ms != 60 && ms != 120) {
            return BAD_DURATION;
        }
        if ((c.channels != 1 && c.channels != 2) || c.streamChannels > c.channels
                || (c.channels == 2) != (second != null)) {
            return BAD_CHANNELS;
        }
        if (ms * apiRate / 1000 != length) {
            return BAD_LENGTH;
        }
        var chunks = ms == 10 ? 1 : ms / 20;
        var chunkLength = length / chunks;
        var duration = switch (ms) {
            case 10 -> 0;
            case 20 -> 1;
            case 60 -> 2;
            default -> 3;
        };
        var threshold = Libm.truncate(
                Tables.f32(THRESHOLDS + 16 * (c.internalRate > 16000 ? 1 : 0) + 4 * duration));
        // The coded channels: two input channels narrow to one at low bitrates, with hysteresis.
        var narrow = false;
        var widen = false;
        if (c.streamChannels == 2) {
            if (c.bitrate <= 17999) {
                if (lastStreamChannels == 1 || c.bitrate < 14001 || narrowed) {
                    c.streamChannels = 1;
                } else {
                    narrow = true;
                }
            } else if (lastStreamChannels == 1) {
                if (c.bitrate > 22000) {
                    widen = true;
                } else {
                    c.streamChannels = 1;
                }
            }
        }
        if (c.streamChannels == 2) {
            encodeStereo(c, pcm, offset, length, ec, analysisActivity, chunkLength, chunks, threshold, narrow,
                    widen);
        } else {
            if (c.channels == 2) {
                mix(pcm, offset, length);
                pcm = mixed;
                offset = 0;
            }
            encodeMono(c, pcm, offset, length, ec, analysisActivity, chunkLength, chunks, threshold);
        }
        lastStreamChannels = c.streamChannels;
        if (!(vad.anyActive && c.holdRate)) {
            maxInternalRate = c.maxInternalRate;
        }
        return 0;
    }

    /** Codes one channel: the voice detector, the rate split, the frame encoder and the table of contents. */
    private void encodeMono(EncoderControl c, short[] pcm, int offset, int length, RangeEncoder ec,
                            int analysisActivity, int chunkLength, int chunks, int threshold) {
        var ms = c.frameMs;
        analyse(c, pcm, offset, length, chunkLength, chunks, analysisActivity);
        c.splitRate();
        var low = c.primaryBitrate <= threshold ? 1 : 0;
        lowBitrate = low;
        frame.encode(c, ec, pcm, offset, length, vad, low);
        if (ec != null) {
            if (!vad.dtx || vad.update) {
                toc = ParameterEncoder.toc(vad.dtx ? 1 : 0, vad.anySpeech ? 1 : 0, vad.anyActive ? 1 : 0, low,
                        c.internalRate, ms, c.redundancy ? 1 : 0, 0);
                payloadBytes = ((ec.nbitsTotal + Integer.numberOfLeadingZeros(ec.rng) - 25) >> 3) + 1;
            } else {
                toc = ParameterEncoder.toc(0, 0, 0, low, c.internalRate, ms, 0, 0);
                payloadBytes = 0;
            }
        } else {
            payloadBytes = 0;
        }
    }

    /**
     * Codes two channels: the second channel's encoder takes a copy of the first's state after a packet of one coded
     * channel; the voice detector runs on the mix and DTX is off (the hangover restarts); each channel is coded at
     * half the bitrate, both after the same rate split and layout decision, the first faded from its side toward the
     * mix when narrowing or from the mix toward its side when widening, then the second.
     */
    private void encodeStereo(EncoderControl c, short[] pcm, int offset, int length, RangeEncoder ec,
                              int analysisActivity, int chunkLength, int chunks, int threshold, boolean narrow,
                              boolean widen) {
        var ms = c.frameMs;
        var half = c.bitrate / 2;
        if (lastStreamChannels == 1) {
            second.copyFrom(frame);
            // The module copies the first channel's state into the second's byte for byte, the subframe encoder's
            // pointer to its noise-feedback buffer included: from then on both channels' subframe encoders write and
            // read the first channel's buffer.
            if (second.subframes instanceof ExcitationStage s) {
                s.state.borrow();
            }
        }
        mix(pcm, offset, length);
        analyse(c, mixed, 0, length, chunkLength, chunks, analysisActivity);
        vad.dtx = false;
        vad.hangover = c.hangover;
        if (narrow) {
            fade(pcm, offset, length, 1.0f, -0.5f);
        } else if (widen) {
            fade(pcm, offset, length, 0.5f, 0.5f);
            narrowed = false;
        } else {
            narrowed = false;
            side(pcm, offset, length, 0);
        }
        c.bitrate = half;
        c.splitRate();
        var low = c.primaryBitrate <= threshold ? 1 : 0;
        lowBitrate = low;
        frame.encode(c, ec, mixed, 0, length, vad, low);
        if (narrow) {
            fade(pcm, offset, length, 0.0f, 0.5f);
            narrowed = true;
        } else if (widen) {
            fade(pcm, offset, length, 0.5f, -0.5f);
        } else {
            side(pcm, offset, length, 1);
        }
        second.encode(c, ec, mixed, 0, length, vad, low);
        if (ec != null) {
            toc = ParameterEncoder.toc(vad.dtx ? 1 : 0, vad.anySpeech ? 1 : 0, vad.anyActive ? 1 : 0, low,
                    c.internalRate, ms, c.redundancy ? 1 : 0, 1);
            payloadBytes = ((ec.nbitsTotal + Integer.numberOfLeadingZeros(ec.rng) - 25) >> 3) + 1;
        } else {
            payloadBytes = 0;
        }
        c.bitrate = c.bitrate << 1;
        c.primaryBitrate = c.primaryBitrate << 1;
        c.fecBitrate = c.fecBitrate << 1;
    }

    /** Mixes two interleaved channels into {@link #mixed}: {@code (l + r + 1) / 2}, truncated toward zero. */
    private void mix(short[] pcm, int offset, int length) {
        for (var i = 0; i < length; i++) {
            mixed[i] = (short) ((pcm[offset + 2 * i] + pcm[offset + 2 * i + 1] + 1) / 2);
        }
    }

    /** Copies one of two interleaved channels into {@link #mixed}. */
    private void side(short[] pcm, int offset, int length, int channel) {
        for (var i = 0; i < length; i++) {
            mixed[i] = pcm[offset + 2 * i + channel];
        }
    }

    /**
     * Fades between the two interleaved channels into {@link #mixed} ({@code mlow_stereo_narrow} and
     * {@code mlow_stereo_widen}): {@code l w + (1 - w) r} in f32, truncated to an integer and wrapped to 16 bits,
     * with {@code w} from {@code start} in steps of {@code span / length}.
     */
    private void fade(short[] pcm, int offset, int length, float start, float span) {
        if (length <= 0) {
            return;
        }
        var step = span / (float) length;
        var w = start;
        for (var i = 0; i < length; i++) {
            var l = (float) pcm[offset + 2 * i];
            var r = (float) pcm[offset + 2 * i + 1];
            mixed[i] = (short) Libm.truncate((l * w) + ((1.0f - w) * r));
            w = step + w;
        }
    }

    /** Runs the voice detector on the packet, resampled to 16 kHz above 16 kHz chunk by chunk. */
    private void analyse(EncoderControl c, short[] pcm, int offset, int length, int chunkLength, int chunks,
                         int analysisActivity) {
        var apiRate = c.apiRate;
        var millis = chunkLength * chunks * 1000 / apiRate;
        if (apiRate < 16001) {
            vad.analyse(pcm, offset, chunkLength, chunks, millis, c.vadNoise, c.vadSlope, c.vadLowCut,
                    c.vadThreshold, analysisActivity, c.hangover, c.dtx);
            return;
        }
        if (!(vadResampler.Fs_out_kHz * 1000 == 16000 && vadResampler.Fs_in_kHz * 1000 == apiRate)) {
            Resampler.resamplerInit(vadResampler, apiRate, 16000, 1);
        }
        var chunk16 = chunkLength * 16000 / apiRate;
        for (var k = 0; k < chunks; k++) {
            Resampler.resampler(vadResampler, vadInput, k * chunk16, pcm, offset + k * chunkLength, chunkLength);
        }
        vad.analyse(vadInput, 0, chunk16, chunks, millis, c.vadNoise, c.vadSlope, c.vadLowCut, c.vadThreshold,
                analysisActivity, c.hangover, c.dtx);
    }
}
