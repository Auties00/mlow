package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.MlowDecoder;
import com.github.auties00.mlow.MlowDecoderOptions;
import com.github.auties00.mlow.fixtures.FixtureStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.github.auties00.smalt.testkit.Skip.unless;

@DisplayName("the encoder's Opus layer and MLow trunk against the module's packets")
class PacketEncoderTest {
    /** A development fixtures directory (not committed), from the system property {@code mlow.devFixtures}. */
    static final Path DEV = Path.of(System.getProperty("mlow.devFixtures", "target/no-dev-fixtures"));

    static FixtureStream fixture(String name) throws Exception {
        if (Files.exists(FixtureStream.FIXTURES.resolve(name + ".mlfx.gz"))) {
            return FixtureStream.load(name);
        }
        unless(Files.exists(DEV.resolve(name + ".mlfx.gz")), "opt-in:dev-fixtures",
                "development fixture " + name + " not present (-Dmlow.devFixtures)");
        return FixtureStream.load(DEV, name);
    }

    /** A subframe encoder that leaves the frame's record cleared. */
    static final class NoSubframes implements FrameEncoder.Subframes {
        @Override
        public void encode(FrameEncoder encoder, EncoderControl control, Vad vad, int frame, boolean continues) {
        }

        @Override
        public void reset() {
        }

        @Override
        public void copyFrom(FrameEncoder.Subframes other) {
        }
    }

    /** A recipe that sets a bitrate above 51000 (CELT). */
    static final String CELT_BITRATE = "(?s).*4002=(5[2-9]|[6-9][0-9]|[1-9][0-9]{2})[0-9]{3}.*";

    /**
     * {@return the derivation recipes of single-rate MLow streams: an encoder, no rate switch, no appended or given
     * bytes, no bitrate beyond the MLow mode}
     */
    static Stream<String> streams() throws Exception {
        var out = new ArrayList<String>();
        for (var name : Files.readAllLines(EncoderRecipe.RECIPES.resolve("index.txt"))) {
            name = name.strip();
            if (name.isEmpty() || name.startsWith("#")) {
                continue;
            }
            var text = Files.readString(EncoderRecipe.RECIPES.resolve(name + ".recipe"));
            var single = !text.contains("encoder.switch") && !text.contains("encoder.append")
                    && !text.contains("decoder.packet") && !text.contains("kind");
            if (text.contains("encoder.ctl") && single && !text.matches(CELT_BITRATE)) {
                out.add(name);
            }
        }
        return out.stream();
    }

    @Nested
    @DisplayName("without the subframe encoder")
    class Front {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.internal.encoder.PacketEncoderTest#streams")
        @DisplayName("every packet's table of contents, and every packet without payload byte for byte")
        void tocs(String name) throws Exception {
            var stream = fixture(name);
            var recipe = EncoderRecipe.load(name);
            var e = new PacketEncoder(recipe.rate(), recipe.channels(), new NoSubframes(),
                    recipe.channels() == 2 ? new NoSubframes() : null);
            recipe.apply(e);
            var input = stream.input();
            var frame = recipe.rate() * recipe.frameMs() / 1000;
            var out = new byte[1276];
            var packets = stream.packets();
            for (var p = 0; p < packets.size(); p++) {
                recipe.applyScheduled(e, p);
                var n = e.encode(input, p * frame * recipe.channels(), frame, out, 0, recipe.maxBytes());
                var expected = packets.get(p);
                assertEquals(expected[0], out[0], name + " packet " + p + " TOC");
                assertEquals(expected.length == 1, n == 1, name + " packet " + p + " without payload");
                if (n == 1) {
                    assertEquals(stream.encoderRanges().get(p), e.finalRange(), name + " packet " + p + " range");
                }
            }
        }
    }

