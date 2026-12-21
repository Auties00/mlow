package com.github.auties00.mlow.bench;

import com.github.auties00.mlow.MlowEncoder;
import com.github.auties00.mlow.MlowEncoderOptions;
import com.github.auties00.mlow.fixtures.FixtureStream;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

import java.util.concurrent.TimeUnit;

/**
 * Measures one encoder call per operation over a fixture's speech input: a frame coded from 16-bit samples, or, every
 * third frame, from float samples, with a setting changed every seventh frame. {@link AllocationGate} runs it with
 * JMH's allocation profiler.
 *
 * <p>Run with {@code org.openjdk.jmh.Main MlowEncodeBenchmark}.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class MlowEncodeBenchmark {
    /**
     * The encoder's settings: frame duration in ms, complexity, bitrate (0 automatic), DTX, in-band FEC with its loss
     * in percent (0 off), fixed FEC bitrate, and optionally the input rate (16000 by default) and channels (1 by
     * default); the input is the 16 kHz fixture's samples taken at that rate, interleaved for two channels.
     */
    @Param({"60:1:0:0:0:0", "60:9:16000:1:0:0", "20:5:16000:0:10:0", "10:10:24000:1:5:6000", "120:3:8000:1:0:0",
            "60:0:6000:0:20:0", "20:9:16000:1:10:0:48000", "60:1:0:0:0:0:8000", "20:9:32000:1:10:0:16000:2",
            "20:5:20000:0:0:0:48000:2"})
    public String config;

    private short[] input;
    private float[] floats;
    private MlowEncoder encoder;
    private byte[] packet;
    private int frame;
    private int next;
    private int bitrate;

    @Setup(Level.Trial)
    public void setup() throws Exception {
        var f = config.split(":");
        input = FixtureStream.load("wb16k-speech-dtx").input();
        floats = new float[input.length];
        for (var i = 0; i < input.length; i++) {
            floats[i] = input[i] * 0x1p-15f;
        }
        var builder = MlowEncoderOptions.builder().frameDurationMillis(Integer.parseInt(f[0]))
                .sampleRate(f.length > 6 ? Integer.parseInt(f[6]) : 16000)
                .channels(f.length > 7 ? Integer.parseInt(f[7]) : 1)
                .complexity(Integer.parseInt(f[1])).dtx(f[3].equals("1"));
        bitrate = Integer.parseInt(f[2]);
        if (bitrate != 0) {
            builder.bitrate(bitrate);
        }
        var loss = Integer.parseInt(f[4]);
        if (loss > 0) {
            builder.inbandFec(true).packetLossPercent(loss).fecBitrate(Integer.parseInt(f[5]));
        }
        encoder = new MlowEncoder(builder.build());
        packet = new byte[MlowEncoder.maxPacketBytes()];
        // interleaved samples per frame
        frame = encoder.frameSize() * encoder.options().channels();
    }

    /**
     * Encodes the next frame of the input, from the start again after the last one.
     *
     * @return the packet's length
     * @throws Exception if the thread is interrupted
     */
    @Benchmark
    public int call() throws Exception {
        var p = next;
        next = (p + 2) * frame <= input.length ? p + 1 : 0;
        if (p == 0) {
            encoder.reset();
        }
        if (p % 7 == 4 && bitrate != 0) {
            encoder.setBitrate(p % 2 == 0 ? bitrate : bitrate - 1000);
        }
        if (p % 3 == 2) {
            return encoder.encode(floats, p * frame, packet, 0, packet.length).bytes();
        }
        return encoder.encode(input, p * frame, packet, 0, packet.length).bytes();
    }
}
