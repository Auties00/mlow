/* Implements the AOT decoding training workload, over the public decoder. */
package com.github.auties00.mlow.internal.aot;

import com.github.auties00.mlow.MlowDecoder;
import com.github.auties00.mlow.MlowDecoderOptions;
import com.github.auties00.mlow.MlowEncoder;
import com.github.auties00.mlow.MlowEncoderOptions;
import com.github.auties00.mlow.MlowPackets;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Packet;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Decodes streams the encoder made from the training signal (60 and 120 ms frames, low and high bitrates, in-band FEC
 * on, DTX, and two coded channels from the signal's samples taken as stereo), with a lost packet in every seven,
 * concealed or recovered from the next packet's redundancy in turn, at 16 and 48 kHz output, mono and stereo, with and
 * without the postfilter, through the array methods and the pull methods.
 */
public final class DecodeWorkload {
    private final List<byte[][]> streams = new ArrayList<>();
    private final MlowDecoder[] decoders;
    private final MlowDecoder pulled;
    private final short[] pcm = new short[2 * 5760];
    private final float[] floats = new float[2 * 5760];
    private long decoded;
    private long concealed;
    private long recovered;

    /**
     * Encodes the streams and creates the decoders.
     *
     * @throws InterruptedException if the thread is interrupted
     */
    public DecodeWorkload() throws InterruptedException {
        var input = TrainingSignal.samples();
        var settings = new MlowEncoderOptions[] {
                MlowEncoderOptions.builder().bitrate(6000).inbandFec(true).packetLossPercent(15).dtx(true).build(),
                MlowEncoderOptions.builder().bitrate(24000).inbandFec(true).packetLossPercent(10).build(),
                MlowEncoderOptions.builder().frameDurationMillis(120).bitrate(9000).inbandFec(true)
                        .packetLossPercent(20).build(),
                MlowEncoderOptions.builder().frameDurationMillis(120).bitrate(32000).build(),
                MlowEncoderOptions.builder().channels(2).frameDurationMillis(20).bitrate(32000).inbandFec(true)
                        .packetLossPercent(10).build()};
        var packet = new byte[MlowEncoder.maxPacketBytes()];
        for (var options : settings) {
            var encoder = new MlowEncoder(options);
            // interleaved samples per frame
            var frame = encoder.frameSize() * options.channels();
            var packets = new ArrayList<byte[]>();
            for (var at = 0; at + frame <= TrainingSignal.LENGTH; at += frame) {
                var result = encoder.encode(input, at, packet, 0, packet.length);
                packets.add(Arrays.copyOf(packet, result.bytes()));
            }
            streams.add(packets.toArray(new byte[0][]));
        }
        decoders = new MlowDecoder[] {
                new MlowDecoder(),
                new MlowDecoder(MlowDecoderOptions.builder().sampleRate(48000).build()),
                new MlowDecoder(MlowDecoderOptions.builder().postfilterMode(0).build()),
                new MlowDecoder(MlowDecoderOptions.builder().channels(2).build())};
        pulled = new MlowDecoder(MlowDecoderOptions.builder().sampleRate(48000).build());
    }

    /**
     * Decodes every stream once with every decoder.
     *
     * @throws MediaException if a packet cannot be decoded, which the encoder's packets never are
     * @throws InterruptedException if the thread is interrupted
     */
    public void round() throws MediaException, InterruptedException {
        for (var d = 0; d < decoders.length; d++) {
            var decoder = decoders[d];
            var rate = decoder.sampleRate();
            for (var packets : streams) {
                for (var p = 0; p < packets.length; p++) {
                    var packet = packets[p];
                    if (p % 7 == 3 && p + 1 < packets.length) {
                        // the lost packet's duration, at the output rate
                        var span = MlowPackets.duration(packet, 0, packet.length, rate);
                        if (p / 7 % 2 == 0) {
                            decoder.recover(packets[p + 1], 0, packets[p + 1].length, pcm, 0, span);
                            recovered++;
                        } else {
                            decoder.conceal(pcm, 0, span);
                            concealed++;
                        }
                    } else if (d == 1 && p % 2 == 1) {
                        decoder.decode(packet, 0, packet.length, floats, 0);
                        decoded++;
                    } else {
                        decoder.decode(packet, 0, packet.length, pcm, 0);
                        decoded++;
                    }
                }
                decoder.reset();
            }
        }
        for (var packets : streams) {
            for (var p = 0; p < packets.length; p++) {
                var data = p % 7 == 3 ? new byte[0] : packets[p];
                pulled.decode(new Packet(0, data, 0, 0, Packet.UNKNOWN_DURATION, true));
                while (pulled.poll() != null) {
                    decoded++;
                }
            }
        }
    }

    /**
     * {@return the packets decoded so far}
     */
    public long decoded() {
        return decoded;
    }

    /**
     * {@return the spans concealed so far}
     */
    public long concealed() {
        return concealed;
    }

    /**
     * {@return the spans recovered from the next packet so far}
     */
    public long recovered() {
        return recovered;
    }
}
