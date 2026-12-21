package com.github.auties00.mlow.internal.math;

import com.github.auties00.mlow.fixtures.FixtureStream;
import com.github.auties00.mlow.internal.tables.Tables;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.function.BinaryOperator;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@DisplayName("musl's libm as the module links it, bit for bit")
class MuslTest {
    private static void unary(String recipe, String role, UnaryOperator<Float> f) throws Exception {
        var stream = FixtureStream.load(recipe);
        var enter = stream.probes(role + " enter arg0");
        var exit = stream.probes(role + " exit ret");
        assertFalse(enter.isEmpty(), role);
        assertEquals(enter.size(), exit.size());
        for (var i = 0; i < enter.size(); i++) {
            var x = enter.get(i).captures().getFirst().getFloat(0);
            var want = exit.get(i).captures().getFirst().getFloat(0);
            var got = f.apply(x);
            assertEquals(Float.floatToRawIntBits(want), Float.floatToRawIntBits(got),
                    role + "(" + Float.toHexString(x) + ") call " + i + ": " + want + " vs " + got);
        }
    }

    private static void binary(String recipe, String role, BinaryOperator<Float> f) throws Exception {
        var stream = FixtureStream.load(recipe);
        var enter = stream.probes(role + " enter arg0, arg1");
        var exit = stream.probes(role + " exit ret");
        assertFalse(enter.isEmpty(), role);
        assertEquals(enter.size(), exit.size());
        for (var i = 0; i < enter.size(); i++) {
            var x = enter.get(i).captures().get(0).getFloat(0);
            var y = enter.get(i).captures().get(1).getFloat(0);
            var want = exit.get(i).captures().getFirst().getFloat(0);
            var got = f.apply(x, y);
            assertEquals(Float.floatToRawIntBits(want), Float.floatToRawIntBits(got),
                    role + "(" + Float.toHexString(x) + ", " + Float.toHexString(y) + ") call " + i);
        }
    }

    @Nested
    @DisplayName("every call of the decoder")
    class Calls {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"stages-exc-wb16k", "stages-exc-lr8k"})
        @DisplayName("expf")
        void expf(String recipe) throws Exception {
            unary(recipe, "expf", Musl::expf);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"stages-exc-wb16k", "stages-exc-lr8k"})
        @DisplayName("logf")
        void logf(String recipe) throws Exception {
            unary(recipe, "logf", Musl::logf);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"stages-exc-wb16k", "stages-exc-lr8k"})
        @DisplayName("log2f")
        void log2f(String recipe) throws Exception {
            unary(recipe, "log2f", Musl::log2f);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"stages-exc-wb16k", "stages-exc-lr8k"})
        @DisplayName("powf")
        void powf(String recipe) throws Exception {
            binary(recipe, "powf", Musl::powf);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"stages-exc-wb16k", "stages-exc-lr8k"})
        @DisplayName("log10f")
        void log10f(String recipe) throws Exception {
            unary(recipe, "mlow_log10f_approx", Musl::log10f);
        }
    }

    @Nested
    @DisplayName("every call of the encoder")
    class EncoderCalls {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-lpc-wb16k", "enc-lpc-cx1", "enc-lpc-lr8k"})
        @DisplayName("sinf")
        void sinf(String recipe) throws Exception {
            unary(recipe, "sinf", Musl::sinf);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"enc-lpc-wb16k", "enc-lpc-cx1", "enc-lpc-lr8k"})
        @DisplayName("cosf")
        void cosf(String recipe) throws Exception {
            unary(recipe, "cosf", Musl::cosf);
        }
    }

    @Test
    @DisplayName("the data tables equal the module's static data")
    void tables() throws Exception {
        // The module's copies: expf/exp2f table at 1094288, logf at 1094616, log2f at 1152800, powf's log2 at 1422912.
        var exp2f = Tables.rodata(1094288);
        var musl = Musl.class.getDeclaredField("EXP2F_TABLE");
        musl.setAccessible(true);
        var table = (long[]) musl.get(null);
        for (var i = 0; i < 32; i++) {
            assertEquals(table[i], Double.doubleToRawLongBits(Tables.f64(exp2f + 8 * i)), "exp2f " + i);
        }
        var invc = (double[]) field("LOG_INVC");
        var logc = (double[]) field("LOGF_LOGC");
        var log2c = (double[]) field("LOG2F_LOGC");
        for (var i = 0; i < 16; i++) {
            assertEquals(invc[i], Tables.f64(Tables.rodata(1094616) + 16 * i), "logf invc " + i);
            assertEquals(logc[i], Tables.f64(Tables.rodata(1094624) + 16 * i), "logf logc " + i);
            assertEquals(invc[i], Tables.f64(Tables.rodata(1152800) + 16 * i), "log2f invc " + i);
            assertEquals(log2c[i], Tables.f64(Tables.rodata(1152808) + 16 * i), "log2f logc " + i);
            assertEquals(invc[i], Tables.f64(Tables.rodata(1422912) + 16 * i), "powf invc " + i);
            assertEquals(log2c[i], Tables.f64(Tables.rodata(1422920) + 16 * i), "powf logc " + i);
        }
    }

    private static Object field(String name) throws ReflectiveOperationException {
        var f = Musl.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(null);
    }

    @Test
    @DisplayName("special values")
    void special() {
        assertEquals(Float.NEGATIVE_INFINITY, Musl.logf(0.0f));
        assertEquals(0.0f, Musl.logf(1.0f));
        assertEquals(Float.POSITIVE_INFINITY, Musl.expf(100.0f));
        assertEquals(0.0f, Musl.expf(-200.0f));
        assertEquals(1.0f, Musl.powf(0.0f, 0.0f));
        assertEquals(-8.0f, Musl.powf(-2.0f, 3.0f));
        assertEquals(Float.NEGATIVE_INFINITY, Musl.log10f(0.0f));
        assertEquals(2.0f, Musl.log10f(100.0f));
    }
}
