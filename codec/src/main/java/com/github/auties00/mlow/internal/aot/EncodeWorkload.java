/* Implements the AOT encoding training workload, over the public encoder. */
package com.github.auties00.mlow.internal.aot;

import com.github.auties00.mlow.MlowEncodeResult;
import com.github.auties00.mlow.MlowEncoder;
import com.github.auties00.mlow.MlowEncoderOptions;
import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;

/**
 * Encodes the training signal in the coding modes that select different paths: 60 and 120 ms frames at WhatsApp's
 * complexity and the automatic bitrate, 20 ms frames at high complexity (the tonality analysis) with in-band FEC
 * against loss, 10 ms frames at a low bitrate with DTX, 48 kHz input (the 32 kHz layout; the signal's samples taken
 * at that rate), stereo input (the signal's samples taken in pairs), 16-bit and float input, the array path and the
 * pull path; and changes the bitrate and the FEC setting between rounds, as a call does.
 */
public final class EncodeWorkload {
    private final short[] input = TrainingSignal.samples();
    private final float[] floats = new float[TrainingSignal.LENGTH];
    private final MlowEncoder[] encoders;
    private final MlowEncoder pulled;
    private final AudioBuffer block;
    private final byte[] packet = new byte[MlowEncoder.maxPacketBytes()];
    private int round;
    private long packets;
    private long comfortNoise;
    private long silent;

    /**
     * Creates the encoders.
     */
    public EncodeWorkload() {
        encoders = new MlowEncoder[] {
                new MlowEncoder(MlowEncoderOptions.defaults()),
                new MlowEncoder(MlowEncoderOptions.builder().frameDurationMillis(120).build()),
                new MlowEncoder(MlowEncoderOptions.builder().frameDurationMillis(20).complexity(9).bitrate(24000)
                        .inbandFec(true).packetLossPercent(10).build()),
                new MlowEncoder(MlowEncoderOptions.builder().frameDurationMillis(10).complexity(5).bitrate(6000)
                        .dtx(true).build()),
                new MlowEncoder(MlowEncoderOptions.builder().sampleRate(48000).frameDurationMillis(20).complexity(8)
                        .bitrate(16000).dtx(true).build()),
                new MlowEncoder(MlowEncoderOptions.builder().channels(2).frameDurationMillis(20).complexity(9)
                        .bitrate(32000).inbandFec(true).packetLossPercent(10).build())};
        pulled = new MlowEncoder(MlowEncoderOptions.builder().frameDurationMillis(60).bitrate(16000).build());
        block = new AudioBuffer(ChannelLayout.MONO, TrainingSignal.RATE, 1000);
        for (var i = 0; i < floats.length; i++) {
            floats[i] = input[i] * 0x1p-15f;
        }
    }

    /**
     * Encodes the signal once with every encoder.
     *
     * @throws InterruptedException if the thread is interrupted
     */
    public void round() throws InterruptedException {
        round++;
        encoders[0].setBitrate(round % 2 == 0 ? 12000 : 20000);
        encoders[2].setInbandFec(round % 3 != 0);
        for (var e = 0; e < encoders.length; e++) {
            var encoder = encoders[e];
            // interleaved samples per frame
            var frame = encoder.frameSize() * encoder.options().channels();
            for (var at = 0; at + frame <= TrainingSignal.LENGTH; at += frame) {
                var result = e == 1 && at / frame % 2 == 1 ? encoder.encode(floats, at, packet, 0, packet.length)
                        : encoder.encode(input, at, packet, 0, packet.length);
                count(result);
            }
        }
        for (var at = 0; at < TrainingSignal.LENGTH; at += 1000) {
            System.arraycopy(floats, at, block.plane(0), 0, 1000);
            block.setFrames(1000);
            pulled.encode(block);
            while (pulled.poll() != null) {
                packets++;
            }
        }
    }

    private void count(MlowEncodeResult result) {
        packets++;
        if (result.kind() == MlowEncodeResult.Kind.COMFORT_NOISE) {
            comfortNoise++;
        } else if (result.kind() == MlowEncodeResult.Kind.NONE) {
            silent++;
        }
    }

    /**
     * {@return the packets coded so far}
     */
    public long packets() {
        return packets;
    }

    /**
     * {@return the comfort-noise packets coded so far}
     */
    public long comfortNoise() {
        return comfortNoise;
    }

    /**
     * {@return the frames coded as no packet so far}
     */
    public long silent() {
        return silent;
    }
}
