package com.github.auties00.mlow.internal.encoder;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;

import static com.github.auties00.mlow.internal.encoder.Captures.assertFloats;
import static com.github.auties00.mlow.internal.encoder.Captures.calls;
import static com.github.auties00.mlow.internal.encoder.Captures.floats;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("the encoder's LPC analysis, bit for bit")
class LpcAnalysisTest {
    @Nested
    @DisplayName("the first probed calls of each recipe (up to its probe limit)")
    class Calls {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-lpc-wb16k", "enc-lpc-cx0", "enc-lpc-cx1", "enc-lpc-cx2", "enc-lpc-cx3",
                "enc-lpc-cx4", "enc-lpc-cx6", "enc-lpc-cx10", "enc-lpc-lr8k", "enc-lpc-fec", "enc-lpc-f10",
                "enc-hb-swb48k", "enc-hb-f10", "enc-hb-lr8k"})
        @DisplayName("the analysis window")
        void window(String recipe) throws Exception {
            var c = calls(recipe, "mlow_analysis_window enter arg2, arg3, arg4, arg5, mem(arg0,f32,arg2)",
                    "mlow_analysis_window exit mem(arg1,f32,arg2)");
            var out = new float[LpcAnalysis.SUBFRAME_FFT];
            for (var i = 0; i < c.size(); i++) {
                var in = c.in(i);
                var length = in.get(0).getInt(0);
                var x = floats(in.get(4));
                LpcAnalysis.window(x, 0, out, 0, length, in.get(1).getInt(0), in.get(2).getInt(0) != 0,
                        in.get(3).getInt(0) != 0);
                assertFloats(c.out(i).getFirst(), out, 0, length, recipe + " call " + i);
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-lpc-wb16k", "enc-lpc-cx0", "enc-lpc-cx1", "enc-lpc-cx2", "enc-lpc-cx3",
                "enc-lpc-cx4", "enc-lpc-cx6", "enc-lpc-cx10", "enc-lpc-lr8k", "enc-lpc-fec", "enc-lpc-f10",
                "enc-hb-swb48k", "enc-hb-f10", "enc-hb-lr8k"})
        @DisplayName("the frame analysis: spectrum, autocorrelation, filter")
        void analyze(String recipe) throws Exception {
            var c = calls(recipe, "mlow_lpc_analysis enter arg1, arg2, arg5, mem(arg0,f32,arg1)",
                    "mlow_lpc_analysis exit mem(arg3,f32,arg5+1), mem(arg4,f64,arg5+1), mem(arg6,f32,257)");
            var analysis = new LpcAnalysis();
            var lpc = new float[17];
            var r = new double[17];
            var power = new float[257];
            var filters = 0;
            for (var i = 0; i < c.size(); i++) {
                var in = c.in(i);
                var length = in.get(0).getInt(0);
                var noise = in.get(1).getFloat(0);
                // The frame encoder asks for an order-16 filter; the high band, for order-4 lags only.
                var order = in.get(2).getInt(0);
                var withFilter = order == 16;
                var x = floats(in.get(3));
                analysis.analyze(x, 0, length, noise, withFilter ? lpc : null, 0, r, order, power);
                var where = recipe + " call " + i;
                var o = c.out(i);
                assertFloats(o.get(2), power, 0, 257, where + " power");
                for (var k = 0; k <= order; k++) {
                    assertEquals(o.get(1).getLong(8 * k), Double.doubleToRawLongBits(r[k]), where + " r[" + k + "]");
                }
                if (withFilter) {
                    assertFloats(o.get(0), lpc, 0, order + 1, where + " lpc");
                    filters++;
                }
            }
            assertTrue(filters > 0);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-lpc-wb16k", "enc-lpc-cx0", "enc-lpc-cx1", "enc-lpc-cx2", "enc-lpc-cx3",
                "enc-lpc-cx4", "enc-lpc-cx6", "enc-lpc-cx10", "enc-lpc-lr8k", "enc-lpc-fec", "enc-lpc-f10"})
        @DisplayName("reflection coefficients to a filter")
        void reflection(String recipe) throws Exception {
            var c = calls(recipe, "mlow_reflection_to_lpc enter arg1, mem(arg0,f32,arg1)",
                    "mlow_reflection_to_lpc exit mem(arg2,f32,arg1+1)");
            var a = new float[LpcAnalysis.MAX_ORDER + 1];
            for (var i = 0; i < c.size(); i++) {
                var order = c.in(i).get(0).getInt(0);
                LpcAnalysis.reflectionToLpc(floats(c.in(i).get(1)), 0, order, a, 0);
                assertFloats(c.out(i).getFirst(), a, 0, order + 1, recipe + " call " + i);
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-lpc-wb16k", "enc-lpc-cx0", "enc-lpc-cx1", "enc-lpc-cx2", "enc-lpc-cx3",
                "enc-lpc-cx4", "enc-lpc-cx6", "enc-lpc-cx10", "enc-lpc-lr8k", "enc-lpc-fec", "enc-lpc-f10"})
        @DisplayName("the subframe autocorrelation from the smoothed spectrum")
        void subframe(String recipe) throws Exception {
            var c = calls(recipe, "mlow_lpc_analysis_b enter arg2, arg3, arg4, arg6, mem(arg0,f32,576), "
                    + "mem(arg1,f32,arg2)", "mlow_lpc_analysis_b exit mem(arg0,f32,576), mem(arg5,f32,arg6)");
            var analysis = new LpcAnalysis();
            var out = new float[64];
            for (var i = 0; i < c.size(); i++) {
                var in = c.in(i);
                var length = in.get(0).getInt(0);
                var count = in.get(3).getInt(0);
                var state = floats(in.get(4));
                analysis.subframeAutocorrelation(state, floats(in.get(5)), 0, length, in.get(1).getInt(0),
                        in.get(2).getInt(0) != 0, out, 0, count);
                var where = recipe + " call " + i;
                assertFloats(c.out(i).get(0), state, 0, 576, where + " state");
                assertFloats(c.out(i).get(1), out, 0, count, where + " lags");
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-lpc-wb16k", "enc-lpc-cx0", "enc-lpc-cx1", "enc-lpc-cx2", "enc-lpc-cx3",
                "enc-lpc-cx4", "enc-lpc-cx6", "enc-lpc-cx10", "enc-lpc-lr8k", "enc-lpc-fec", "enc-lpc-f10"})
        @DisplayName("the filter of the emphasized autocorrelation")
        void emphasized(String recipe) throws Exception {
            var c = calls(recipe, "mlow_lpc_bwe enter arg1, arg3, mem(arg0,f32,arg3+1)",
                    "mlow_lpc_bwe exit mem(arg2,f32,arg3)");
            var analysis = new LpcAnalysis();
            var lpc = new float[LpcAnalysis.MAX_ORDER + 1];
            for (var i = 0; i < c.size(); i++) {
                var in = c.in(i);
                var count = in.get(1).getInt(0);
                analysis.emphasizedLpc(floats(in.get(2)), 0, in.get(0).getFloat(0), lpc, 0, count);
                assertFloats(c.out(i).getFirst(), lpc, 0, count, recipe + " call " + i + " count " + count);
            }
        }
    }

    @Nested
    @DisplayName("the analysis filters, the first probed calls of each recipe")
    class Kernels {
        private static final int HISTORY = 32;

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-lpc-wb16k", "enc-lpc-cx0", "enc-lpc-cx1", "enc-lpc-cx2", "enc-lpc-cx3",
                "enc-lpc-cx4", "enc-lpc-cx6", "enc-lpc-cx10", "enc-lpc-lr8k", "enc-lpc-fec", "enc-lpc-f10"})
        @DisplayName("taps built one by one")
        void fir(String recipe) throws Exception {
            var c = calls(recipe, "mlow_fir_filter enter arg1, arg3, mem(arg0+-128,f32,arg1+32), mem(arg2,f32,arg3)",
                    "mlow_fir_filter exit mem(arg4,f32,arg1)");
            var y = new float[512];
            for (var i = 0; i < c.size(); i++) {
                var in = c.in(i);
                var length = in.get(0).getInt(0);
                var taps = in.get(1).getInt(0);
                assertTrue(taps <= HISTORY + 1, recipe + " call " + i + ": " + taps + " taps read past the capture");
                AnalysisFilters.fir(floats(in.get(2)), HISTORY, length, floats(in.get(3)), 0, taps, y, 0);
                assertFloats(c.out(i).getFirst(), y, 0, length, recipe + " call " + i + " taps " + taps);
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-lpc-cx0", "enc-lpc-cx1", "enc-lpc-cx2"})
        @DisplayName("ten taps")
        void fir10(String recipe) throws Exception {
            kernel(recipe, "mlow_fir10", 10);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-lpc-wb16k", "enc-lpc-cx6", "enc-lpc-cx10", "enc-lpc-fec", "enc-lpc-f10"})
        @DisplayName("seventeen taps")
        void fir17(String recipe) throws Exception {
            kernel(recipe, "mlow_fir17", 17);
        }

        private void kernel(String recipe, String role, int taps) throws Exception {
            var c = calls(recipe, role + " enter arg1, mem(arg0+-128,f32,arg1+32), mem(arg2,f32," + taps + ")",
                    role + " exit mem(arg4,f32,arg1)");
            var y = new float[512];
            for (var i = 0; i < c.size(); i++) {
                var in = c.in(i);
                var length = in.get(0).getInt(0);
                var kernel = taps == 10 ? AnalysisFilters.KERNEL_FIR10 : AnalysisFilters.KERNEL_FIR17;
                AnalysisFilters.run(kernel, floats(in.get(1)), HISTORY, length, floats(in.get(2)), 0, taps, y, 0);
                assertFloats(c.out(i).getFirst(), y, 0, length, recipe + " call " + i);
            }
        }
    }

    @Nested
    @DisplayName("the excitation search's set-up, the first probed calls of each recipe")
    class Setup {
        private static final String INIT_ENTER = "mlow_analysis_window_init enter arg1, arg2, arg3, arg4, arg5, "
                + "mem(arg0+776,f32,32), mem(arg0+4144,i32,13)";
        private static final String INIT_EXIT = "mlow_analysis_window_init exit mem(arg0+776,f32,32), "
                + "mem(arg0+4144,i32,13)";

        /**
         * Loads the record's window (+776) and its fields from +4144 to +4196; the analysis filter at +4196 is a
         * function-table index of the build, so it is not captured.
         */
        private static void load(ByteBuffer window, ByteBuffer b, SearchSetup s) {
            for (var i = 0; i < SearchSetup.MAX_ORDER; i++) {
                s.window[i] = window.getFloat(4 * i);
            }
            s.span = b.getInt(0);
            for (var i = 0; i < 4; i++) {
                s.markers[i] = b.getInt(4 + 4 * i);
            }
            s.count = b.getInt(20);
            s.subframeUnits = b.getInt(24);
            s.subframeLength = b.getInt(28);
            s.order = b.getInt(32);
            s.lowBitrate = b.getInt(36);
            s.layoutValue = b.getInt(40);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-lpc-wb16k", "enc-lpc-cx0", "enc-lpc-cx1", "enc-lpc-cx2", "enc-lpc-cx3",
                "enc-lpc-cx4", "enc-lpc-cx6", "enc-lpc-cx10", "enc-lpc-lr8k", "enc-lpc-fec", "enc-lpc-f10"})
        @DisplayName("window, filter and layout fields")
        void init(String recipe) throws Exception {
            var c = calls(recipe, INIT_ENTER, INIT_EXIT);
            var s = new SearchSetup();
            var copy = new SearchSetup();
            var expected = new SearchSetup();
            for (var i = 0; i < c.size(); i++) {
                var in = c.in(i);
                load(in.get(5), in.get(6), s);
                var changed = s.order != in.get(2).getInt(0);
                copy.reset();
                copy.copyFrom(s);
                s.init(in.get(0).getInt(0), in.get(1).getInt(0), in.get(2).getInt(0), in.get(3).getInt(0),
                        in.get(4).getInt(0));
                if (changed) {
                    // The module stores a function-table index of its build; the choice follows the order.
                    assertEquals(s.order == 10 ? AnalysisFilters.KERNEL_FIR10 : AnalysisFilters.KERNEL_FIR, s.kernel);
                }
                copy.init(in.get(0).getInt(0), in.get(1).getInt(0), in.get(2).getInt(0), in.get(3).getInt(0),
                        in.get(4).getInt(0));
                assertEquals(s.kernel, copy.kernel);
                load(c.out(i).get(0), c.out(i).get(1), expected);
                assertSame(expected, s, recipe + " call " + i);
                assertSame(expected, copy, recipe + " call " + i + " (copy)");
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-lpc-wb16k", "enc-lpc-cx1", "enc-lpc-f10"})
        @DisplayName("a new encoder's set-up is the reset state")
        void initial(String recipe) throws Exception {
            var c = calls(recipe, INIT_ENTER, INIT_EXIT);
            var expected = new SearchSetup();
            load(c.in(0).get(5), c.in(0).get(6), expected);
            var s = new SearchSetup();
            s.init(80, 4, 16, 1, 1);
            s.reset();
            assertSame(expected, s, recipe + " first call");
        }

        private static void assertSame(SearchSetup expected, SearchSetup s, String where) {
            for (var k = 0; k < SearchSetup.MAX_ORDER; k++) {
                assertEquals(Float.floatToRawIntBits(expected.window[k]), Float.floatToRawIntBits(s.window[k]),
                        where + " window " + k);
            }
            assertEquals(expected.span, s.span, where);
            for (var k = 0; k < 4; k++) {
                assertEquals(expected.markers[k], s.markers[k], where);
            }
            assertEquals(expected.count, s.count, where);
            assertEquals(expected.subframeUnits, s.subframeUnits, where);
            assertEquals(expected.subframeLength, s.subframeLength, where);
            assertEquals(expected.order, s.order, where);
            assertEquals(expected.lowBitrate, s.lowBitrate, where);
            assertEquals(expected.layoutValue, s.layoutValue, where);
        }
    }
}
