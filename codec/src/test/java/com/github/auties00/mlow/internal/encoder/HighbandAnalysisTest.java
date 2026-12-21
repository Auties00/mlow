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

@DisplayName("the encoder's high band, bit for bit")
class HighbandAnalysisTest {
    static final String EXIT = "mlow_encode_highband exit mem(arg0,u8,1796), mem(arg1,i32,2), mem(arg2,u8,36)";

    /**
     * The entry probe of a recipe: the bands are captured for the recipe's block count only (two blocks in 10 ms
     * frames), since the memory past them differs between builds.
     */
    static String enter(String recipe) {
        var blocks = recipe.equals("enc-hb-f10") ? 2 : 4;
        return "mlow_encode_highband enter arg3, arg4, arg5, arg8, arg9, arg10, mem(arg0,u8,1796), mem(arg2,u8,36), "
                + "mem(arg6+-64,f32," + (80 * blocks + 16) + "), mem(arg7,f32," + 80 * blocks + ")";
    }

    @Nested
    @DisplayName("the first probed calls of each recipe (up to its probe limit)")
    class Calls {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-hb-swb48k", "enc-hb-f10", "enc-hb-lr8k"})
        @DisplayName("the band split")
        void split(String recipe) throws Exception {
            var c = calls(recipe, "mlow_highband_split enter arg1, mem(arg0,f32,arg1), mem(arg4,f32,8)",
                    "mlow_highband_split exit mem(arg2,f32,arg1), mem(arg3,f32,arg1), mem(arg4,f32,8)");
            var h = new HighbandAnalysis();
            var low = new float[320];
            var high = new float[320];
            for (var i = 0; i < c.size(); i++) {
                var in = c.in(i);
                var length = in.get(0).getInt(0);
                var memory = floats(in.get(2));
                h.split(floats(in.get(1)), 0, length, low, 0, high, 0, memory);
                var where = recipe + " call " + i;
                assertFloats(c.out(i).get(0), low, 0, length / 2, where + " low");
                assertFloats(c.out(i).get(1), high, 0, length / 2, where + " high");
                assertFloats(c.out(i).get(2), memory, 0, 8, where + " memory");
            }
        }

        static void load(ByteBuffer b, HighbandAnalysis h) {
            for (var i = 0; i < HighbandAnalysis.SIGNAL; i++) {
                h.signal[i] = b.getFloat(4 * i);
            }
            h.context = b.getInt(1792);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-hb-swb48k", "enc-hb-f10", "enc-hb-lr8k"})
        @DisplayName("the indices, the signal state and the redundancy store")
        void encode(String recipe) throws Exception {
            var c = calls(recipe, enter(recipe), EXIT);
            var h = new HighbandAnalysis();
            var indices = new int[2];
            var modes = new int[3];
            for (var i = 0; i < c.size(); i++) {
                var in = c.in(i);
                var type = in.get(0).getInt(0);
                var predicted = in.get(1).getInt(0) != 0;
                var lowBitrate = in.get(2).getInt(0) != 0;
                var blocks = in.get(3).getInt(0);
                var bitrate = in.get(4).getInt(0);
                var mode = in.get(5).getInt(0);
                load(in.get(6), h);
                var store = floats(in.get(7));
                h.encode(indices, store, 0, type, predicted, lowBitrate, floats(in.get(8)), 16, floats(in.get(9)), 0,
                        blocks, bitrate, mode);
                var where = recipe + " call " + i + " mode " + mode;
                var o = c.out(i);
                assertFloats(o.get(0), h.signal, 0, HighbandAnalysis.SIGNAL, where + " signal");
                assertEquals(o.get(0).getInt(1792), h.context, where + " context");
                assertEquals(o.get(1).getInt(0), indices[0], where + " level index");
                assertEquals(o.get(1).getInt(4), indices[1], where + " envelope index");
                assertFloats(o.get(2), store, 0, HighbandAnalysis.STORE, where + " store");
                modes[Math.min(mode, 2)]++;
            }
            assertTrue(modes[1] > 0, "the plain mode is covered");
        }
    }

    @Nested
    @DisplayName("the state's checkpoints")
    class State {

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-hb-swb48k", "enc-hb-f10", "enc-hb-lr8k"})
        @DisplayName("a new encoder's state is the reset state")
        void initial(String recipe) throws Exception {
            var first = calls(recipe, enter(recipe), EXIT).in(0).get(6);
            var h = new HighbandAnalysis();
            h.signal[3] = 1.0f;
            h.context = 5;
            h.reset();
            for (var i = 0; i < HighbandAnalysis.SIGNAL; i++) {
                assertEquals(first.getInt(4 * i), Float.floatToRawIntBits(h.signal[i]), "signal " + i);
            }
            assertEquals(first.getInt(1792), h.context);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-hb-lr8k"})
        @DisplayName("a copy continues exactly as the original")
        void copy(String recipe) throws Exception {
            var c = calls(recipe, enter(recipe), EXIT);
            var original = new HighbandAnalysis();
            var copy = new HighbandAnalysis();
            var a = new int[2];
            var b = new int[2];
            for (var i = 0; i < c.size(); i++) {
                var in = c.in(i);
                if (i == 0) {
                    Calls.load(in.get(6), original);
                }
                copy.reset();
                copy.copyFrom(original);
                var storeA = floats(in.get(7));
                var storeB = floats(in.get(7));
                var low = floats(in.get(8));
                var high = floats(in.get(9));
                original.encode(a, storeA, 0, in.get(0).getInt(0), in.get(1).getInt(0) != 0, in.get(2).getInt(0) != 0,
                        low, 16, high, 0, in.get(3).getInt(0), in.get(4).getInt(0), in.get(5).getInt(0));
                copy.encode(b, storeB, 0, in.get(0).getInt(0), in.get(1).getInt(0) != 0, in.get(2).getInt(0) != 0,
                        low, 16, high, 0, in.get(3).getInt(0), in.get(4).getInt(0), in.get(5).getInt(0));
                var where = recipe + " call " + i;
                assertEquals(c.out(i).get(1).getInt(0), a[0], where);
                assertEquals(c.out(i).get(1).getInt(4), a[1], where);
                assertEquals(a[0], b[0], where);
                assertEquals(a[1], b[1], where);
                assertFloats(c.out(i).get(0), original.signal, 0, HighbandAnalysis.SIGNAL, where + " signal");
                assertFloats(c.out(i).get(0), copy.signal, 0, HighbandAnalysis.SIGNAL, where + " copied signal");
                // The context is the frame encoder's to update: take the module's next value.
                if (i + 1 < c.size()) {
                    original.context = c.in(i + 1).get(6).getInt(1792);
                }
            }
        }
    }
}
