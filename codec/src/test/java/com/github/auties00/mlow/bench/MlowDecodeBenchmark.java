package com.github.auties00.mlow.bench;

import com.github.auties00.mlow.MlowDecoder;
import com.github.auties00.mlow.MlowDecoderOptions;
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
 * Measures one decoder call per operation over a fixture stream: a packet decoded, or, every seventh packet, the
 * packet's span concealed and, every eleventh, recovered from the next packet. {@link AllocationGate} runs it with
 * JMH's allocation profiler.
 *
 * <p>Run with {@code org.openjdk.jmh.Main MlowDecodeBenchmark}.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class MlowDecodeBenchmark {
    /**
     * The stream and the decoder's settings: fixture, output rate, postfilter mode, cutoff, and optionally the output
     * channels (1 by default).
     */
    @Param({"wb16k-speech-dtx:16000:3:24000", "fec-speech:48000:1:24000", "swb48k-speech-dtx:48000:0:24000",
            "cutoff-swb48k-12000:16000:3:12000", "switch-swb48k:24000:6:24000", "switch-celt-spike:16000:3:24000",
            "redundancy-celt-spike:48000:3:24000", "stereo-switch-celt:48000:3:24000:2",
            "stereo-wb16k:16000:3:24000:1"})
    public String stream;

    private byte[][] packets;
    private MlowDecoder decoder;
    private short[] pcm;
    private int next;
    private int span;

    @Setup(Level.Trial)
    public void setup() throws Exception {
        var f = stream.split(":");
        packets = FixtureStream.load(f[0]).packets().toArray(new byte[0][]);
        var rate = Integer.parseInt(f[1]);
        var channels = f.length > 4 ? Integer.parseInt(f[4]) : 1;
        decoder = new MlowDecoder(MlowDecoderOptions.builder().sampleRate(rate).postfilterMode(Integer.parseInt(f[2]))
                .cutoff(Integer.parseInt(f[3])).channels(channels).build());
        pcm = new short[rate * 120 / 1000 * channels];
        span = rate * 60 / 1000;
    }

    /**
     * Decodes, conceals or recovers the next packet of the stream, from the start again after the last one.
     *
     * @return the samples written
     * @throws Exception if the decoder rejects a fixture packet
     */
    @Benchmark
    public int call() throws Exception {
        var p = next;
        next = p + 2 < packets.length ? p + 1 : 0;
        if (p == 0) {
            decoder.reset();
        }
        if (p % 7 == 3) {
            return decoder.conceal(pcm, 0, span);
        }
        if (p % 11 == 5) {
            return decoder.recover(packets[p + 1], 0, packets[p + 1].length, pcm, 0, span);
        }
        return decoder.decode(packets[p], 0, packets[p].length, pcm, 0);
    }
}
