package com.github.auties00.mlow.internal.encoder;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("the encoder's pitch search and its helpers, bit for bit")
class PitchAnalysisTest {
    static final String FRAME = "mlow_encode_frame enter arg7, mem(arg0+24748,u8,32), mem(arg1+44,i32,1)";
    static final String FILTER = "mlow_fir1 enter arg1, mem(arg2,f32,2), mem(arg0,f32,arg1)";
    static final String SPECTRUM = "mlow_lpc_analysis exit arg5, mem(arg6,f32,257)";
    static final String SUBFRAMES = "mlow_encode_subframes enter arg8, mem(arg0+24748,u8,32), "
            + "mem(arg0+28728,u8,456), mem(arg2+52,i32,2), mem(arg4+-13000,f32,3)";
    static final String ENERGY_ENTER = "mlow_pitch_energy enter arg2, arg3, arg4, arg5, arg6, mem(arg1,f32,arg2)";
    static final String ENERGY_EXIT = "mlow_pitch_energy exit mem(arg0,f32,1256)";
    static final String UP_ENTER = "mlow_upsample2_avg enter arg0, mem(arg1,i32,1), mem(arg2,i32,1), "
            + "mem(arg3,f32,1256)";
    static final String UP_EXIT = "mlow_upsample2_avg exit mem(arg1,i32,1), mem(arg2,i32,1), mem(arg3,f32,2496)";
    static final String HARMONIC_ENTER = "mlow_harmonic_analysis enter arg0, arg3, mem(arg1,f32,257)";
    static final String HARMONIC_EXIT = "mlow_harmonic_analysis exit ret, mem(arg2,f32,50)";
    static final String ARGMAX_ENTER = "mlow_median_small enter arg1, mem(arg0,f32,arg1)";
    static final String ARGMAX_EXIT = "mlow_median_small exit ret";
    static final String TOPK_ENTER = "mlow_median enter arg2, arg3, mem(arg0,f32,arg2)";
    static final String TOPK_EXIT = "mlow_median exit mem(arg1,i32,arg3)";
    static final String RATE_ENTER = "mlow_pitch_tracker enter arg2, arg3, arg5, mem(arg0+16,f32,6), "
            + "mem(arg1+32,i32,2), mem(arg1+120,i32,1), mem(arg4,f32,2)";
    static final String RATE_EXIT = "mlow_pitch_tracker exit mem(arg0+16,f32,6)";

    /** Tells whether a first-order FIR call is the pitch search's: its coefficients are {@code [1, -1]}. */
    static boolean difference(ByteBuffer coefficients) {
        return coefficients.getFloat(0) == 1.0f && coefficients.getFloat(4) == -1.0f;
    }

    static String[] recipes() {
        return Probes.RECIPES;
    }

    static String[] helpers() {
        return Probes.HELPERS;
    }

    static void assertFloat(float expected, float actual, String where) {
        assertEquals(Float.floatToRawIntBits(expected), Float.floatToRawIntBits(actual), where);
    }

    static void assertFloats(ByteBuffer expected, float[] actual, int offset, int count, String where) {
        for (var i = 0; i < count; i++) {
            assertEquals(expected.getInt(4 * i), Float.floatToRawIntBits(actual[offset + i]), where + " [" + i + "]");
        }
    }

