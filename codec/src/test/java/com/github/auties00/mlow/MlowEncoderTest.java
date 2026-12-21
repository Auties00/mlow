package com.github.auties00.mlow;

import com.github.auties00.mlow.fixtures.FixtureStream;
import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.github.auties00.smalt.testkit.Skip.unless;

@DisplayName("MlowEncoder")
class MlowEncoderTest {
    /** The derivation recipes, relative to the codec module. */
    static final Path RECIPES = Path.of("../oracle/recipes/derivations");
    /** The value of request 4002 that selects the automatic bitrate. */
    static final int OPUS_AUTO = -1000;
    /** A development fixtures directory (not committed), from the system property {@code mlow.devFixtures}. */
    static final Path DEV = Path.of(System.getProperty("mlow.devFixtures", "target/no-dev-fixtures"));
    /** The skip reason of a recipe whose input or requests the public API does not take. */
    static final String PUBLIC_API = "input:public-api";

    /**
     * The encoder settings of a derivation recipe, as the public API takes them.
     *
     * @param name the recipe
     * @param rate the input rate
     * @param channels the input channels
     * @param frameMs the frame duration
     * @param options the options of the initial requests
     * @param schedule the requests applied before a packet, {@code {request, value}}, by packet index
     * @param maxBytes the packet capacity of each encode call
     */
    record Recipe(String name, int rate, int channels, int frameMs, MlowEncoderOptions options,
                  Map<Integer, List<int[]>> schedule, int maxBytes) {
        /**
         * Reads a recipe, skipping the test when the public API cannot express it.
         */
        static Recipe load(String name) throws Exception {
            var rate = 16000;
            var channels = 1;
            var frameMs = 60;
            var maxBytes = 4000;
            var requests = new ArrayList<int[]>();
            var schedule = new HashMap<Integer, List<int[]>>();
            for (var line : Files.readAllLines(RECIPES.resolve(name + ".recipe"))) {
                var t = line.strip();
                if (t.isEmpty() || t.startsWith("#") || t.indexOf('=') < 0) {
                    continue;
                }
                var eq = t.indexOf('=');
                var key = t.substring(0, eq).strip();
                var value = t.substring(eq + 1).strip();
                switch (key) {
                    case "encoder.rate" -> rate = Integer.parseInt(value);
                    case "signal.right" -> channels = 2;
                    case "encoder.frame_ms" -> frameMs = Integer.parseInt(value);
                    case "encoder.max_bytes" -> maxBytes = Integer.parseInt(value);
                    case "encoder.ctl" -> requests.addAll(requests(value));
                    case "encoder.schedule" -> {
                        // "P:R=V" starts the requests before packet P; a bare "R=V" adds to the same packet.
                        var packet = -1;
                        for (var item : value.split("\\s+")) {
                            var colon = item.indexOf(':');
                            if (colon >= 0) {
                                packet = Integer.parseInt(item.substring(0, colon));
                            }
                            schedule.computeIfAbsent(packet, k -> new ArrayList<>())
                                    .addAll(requests(item.substring(colon + 1)));
                        }
                    }
                    default -> {
                    }
                }
            }
            // The module's defaults where the recipe sets nothing (complexity 9), not the wrapper's.
            var builder = MlowEncoderOptions.builder().sampleRate(rate).channels(channels).frameDurationMillis(frameMs)
                    .complexity(9);
            unless(channels == 1 || requests.stream().anyMatch(r -> r[0] == 4022), PUBLIC_API,
                    name + ": stereo input without request 4022=2, which the public API sends");
            // The public API sets request 4076 to 1, as WhatsApp does; the module's default is 0.
            var holdRate = false;
            for (var r : requests) {
                switch (r[0]) {
                    case 4024 -> unless(r[1] == 3001, PUBLIC_API, name + ": signal " + r[1] + " is not voice");
                    // The public API forces the coded channels to the input's, as WhatsApp's codec does.
                    case 4022 -> unless(r[1] == channels, PUBLIC_API, name + ": request 4022=" + r[1] + " with "
                            + channels + " input channels");
                    case 4050 -> unless(r[1] == 1, PUBLIC_API, name + ": request " + r[0] + "=" + r[1]);
                    case 4076 -> holdRate = r[1] == 1;
                    case 4002 -> {
                        if (r[1] == OPUS_AUTO) {
                            builder.automaticBitrate();
                        } else {
                            builder.bitrate(r[1]);
                        }
                    }
                    case 4010 -> builder.complexity(r[1]);
                    case 4012 -> builder.inbandFec(r[1] != 0);
                    case 4014 -> builder.packetLossPercent(r[1]);
                    case 4016 -> builder.dtx(r[1] != 0);
                    case 4060 -> builder.subframeImportance(r[1]);
                    case 4062 -> builder.speechActivityFlatness(r[1] != 0);
                    case 4066 -> builder.vadNonBinary(r[1]);
                    case 4068 -> builder.vadHighpassSharpness(r[1]);
                    case 4080 -> builder.dtxHangoverMillis(r[1]);
                    case 4082 -> builder.fecBitrate(r[1]);
                    case 4090 -> builder.vadThreshold(r[1]);
                    // The Opus layer's FEC decision threshold: no effect on the MLow packets.
                    case 4094 -> {
                    }
                    default -> unless(false, PUBLIC_API,
                            name + ": request " + r[0] + " is not a setting of the public API");
                }
            }
            // The maximum internal rate a packet keeps: no effect with input up to 16 kHz.
            unless(holdRate || rate <= 16000, PUBLIC_API, name + ": request 4076 is not 1 with input at " + rate
                    + " Hz");
            for (var list : schedule.values()) {
                for (var r : list) {
                    unless(r[0] != 4036, PUBLIC_API, name + ": request 4036 (input bit depth) is not a setting of"
                            + " the public API, which codes 16-bit input");
                    unless(settable(r[0]), PUBLIC_API,
                            name + ": scheduled request " + r[0] + " is not a live setter");
                }
            }
            return new Recipe(name, rate, channels, frameMs, builder.build(), schedule, maxBytes);
        }

        private static List<int[]> requests(String value) {
            var out = new ArrayList<int[]>();
            for (var item : value.split("\\s+")) {
                var eq = item.indexOf('=');
                out.add(new int[] {Integer.parseInt(item.substring(0, eq)), Integer.parseInt(item.substring(eq + 1))});
            }
            return out;
        }

        private static boolean settable(int request) {
            return switch (request) {
                // 4002 takes a bitrate or OPUS_AUTO; no recipe uses OPUS_BITRATE_MAX, which the API does not offer.
                // 4094, the Opus layer's FEC decision threshold, has no effect on the MLow packets.
                // 4028 (OPUS_RESET_STATE) is reset().
                case 4002, 4010, 4012, 4014, 4016, 4028, 4060, 4062, 4066, 4068, 4080, 4082, 4090, 4094 -> true;
                default -> false;
            };
        }

        /** Applies the requests scheduled before a packet through the live setters. */
        void applyScheduled(MlowEncoder e, int packet) {
            for (var r : schedule.getOrDefault(packet, List.of())) {
                switch (r[0]) {
                    case 4002 -> {
                        if (r[1] == OPUS_AUTO) {
                            e.setAutomaticBitrate();
                        } else {
                            e.setBitrate(r[1]);
                        }
                    }
                    case 4010 -> e.setComplexity(r[1]);
                    case 4012 -> e.setInbandFec(r[1] != 0);
                    case 4014 -> e.setPacketLossPercent(r[1]);
                    case 4016 -> e.setDtx(r[1] != 0);
                    case 4060 -> e.setSubframeImportance(r[1]);
                    case 4062 -> e.setSpeechActivityFlatness(r[1] != 0);
                    case 4066 -> e.setVadNonBinary(r[1]);
                    case 4068 -> e.setVadHighpassSharpness(r[1]);
                    case 4080 -> e.setDtxHangoverMillis(r[1]);
                    case 4082 -> e.setFecBitrate(r[1]);
                    case 4090 -> e.setVadThreshold(r[1]);
                    case 4028 -> e.reset();
                    case 4094 -> {
                    }
                    default -> throw new IllegalArgumentException("request " + r[0]);
                }
            }
        }
    }

