/* Implements MLow per spec/encoder/frame.md. */
package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.internal.bitstream.RangeEncoder;
import com.github.auties00.mlow.internal.math.Libm;
import com.github.auties00.mlow.internal.resampler.Resampler;
import com.github.auties00.mlow.internal.resampler.ResamplerState;
import com.github.auties00.mlow.internal.tables.Tables;

/**
 * The MLow encoder of a mono stream ({@code mlow_encode}): the checks of the packet's layout, the internal rate, the
 * voice detector and the DTX decision, the rate split, the frame encoder, and the table of contents.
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
    /** The detector's resampler to 16 kHz for input above 16 kHz (+105136). */
    final ResamplerState vadResampler = new ResamplerState();
    /** The highest internal rate of the next packet (+278272). */
    int maxInternalRate;
    /** The coded channels of the last packet (+100672). */
    int lastStreamChannels;

    /** The table-of-contents byte of the last packet. */
    int toc;
    /** The payload bytes of the last packet, 0 for a DTX packet without payload. */
    int payloadBytes;
    /** The low-bitrate flag of the last packet. */
    int lowBitrate;

    private final short[] vadInput = new short[1920];

    ChannelEncoder(FrameEncoder frame) {
        this.frame = frame;
        reset();
    }

    /**
     * Returns the encoder to the state of a new encoder.
     */
    void reset() {
        vad.reset();
        frame.reset();
        vadResampler.clear();
        maxInternalRate = 48000;
        lastStreamChannels = 0;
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
        vadResampler.copyFrom(o.vadResampler);
        maxInternalRate = o.maxInternalRate;
        lastStreamChannels = o.lastStreamChannels;
        toc = o.toc;
        payloadBytes = o.payloadBytes;
        lowBitrate = o.lowBitrate;
    }

    /**
     * Encodes one packet: the parameters into the range encoder, the table of contents into {@link #toc} and the
     * payload size into {@link #payloadBytes}.
     *
     * @param c the encoder control
     * @param pcm the samples at the input rate
     * @param offset the index of the first sample
     * @param length the samples of the packet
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
        if (c.channels != 1 || c.streamChannels != 1) {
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
        lastStreamChannels = c.streamChannels;
        if (!(vad.anyActive && c.holdRate)) {
            maxInternalRate = c.maxInternalRate;
        }
        return 0;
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
