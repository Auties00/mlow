package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.fixtures.FixtureStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@DisplayName("the noise excitation of each subframe, bit for bit")
class ExcitationTest {
    static final String ENTER = "mlow_excitation_subframe enter arg2, arg3, arg4, arg5, arg6, arg8, mem(arg0,u8,56), "
            + "mem(arg1,f32,arg2), mem(arg7,f32,16)";
    static final String EXIT = "mlow_excitation_subframe exit mem(arg0,u8,56), mem(arg1,f32,arg2), mem(arg9,f32,arg2)";

    /** Loads the module's 56-byte state record. */
    static void load(ByteBuffer b, Excitation e) {
        for (var i = 0; i < 11; i++) {
            e.f[i] = b.getFloat(4 * i);
        }
        e.previousVoiced = b.getInt(44);
        e.count = b.getInt(48);
        e.seed[0] = b.getInt(52);
    }

    static void assertState(ByteBuffer b, Excitation e, String where) {
        for (var i = 0; i < 11; i++) {
            assertEquals(b.getInt(4 * i), Float.floatToRawIntBits(e.f[i]), where + " state float " + i);
        }
        assertEquals(b.getInt(44), e.previousVoiced, where + " voiced");
        assertEquals(b.getInt(48), e.count, where + " count");
        assertEquals(b.getInt(52), e.seed[0], where + " seed");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"stages-exc-wb16k", "stages-exc-lr8k"})
    @DisplayName("every call the module made, from its state and inputs")
    void calls(String recipe) throws Exception {
        var stream = FixtureStream.load(recipe);
        var enter = stream.probes(ENTER);
        var exit = stream.probes(EXIT);
        assertFalse(enter.isEmpty());
        assertEquals(enter.size(), exit.size());
        var e = new Excitation();
        var lsf = new float[16];
        var out = new float[160];
        var voicedCalls = 0;
        for (var c = 0; c < enter.size(); c++) {
            var in = enter.get(c).captures();
            var length = in.get(0).getInt(0);
            var voiced = in.get(1).getInt(0) == 1;
            var pulses = in.get(2).getInt(0);
            var gain = in.get(3).getFloat(0);
            var gainIndex = in.get(4).getInt(0);
            var voicing = in.get(5).getFloat(0);
            load(in.get(6), e);
            var x = new float[length];
            in.get(7).asFloatBuffer().get(x);
            in.get(8).asFloatBuffer().get(lsf);
            e.subframe(x, 0, length, voiced, pulses, gain, gainIndex, lsf, 0, voicing, out);
            var where = "call " + c + (voiced ? " voiced" : " unvoiced") + " pulses " + pulses;
            var o = exit.get(c).captures();
            assertState(o.get(0), e, where);
            for (var i = 0; i < length; i++) {
                assertEquals(o.get(2).getInt(4 * i), Float.floatToRawIntBits(out[i]),
                        where + " out[" + i + "]: " + o.get(2).getFloat(4 * i) + " vs " + out[i]);
            }
            for (var i = 0; i < length; i++) {
                assertEquals(o.get(1).getInt(4 * i), Float.floatToRawIntBits(x[i]), where + " input kept [" + i + "]");
            }
            if (voiced) {
                voicedCalls++;
            }
        }
        assertFalse(voicedCalls == 0 || voicedCalls == enter.size(), "both kinds of subframe are covered");
    }
}