    @Nested
    @DisplayName("end to end")
    class Packets {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.internal.encoder.PacketEncoderTest#streams")
        @DisplayName("every packet and final range byte for byte, and the packets' decoding")
        void packets(String name) throws Exception {
            var stream = fixture(name);
            var recipe = EncoderRecipe.load(name);
            var e = new PacketEncoder(recipe.rate(), recipe.channels());
            recipe.apply(e);
            var input = stream.input();
            var frame = recipe.rate() * recipe.frameMs() / 1000;
            var out = new byte[1276];
            var packets = stream.packets();
            var ours = new ArrayList<byte[]>();
            for (var p = 0; p < packets.size(); p++) {
                recipe.applyScheduled(e, p);
                var n = e.encode(input, p * frame * recipe.channels(), frame, out, 0, recipe.maxBytes());
                ours.add(Arrays.copyOf(out, n));
                var want = packets.get(p);
                var first = -1;
                for (var i = 0; i < Math.min(want.length, n); i++) {
                    if (want[i] != out[i]) {
                        first = i;
                        break;
                    }
                }
                assertArrayEquals(want, ours.get(p), name + " packet " + p + " (first differing byte " + first
                        + ", redundancy bytes " + e.channelFecBytes() + ")");
                assertEquals(stream.encoderRanges().get(p), e.finalRange(), name + " packet " + p + " final range");
            }
            var text = Files.readString(EncoderRecipe.RECIPES.resolve(name + ".recipe"));
            if (!text.contains("decoder.ctl = 4050=1\n")) {
                return;
            }
            for (var entry : stream.passes().entrySet()) {
                if (!entry.getKey().endsWith(" plain")) {
                    continue;
                }
                var pass = entry.getValue();
                var channels = stream.decoderChannels();
                var decoder = new MlowDecoder(MlowDecoderOptions.builder().sampleRate(pass.rate()).channels(channels)
                        .build());
                var pcm = new short[5760 * channels];
                for (var p = 0; p < ours.size(); p++) {
                    var n = decoder.decode(ours.get(p), 0, ours.get(p).length, pcm, 0);
                    assertArrayEquals(pass.outputs().get(p).pcm(), Arrays.copyOf(pcm, n * channels),
                            name + " " + entry.getKey() + " packet " + p);
                }
            }
        }
    }

