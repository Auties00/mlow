package com.github.auties00.mlow.internal.math;

import com.github.auties00.mlow.fixtures.FixtureStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.function.DoubleUnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@DisplayName("musl's double-precision logarithms as the module links them, bit for bit")
class MuslLogTest {
    private static void calls(String role, DoubleUnaryOperator f) throws Exception {
        var stream = FixtureStream.load("stages-enc-analysis");
        var enter = stream.probes(role + " enter arg0");
        var exit = stream.probes(role + " exit ret");
        assertFalse(enter.isEmpty(), role);
        assertEquals(enter.size(), exit.size());
        for (var i = 0; i < enter.size(); i++) {
            var x = enter.get(i).captures().getFirst().getDouble(0);
            var want = exit.get(i).captures().getFirst().getDouble(0);
            var got = f.applyAsDouble(x);
            assertEquals(Double.doubleToRawLongBits(want), Double.doubleToRawLongBits(got),
                    role + "(" + Double.toHexString(x) + ") call " + i + ": " + want + " vs " + got);
        }
    }

    @Nested
    @DisplayName("every call of the encoder's tonality analysis")
    class Calls {
        @Test
        @DisplayName("log")
        void log() throws Exception {
            calls("log", MuslLog::log);
        }

        @Test
        @DisplayName("log10")
        void log10() throws Exception {
            calls("log10", MuslLog::log10);
        }
    }

    @Nested
    @DisplayName("special values")
    class Special {
        @Test
        @DisplayName("zeros, negatives, one, infinity and NaN")
        void special() {
            for (DoubleUnaryOperator f : new DoubleUnaryOperator[]{MuslLog::log, MuslLog::log10}) {
                assertEquals(Double.NEGATIVE_INFINITY, f.applyAsDouble(0.0));
                assertEquals(Double.NEGATIVE_INFINITY, f.applyAsDouble(-0.0));
                assertEquals(0.0, f.applyAsDouble(1.0));
                assertEquals(Double.POSITIVE_INFINITY, f.applyAsDouble(Double.POSITIVE_INFINITY));
                assertEquals(Double.NaN, f.applyAsDouble(-1.0));
                assertEquals(Double.NaN, f.applyAsDouble(Double.NaN));
            }
        }
    }
}