    @Nested
    @DisplayName("the pitch search of each frame")
    class Search {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.internal.encoder.PitchAnalysisTest#recipes")
        @DisplayName("every frame from the initial state: lags, lag values, contour, measures and state")
        void frames(String recipe) throws Exception {
            var stream = Probes.load(recipe);
            var calls = stream.probes(FRAME);
            var filters = stream.probes(FILTER);
            var spectra = stream.probes(SPECTRUM);
            var subframes = stream.probes(SUBFRAMES);
            assertFalse(subframes.isEmpty());
            var frameLength = Probes.frameLength(recipe);
            var segments = frameLength / 40;
            var pitch = new PitchAnalysis();
            var lagValues = new float[8];
            var lags = new int[8];
            var contour = new int[1];
            var expectedValues = new float[8];
            var call = -1;
            var filter = 0;
            var spectrum = 0;
            var active = 0;
            for (var f = 0; f < subframes.size(); f++) {
                var s = subframes.get(f).captures();
                var index = s.get(0).getInt(0);
                var where = recipe + " frame " + f + " (packet " + subframes.get(f).packet() + ", index " + index + ")";
                if (index == 0) {
                    assertTrue(++call < calls.size(), where + ": frame encoder call missing");
                    var c = calls.get(call).captures();
                    assertState(c.get(1), pitch, where + " before the call");
                    pitch.configure(c.get(2).getInt(0), c.get(0).getInt(0) != 0);
                }
                var isActive = s.get(3).getInt(0) != 0;
                float[] x = null;
                if (isActive) {
                    while (filter < filters.size() && !difference(filters.get(filter).captures().get(1))) {
                        filter++;
                    }
                    assertTrue(filter < filters.size(), where + ": residual missing (probe limit)");
                    var fc = filters.get(filter++).captures();
                    assertEquals(frameLength + 339, fc.get(0).getInt(0), where + " residual length");
                    x = Probes.floats(fc.get(2));
                }
                while (spectrum < spectra.size() && spectra.get(spectrum).captures().get(0).getInt(0) != 16) {
                    spectrum++;
                }
                assertTrue(spectrum < spectra.size(), where + ": spectrum missing (probe limit)");
                var spec = Probes.floats(spectra.get(spectrum++).captures().get(1));
                // The frame encoder clears the frame's eight lag values before the search.
                Arrays.fill(lagValues, 0.0f);
                pitch.analyze(x, 0, frameLength, spec, 0, isActive, lagValues, 0, lags, 0, contour, 0);
                var out = s.get(2);
                var voiced = out.getInt(432 + 4 * index) != 0;
                // After the search the frame encoder clears the lag values of a frame it does not mark voiced.
                for (var k = 0; k < 8; k++) {
                    expectedValues[k] = voiced ? lagValues[k] : 0.0f;
                }
                var values = out.slice(32 * index, 32).order(ByteOrder.LITTLE_ENDIAN);
                assertFloats(values, expectedValues, 0, 8, where + " lag values");
                for (var k = 0; k < segments; k++) {
                    assertEquals(out.getInt(192 + 32 * index + 4 * k), lags[k], where + " lag " + k);
                }
                assertEquals(out.getInt(384 + 4 * index), contour[0], where + " contour");
                var measures = s.get(4);
                assertFloat(measures.getFloat(0), pitch.harmonic, where + " harmonic measure");
                assertFloat(measures.getFloat(4), pitch.lagValue, where + " lag value");
                assertFloat(measures.getFloat(8), pitch.correlation, where + " correlation");
                assertState(s.get(1), pitch, where + " after the search");
                // The frame encoder forgets the lag continuity after the call's last frame and after a frame it
                // does not mark voiced.
                var last = s.get(3).getInt(4) - 1;
                if (index == last || !voiced) {
                    pitch.previousCoarse = -1;
                    pitch.previousLag = -1;
                }
                active += isActive ? 1 : 0;
            }
            assertTrue(active > 0, "no active frame");
        }

        static void assertState(ByteBuffer b, PitchAnalysis p, String where) {
            assertFloat(b.getFloat(0), p.previousLagValue, where + ": previous lag value");
            assertFloat(b.getFloat(4), p.previousCorrelation, where + ": previous correlation");
            assertEquals(b.getInt(8), p.previousCoarse, where + ": previous coarse lag");
            assertEquals(b.getInt(12), p.previousLag, where + ": previous lag");
            assertEquals(b.getInt(16), p.offset, where + ": offset");
            assertEquals(b.getInt(20), p.candidates, where + ": kept models");
            assertEquals(b.getInt(24), p.lowBitrate, where + ": low bitrate");
            assertEquals(b.getInt(28), p.fast, where + ": fast");
        }
    }

    @Nested
    @DisplayName("mlow_pitch_energy")
    class Energies {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.internal.encoder.PitchAnalysisTest#helpers")
        @DisplayName("every call")
        void calls(String recipe) throws Exception {
            var stream = Probes.load(recipe);
            var enter = stream.probes(ENERGY_ENTER);
            var exit = stream.probes(ENERGY_EXIT);
            assertFalse(enter.isEmpty());
            assertEquals(enter.size(), exit.size());
            var out = new float[2496];
            var scratch = new float[1024];
            for (var c = 0; c < enter.size(); c++) {
                var in = enter.get(c).captures();
                var n = in.get(0).getInt(0);
                var count = in.get(1).getInt(0);
                var from = in.get(2).getInt(0);
                var to = in.get(3).getInt(0);
                var length = in.get(4).getInt(0);
                PitchAnalysis.energies(out, 0, Probes.floats(in.get(5)), 0, n, count, from, to, length, scratch);
                // The capture holds the first 1256 values (all of the coarse search's, the first rows of the fine).
                assertFloats(exit.get(c).captures().getFirst(), out, 0, Math.min(count * (to - from + 1), 1256),
                        recipe + " call " + c);
            }
        }
    }

    @Nested
    @DisplayName("mlow_upsample2_avg")
    class Upsample {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.internal.encoder.PitchAnalysisTest#helpers")
        @DisplayName("every call")
        void calls(String recipe) throws Exception {
            var stream = Probes.load(recipe);
            var enter = stream.probes(UP_ENTER);
            var exit = stream.probes(UP_EXIT);
            assertFalse(enter.isEmpty());
            assertEquals(enter.size(), exit.size());
            for (var c = 0; c < enter.size(); c++) {
                var in = enter.get(c).captures();
                var count = in.get(0).getInt(0);
                var start = in.get(1).getInt(0);
                // The capture holds the rows the call reads (count times 157); the call rewrites them doubled.
                var x = Arrays.copyOf(Probes.floats(in.get(3)), 2496);
                var length = PitchAnalysis.upsample(count, in.get(2).getInt(0), x, 0);
                var out = exit.get(c).captures();
                var where = recipe + " call " + c;
                assertEquals(out.get(0).getInt(0), start * 2, where + " start");
                assertEquals(out.get(1).getInt(0), length, where + " length");
                assertFloats(out.get(2), x, 0, count * length, where);
            }
        }
    }