    @Nested
    @DisplayName("checkpoints and resets")
    class Checkpoints {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"fec-speech", "swb48k-speech-dtx", "trunk-fecfix-cx1", "stereo-wb16k",
                "stereo-wb16k-mono", "stereo-swb48k"})
        @DisplayName("a copy of the encoder taken before a packet codes that packet and the next ones identically")
        void checkpoint(String name) throws Exception {
            var stream = fixture(name);
            var recipe = EncoderRecipe.load(name);
            var e = new PacketEncoder(recipe.rate(), recipe.channels());
            recipe.apply(e);
            var copy = new PacketEncoder(recipe.rate(), recipe.channels());
            var input = stream.input();
            var frame = recipe.rate() * recipe.frameMs() / 1000;
            var out = new byte[1276];
            var packets = stream.packets();
            for (var p = 0; p < packets.size(); p++) {
                recipe.applyScheduled(e, p);
                if (p % 5 == 3) {
                    copy.copyFrom(e);
                    var m = copy.encode(input, p * frame * recipe.channels(), frame, out, 0, recipe.maxBytes());
                    assertArrayEquals(packets.get(p), Arrays.copyOf(out, m), name + " packet " + p + " from the copy");
                    assertEquals(stream.encoderRanges().get(p), copy.finalRange(), name + " packet " + p + " range");
                    e.reset();
                    e.copyFrom(copy);
                    e.encode(input, (p - 1) * frame * recipe.channels(), frame, new byte[1276], 0,
                            recipe.maxBytes());
                    e.copyFrom(copy);
                    continue;
                }
                var n = e.encode(input, p * frame * recipe.channels(), frame, out, 0, recipe.maxBytes());
                assertArrayEquals(packets.get(p), Arrays.copyOf(out, n), name + " packet " + p);
                assertEquals(stream.encoderRanges().get(p), e.finalRange(), name + " packet " + p + " final range");
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"wa-default-speech", "trunk-swb48k-cx3"})
        @DisplayName("a reset keeps the settings: the stream coded again from a reset encoder is the module's")
        void reset(String name) throws Exception {
            var stream = fixture(name);
            var recipe = EncoderRecipe.load(name);
            var e = new PacketEncoder(recipe.rate(), recipe.channels());
            recipe.apply(e);
            var input = stream.input();
            var frame = recipe.rate() * recipe.frameMs() / 1000;
            var out = new byte[1276];
            for (var p = 0; p < 7; p++) {
                e.encode(input, (p + 11) * frame * recipe.channels(), frame, out, 0, recipe.maxBytes());
            }
            e.reset();
            var packets = stream.packets();
            for (var p = 0; p < packets.size(); p++) {
                var n = e.encode(input, p * frame * recipe.channels(), frame, out, 0, recipe.maxBytes());
                assertArrayEquals(packets.get(p), Arrays.copyOf(out, n), name + " packet " + p);
                assertEquals(stream.encoderRanges().get(p), e.finalRange(), name + " packet " + p + " final range");
            }
        }

        @Test
        @DisplayName("a copy between encoders of different input rates is refused")
        void otherRate() {
            var wide = new PacketEncoder(48000);
            assertThrows(IllegalArgumentException.class, () -> new PacketEncoder(16000).copyFrom(wide));
        }
    }

    @Nested
    @DisplayName("float input")
    class FloatInput {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"wa-default-speech", "trunk-swb48k-cx3", "fec-speech", "stereo-wb16k-mono"})
        @DisplayName("float samples that round to the 16-bit input give the module's packets")
        void rounded(String name) throws Exception {
            var stream = fixture(name);
            var recipe = EncoderRecipe.load(name);
            var e = new PacketEncoder(recipe.rate(), recipe.channels());
            recipe.apply(e);
            var input = stream.input();
            var floats = new float[input.length];
            for (var i = 0; i < input.length; i++) {
                // Within half a step of the sample, away from the rounding boundary.
                floats[i] = ((float) input[i] + ((i % 7) - 3) * 0.1f) * 0x1p-15f;
            }
            var frame = recipe.rate() * recipe.frameMs() / 1000;
            var out = new byte[1276];
            var packets = stream.packets();
            for (var p = 0; p < packets.size(); p++) {
                recipe.applyScheduled(e, p);
                var n = e.encode(floats, p * frame * recipe.channels(), frame, out, 0, recipe.maxBytes());
                assertArrayEquals(packets.get(p), Arrays.copyOf(out, n), name + " packet " + p);
                assertEquals(stream.encoderRanges().get(p), e.finalRange(), name + " packet " + p + " final range");
            }
        }

        @Test
        @DisplayName("NaN and out-of-range samples convert as the module's Opus layer converts them")
        void extremes() throws Exception {
            var a = new PacketEncoder(16000);
            var b = new PacketEncoder(16000);
            var floats = new float[320];
            var shorts = new short[320];
            for (var i = 0; i < 320; i++) {
                floats[i] = switch (i % 4) {
                    case 0 -> Float.NaN;
                    case 1 -> 2.0f;
                    case 2 -> Float.NEGATIVE_INFINITY;
                    default -> 0.5f;
                };
                shorts[i] = switch (i % 4) {
                    case 0, 2 -> (short) -32768;
                    case 1 -> (short) 32767;
                    default -> (short) 16384;
                };
            }
            var x = new byte[1276];
            var y = new byte[1276];
            for (var p = 0; p < 5; p++) {
                var n = a.encode(floats, 0, 320, x, 0, 1276);
                var m = b.encode(shorts, 0, 320, y, 0, 1276);
                assertArrayEquals(Arrays.copyOf(y, m), Arrays.copyOf(x, n), "packet " + p);
            }
        }
    }

    @Nested
    @DisplayName("settings and errors")
    class Settings {
        @Test
        @DisplayName("the input high-pass takes 0 to 250 Hz, as the module's control function")
        void highpass() {
            var e = new PacketEncoder(16000);
            e.highpass(0);
            e.highpass(250);
            assertThrows(IllegalArgumentException.class, () -> e.highpass(251));
            assertThrows(IllegalArgumentException.class, () -> e.highpass(-1));
        }

        @Test
        @DisplayName("a call that fails after the length check leaves the final range 0")
        void finalRange() throws Exception {
            var stream = fixture("wa-default-speech");
            var e = new PacketEncoder(16000);
            EncoderRecipe.load("wa-default-speech").apply(e);
            var out = new byte[1276];
            var input = stream.input();
            var p = 0;
            while (e.encode(input, p * 960, 960, out, 0, 1276) <= 1) {
                p++;
            }
            assertTrue(e.finalRange() != 0, "a packet with payload");
            assertEquals(PacketEncoder.BAD_ARG, e.encode(input, 0, 960, out, 0, 0));
            assertEquals(0, e.finalRange());
        }
    }
}
