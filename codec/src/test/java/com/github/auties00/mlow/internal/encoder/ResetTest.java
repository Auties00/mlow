package com.github.auties00.mlow.internal.encoder;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("the encoder states' reset, equal to the state a new instance starts in")
class ResetTest {
    static void assertFloat(float expected, float actual, String where) {
        assertEquals(Float.floatToRawIntBits(expected), Float.floatToRawIntBits(actual), where);
    }

    @Nested
    @DisplayName("ParameterEncoder")
    class Parameters {
        static void assertInitial(ParameterEncoder e) {
            assertEquals(-1, e.ltp, "ltp");
            assertEquals(-1, e.gain, "gain");
            assertEquals(-1, e.coarseLag, "coarse lag");
            assertEquals(-1, e.lag, "lag");
            assertEquals(0, e.unused, "unused");
            assertEquals(0, e.highband, "high band");
        }

        @Test
        @DisplayName("a new instance and a reset one hold the module's initial state")
        void reset() {
            var e = new ParameterEncoder();
            assertInitial(e);
            e.ltp = 3;
            e.gain = 7;
            e.coarseLag = 5;
            e.lag = 400;
            e.unused = -1;
            e.highband = 2;
            e.reset();
            assertInitial(e);
        }
    }

    @Nested
    @DisplayName("PitchAnalysis")
    class Pitch {
        static void assertInitial(PitchAnalysis p) {
            assertFloat(0.0f, p.previousLagValue, "previous lag value");
            assertFloat(0.0f, p.previousCorrelation, "previous correlation");
            assertEquals(-1, p.previousCoarse, "previous coarse lag");
            assertEquals(-1, p.previousLag, "previous lag");
            assertEquals(0, p.offset, "offset");
            assertEquals(8, p.candidates, "kept models");
            assertEquals(0, p.lowBitrate, "low bitrate");
            assertEquals(0, p.fast, "fast");
            assertFloat(0.0f, p.harmonic, "harmonic");
            assertFloat(0.0f, p.lagValue, "lag value");
            assertFloat(0.0f, p.correlation, "correlation");
            assertEquals(0, p.contours, "contours");
        }

        @Test
        @DisplayName("a new instance and a reset one hold the module's initial state")
        void reset() {
            var p = new PitchAnalysis();
            assertInitial(p);
            p.previousLagValue = 80.5f;
            p.previousCorrelation = 0.7f;
            p.previousCoarse = 4;
            p.previousLag = 300;
            p.offset = 12;
            p.configure(1, true);
            p.harmonic = 0.3f;
            p.lagValue = 64.0f;
            p.correlation = 0.9f;
            p.contours = 5;
            p.reset();
            assertInitial(p);
        }
    }

    @Nested
    @DisplayName("RateFeedback")
    class Rate {
        static void assertInitial(RateFeedback r) {
            assertFloat(0.0f, r.deviation[0], "deviation 0");
            assertFloat(0.0f, r.deviation[1], "deviation 1");
            assertFloat(1.0f, r.factor[0], "factor 0");
            assertFloat(1.0f, r.factor[1], "factor 1");
        }

        @Test
        @DisplayName("a new instance and a reset one hold the module's initial state")
        void reset() {
            var r = new RateFeedback();
            assertInitial(r);
            r.deviation[0] = 0.1f;
            r.deviation[1] = -0.2f;
            r.factor[0] = 0.5f;
            r.factor[1] = 0.0f;
            r.reset();
            assertInitial(r);
        }
    }
}
