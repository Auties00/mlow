package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.fixtures.FixtureStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("the Opus layer's tonality analysis, bit for bit")
class TonalityAnalysisTest {
    static final String ENTER = "opus_tonality_analysis enter arg3, arg4, arg5, arg6, arg7, arg8, mem(arg2,i16,arg3)";
    static final String EXIT = "opus_tonality_analysis exit mem(arg10,u8,64)";

    /** One call of the module's analysis: its arguments and input, and the record it returned. */
    record Call(int packet, int size, int frame, int second, int channels, int rate, int lsb, short[] pcm,
                ByteBuffer record) {
    }

    static java.util.List<Call> calls(String recipe) throws Exception {
        var stream = FixtureStream.load(recipe);
        var enter = stream.probes(ENTER);
        var exit = stream.probes(EXIT);
        assertFalse(enter.isEmpty(), recipe);
        assertEquals(enter.size(), exit.size());
        var calls = new java.util.ArrayList<Call>();
        for (var p = 0; p < enter.size(); p++) {
            var in = enter.get(p).captures();
            var size = in.get(0).getInt(0);
            var channels = in.get(3).getInt(0);
            var pcm = new short[size * channels];
            for (var i = 0; i < pcm.length; i++) {
                pcm[i] = in.get(6).getShort(2 * i);
            }
            calls.add(new Call(enter.get(p).packet(), size, in.get(1).getInt(0), in.get(2).getInt(0), channels,
                    in.get(4).getInt(0), in.get(5).getInt(0), pcm, exit.get(p).captures().getFirst()));
        }
        return calls;
    }

    static void assertRecord(ByteBuffer r, TonalityAnalysis.Info info, String where) {
        assertEquals(r.getInt(0), info.valid ? 1 : 0, where + " valid");
        bits(r, 4, info.tonality, where + " tonality");
        bits(r, 8, info.tonalitySlope, where + " tonality slope");
        bits(r, 12, info.noisiness, where + " noisiness");
        bits(r, 16, info.activity, where + " activity");
        bits(r, 20, info.musicProb, where + " music probability");
        bits(r, 24, info.musicProbMin, where + " music probability min");
        bits(r, 28, info.musicProbMax, where + " music probability max");
        assertEquals(r.getInt(32), info.bandwidth, where + " bandwidth");
        bits(r, 36, info.activityProbability, where + " activity probability");
        bits(r, 40, info.maxPitchRatio, where + " max pitch ratio");
        for (var b = 0; b < TonalityAnalysis.LEAK_BANDS; b++) {
            assertEquals(r.get(44 + b), info.leakBoost[b], where + " leak boost " + b);
        }
    }

    private static void bits(ByteBuffer r, int at, float got, String where) {
        assertEquals(r.getInt(at), Float.floatToRawIntBits(got), where + ": " + r.getFloat(at) + " vs " + got);
    }

    @Nested
    @DisplayName("every call of a stream from a new encoder")
    class Streams {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"stages-enc-analysis", "stages-enc-analysis-48k", "stages-enc-analysis-f120",
                "stages-enc-analysis-mixed", "stages-enc-analysis-noise", "stages-enc-analysis-silence",
                "stages-enc-analysis-reset"})
        @DisplayName("the record returned for each frame (cleared over frames the Opus layer does not analyse)")
        void records(String recipe) throws Exception {
            var calls = calls(recipe);
            var analysis = new TonalityAnalysis(calls.getFirst().rate());
            var info = new TonalityAnalysis.Info();
            var valid = 0;
            for (var p = 0; p < calls.size(); p++) {
                var c = calls.get(p);
                if (p > 0 && c.packet() != calls.get(p - 1).packet() + 1) {
                    analysis.reset();
                }
                analysis.analyse(c.pcm(), 0, c.size(), c.frame(), c.second(), c.channels(), c.lsb(), info);
                assertRecord(c.record(), info, recipe + " call " + p);
                valid += info.valid ? 1 : 0;
            }
            assertTrue(valid > 0, recipe + ": no valid record");
        }
    }

    @Nested
    @DisplayName("checkpoints")
    class Checkpoints {
        @Test
        @DisplayName("a copy continues as the original, and a reset starts over")
        void copyAndReset() throws Exception {
            var calls = calls("stages-enc-analysis-48k");
            var rate = calls.getFirst().rate();
            var analysis = new TonalityAnalysis(rate);
            var info = new TonalityAnalysis.Info();
            var half = calls.size() / 2;
            for (var p = 0; p < half; p++) {
                var c = calls.get(p);
                analysis.analyse(c.pcm(), 0, c.size(), c.frame(), c.second(), c.channels(), c.lsb(), info);
            }
            var copy = new TonalityAnalysis(rate);
            copy.copyFrom(analysis);
            analysis.reset();
            for (var p = half; p < calls.size(); p++) {
                var c = calls.get(p);
                copy.analyse(c.pcm(), 0, c.size(), c.frame(), c.second(), c.channels(), c.lsb(), info);
                assertRecord(c.record(), info, "copy call " + p);
            }
            for (var p = 0; p < calls.size(); p++) {
                var c = calls.get(p);
                analysis.analyse(c.pcm(), 0, c.size(), c.frame(), c.second(), c.channels(), c.lsb(), info);
                assertRecord(c.record(), info, "reset call " + p);
            }
        }
    }

    @Nested
    @DisplayName("arguments")
    class Arguments {
        @Test
        @DisplayName("rates, sizes, channels, depths and checkpoints outside the contract are refused")
        void refused() {
            assertThrows(IllegalArgumentException.class, () -> new TonalityAnalysis(8000));
            assertThrows(IllegalArgumentException.class, () -> new TonalityAnalysis(16000)
                    .copyFrom(new TonalityAnalysis(48000)));
            var analysis = new TonalityAnalysis(16000);
            var info = new TonalityAnalysis.Info();
            var pcm = new short[1920];
            assertThrows(IllegalArgumentException.class, () -> analysis.analyse(pcm, 0, 320, 640, -2, 1, 16, info));
            assertThrows(IllegalArgumentException.class, () -> analysis.analyse(pcm, 0, 640, 640, 1, 1, 16, info));
            assertThrows(IllegalArgumentException.class, () -> analysis.analyse(pcm, 0, 640, 640, -2, 1, 7, info));
            assertThrows(IllegalArgumentException.class, () -> analysis.analyse(pcm, 0, 640, 640, -2, 1, 25, info));
        }
    }

    @Nested
    @DisplayName("allocation")
    class Allocation {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"stages-enc-analysis", "stages-enc-analysis-f120"})
        @DisplayName("a warm analysis allocates nothing per call")
        void none(String recipe) throws Exception {
            var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
            assertTrue(threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled(),
                    "per-thread allocation counting");
            var calls = calls(recipe).toArray(new Call[0]);
            var analysis = new TonalityAnalysis(calls[0].rate());
            var info = new TonalityAnalysis.Info();
            Runnable run = () -> {
                analysis.reset();
                for (var i = 0; i < calls.length; i++) {
                    var c = calls[i];
                    analysis.analyse(c.pcm(), 0, c.size(), c.frame(), c.second(), c.channels(), c.lsb(), info);
                }
            };
            for (var i = 0; i < 3; i++) {
                run.run();
            }
            var id = Thread.currentThread().threadId();
            var before = threads.getThreadAllocatedBytes(id);
            run.run();
            var after = threads.getThreadAllocatedBytes(id);
            assertEquals(0, after - before, "bytes allocated over " + calls.length + " calls");
        }
    }
}