    static FixtureStream fixture(String name) throws Exception {
        if (Files.exists(FixtureStream.FIXTURES.resolve(name + ".mlfx.gz"))) {
            return FixtureStream.load(name);
        }
        unless(Files.exists(DEV.resolve(name + ".mlfx.gz")), "opt-in:dev-fixtures",
                "fixture " + name + " not present (-Dmlow.devFixtures)");
        return FixtureStream.load(DEV, name);
    }

    /**
     * {@return the derivation recipes of single-rate MLow streams: an encoder, no rate switch, no appended or given
     * bytes, no bitrate beyond the MLow mode}
     */
    static Stream<String> streams() throws Exception {
        var out = new ArrayList<String>();
        for (var name : Files.readAllLines(RECIPES.resolve("index.txt"))) {
            name = name.strip();
            if (name.isEmpty() || name.startsWith("#")) {
                continue;
            }
            var text = Files.readString(RECIPES.resolve(name + ".recipe"));
            if (text.contains("encoder.ctl") && !text.contains("encoder.switch") && !text.contains("encoder.append")
                    && !text.contains("decoder.packet") && !text.contains("kind")
                    && !text.matches("(?s).*4002=(5[2-9]|[6-9][0-9]|[1-9][0-9]{2})[0-9]{3}.*")) {
                out.add(name);
            }
        }
        return out.stream();
    }

