package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.fixtures.FixtureStream;
import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;

import static com.github.auties00.mlow.internal.encoder.Captures.assertFloats;
import static com.github.auties00.mlow.internal.encoder.Captures.calls;
import static com.github.auties00.mlow.internal.encoder.Captures.floats;
import static com.github.auties00.mlow.internal.encoder.Captures.ints;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("the encoder's LSF quantization, bit for bit")
class LsfQuantizerTest {
    private static final String QUANTIZE_ENTER = "mlow_lsf_quantize enter arg2, arg4, arg5, arg6, mem(arg3,f32,17)";
    private static final String FRAME_ENTER = "mlow_encode_subframes enter arg8, arg9, arg10, mem(arg0+24800,f32,16)";
    private static final String WEIGHTS_ENTER = "mlow_lsf_weights_encoder enter mem(arg0,f32,256), mem(arg1,f32,16)";
    private static final String WEIGHTS_EXIT = "mlow_lsf_weights_encoder exit mem(arg2,f32,256), mem(arg3,f32,256)";
    private static final String QUANTIZE_EXIT = "mlow_lsf_quantize exit mem(arg8,f32,16), mem(arg9,u8,17), "
            + "mem(arg10,f32,1), mem(arg11,f32,1), mem(arg12,f32,16)";

