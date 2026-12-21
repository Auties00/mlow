package com.github.auties00.mlow.oracle;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("Signals")
class SignalsTest {
    private static String sha(short[] s) {
        return OracleBuilds.sha256(new Fixture.Body().s16(s, s.length).build());
    }

    // The fixtures depend on these bytes: a change here invalidates every fixture.
    @ParameterizedTest(name = "{0} at {1} Hz")
    @DisplayName("gives pinned bytes")
    @CsvSource(delimiter = '|', value = {
            "speech seed=1 seconds=1|16000|be44c943756329ba5ee6c26817ec0c62d16e439f5263421547bc273391f8363f",
            "tones seed=2 seconds=1|16000|437a4cd5b02a9278e5e51315e80a15bd1edb9c3577df2d872db6a4538fc6fba1",
            "silence seed=3 seconds=1|16000|0fcfe31c8d46c4c58548d58c72158027eb19d8a5498e6620d28a09b0eaddf056",
            "noise seed=4 seconds=1|16000|ff564a5a95e6a363cf1457482a362b8a3ae371a00a6c01c57785c2d69e65ee1f",
            "ramp seed=5 seconds=1|16000|2d2abd73992b15a2c7a26e2a66fa8adf566cab9e39660dee1bbe34ce957f3432",
            "clip seed=6 seconds=1|16000|8f8690195d4ce137bc0428a00d81b9f5295978f55118a4cebe3e129d45c4fbfe",
            "mixed seed=7 seconds=1|16000|fc466cc81aa361769b092334bf0c7e98ef1e4df5b9ae049a5e0fb82bb3be4664",
            "spike seed=1 seconds=1|16000|9a15da29cb4b372a58f6f615a90455433dbf641d41d3f6dece3ab77b754a15e7",
            "speech seed=1 seconds=1|48000|2f2ca862a73965a01b91939b99ce585555e78d9a10ba172ac6fafb1b1bbbd46c"})
    void pinned(String spec, int rate, String expected) {
        assertEquals(expected, sha(Signals.generate(spec, rate)));
    }

    @Test
    @DisplayName("depends on the seed")
    void seed() {
        assertNotEquals(sha(Signals.generate("speech seed=1 seconds=1", 16000)),
                sha(Signals.generate("speech seed=2 seconds=1", 16000)));
    }

    @Test
    @DisplayName("refuses an unknown kind")
    void unknown() {
        assertThrows(IllegalArgumentException.class, () -> Signals.generate("music seed=1", 16000));
    }
}
