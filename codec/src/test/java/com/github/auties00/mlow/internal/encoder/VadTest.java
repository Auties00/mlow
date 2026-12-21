package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.fixtures.FixtureStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@DisplayName("the encoder's voice activity detector, bit for bit")
class VadTest {
    static final String ENTER = "mlow_encoder_front_end enter arg5, arg6, arg7";
    static final String EXIT = "mlow_encoder_front_end exit mem(arg2,u8,60)";

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "stages-enc-vad, 0, 0, 0, 5, 60, true",
            "stages-enc-vad-tuned, 50, 70, 30, 20, 200, true",
            "stages-enc-vad-mixed, 100, 100, 100, 5, 1, false",
            "stages-enc-vad-f10, 0, 40, 0, 5, 60, true"})
    @DisplayName("every frame of a stream from a new encoder: chunk states, levels and the frame's flags")
    void frames(String recipe, int noiseAdaptation, int snrScale, int lowCut, int threshold, int hangover,
                boolean dtx) throws Exception {
        var stream = FixtureStream.load(recipe);
        var enter = stream.probes(ENTER);
        var exit = stream.probes(EXIT);
        assertFalse(enter.isEmpty());
        assertEquals(enter.size(), exit.size());
        var input = stream.input();
        var vad = new Vad();
        var at = 0;
        for (var p = 0; p < enter.size(); p++) {
            var in = enter.get(p).captures();
            var chunk = in.get(0).getInt(0);
            var chunks = in.get(1).getInt(0);
            var analysis = in.get(2).getInt(0);
            var millis = chunk * chunks * 1000 / 16000;
            vad.analyse(input, at, chunk, chunks, millis, noiseAdaptation, snrScale, lowCut, threshold / 100.0f,
                    analysis, hangover, dtx);
            at += chunk * chunks;
            results(exit.get(p).captures().get(0), vad, recipe + " frame " + p);
        }
    }

    static void results(ByteBuffer r, Vad vad, String where) {
        for (var c = 0; c < vad.chunks; c++) {
            assertEquals(r.getInt(4 * c), vad.chunkState[c], where + " chunk " + c);
            assertEquals(r.getInt(24 + 4 * c), Float.floatToRawIntBits(vad.chunkActivity[c]), where + " level " + c);
        }
        assertEquals(r.getInt(48), vad.anyActive ? 1 : 0, where + " active");
        assertEquals(r.getInt(52), vad.anySpeech ? 1 : 0, where + " speech");
        assertEquals(r.getInt(56), vad.chunks, where + " chunks");
    }
}