    @Nested
    @DisplayName("the first probed calls of each recipe (up to its probe limit)")
    class Calls {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-lpc-wb16k", "enc-lpc-cx0", "enc-lpc-cx1", "enc-lpc-cx2", "enc-lpc-cx3",
                "enc-lpc-cx4", "enc-lpc-cx6", "enc-lpc-cx10", "enc-lpc-lr8k", "enc-lpc-fec", "enc-lpc-f10"})
        @DisplayName("SILK's A2NLSF")
        void a2nlsf(String recipe) throws Exception {
            var c = calls(recipe, "silk_a2nlsf enter arg2, mem(arg1,i32,arg2)",
                    "silk_a2nlsf exit mem(arg0,i16,arg2), mem(arg1,i32,arg2)");
            var a2nlsf = new A2Nlsf();
            var nlsf = new short[16];
            for (var i = 0; i < c.size(); i++) {
                var order = c.in(i).get(0).getInt(0);
                var a = ints(c.in(i).get(1));
                a2nlsf.convert(nlsf, a, order);
                var where = recipe + " call " + i;
                for (var k = 0; k < order; k++) {
                    assertEquals(c.out(i).get(0).getShort(2 * k), nlsf[k], where + " nlsf " + k);
                    assertEquals(c.out(i).get(1).getInt(4 * k), a[k], where + " a " + k);
                }
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-lpc-wb16k", "enc-lpc-lr8k", "enc-lpc-fec"})
        @DisplayName("the prediction record from the previous frame's frequencies")
        void predict(String recipe) throws Exception {
            // Each predicted frame's record: its prediction is 7695's entry, its weighted matrices 7695's exit.
            var stream = FixtureStream.load(recipe);
            var frames = stream.probes(FRAME_ENTER);
            var quantize = stream.probes(QUANTIZE_ENTER);
            var weightsIn = stream.probes(WEIGHTS_ENTER);
            var weightsOut = stream.probes(WEIGHTS_EXIT);
            assertFalse(frames.isEmpty());
            assertEquals(frames.size(), quantize.size(), "one quantization per frame");
            assertEquals(weightsIn.size(), weightsOut.size());
            var q = new LsfQuantizer();
            var record = new float[LsfQuantizer.PREDICTION_SIZE];
            var prediction = new float[16];
            var predicted = 0;
            for (var i = 0; i < frames.size() && predicted < weightsIn.size(); i++) {
                var f = frames.get(i).captures();
                var where = recipe + " frame " + i;
                assertEquals(0, f.get(2).getInt(0), where + ": record slot 0");
                if (f.get(1).getInt(0) == 0) {
                    continue;
                }
                var in = quantize.get(i).captures();
                q.predict(in.get(2).getInt(0), in.get(3).getInt(0) != 0, floats(f.get(3)), record);
                for (var k = 0; k < 16; k++) {
                    prediction[k] = record[k] + record[k];
                }
                assertFloats(weightsIn.get(predicted).captures().get(1), prediction, 0, 16, where + " prediction");
                var o = weightsOut.get(predicted).captures();
                assertFloats(o.get(0), record, 32, 256, where + " a");
                assertFloats(o.get(1), record, 288, 256, where + " b");
                predicted++;
            }
            assertTrue(predicted > 0);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-lpc-wb16k", "enc-lpc-cx1", "enc-lpc-cx3", "enc-lpc-cx4", "enc-lpc-cx6",
                "enc-lpc-lr8k", "enc-lpc-fec"})
        @DisplayName("the weighted matrices of a prediction")
        void weights(String recipe) throws Exception {
            var c = calls(recipe, WEIGHTS_ENTER, WEIGHTS_EXIT);
            var q = new LsfQuantizer();
            var a = new float[256];
            var b = new float[256];
            for (var i = 0; i < c.size(); i++) {
                var matrix = find(c.in(i).getFirst());
                q.weights(matrix, floats(c.in(i).get(1)), a, 0, b, 0);
                assertFloats(c.out(i).get(0), a, 0, 256, recipe + " call " + i + " a");
                assertFloats(c.out(i).get(1), b, 0, 256, recipe + " call " + i + " b");
            }
        }

        /** Finds the arena address of a captured second-stage matrix among the types and layouts. */
        private static int find(ByteBuffer m) {
            for (var type = 0; type < 2; type++) {
                for (var low = 0; low < 2; low++) {
                    var at = TableRoles.LSF + type * 38020 + low * 1024 + 2116;
                    var same = true;
                    for (var i = 0; i < 256 && same; i++) {
                        same = Tables.i32(at + 4 * i) == m.getInt(4 * i);
                    }
                    if (same) {
                        return at;
                    }
                }
            }
            throw new AssertionError("matrix not found in the tables");
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-lpc-wb16k", "enc-lpc-cx0", "enc-lpc-cx1", "enc-lpc-cx2", "enc-lpc-cx3",
                "enc-lpc-cx4", "enc-lpc-cx6", "enc-lpc-cx10", "enc-lpc-lr8k", "enc-lpc-fec", "enc-lpc-f10",
                "enc-hb-swb48k", "enc-hb-f10", "enc-hb-lr8k"})
        @DisplayName("the quantization, with the prediction record built from the previous frame")
        void quantize(String recipe) throws Exception {
            var stream = FixtureStream.load(recipe);
            var frames = stream.probes(FRAME_ENTER);
            var c = calls(recipe, QUANTIZE_ENTER, QUANTIZE_EXIT);
            assertEquals(frames.size(), c.size(), "one quantization per frame");
            var q = new LsfQuantizer();
            var lsf = new float[16];
            var indices = new byte[17];
            var weights = new float[16];
            var result = new float[2];
            var record = new float[LsfQuantizer.PREDICTION_SIZE];
            var predicted = 0;
            for (var i = 0; i < c.size(); i++) {
                var in = c.in(i);
                var type = in.get(2).getInt(0);
                var low = in.get(3).getInt(0) != 0;
                var where = recipe + " call " + i;
                float[] p = null;
                var frame = frames.get(i).captures();
                if (frame.get(1).getInt(0) != 0) {
                    q.predict(type, low, floats(frame.get(3)), record);
                    p = record;
                    predicted++;
                }
                java.util.Arrays.fill(result, Float.NaN);
                q.quantize(type, low, in.get(0).getInt(0), floats(in.get(4)), 0, in.get(1).getFloat(0), p, lsf,
                        indices, weights, result);
                var o = c.out(i);
                assertFloats(o.get(4), weights, 0, 16, where + " weights");
                assertFloats(o.get(3), result, 1, 1, where + " cost");
                assertTrue(result[1] < Float.MAX_VALUE, where + " a candidate was chosen");
                assertFloats(o.get(2), result, 0, 1, where + " rate");
                for (var k = 0; k < 17; k++) {
                    assertEquals(o.get(1).get(k), indices[k], where + " index " + k);
                }
                assertFloats(o.get(0), lsf, 0, 16, where + " lsf");
            }
            if (recipe.startsWith("enc-lpc") && !recipe.equals("enc-lpc-f10")) {
                assertTrue(predicted > 0, "the predictive candidate is covered");
            }
        }

    }
}