    @Nested
    @DisplayName("mlow_harmonic_analysis")
    class Harmonic {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.internal.encoder.PitchAnalysisTest#helpers")
        @DisplayName("every call, the cache carried from call to call: the measure and the cache")
        void calls(String recipe) throws Exception {
            var stream = Probes.load(recipe);
            var enter = stream.probes(HARMONIC_ENTER);
            var exit = stream.probes(HARMONIC_EXIT);
            assertFalse(enter.isEmpty());
            assertEquals(enter.size(), exit.size());
            var scratch = new float[36];
            // The cache on entry is the previous call's on exit; a call that clears it starts each frame, and the
            // recipe's first call is one.
            var cache = new float[50];
            Arrays.fill(cache, Float.NaN);
            for (var c = 0; c < enter.size(); c++) {
                var in = enter.get(c).captures();
                var h = PitchAnalysis.harmonic(in.get(0).getFloat(0), Probes.floats(in.get(2)), 0, cache,
                        in.get(1).getInt(0) != 0, scratch);
                var out = exit.get(c).captures();
                var where = recipe + " call " + c;
                assertFloat(out.get(0).getFloat(0), h, where);
                assertFloats(out.get(1), cache, 0, 50, where + " cache");
            }
        }
    }

    @Nested
    @DisplayName("mlow_median_small and mlow_median (the tournament searches)")
    class Searches {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.internal.encoder.PitchAnalysisTest#helpers")
        @DisplayName("every argmax call")
        void argmax(String recipe) throws Exception {
            var stream = Probes.load(recipe);
            var enter = stream.probes(ARGMAX_ENTER);
            var exit = stream.probes(ARGMAX_EXIT);
            assertFalse(enter.isEmpty());
            var t = new Tournament();
            for (var c = 0; c < enter.size(); c++) {
                var in = enter.get(c).captures();
                var x = Probes.floats(in.get(1));
                assertEquals(exit.get(c).captures().getFirst().getInt(0), t.argmax(x, 0, in.get(0).getInt(0)),
                        recipe + " call " + c);
            }
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.internal.encoder.PitchAnalysisTest#helpers")
        @DisplayName("every top-k call")
        void topK(String recipe) throws Exception {
            var stream = Probes.load(recipe);
            var enter = stream.probes(TOPK_ENTER);
            var exit = stream.probes(TOPK_EXIT);
            assertFalse(enter.isEmpty());
            var t = new Tournament();
            var out = new int[256];
            for (var c = 0; c < enter.size(); c++) {
                var in = enter.get(c).captures();
                var k = in.get(1).getInt(0);
                t.topK(Probes.floats(in.get(2)), 0, in.get(0).getInt(0), out, 0, k);
                var expected = Probes.ints(exit.get(c).captures().getFirst());
                for (var i = 0; i < k; i++) {
                    assertEquals(expected[i], out[i], recipe + " call " + c + " rank " + i);
                }
            }
        }
    }

    @Nested
    @DisplayName("mlow_pitch_tracker (the bit-rate feedback)")
    class Rate {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.internal.encoder.PitchAnalysisTest#recipes")
        @DisplayName("every call, from the initial state")
        void calls(String recipe) throws Exception {
            var stream = Probes.load(recipe);
            var enter = stream.probes(RATE_ENTER);
            var exit = stream.probes(RATE_EXIT);
            assertFalse(enter.isEmpty());
            assertEquals(enter.size(), exit.size());
            var r = new RateFeedback();
            for (var c = 0; c < enter.size(); c++) {
                var in = enter.get(c).captures();
                var state = in.get(3);
                var control = in.get(4);
                var where = recipe + " call " + c;
                // Chained from the initial state: the module's state on entry is the Java state.
                assertFloat(state.getFloat(0), r.deviation[0], where + " deviation 0 on entry");
                assertFloat(state.getFloat(4), r.deviation[1], where + " deviation 1 on entry");
                assertFloat(state.getFloat(16), r.factor[0], where + " factor 0 on entry");
                assertFloat(state.getFloat(20), r.factor[1], where + " factor 1 on entry");
                r.update(control.getInt(0), control.getInt(4), in.get(5).getInt(0) != 0, in.get(0).getInt(0),
                        in.get(1).getInt(0), Probes.floats(in.get(6)), in.get(2).getInt(0) != 0);
                var out = exit.get(c).captures().getFirst();
                assertFloat(out.getFloat(0), r.deviation[0], where + " deviation 0");
                assertFloat(out.getFloat(4), r.deviation[1], where + " deviation 1");
                assertFloat(out.getFloat(16), r.factor[0], where + " factor 0");
                assertFloat(out.getFloat(20), r.factor[1], where + " factor 1");
            }
        }
    }
}
