package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.fixtures.FixtureStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Decoder kernels, bit for bit against the module's calls")
class FiltersTest {
    private static final String RECIPE = "wb16k-speech-dtx";

    @Test
    @DisplayName("noise generator: values and state")
    void noise() throws Exception {
        var stream = FixtureStream.load(RECIPE);
        var enter = stream.probes("mlow_noise_lcg enter arg1, mem(arg2,i32,1)");
        var exit = stream.probes("mlow_noise_lcg exit mem(arg0,f32,arg1), mem(arg2,i32,1)");
        assertFalse(enter.isEmpty());
        for (var i = 0; i < enter.size(); i++) {
            var length = enter.get(i).captures().get(0).getInt(0);
            var seed = new int[] {enter.get(i).captures().get(1).getInt(0)};
            var out = new float[length];
            Filters.noise(out, 0, length, seed);
            var values = exit.get(i).captures().get(0);
            for (var n = 0; n < length; n++) {
                assertEquals(Float.floatToRawIntBits(values.getFloat(4 * n)), Float.floatToRawIntBits(out[n]),
                        "call " + i + " value " + n);
            }
            assertEquals(exit.get(i).captures().get(1).getInt(0), seed[0], "call " + i + " state");
        }
    }

    @Test
    @DisplayName("order-16 synthesis: every call that continues the previous one")
    void synthesis() throws Exception {
        var stream = FixtureStream.load(RECIPE);
        var enter = stream.probes("mlow_lpc_synthesis16 enter arg1, mem(arg0,f32,arg1), mem(arg2,f32,17)");
        var exit = stream.probes("mlow_lpc_synthesis16 exit mem(arg3,f32,arg1)");
        assertFalse(enter.isEmpty());
        var checked = 0;
        float[] previous = null;
        for (var i = 0; i < enter.size(); i++) {
            var e = enter.get(i);
            var length = e.captures().get(0).getInt(0);
            var x = new float[length];
            e.captures().get(1).asFloatBuffer().get(x);
            var a = new float[17];
            e.captures().get(2).asFloatBuffer().get(a);
            var want = new float[length];
            exit.get(i).captures().get(0).asFloatBuffer().get(want);
            if (previous != null && i > 0 && e.section().startsWith("decode") && enter.get(i - 1).packet() == e.packet()
                    && enter.get(i - 1).section().equals(e.section())) {
                var y = new float[16 + length];
                System.arraycopy(previous, previous.length - 16, y, 0, 16);
                Filters.synthesis16(x, 0, length, a, 0, y, 16);
                for (var n = 0; n < length; n++) {
                    assertEquals(Float.floatToRawIntBits(want[n]), Float.floatToRawIntBits(y[16 + n]),
                            "call " + i + " sample " + n);
                }
                checked++;
            }
            previous = want;
        }
        var decodeCalls = enter.stream().filter(e -> e.section().startsWith("decode")).count();
        assertTrue(checked > decodeCalls / 2, "checked " + checked + " of " + decodeCalls);
    }

    @Test
    @DisplayName("first-order FIR and IIR filters: outputs and memory of every call")
    void firstOrder() throws Exception {
        var stream = FixtureStream.load("stages-wb16k");
        for (var iir : new boolean[] {false, true}) {
            var name = iir ? "mlow_iir1" : "mlow_fir1";
            var enter = stream.probes(name + " enter arg1, mem(arg0,f32,arg1), mem(arg2,f32,2), mem(arg3,f32,1)");
            var exit = stream.probes(name + " exit mem(arg4,f32,arg1), mem(arg3,f32,1)");
            assertFalse(enter.isEmpty(), name);
            assertEquals(enter.size(), exit.size());
            for (var i = 0; i < enter.size(); i++) {
                var e = enter.get(i);
                var length = e.captures().get(0).getInt(0);
                var x = new float[length];
                e.captures().get(1).asFloatBuffer().get(x);
                var c0 = e.captures().get(2).getFloat(0);
                var c1 = e.captures().get(2).getFloat(4);
                var memory = new float[] {e.captures().get(3).getFloat(0)};
                var y = new float[length];
                if (iir) {
                    Filters.iir1(x, 0, length, c1, memory, 0, y, 0);
                } else {
                    Filters.fir1(x, 0, length, c0, c1, memory, 0, y, 0);
                }
                var want = exit.get(i).captures().get(0);
                for (var n = 0; n < length; n++) {
                    assertEquals(Float.floatToRawIntBits(want.getFloat(4 * n)), Float.floatToRawIntBits(y[n]),
                            name + " call " + i + " sample " + n);
                }
                assertEquals(Float.floatToRawIntBits(exit.get(i).captures().get(1).getFloat(0)),
                        Float.floatToRawIntBits(memory[0]), name + " call " + i + " memory");
            }
        }
    }

    @Test
    @DisplayName("conversion to 16-bit samples: every call")
    void toShortsModule() throws Exception {
        var stream = FixtureStream.load("stages-wb16k");
        var enter = stream.probes("mlow_float_to_s16_32767 enter arg2, mem(arg0,f32,arg2)");
        var exit = stream.probes("mlow_float_to_s16_32767 exit mem(arg1,i16,arg2)");
        assertFalse(enter.isEmpty());
        for (var i = 0; i < enter.size(); i++) {
            var length = enter.get(i).captures().get(0).getInt(0);
            var x = new float[length];
            enter.get(i).captures().get(1).asFloatBuffer().get(x);
            var out = new short[length];
            Filters.toShorts(x, 0, out, 0, length);
            var want = exit.get(i).captures().get(0);
            for (var n = 0; n < length; n++) {
                assertEquals(want.getShort(2 * n), out[n], "call " + i + " sample " + n);
            }
        }
    }

    @Test
    @DisplayName("conversion to 16-bit samples")
    void toShorts() throws Exception {
        var stream = FixtureStream.load(RECIPE);
        var exit = stream.probes("mlow_float_to_s16_32767 exit mem(arg1,i16,arg2)");
        assertFalse(exit.isEmpty());
        // The conversion's input is not recorded; check the defining properties on its outputs and on edge values.
        var out = new short[6];
        Filters.toShorts(new float[] {1.0f, -1.0f, 2.0f, 0.5f, -0.99999f, Float.NaN}, 0, out, 0, 6);
        assertEquals(32767, out[0]);
        assertEquals(-32767, out[1]);
        assertEquals(32767, out[2]);
        assertEquals(16383, out[3]);
        assertEquals(-32766, out[4]);
        for (var p : exit) {
            var s = p.captures().getFirst();
            while (s.hasRemaining()) {
                var v = s.getShort();
                assertTrue(v >= -32767, "sample " + v);
            }
        }
    }
}