    /** {@return the stream recipes that change settings between packets} */
    static Stream<String> scheduled() throws Exception {
        return streams().filter(name -> {
            try {
                return Files.readString(RECIPES.resolve(name + ".recipe")).contains("encoder.schedule");
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
    }

    /** Checks a packet's table of contents and duration against the encoder's options and the call's result. */
    static void checkToc(byte[] packet, int offset, MlowEncodeResult result, int rate, int frameMs, String where)
            throws Exception {
        checkToc(packet, offset, result, rate, 1, frameMs, where);
    }

    /** Checks a packet's table of contents against the options and the result, for one or two input channels. */
    static void checkToc(byte[] packet, int offset, MlowEncodeResult result, int rate, int channels, int frameMs,
                         String where) throws Exception {
        var toc = packet[offset] & 0xFF;
        assertEquals(MlowMode.MLOW, MlowToc.mode(toc), where + " mode");
        assertEquals(frameMs * 1000, MlowToc.frameDurationMicros(toc), where + " duration");
        assertEquals(rate > 16000 ? 32000 : 16000, MlowToc.codedRate(toc), where + " coded rate");
        assertTrue(MlowToc.channels(toc) <= channels, where + " channels");
        assertFalse(MlowToc.isMultiframe(toc), where + " one frame");
        assertEquals(frameMs * 16, MlowPackets.duration(packet, offset, result.bytes(), 16000), where + " samples");
        switch (result.kind()) {
            case NONE -> {
                assertEquals(1, result.bytes(), where + " one byte");
                assertEquals(0, toc & 0xC2, where + " no flags");
            }
            case COMFORT_NOISE -> {
                assertTrue(MlowToc.isComfortNoise(toc), where + " comfort noise");
                assertFalse(MlowToc.voiceActivity(toc), where + " no activity");
            }
            case NORMAL -> {
                assertFalse(MlowToc.isComfortNoise(toc), where + " not comfort noise");
                assertEquals(result.voiceActivity(), MlowToc.voiceActivity(toc), where + " activity");
                assertTrue(result.bytes() > 1, where + " payload");
            }
        }
        if (result.kind() == MlowEncodeResult.Kind.NONE) {
            assertTrue(MlowPackets.isDtx(packet, offset, result.bytes()), where + " DTX");
        }
    }

    /** Encodes a fixture's input through the per-frame 16-bit method, applying the scheduled setters. */
    static void checkStream(String name, boolean floats) throws Exception {
        var stream = fixture(name);
        var recipe = Recipe.load(name);
        var e = new MlowEncoder(recipe.options());
        var input = stream.input();
        var floatInput = new float[input.length];
        for (var i = 0; i < input.length; i++) {
            floatInput[i] = input[i] * 0x1p-15f;
        }
        // interleaved samples per frame
        var frame = e.frameSize() * recipe.channels();
        var out = new byte[1300];
        var capacity = Math.min(recipe.maxBytes(), MlowEncoder.maxPacketBytes());
        var packets = stream.packets();
        for (var p = 0; p < packets.size(); p++) {
            recipe.applyScheduled(e, p);
            var r = floats ? e.encode(floatInput, p * frame, out, 3, capacity)
                    : e.encode(input, p * frame, out, 3, capacity);
            assertArrayEquals(packets.get(p), Arrays.copyOfRange(out, 3, 3 + r.bytes()), name + " packet " + p);
            assertEquals(stream.encoderRanges().get(p), e.finalRange(), name + " packet " + p + " final range");
            checkToc(out, 3, r, recipe.rate(), recipe.channels(), recipe.frameMs(), name + " packet " + p);
        }
    }

    @Nested
    @DisplayName("array methods")
    class ArrayMethods {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.MlowEncoderTest#streams")
        @DisplayName("every packet, final range and TOC of the MLow stream fixtures, every input rate, byte for byte")
        void fixtures(String name) throws Exception {
            checkStream(name, false);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.MlowEncoderTest#scheduled")
        @DisplayName("settings changed between packets through the live setters")
        void schedule(String name) throws Exception {
            checkStream(name, false);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"wb16k-speech-dtx", "wb16k-speech-cx1", "fec-speech", "f10-wb-speech",
                "f120-speech-dtx", "wb16k-clip-dtx", "trunk-fecfix-cx1", "cap-f60-100", "cap-f20-2", "in12k-speech-fec",
                "swb48k-speech-dtx", "trunk-wb24k-cx0", "trunk-nb8k-cx1", "stereo-wb16k", "stereo-swb48k"})
        @DisplayName("float samples equal to 16-bit samples times 2^-15 give the same packets")
        void floats(String name) throws Exception {
            checkStream(name, true);
        }

        @ParameterizedTest(name = "complexity {0}")
        @ValueSource(ints = {1, 9})
        @DisplayName("float samples are clamped and rounded to 16 bits, ties to even, NaN to -32768")
        void floatConversion(int complexity) throws Exception {
            var options = MlowEncoderOptions.builder().complexity(complexity).dtx(true).build();
            var a = new MlowEncoder(options);
            var b = new MlowEncoder(options);
            var frame = a.frameSize();
            var floats = new float[frame];
            var shorts = new short[frame];
            var x = new byte[1276];
            var y = new byte[1276];
            var random = new java.util.Random(7);
            for (var p = 0; p < 40; p++) {
                for (var i = 0; i < frame; i++) {
                    var v = (float) (Math.sin(i * 0.07 + p) * 1.2 + random.nextGaussian() * 0.01);
                    switch (i % 61) {
                        case 3 -> v = Float.NaN;
                        case 4 -> v = 1e6f;
                        case 5 -> v = Float.NEGATIVE_INFINITY;
                        case 6 -> v = (2 * (i % 7) + 1) * 0x1p-16f;
                        default -> {
                        }
                    }
                    if (p % 10 == 7) {
                        v = i == p ? Float.NaN : 0.0f;
                    }
                    floats[i] = v;
                    var scaled = v * 32768.0f;
                    shorts[i] = v != v ? -32768 : (short) Math.max(-32768, Math.min(32767, Math.rint(scaled)));
                }
                var r = a.encode(floats, 0, x, 0, 1276);
                var s = b.encode(shorts, 0, y, 0, 1276);
                assertSame(s, r, "packet " + p);
                assertArrayEquals(Arrays.copyOf(y, s.bytes()), Arrays.copyOf(x, r.bytes()), "packet " + p);
                assertEquals(b.finalRange(), a.finalRange(), "packet " + p);
            }
        }
    }

    @Nested
    @DisplayName("pull methods")
    class Pull {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"wb16k-speech-dtx", "fec-speech", "f20-speech-dtx", "enc-exc-mix", "in12k-speech-fec",
                "swb48k-speech-dtx", "trunk-wb24k-cx0", "trunk-nb8k-cx1", "stereo-swb48k", "stereo-swb48k-mono"})
        @DisplayName("blocks of any length give the fixture's packets, timestamped, then silence padding")
        void blocks(String name) throws Exception {
            var stream = fixture(name);
            var recipe = Recipe.load(name);
            var e = new MlowEncoder(recipe.options());
            assertEquals(Codec.UNKNOWN_AUDIO, e.codec());
            assertEquals(recipe.rate(), e.sampleRate());
            var layout = recipe.channels() == 2 ? ChannelLayout.STEREO : ChannelLayout.MONO;
            assertEquals(layout, e.layout());
            assertTrue(e.codecConfig().isEmpty());
            var input = stream.input();
            var channels = recipe.channels();
            var frame = e.frameSize();
            assertEquals(recipe.rate() * recipe.frameMs() / 1000, frame);
            var want = stream.packets();
            var got = new ArrayList<Packet>();
            var block = new AudioBuffer(layout, recipe.rate(), 1777);
            assertThrows(IllegalArgumentException.class, () -> e.encode(new AudioBuffer(layout,
                    recipe.rate() == 16000 ? 48000 : 16000, 10)));
            assertThrows(IllegalArgumentException.class, () -> e.encode(new AudioBuffer(
                    channels == 2 ? ChannelLayout.MONO : ChannelLayout.STEREO, recipe.rate(), 10)));
            var at = 0;
            var sizes = new int[] {1, 1777, 333, 960, 7, 1500};
            recipe.applyScheduled(e, 0);
            for (var k = 0; at < want.size() * frame; k++) {
                var n = Math.min(sizes[k % sizes.length], want.size() * frame - at);
                for (var c = 0; c < channels; c++) {
                    for (var i = 0; i < n; i++) {
                        block.plane(c)[i] = input[(at + i) * channels + c] * 0x1p-15f;
                    }
                }
                block.setFrames(n);
                e.encode(block);
                at += n;
                for (var packet = e.poll(); packet != null; packet = e.poll()) {
                    recipe.applyScheduled(e, got.size() + 1);
                    got.add(packet);
                }
            }
            e.finish();
            e.finish();
            assertThrows(IllegalStateException.class, () -> e.encode(block));
            for (var packet = e.poll(); packet != null; packet = e.poll()) {
                got.add(packet);
            }
            var padding = (int) ((want.size() * (long) frame + e.delay() + frame - 1) / frame);
            assertEquals(padding, got.size(), "packets with the padding");
            for (var p = 0; p < got.size(); p++) {
                var packet = got.get(p);
                assertEquals((long) p * frame, packet.pts(), "packet " + p + " timestamp");
                assertEquals(packet.pts(), packet.dts());
                assertEquals(frame, packet.duration());
                assertTrue(packet.keyframe());
                if (p < want.size()) {
                    assertArrayEquals(want.get(p), packet.data(), name + " packet " + p);
                }
            }
            assertNull(e.poll());
        }

        @Test
        @DisplayName("the array methods fail while samples wait and count as input; reset keeps the timestamps")
        void mixed() throws Exception {
            var e = new MlowEncoder();
            var frame = e.frameSize();
            var pcm = new short[frame];
            var out = new byte[1276];
            e.encode(pcm, 0, out, 0, 1276);
            var block = new AudioBuffer(ChannelLayout.MONO, 16000, frame);
            block.setFrames(100);
            e.encode(block);
            assertThrows(IllegalStateException.class, () -> e.encode(pcm, 0, out, 0, 1276));
            assertNull(e.poll());
            block.setFrames(frame - 100);
            e.encode(block);
            var packet = e.poll();
            assertEquals(frame, packet.pts());
            e.encode(pcm, 0, out, 0, 1276);
            // A reset discards the samples not polled and keeps the timestamps going.
            block.setFrames(100);
            e.encode(block);
            e.reset();
            block.setFrames(frame);
            e.encode(block);
            assertEquals(3L * frame, e.poll().pts());
            e.finish();
            assertThrows(IllegalStateException.class, () -> e.encode(pcm, 0, out, 0, 1276));
            assertThrows(IllegalStateException.class, e::reset);
            assertEquals(4L * frame, e.poll().pts());
            assertNull(e.poll());
        }

        @Test
        @DisplayName("an encoder without input finishes without packets; samples are clipped and NaN is silence")
        void edges() throws Exception {
            var e = new MlowEncoder();
            e.finish();
            assertNull(e.poll());
            var a = new MlowEncoder(MlowEncoderOptions.builder().frameDurationMillis(20).build());
            var b = new MlowEncoder(MlowEncoderOptions.builder().frameDurationMillis(20).build());
            var block = new AudioBuffer(ChannelLayout.MONO, 16000, 320);
            var clipped = new float[320];
            for (var i = 0; i < 320; i++) {
                var v = (float) Math.sin(i * 0.1) * 3.0f;
                block.plane(0)[i] = i == 5 ? Float.NaN : v;
                clipped[i] = i == 5 ? 0.0f : Math.max(-1.0f, Math.min(1.0f, v));
            }
            block.setFrames(320);
            a.encode(block);
            var out = new byte[1276];
            var r = b.encode(clipped, 0, out, 0, 1276);
            assertArrayEquals(Arrays.copyOf(out, r.bytes()), a.poll().data());
            assertThrows(IllegalArgumentException.class,
                    () -> a.encode(new AudioBuffer(ChannelLayout.MONO, 48000, 10)));
            assertThrows(IllegalArgumentException.class,
                    () -> a.encode(new AudioBuffer(ChannelLayout.STEREO, 16000, 10)));
        }
    }

    @Nested
    @DisplayName("contracts")
    class Contracts {
        @Test
        @DisplayName("an interrupted call has no effect, and its retry gives the same packet")
        void interrupted() throws Exception {
            var stream = fixture("wb16k-speech-dtx");
            var input = stream.input();
            var options = Recipe.load("wb16k-speech-dtx").options();
            var a = new MlowEncoder(options);
            var b = new MlowEncoder(options);
            var frame = a.frameSize();
            var floats = new float[frame];
            var block = new AudioBuffer(ChannelLayout.MONO, 16000, frame);
            var x = new byte[1276];
            var y = new byte[1276];
            for (var p = 0; p < stream.packets().size(); p++) {
                var offset = p * frame;
                for (var i = 0; i < frame; i++) {
                    floats[i] = input[offset + i] * 0x1p-15f;
                    block.plane(0)[i] = floats[i];
                }
                block.setFrames(frame);
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, () -> a.encode(input, offset, x, 0, 1276));
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, () -> a.encode(floats, 0, x, 0, 1276));
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, () -> a.encode(block));
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, a::poll);
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, a::finish);
                assertFalse(Thread.currentThread().isInterrupted());
                MlowEncodeResult r;
                if (p % 3 == 0) {
                    a.encode(block);
                    Thread.currentThread().interrupt();
                    assertThrows(InterruptedException.class, a::poll);
                    var packet = a.poll();
                    System.arraycopy(packet.data(), 0, x, 0, packet.data().length);
                    r = null;
                    var s = b.encode(input, offset, y, 0, 1276);
                    assertArrayEquals(Arrays.copyOf(y, s.bytes()), packet.data(), "packet " + p);
                } else {
                    r = p % 3 == 1 ? a.encode(input, offset, x, 0, 1276) : a.encode(floats, 0, x, 0, 1276);
                    var s = b.encode(input, offset, y, 0, 1276);
                    assertSame(s, r, "packet " + p);
                    assertArrayEquals(Arrays.copyOf(y, s.bytes()), Arrays.copyOf(x, r.bytes()), "packet " + p);
                }
                assertEquals(b.finalRange(), a.finalRange(), "packet " + p);
            }
        }

        @Test
        @DisplayName("interrupts from another thread at any time leave the packets as without them")
        void interruptedFromAnotherThread() throws Exception {
            var stream = fixture("fec-speech");
            var input = stream.input();
            var options = Recipe.load("fec-speech").options();
            var want = stream.packets();
            var frame = options.frameDurationMillis() * 16;
            var got = new ArrayList<byte[]>();
            var failure = new Throwable[1];
            var interrupts = new int[1];
            var done = new AtomicBoolean();
            var worker = Thread.ofPlatform().start(() -> {
                try {
                    var e = new MlowEncoder(options);
                    var out = new byte[1276];
                    var block = new AudioBuffer(ChannelLayout.MONO, 16000, frame);
                    for (var p = 0; p < want.size(); ) {
                        try {
                            if (p % 2 == 0) {
                                var r = e.encode(input, p * frame, out, 0, 1276);
                                got.add(Arrays.copyOf(out, r.bytes()));
                                p++;
                            } else {
                                for (var i = 0; i < frame; i++) {
                                    block.plane(0)[i] = input[p * frame + i] * 0x1p-15f;
                                }
                                block.setFrames(frame);
                                e.encode(block);
                                Packet packet;
                                while (true) {
                                    try {
                                        packet = e.poll();
                                        break;
                                    } catch (InterruptedException retry) {
                                        interrupts[0]++;
                                    }
                                }
                                got.add(packet.data());
                                p++;
                            }
                        } catch (InterruptedException retry) {
                            interrupts[0]++;
                        }
                    }
                } catch (Throwable t) {
                    failure[0] = t;
                } finally {
                    done.set(true);
                }
            });
            var random = new java.util.Random(3);
            while (!done.get()) {
                worker.interrupt();
                Thread.sleep(0, random.nextInt(200_000));
            }
            worker.join();
            if (failure[0] != null) {
                throw new AssertionError(failure[0]);
            }
            assertTrue(interrupts[0] > 0, "no call was interrupted");
            assertEquals(want.size(), got.size());
            for (var p = 0; p < want.size(); p++) {
                assertArrayEquals(want.get(p), got.get(p), "packet " + p);
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"fec-speech", "wb16k-speech-dtx", "trunk-fecfix-cx1", "enc-exc-mix"})
        @DisplayName("copyFrom checkpoints the coding state, the live settings and the buffered samples")
        void checkpoint(String name) throws Exception {
            var stream = fixture(name);
            var recipe = Recipe.load(name);
            var e = new MlowEncoder(recipe.options());
            // Another history and other options: the copy must carry everything.
            var copy = new MlowEncoder(recipe.options().toBuilder().complexity(0).dtx(false).inbandFec(true)
                    .packetLossPercent(30).bitrate(6000).build());
            var input = stream.input();
            var frame = e.frameSize();
            var out = new byte[1276];
            var packets = stream.packets();
            var block = new AudioBuffer(ChannelLayout.MONO, 16000, frame);
            for (var p = 0; p < packets.size(); p++) {
                recipe.applyScheduled(e, p);
                if (p % 5 == 3) {
                    copy.encode(input, 0, out, 0, 1276);
                    copy.copyFrom(e);
                    var r = copy.encode(input, p * frame, out, 0, 1276);
                    assertArrayEquals(packets.get(p), Arrays.copyOf(out, r.bytes()), name + " packet " + p);
                    assertEquals(stream.encoderRanges().get(p), copy.finalRange(), name + " packet " + p);
                    e.copyFrom(copy);
                    continue;
                }
                if (p % 5 == 4) {
                    // Buffered samples travel with the copy.
                    for (var i = 0; i < frame; i++) {
                        block.plane(0)[i] = input[p * frame + i] * 0x1p-15f;
                    }
                    block.setFrames(frame);
                    e.encode(block);
                    copy.copyFrom(e);
                    assertArrayEquals(packets.get(p), copy.poll().data(), name + " packet " + p);
                    assertEquals(stream.encoderRanges().get(p), copy.finalRange(), name + " packet " + p);
                    e.copyFrom(copy);
                    assertNull(e.poll());
                    continue;
                }
                var r = e.encode(input, p * frame, out, 0, 1276);
                assertArrayEquals(packets.get(p), Arrays.copyOf(out, r.bytes()), name + " packet " + p);
            }
            assertThrows(IllegalArgumentException.class, () -> e.copyFrom(new MlowEncoder(
                    MlowEncoderOptions.builder().frameDurationMillis(recipe.frameMs() == 20 ? 60 : 20).build())));
            // The same frame size at another input rate: 60 ms at 16 kHz and 20 ms at 48 kHz are 960 samples.
            var sixty = new MlowEncoder(MlowEncoderOptions.builder().frameDurationMillis(60).build());
            assertThrows(IllegalArgumentException.class, () -> sixty.copyFrom(new MlowEncoder(
                    MlowEncoderOptions.builder().sampleRate(48000).frameDurationMillis(20).build())));
        }

        @Test
        @DisplayName("reset codes like a new encoder with the live settings")
        void reset() throws Exception {
            var stream = fixture("wb16k-speech-cx1");
            var input = stream.input();
            var e = new MlowEncoder(MlowEncoderOptions.builder().complexity(5).dtx(false).build());
            var out = new byte[1276];
            for (var p = 0; p < 10; p++) {
                e.encode(input, p * 960, out, 0, 1276);
            }
            e.setComplexity(9);
            e.setDtx(true);
            e.setBitrate(16000);
            e.reset();
            assertEquals(0, e.finalRange());
            var fresh = new MlowEncoder(MlowEncoderOptions.builder().complexity(9).dtx(true).bitrate(16000).build());
            var reference = fixture("wb16k-speech-dtx");
            e.reset();
            var x = new byte[1276];
            for (var p = 0; p < reference.packets().size(); p++) {
                var r = e.encode(reference.input(), p * 960, out, 0, 1276);
                var s = fresh.encode(reference.input(), p * 960, x, 0, 1276);
                assertArrayEquals(reference.packets().get(p), Arrays.copyOf(out, r.bytes()), "packet " + p);
                assertArrayEquals(Arrays.copyOf(x, s.bytes()), Arrays.copyOf(out, r.bytes()), "packet " + p);
            }
        }

        @Test
        @DisplayName("bad arguments are rejected before any effect")
        void arguments() throws Exception {
            var e = new MlowEncoder();
            var pcm = new short[960];
            var out = new byte[1276];
            assertThrows(IllegalArgumentException.class, () -> e.encode(pcm, 0, out, 0, 1));
            assertThrows(IllegalArgumentException.class, () -> e.encode(new float[960], 0, out, 0, 0));
            assertThrows(IndexOutOfBoundsException.class, () -> e.encode(pcm, 1, out, 0, 1276));
            assertThrows(IndexOutOfBoundsException.class, () -> e.encode(new short[959], 0, out, 0, 1276));
            assertThrows(IndexOutOfBoundsException.class, () -> e.encode(pcm, 0, out, 1, 1276));
            assertThrows(IndexOutOfBoundsException.class, () -> e.encode(pcm, -1, out, 0, 1276));
            assertThrows(IllegalArgumentException.class, () -> e.setBitrate(0));
            assertThrows(IllegalArgumentException.class, () -> e.setBitrate(51001));
            assertThrows(IllegalArgumentException.class, () -> e.setTargetBitrate(0));
            assertThrows(IllegalArgumentException.class, () -> e.setTargetBitrate(51001));
            assertThrows(IllegalArgumentException.class, () -> e.setTargetBitrate(1L << 40));
            assertThrows(IllegalArgumentException.class, () -> e.setComplexity(11));
            assertThrows(IllegalArgumentException.class, () -> e.setComplexity(-1));
            assertThrows(IllegalArgumentException.class, () -> e.setPacketLossPercent(101));
            assertThrows(IllegalArgumentException.class, () -> e.setFecBitrate(4499));
            assertThrows(IllegalArgumentException.class, () -> e.setFecBitrate(30001));
            assertThrows(IllegalArgumentException.class, () -> e.setDtxHangoverMillis(0));
            assertThrows(IllegalArgumentException.class, () -> e.setDtxHangoverMillis(201));
            assertThrows(IllegalArgumentException.class, () -> e.setVadThreshold(101));
            assertThrows(IllegalArgumentException.class, () -> e.setVadNonBinary(-1));
            assertThrows(IllegalArgumentException.class, () -> e.setVadHighpassSharpness(101));
            assertThrows(IllegalArgumentException.class, () -> e.setSubframeImportance(301));
            assertThrows(IllegalArgumentException.class, () -> MlowEncoderOptions.builder().frameDurationMillis(40));
            assertThrows(IllegalArgumentException.class, () -> MlowEncoderOptions.builder().bitrate(51001));
            assertThrows(IllegalArgumentException.class, () -> MlowEncoderOptions.builder().fecBitrate(100));
            assertThrows(NullPointerException.class, () -> new MlowEncoder(null));
            assertThrows(IllegalArgumentException.class,
                    () -> new MlowEncodeResult(2, MlowEncodeResult.Kind.NONE, false));
            assertThrows(IllegalArgumentException.class,
                    () -> new MlowEncodeResult(9, MlowEncodeResult.Kind.COMFORT_NOISE, true));
            assertSame(MlowEncoderOptions.defaults(), e.options());
            assertEquals(MlowEncoderOptions.defaults(), MlowEncoderOptions.defaults().toBuilder().build());
            assertEquals(1276, MlowEncoder.maxPacketBytes());
            assertEquals(0, e.finalRange());
            // Nothing above changed the encoder: it codes like a new one (with the recipe's DTX).
            var reference = fixture("wa-default-speech");
            e.setDtx(true);
            var r = e.encode(reference.input(), 0, out, 0, 1276);
            assertArrayEquals(reference.packets().get(0), Arrays.copyOf(out, r.bytes()));
        }

        @Test
        @DisplayName("WhatsApp's defaults: complexity 1, automatic bitrate, 60 ms frames")
        void defaults() throws Exception {
            var d = MlowEncoderOptions.defaults();
            assertEquals(60, d.frameDurationMillis());
            assertTrue(d.bitrate().isEmpty());
            assertEquals(1, d.complexity());
            assertEquals(60, d.dtxHangoverMillis());
            assertEquals(5, d.vadThreshold());
            assertEquals(20, d.subframeImportance());
            assertEquals(16000, d.sampleRate());
            assertEquals(960, new MlowEncoder().frameSize());
            assertEquals(80, new MlowEncoder().delay());
        }

        @Test
        @DisplayName("the input rate: the five rates, the frame size and delay at each, others rejected")
        void sampleRates() throws Exception {
            var rates = new int[] {8000, 12000, 16000, 24000, 48000};
            var delays = new int[] {51, 67, 80, 142, 266};
            for (var i = 0; i < rates.length; i++) {
                var options = MlowEncoderOptions.builder().sampleRate(rates[i]).frameDurationMillis(20).build();
                assertEquals(rates[i], options.sampleRate());
                assertEquals(options, options.toBuilder().build());
                assertEquals(options.hashCode(), options.toBuilder().build().hashCode());
                assertTrue(options.toString().contains("sampleRate=" + rates[i]));
                var e = new MlowEncoder(options);
                assertEquals(rates[i], e.sampleRate());
                assertEquals(rates[i] / 50, e.frameSize());
                assertEquals(delays[i], e.delay());
            }
            assertFalse(MlowEncoderOptions.builder().sampleRate(48000).build().equals(MlowEncoderOptions.defaults()));
            for (var bad : new int[] {0, -16000, 11025, 22050, 32000, 44100, 96000}) {
                assertThrows(IllegalArgumentException.class, () -> MlowEncoderOptions.builder().sampleRate(bad));
            }
        }

        @Test
        @DisplayName("the input channels: stereo layout and interleaved frames, others rejected, no automatic bitrate"
                + " for stereo at 48 kHz")
        void channels() throws Exception {
            var stereo = MlowEncoderOptions.builder().channels(2).frameDurationMillis(20).build();
            assertEquals(2, stereo.channels());
            assertEquals(1, MlowEncoderOptions.defaults().channels());
            assertEquals(stereo, stereo.toBuilder().build());
            assertFalse(stereo.equals(stereo.toBuilder().channels(1).build()));
            assertTrue(stereo.toString().contains("channels=2"));
            var e = new MlowEncoder(stereo);
            assertEquals(ChannelLayout.STEREO, e.layout());
            assertEquals(320, e.frameSize());
            var out = new byte[1276];
            // a stereo frame takes twice the frame size in samples
            assertThrows(IndexOutOfBoundsException.class, () -> e.encode(new short[639], 0, out, 0, 1276));
            e.encode(new short[640], 0, out, 0, 1276);
            for (var bad : new int[] {0, 3, -1}) {
                assertThrows(IllegalArgumentException.class, () -> MlowEncoderOptions.builder().channels(bad));
            }
            // the automatic bitrate of stereo at 48 kHz would leave MLow
            assertThrows(IllegalArgumentException.class,
                    () -> MlowEncoderOptions.builder().channels(2).sampleRate(48000).build());
            var wide = new MlowEncoder(MlowEncoderOptions.builder().channels(2).sampleRate(48000).bitrate(40000)
                    .build());
            assertThrows(IllegalStateException.class, wide::setAutomaticBitrate);
            new MlowEncoder(MlowEncoderOptions.builder().channels(2).sampleRate(24000).build()).setAutomaticBitrate();
            var mono = new MlowEncoder(MlowEncoderOptions.builder().frameDurationMillis(20).build());
            assertThrows(IllegalArgumentException.class, () -> mono.copyFrom(e));
            assertThrows(IllegalArgumentException.class, () -> e.copyFrom(mono));
        }

        @ParameterizedTest(name = "{0} Hz")
        @ValueSource(ints = {16000, 24000, 48000})
        @DisplayName("delay: the decoded speech's cross-correlation with the input peaks within a sample of it")
        void delayMeasured(int rate) throws Exception {
            var input = fixture(switch (rate) {
                case 16000 -> "wb16k-speech-nodtx";
                case 24000 -> "trunk-wb24k-cx0";
                default -> "swb48k-speech-dtx";
            }).input();
            var e = new MlowEncoder(MlowEncoderOptions.builder().sampleRate(rate).frameDurationMillis(20)
                    .bitrate(32000).complexity(9).build());
            var d = new MlowDecoder(MlowDecoderOptions.builder().sampleRate(rate).build());
            var frame = e.frameSize();
            var count = input.length / frame;
            // room for the decoder's 120 ms after the last packet
            var output = new short[count * frame + rate * 120 / 1000];
            var packet = new byte[1276];
            for (var p = 0; p < count; p++) {
                var r = e.encode(input, p * frame, packet, 0, packet.length);
                assertEquals(frame, d.decode(packet, 0, r.bytes(), output, p * frame));
            }
            var lag = Delays.correlationPeak(input, output, rate / 50);
            assertTrue(Math.abs(lag - e.delay()) < 1.0, "peak at " + lag + ", delay " + e.delay());
        }

        @ParameterizedTest(name = "{0} Hz")
        @ValueSource(ints = {8000, 12000})
        @DisplayName("delay below 16 kHz: 5 ms and the phase delays of the resamplers to 16 kHz and back")
        void delayDerived(int rate) throws Exception {
            // The encoder's resampler to 16 kHz, then the decoder's back to 8 kHz (none at 16 kHz for 12 kHz input).
            var seconds = 0.005 + Delays.resamplerPhaseDelay(rate, 16000, true)
                    + (rate == 8000 ? Delays.resamplerPhaseDelay(16000, 8000, false) : 0.0);
            assertEquals(Math.round(seconds * rate), new MlowEncoder(MlowEncoderOptions.builder().sampleRate(rate)
                    .build()).delay());
        }
    }

    /** {@return input rates, frame durations and the fixture whose input they code} */
    static Stream<Arguments> tocCases() {
        var out = new ArrayList<Arguments>();
        for (var ms : new int[] {10, 20, 60, 120}) {
            out.add(Arguments.of(16000, ms, "wb16k-speech-dtx"));
            out.add(Arguments.of(48000, ms, "swb48k-speech-dtx"));
        }
        out.add(Arguments.of(8000, 20, "wb16k-speech-dtx"));
        out.add(Arguments.of(12000, 60, "in12k-speech-fec"));
        out.add(Arguments.of(24000, 10, "trunk-wb24k-cx0"));
        return out.stream();
    }

    @ParameterizedTest(name = "{0} Hz, {1} ms")
    @MethodSource("tocCases")
    @DisplayName("every packet's table of contents matches the options and the result")
    void tocs(int rate, int frameMs, String fixture) throws Exception {
        var input = fixture(fixture).input();
        if (rate == 8000) {
            // every other sample of the 16 kHz input: speech with pauses
            var half = new short[input.length / 2];
            for (var i = 0; i < half.length; i++) {
                half[i] = input[2 * i];
            }
            input = half;
        }
        var frame = frameMs * rate / 1000;
        // The bitrate at or below which the encoder picks the low-bitrate layout, without FEC: 500 more in the 32 kHz
        // layout.
        var low = switch (frameMs) {
            case 10 -> 12000;
            case 20 -> 10200;
            default -> 8700;
        } + (rate > 16000 ? 500 : 0);
        var out = new byte[1276];
        var kinds = new HashMap<MlowEncodeResult.Kind, Integer>();
        var redundancy = 0;
        for (var bitrate : new int[] {500, 6000, low, low + 1, 16000, 32000, 51000}) {
            for (var fec = 0; fec < 2; fec++) {
                var e = new MlowEncoder(MlowEncoderOptions.builder().sampleRate(rate).frameDurationMillis(frameMs)
                        .bitrate(bitrate).complexity(bitrate % 11).dtx(bitrate % 3 != 0).inbandFec(fec == 1)
                        .packetLossPercent(20).build());
                assertEquals(frame, e.frameSize());
                for (var p = 0; (p + 1) * frame <= input.length; p++) {
                    var r = e.encode(input, p * frame, out, 0, 1276);
                    var where = bitrate + " bit/s, FEC " + fec + ", packet " + p;
                    checkToc(out, 0, r, rate, frameMs, where);
                    kinds.merge(r.kind(), 1, Integer::sum);
                    if (fec == 0) {
                        assertFalse(MlowToc.hasRedundancy(out[0]), where);
                        assertEquals(bitrate <= low, MlowToc.isLowBitrate(out[0]), where + " low bitrate");
                    } else if (MlowToc.hasRedundancy(out[0])) {
                        redundancy++;
                    }
                }
            }
        }
        assertEquals(3, kinds.size(), "every kind of packet: " + kinds);
        assertTrue(redundancy > 0, "packets with redundancy");
    }

    @Test
    @DisplayName("encoding allocates nothing once warm, with the settings changing")
    void allocation() throws Exception {
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        assertTrue(threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled(),
                "per-thread allocation counting");
        var input = fixture("wb16k-speech-dtx").input();
        var floats = new float[input.length];
        for (var i = 0; i < input.length; i++) {
            floats[i] = input[i] * 0x1p-15f;
        }
        var encoders = new MlowEncoder[] {
                new MlowEncoder(),
                new MlowEncoder(MlowEncoderOptions.builder().complexity(9).dtx(true).bitrate(16000).build()),
                new MlowEncoder(MlowEncoderOptions.builder().frameDurationMillis(20).complexity(5).inbandFec(true)
                        .packetLossPercent(10).build()),
                new MlowEncoder(MlowEncoderOptions.builder().frameDurationMillis(10).complexity(10).dtx(true)
                        .fecBitrate(6000).inbandFec(true).packetLossPercent(5).bitrate(24000).build()),
                new MlowEncoder(MlowEncoderOptions.builder().frameDurationMillis(120).bitrate(8000).build()),
                new MlowEncoder(MlowEncoderOptions.builder().sampleRate(48000).frameDurationMillis(20).complexity(9)
                        .inbandFec(true).packetLossPercent(10).dtx(true).build()),
                new MlowEncoder(MlowEncoderOptions.builder().sampleRate(24000).frameDurationMillis(10).complexity(8)
                        .bitrate(9000).build()),
                new MlowEncoder(MlowEncoderOptions.builder().sampleRate(8000).frameDurationMillis(60).build()),
                new MlowEncoder(MlowEncoderOptions.builder().sampleRate(12000).frameDurationMillis(20).dtx(true)
                        .build()),
                new MlowEncoder(MlowEncoderOptions.builder().channels(2).frameDurationMillis(20).complexity(9)
                        .inbandFec(true).packetLossPercent(10).bitrate(32000).build()),
                new MlowEncoder(MlowEncoderOptions.builder().channels(2).sampleRate(48000).frameDurationMillis(10)
                        .bitrate(24000).build())};
        var checkpoint = new MlowEncoder();
        var out = new byte[1276];
        Runnable run = () -> {
            try {
                for (var e : encoders) {
                    e.reset();
                    // interleaved samples per frame
                    var frame = e.frameSize() * e.options().channels();
                    for (var p = 0; (p + 1) * frame <= input.length; p++) {
                        switch (p % 9) {
                            case 2 -> e.setBitrate(6000 + 1000 * (p % 20) + (e.options().channels() - 1) * 12000);
                            case 4 -> e.setComplexity(p % 11);
                            case 5 -> e.setDtx(p % 2 == 0);
                            case 6 -> e.setVadThreshold(p % 30);
                            case 7 -> e.setInbandFec(p % 4 < 2);
                            case 8 -> {
                                // stereo at 48 kHz takes an explicit bitrate
                                if (e.options().channels() == 1 || e.sampleRate() != 48000) {
                                    e.setAutomaticBitrate();
                                }
                            }
                            default -> {
                            }
                        }
                        if (p % 2 == 0) {
                            e.encode(input, p * frame, out, 0, 1276);
                        } else {
                            e.encode(floats, p * frame, out, 0, 1276);
                        }
                        if (e.sampleRate() == 16000 && frame == 960 && p % 13 == 5) {
                            checkpoint.copyFrom(e);
                        }
                    }
                }
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        };
        for (var i = 0; i < 3; i++) {
            run.run();
        }
        var id = Thread.currentThread().threadId();
        // The least of three rounds: a round may count a one-off of the JVM's own, such as the objects a
        // deoptimization rematerializes, while a codec allocation shows in every round (and in the JMH gate, which
        // runs without escape analysis).
        var least = Long.MAX_VALUE;
        for (var round = 0; round < 3 && least > 0; round++) {
            var before = threads.getThreadAllocatedBytes(id);
            run.run();
            least = Math.min(least, threads.getThreadAllocatedBytes(id) - before);
        }
        assertEquals(0, least, "bytes allocated");
    }

    @Test
    @DisplayName("a warm encoder allocates nothing after a bitrate change, for packet lengths it never made before")
    void allocationAfterBitrateChange() throws Exception {
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        var input = fixture("wb16k-speech-dtx").input();
        var e = new MlowEncoder(MlowEncoderOptions.builder().bitrate(8000).build());
        var out = new byte[1276];
        var lengths = new java.util.BitSet();
        for (var p = 0; p < 20; p++) {
            lengths.set(e.encode(input, p * 960, out, 0, 1276).bytes());
        }
        e.setBitrate(51000);
        var id = Thread.currentThread().threadId();
        var fresh = 0;
        var bytes = 0L;
        for (var p = 20; (p + 1) * 960 <= input.length; p++) {
            var before = threads.getThreadAllocatedBytes(id);
            var n = e.encode(input, p * 960, out, 0, 1276).bytes();
            bytes += threads.getThreadAllocatedBytes(id) - before;
            fresh += lengths.get(n) ? 0 : 1;
            lengths.set(n);
        }
        assertTrue(fresh > 0, "no new packet length");
        assertEquals(0, bytes, "bytes allocated");
    }
}
