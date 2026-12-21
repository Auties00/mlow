package com.github.auties00.mlow;

import com.github.auties00.mlow.fixtures.FixtureStream;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.management.ManagementFactory;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("MlowDecoder")
class MlowDecoderTest {
    // Decodes a pass through the array methods: packets with decode, lost ones with conceal or, where the pass
    // recovered them, with recover from the next packet.
    private static void arrayPass(String recipe, String passName, int mode, boolean floats) throws Exception {
        arrayPass(recipe, passName, mode, floats, 16000);
    }

    private static void arrayPass(String recipe, String passName, int mode, boolean floats, int rate)
            throws Exception {
        arrayPass(recipe, passName, mode, floats, rate, 24000);
    }

    private static void arrayPass(String recipe, String passName, int mode, boolean floats, int rate, int cutoff)
            throws Exception {
        arrayPass(recipe, passName, floats,
                MlowDecoderOptions.builder().postfilterMode(mode).sampleRate(rate).cutoff(cutoff).build());
    }

    private static void arrayPass(String recipe, String passName, boolean floats, MlowDecoderOptions options)
            throws Exception {
        var stream = MlowEncoderTest.fixture(recipe);
        // The fixture's decoders give the output channels.
        options = options.toBuilder().channels(stream.decoderChannels()).build();
        var channels = options.channels();
        var pass = stream.passes().get(options.sampleRate() + " " + passName);
        assertTrue(pass != null, recipe + " has no pass " + options.sampleRate() + " " + passName);
        var decoder = new MlowDecoder(options);
        var span = pass.outputs().getFirst().pcm().length / channels;
        var shorts = new short[5760 * channels];
        var pcm = new float[5760 * channels];
        for (var p = 0; p < stream.packets().size(); p++) {
            var want = pass.outputs().get(p).pcm();
            int n;
            var output = pass.outputs().get(p);
            if (output.lost()) {
                // A loss can span less than a packet.
                span = want.length / channels;
                if (output.recovered()) {
                    var next = stream.packets().get(p + 1);
                    n = floats ? decoder.recover(next, 0, next.length, pcm, 0, span)
                            : decoder.recover(next, 0, next.length, shorts, 0, span);
                } else {
                    n = floats ? decoder.conceal(pcm, 0, span) : decoder.conceal(shorts, 0, span);
                }
            } else {
                var packet = stream.packets().get(p);
                n = floats ? decoder.decode(packet, 0, packet.length, pcm, 0)
                        : decoder.decode(packet, 0, packet.length, shorts, 0);
            }
            assertEquals(want.length, n * channels, recipe + " packet " + p);
            for (var i = 0; i < want.length; i++) {
                if (floats) {
                    assertEquals(Float.floatToRawIntBits(want[i] * 0x1p-15f), Float.floatToRawIntBits(pcm[i]),
                            recipe + " packet " + p + " sample " + i);
                } else {
                    assertEquals(want[i], shorts[i], recipe + " packet " + p + " sample " + i);
                }
            }
        }
    }

    @Nested
    @DisplayName("array methods")
    class Arrays16 {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"wb16k-speech-dtx:plain", "wb16k-speech-dtx:every 7 3", "lr8k-speech-dtx:every 7 3",
                "f120-speech-dtx:every 5 2", "f20-speech-dtx:every 7 3", "f10-wb-speech:every 7 3",
                "f10-lr-speech:plain", "f20-lr-speech:every 7 3", "wb24k-mixed-dtx:random 5 10",
                "fec-speech:fec 7 3", "fec-speech:every 7 3", "wb16k-silence-dtx:every 7 3"})
        @DisplayName("16-bit samples equal the module's")
        void shorts(String spec) throws Exception {
            var colon = spec.indexOf(':');
            arrayPass(spec.substring(0, colon), spec.substring(colon + 1), 3, false);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"wb16k-speech-dtx:every 7 3", "fec-speech:fec 7 3", "lr8k-speech-dtx:every 7 3"})
        @DisplayName("float samples are the module's times 2^-15")
        void floats(String spec) throws Exception {
            var colon = spec.indexOf(':');
            arrayPass(spec.substring(0, colon), spec.substring(colon + 1), 3, true);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"rates-wb16k:8000", "rates-wb16k:24000", "rates-wb16k:48000", "rates-lr8k:8000",
                "rates-lr8k:24000", "rates-lr8k:48000"})
        @DisplayName("the other output rates equal the module's resampled output, plain and with losses")
        void rates(String spec) throws Exception {
            var colon = spec.indexOf(':');
            var rate = Integer.parseInt(spec.substring(colon + 1));
            arrayPass(spec.substring(0, colon), "plain", 3, false, rate);
            arrayPass(spec.substring(0, colon), "every 7 3", 3, false, rate);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"gaps-wb16k:16000:gaps 7 0 2.5,5,7.5,10,15,25,45,60,120",
                "gaps-wb16k:48000:gaps 7 0 2.5,5,7.5,10,15,25,45,60,120", "gaps-f10-wb:16000:gaps 7 3 20,5,15,30"})
        @DisplayName("lost spans of other durations than the packet's, and before the first packet")
        void gaps(String spec) throws Exception {
            var f = spec.split(":");
            var stream = FixtureStream.load(f[0]);
            var rate = Integer.parseInt(f[1]);
            var pass = stream.passes().get(rate + " " + f[2]);
            var decoder = new MlowDecoder(MlowDecoderOptions.builder().sampleRate(rate).build());
            var pcm = new short[5760];
            for (var p = 0; p < stream.packets().size(); p++) {
                var output = pass.outputs().get(p);
                var want = output.pcm();
                int n;
                if (output.lost()) {
                    n = decoder.conceal(pcm, 0, want.length);
                } else {
                    var packet = stream.packets().get(p);
                    n = decoder.decode(packet, 0, packet.length, pcm, 0);
                }
                assertEquals(want.length, n, "packet " + p);
                for (var i = 0; i < n; i++) {
                    assertEquals(want[i], pcm[i], f[0] + " " + rate + " packet " + p + " sample " + i);
                }
            }
        }

        @ParameterizedTest(name = "mode {0}")
        @ValueSource(ints = {1, 2, 4})
        @DisplayName("the postfilter option equals the module's request 4058")
        void postfilter(int mode) throws Exception {
            arrayPass("pf-lr8k-m" + mode, "every 7 3", mode, false);
            arrayPass("pf-wb16k-m" + mode, "every 7 3", mode, false);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"swb48k-speech-dtx:48000:24000", "swb48k-speech-dtx:16000:24000",
                "cutoff-swb48k-8000:48000:8000", "cutoff-swb48k-8000:16000:8000", "cutoff-swb48k-12000:48000:12000",
                "cutoff-swb48k-12000:16000:12000", "cutoff-swb48k-16000:48000:16000",
                "cutoff-swb48k-16000:16000:16000"})
        @DisplayName("the 32 kHz layout and the cutoff option equal the module's request 4074, plain and with losses")
        void wide(String spec) throws Exception {
            var f = spec.split(":");
            var rate = Integer.parseInt(f[1]);
            var cutoff = Integer.parseInt(f[2]);
            arrayPass(f[0], "plain", 3, false, rate, cutoff);
            arrayPass(f[0], "every 7 3", 3, false, rate, cutoff);
            arrayPass(f[0], "every 7 3", 3, true, rate, cutoff);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"switch-swb48k:48000:24000:3:every 7 3", "switch-swb48k:24000:24000:3:every 7 3",
                "switch-swb48k:16000:24000:3:every 7 3", "switch-swb48k-12000:48000:12000:3:every 7 3",
                "fec-swb48k:48000:24000:3:fec 7 3", "fec-swb48k:16000:24000:3:fec 7 3",
                "pf-swblr8k-m7:48000:24000:7:every 7 3", "pf-swblr-m7-rates:48000:24000:7:every 7 3"})
        @DisplayName("32 kHz streams with internal rate switches, in-band redundancy and the neural modes")
        void wideStreams(String spec) throws Exception {
            var f = spec.split(":");
            arrayPass(f[0], f[4], Integer.parseInt(f[3]), false, Integer.parseInt(f[1]), Integer.parseInt(f[2]));
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"celt-spike-64k:plain", "celt-spike-64k:every 7 3", "switch-celt-spike:plain",
                "switch-celt-spike:every 7 3"})
        @DisplayName("CELT packets and the switches between MLow and CELT")
        void celt(String spec) throws Exception {
            var colon = spec.indexOf(':');
            arrayPass(spec.substring(0, colon), spec.substring(colon + 1), 3, false);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(ints = {8000, 24000, 48000})
        @DisplayName("CELT and the switches at the other output rates, plain and with losses")
        void celtRates(int rate) throws Exception {
            arrayPass("celt-spike-rates", "plain", 3, false, rate);
            arrayPass("celt-spike-rates", "every 7 3", 3, false, rate);
            arrayPass("celt-spike-rates", "every 7 3", 3, true, rate);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"16000:plain", "16000:every 7 3", "48000:plain", "48000:every 7 3"})
        @DisplayName("CELT redundancy frames at the end of MLow frames, into and out of CELT")
        void redundancy(String spec) throws Exception {
            var colon = spec.indexOf(':');
            arrayPass("redundancy-celt-spike", spec.substring(colon + 1), 3, false,
                    Integer.parseInt(spec.substring(0, colon)));
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"plain", "every 7 3"})
        @DisplayName("CELT redundancy frames past the CELT decoder's 1275 bytes fade from silence")
        void longRedundancy(String pass) throws Exception {
            arrayPass("redundancy-celt-long", pass, 3, false, 48000);
            arrayPass("redundancy-celt-long", pass, 3, true, 48000);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"celt-f5:16000:plain", "celt-f5:16000:gaps 7 3 2.5,5"})
        @DisplayName("CELT in 5 ms frames, with losses shorter than a frame")
        void shortCelt(String spec) throws Exception {
            var f = spec.split(":");
            arrayPass(f[0], f[2], 3, false, Integer.parseInt(f[1]));
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"16000:plain", "16000:gaps 7 3 2.5,5,7.5,10,15", "16000:fec 7 3", "48000:plain",
                "48000:gaps 7 3 2.5,5,7.5,10,15", "48000:fec 7 3"})
        @DisplayName("CELT in 10 ms frames, with losses of 2.5 to 15 ms and recovery from the next packet")
        void celtTen(String spec) throws Exception {
            var colon = spec.indexOf(':');
            var rate = Integer.parseInt(spec.substring(0, colon));
            arrayPass("celt-f10", spec.substring(colon + 1), 3, false, rate);
            arrayPass("celt-f10", spec.substring(colon + 1), 3, true, rate);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"16000:plain", "16000:every 7 3", "16000:fec 7 3", "48000:plain", "48000:every 7 3",
                "48000:fec 7 3"})
        @DisplayName("packets of several frames and padded packets: build nov's packets in constant bitrate, and "
                + "frames framed by hand")
        void severalFrames(String spec) throws Exception {
            var colon = spec.indexOf(':');
            var rate = Integer.parseInt(spec.substring(0, colon));
            for (var recipe : new String[]{"multiframe-cbr", "multiframe-joined"}) {
                arrayPass(recipe, spec.substring(colon + 1), 3, false, rate);
                arrayPass(recipe, spec.substring(colon + 1), 3, true, rate);
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"16000:plain", "16000:every 7 3", "48000:plain", "48000:every 7 3"})
        @DisplayName("payloads 1 to 6 bytes longer, or 1 to 7 bytes shorter, than their frames use")
        void consumption(String spec) throws Exception {
            var colon = spec.indexOf(':');
            arrayPass("consumed-edge", spec.substring(colon + 1), 3, false, Integer.parseInt(spec.substring(0, colon)));
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"16000:plain", "16000:gaps 7 3 2.5,5", "16000:every 7 3", "48000:plain",
                "48000:gaps 7 3 2.5,5", "48000:every 7 3"})
        @DisplayName("CELT in 2.5 ms frames, with losses of 2.5 and 5 ms and of whole packets")
        void celtShortest(String spec) throws Exception {
            var colon = spec.indexOf(':');
            var rate = Integer.parseInt(spec.substring(0, colon));
            arrayPass("celt-f2.5", spec.substring(colon + 1), 3, false, rate);
            arrayPass("celt-f2.5", spec.substring(colon + 1), 3, true, rate);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(ints = {8000, 16000, 24000, 48000})
        @DisplayName("CELT in narrowband, wideband, super-wideband and fullband, plain and with losses")
        void celtBands(int rate) throws Exception {
            arrayPass("celt-bands", "plain", 3, false, rate);
            arrayPass("celt-bands", "every 7 3", 3, false, rate);
            arrayPass("celt-bands", "every 7 3", 3, true, rate);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(ints = {16000, 48000})
        @DisplayName("CELT packets of several frames with padding")
        void celtPadded(int rate) throws Exception {
            arrayPass("celt-padded", "plain", 3, false, rate);
            arrayPass("celt-padded", "every 7 3", 3, false, rate);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(ints = {16000, 48000})
        @DisplayName("stereo CELT, and switches between mono and stereo CELT, decoded to mono")
        void celtStereo(int rate) throws Exception {
            arrayPass("celt-stereo", "plain", 3, false, rate);
            arrayPass("celt-stereo", "every 7 3", 3, false, rate);
            arrayPass("celt-stereo", "every 7 3", 3, true, rate);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"pf-swblr-m7-thr:20000:5000", "pf-swblr-m7-wrap:2147483647:2",
                "pf-swblr-m7-hyst:15000:2000"})
        @DisplayName("mode 7's bitrate and margin options equal the module's requests 4096 and 4098")
        void neuralThresholds(String spec) throws Exception {
            var f = spec.split(":");
            var options = MlowDecoderOptions.builder().sampleRate(48000).postfilterMode(7)
                    .neuralBitrate(Integer.parseInt(f[1])).neuralMargin(Integer.parseInt(f[2])).build();
            arrayPass(f[0], "plain", false, options);
            arrayPass(f[0], "every 7 3", false, options);
            arrayPass(f[0], "every 7 3", true, options);
            if (f[0].endsWith("wrap")) {
                arrayPass(f[0], "gaps 7 3 2.5,7.5,20,5,12.5", false, options);
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"stereo-wb16k", "stereo-wb16k-mono", "stereo-swb48k", "stereo-swb48k-mono",
                "stereo-celt", "stereo-switch-celt", "stereo-pf-m7", "stereo-gaps", "stereo-wb24k-f120", "stereo-in12k",
                "stereo-nb8k", "stereo-multiframe"})
        @DisplayName("two coded MLow channels, mono and stereo output: every pass, 16-bit and float")
        void stereo(String recipe) throws Exception {
            var options = recipe.endsWith("-m7")
                    ? MlowDecoderOptions.builder().postfilterMode(7).neuralBitrate(13250).neuralMargin(1000)
                    : MlowDecoderOptions.builder();
            for (var key : MlowEncoderTest.fixture(recipe).passes().keySet()) {
                var space = key.indexOf(' ');
                var rate = Integer.parseInt(key.substring(0, space));
                arrayPass(recipe, key.substring(space + 1), false, options.sampleRate(rate).build());
                arrayPass(recipe, key.substring(space + 1), true, options.sampleRate(rate).build());
            }
        }

        @ParameterizedTest(name = "mode {0}")
        @ValueSource(ints = {0, 1, 6})
        @DisplayName("the postfilter option on the 32 kHz layout")
        void postfilterWide(int mode) throws Exception {
            arrayPass("pf-swb48k-m" + mode, "every 7 3", mode, false, 48000);
            arrayPass("pf-swb48k-m" + mode, "every 7 3", mode, false, 16000);
        }
    }

    @Nested
    @DisplayName("pull methods")
    class Pull {
        @Test
        @DisplayName("each packet yields one block equal to the array methods' output")
        void blocks() throws Exception {
            var stream = FixtureStream.load("wb16k-speech-dtx");
            var pass = stream.passes().get("16000 every 7 3");
            var decoder = new MlowDecoder();
            for (var p = 0; p < stream.packets().size(); p++) {
                var want = pass.outputs().get(p).pcm();
                if (pass.outputs().get(p).lost()) {
                    assertEquals(want.length, decoder.conceal(want.length));
                } else {
                    decoder.decode(new Packet(0, stream.packets().get(p), 0, 0, Packet.UNKNOWN_DURATION, true));
                }
                var block = decoder.poll();
                assertEquals(want.length, block.frames());
                for (var i = 0; i < want.length; i++) {
                    assertEquals(Float.floatToRawIntBits(want[i] * 0x1p-15f),
                            Float.floatToRawIntBits(block.plane(0)[i]), "packet " + p + " sample " + i);
                }
                assertNull(decoder.poll());
            }
            decoder.finish();
            assertNull(decoder.poll());
        }

        @Test
        @DisplayName("stereo output: each block's planes are the fixture's interleaved samples, left and right")
        void stereoBlocks() throws Exception {
            var stream = FixtureStream.load("stereo-wb16k");
            var pass = stream.passes().get("48000 every 7 3");
            var decoder = new MlowDecoder(MlowDecoderOptions.builder().sampleRate(48000).channels(2).build());
            assertEquals(ChannelLayout.STEREO, decoder.layout());
            for (var p = 0; p < stream.packets().size(); p++) {
                var want = pass.outputs().get(p).pcm();
                if (pass.outputs().get(p).lost()) {
                    assertEquals(want.length / 2, decoder.conceal(want.length / 2));
                } else {
                    decoder.decode(new Packet(0, stream.packets().get(p), 0, 0, Packet.UNKNOWN_DURATION, true));
                }
                var block = decoder.poll();
                assertEquals(want.length / 2, block.frames());
                for (var i = 0; i < want.length / 2; i++) {
                    for (var c = 0; c < 2; c++) {
                        assertEquals(Float.floatToRawIntBits(want[2 * i + c] * 0x1p-15f),
                                Float.floatToRawIntBits(block.plane(c)[i]), "packet " + p + " sample " + i);
                    }
                }
                assertNull(decoder.poll());
            }
        }

        @Test
        @DisplayName("a span over 120 ms is concealed in blocks of at most 120 ms, equal to the array method's output")
        void longSpan() throws Exception {
            var packets = FixtureStream.load("wb16k-speech-dtx").packets();
            var a = new MlowDecoder();
            var b = new MlowDecoder();
            var x = new short[1920];
            for (var p = 0; p < 5; p++) {
                a.decode(new Packet(0, packets.get(p), 0, 0, Packet.UNKNOWN_DURATION, true));
                a.poll();
                a.poll();
                b.decode(packets.get(p), 0, packets.get(p).length, x, 0);
            }
            assertEquals(5000, a.conceal(5000));
            var total = 0;
            for (var block = a.poll(); block != null; block = a.poll()) {
                assertTrue(block.frames() <= 1920);
                b.conceal(x, 0, block.frames());
                for (var i = 0; i < block.frames(); i++) {
                    assertEquals(Float.floatToRawIntBits(x[i] * 0x1p-15f), Float.floatToRawIntBits(block.plane(0)[i]));
                }
                total += block.frames();
            }
            assertEquals(5000, total);
            a.finish();
            assertNull(a.poll());
            a.decode(new Packet(0, packets.get(5), 0, 0, Packet.UNKNOWN_DURATION, true));
            assertEquals(960, a.poll().frames());
        }

        @Test
        @DisplayName("a call before the output is drained fails")
        void drained() throws Exception {
            var stream = FixtureStream.load("wb16k-speech-dtx");
            var decoder = new MlowDecoder();
            decoder.decode(new Packet(0, stream.packets().getFirst(), 0, 0, Packet.UNKNOWN_DURATION, true));
            assertThrows(IllegalStateException.class,
                    () -> decoder.decode(new Packet(0, stream.packets().get(1), 0, 0, 0, true)));
            assertThrows(IllegalStateException.class, () -> decoder.conceal(new short[1920], 0, 960));
            decoder.poll();
            decoder.poll();
            decoder.decode(new Packet(0, stream.packets().get(1), 0, 0, Packet.UNKNOWN_DURATION, true));
        }
    }

    @Nested
    @DisplayName("packets of several frames")
    class SeveralFrames {
        // Frames the module's packets of one frame carry, framed as one packet: a first byte with bits 7 and 1 set
        // and the first frame's rate, layout and duration bits, the count byte, the padding lengths, the lengths of
        // all frames but the last, the frames, then the padding.
        static byte[] join(int padding, byte[]... frames) {
            var out = new java.io.ByteArrayOutputStream();
            out.write(frames[0][0] & 0x3D | 0x82);
            out.write(frames.length | (padding > 0 ? 0x40 : 0));
            if (padding > 0) {
                var left = padding;
                while (left >= 254) {
                    out.write(255);
                    left -= 254;
                }
                out.write(left);
            }
            for (var f = 0; f < frames.length - 1; f++) {
                var size = frames[f].length;
                if (size < 252) {
                    out.write(size);
                } else {
                    out.write(252 + (size - 252 & 3));
                    out.write(size - 252 >> 2);
                }
            }
            for (var frame : frames) {
                out.writeBytes(frame);
            }
            for (var i = 0; i < padding; i++) {
                out.write(i * 37 + 11);
            }
            return out.toByteArray();
        }

        // Decodes a stream twice: one decoder takes every packet alone, the other runs of `group` packets with the
        // same duration joined into one packet (with `padding` bytes); the outputs must be equal sample for sample.
        static void compare(String recipe, int rate, int group, int padding) throws Exception {
            var packets = FixtureStream.load(recipe).packets();
            var options = MlowDecoderOptions.builder().sampleRate(rate).build();
            var single = new MlowDecoder(options);
            var joined = new MlowDecoder(options);
            // Each decode call needs room for 120 ms after its offset.
            var want = new short[2 * 5760];
            var got = new short[5760];
            var framed = 0;
            for (var p = 0; p < packets.size(); ) {
                var run = 1;
                // A packet holds at most 120 ms.
                var most = Math.min(group, 120 / durationMs(packets.get(p)));
                while (run < most && p + run < packets.size() && mlow(packets.get(p + run))
                        && durationMs(packets.get(p + run)) == durationMs(packets.get(p))) {
                    run++;
                }
                if (!mlow(packets.get(p)) || (run == 1 && padding == 0)) {
                    var packet = packets.get(p);
                    var n = single.decode(packet, 0, packet.length, want, 0);
                    assertEquals(n, joined.decode(packet, 0, packet.length, got, 0));
                    assertArrayEquals(Arrays.copyOf(want, n), Arrays.copyOf(got, n), recipe + " packet " + p);
                    p++;
                    continue;
                }
                var n = 0;
                for (var k = 0; k < run; k++) {
                    var packet = packets.get(p + k);
                    n += single.decode(packet, 0, packet.length, want, n);
                }
                var packet = join(padding, packets.subList(p, p + run).toArray(new byte[0][]));
                assertEquals(run, MlowPackets.frames(packet, 0, packet.length));
                assertEquals(n, joined.decode(packet, 0, packet.length, got, 0), recipe + " packets " + p);
                assertArrayEquals(Arrays.copyOf(want, n), Arrays.copyOf(got, n), recipe + " packets " + p);
                framed++;
                p += run;
            }
            assertTrue(framed > 10, recipe + ": " + framed + " packets of several frames");
        }

        private static boolean mlow(byte[] packet) {
            return packet.length > 0 && (packet[0] & 0xFF) < 0xC0;
        }

        private static int durationMs(byte[] packet) {
            return new int[]{10, 20, 60, 120}[(packet[0] >>> 3) & 3];
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"f20-speech-dtx:16000", "f10-wb-speech:16000", "fec-speech:16000",
                "lr8k-speech-dtx:16000", "f10-swb-speech:48000", "f20-swb-speech:24000", "switch-swb48k:48000",
                "redundancy-celt-spike:16000", "wb16k-speech-dtx:8000"})
        @DisplayName("decode to what their frames decode to one packet at a time")
        void frames(String spec) throws Exception {
            var colon = spec.indexOf(':');
            var rate = Integer.parseInt(spec.substring(colon + 1));
            for (var group : new int[]{2, 3, 6}) {
                compare(spec.substring(0, colon), rate, group, 0);
            }
        }

        @ParameterizedTest(name = "{0} bytes")
        @ValueSource(ints = {1, 2, 253, 254, 255, 600})
        @DisplayName("with padding decode to what their frames decode to")
        void padded(int padding) throws Exception {
            compare("f20-speech-dtx", 16000, 1, padding);
            compare("f20-speech-dtx", 16000, 3, padding);
            compare("fec-speech", 16000, 2, padding);
        }
    }

    @Nested
    @DisplayName("contracts")
    class Contracts {
        private static byte[][] packets() throws Exception {
            return FixtureStream.load("wb16k-speech-dtx").packets().toArray(new byte[0][]);
        }

        @Test
        @DisplayName("invalid framing is Malformed and leaves the decoder unchanged")
        void malformed() throws Exception {
            var packets = packets();
            var a = new MlowDecoder();
            var b = new MlowDecoder();
            var x = new short[1920];
            var y = new short[1920];
            for (var p = 0; p < 10; p++) {
                a.decode(packets[p], 0, packets[p].length, x, 0);
                b.decode(packets[p], 0, packets[p].length, y, 0);
            }
            // A multi-frame table of contents (bits 7 and 1) with a frame count of zero.
            assertThrows(MediaException.Malformed.class, () -> a.decode(new byte[]{(byte) 0x92, 0}, 0, 2, x, 0));
            // A packet longer than 120 ms: a count of 3 frames of 60 ms.
            assertThrows(MediaException.Malformed.class,
                    () -> a.decode(new byte[]{(byte) 0x92, 3, 1, 1, 0x50, 0, 0x50, 0, 0x50, 0}, 0, 10, x, 0));
            for (var p = 10; p < packets.length; p++) {
                var n = a.decode(packets[p], 0, packets[p].length, x, 0);
                assertEquals(n, b.decode(packets[p], 0, packets[p].length, y, 0));
                assertArrayEquals(Arrays.copyOf(y, n), Arrays.copyOf(x, n), "packet " + p);
            }
        }

        @Test
        @DisplayName("recovering from a malformed CELT packet is Malformed and leaves the decoder unchanged")
        void malformedCelt() throws Exception {
            var packets = FixtureStream.load("switch-celt-spike").packets().toArray(new byte[0][]);
            var a = new MlowDecoder();
            var b = new MlowDecoder();
            var x = new short[1920];
            var y = new short[1920];
            for (var p = 0; p < 40; p++) {
                a.decode(packets[p], 0, packets[p].length, x, 0);
                b.decode(packets[p], 0, packets[p].length, y, 0);
            }
            // The module's CELT framing: several frames without a header, with a count of zero, a length past the
            // end, a payload three equal frames cannot split, padding past the end; one frame over 1275 bytes.
            var longFrame = new byte[1277];
            longFrame[0] = (byte) 0xC0;
            var crafted = new byte[][]{{(byte) 0xC1}, {(byte) 0xC1, 0}, {(byte) 0xC1, (byte) 0x83, 9, 1},
                    {(byte) 0xC1, 3, 1}, {(byte) 0xC1, 0x42}, longFrame};
            for (var packet : crafted) {
                assertThrows(MediaException.Malformed.class,
                        () -> a.recover(packet, 0, packet.length, x, 0, 320), () -> Arrays.toString(packet));
            }
            for (var p = 40; p < packets.length; p++) {
                var n = a.decode(packets[p], 0, packets[p].length, x, 0);
                assertEquals(n, b.decode(packets[p], 0, packets[p].length, y, 0));
                assertArrayEquals(Arrays.copyOf(y, n), Arrays.copyOf(x, n), "packet " + p);
            }
        }

        @Test
        @DisplayName("a packet of two coded MLow channels decodes, to mono and to stereo")
        void twoChannels() throws Exception {
            var packet = MlowEncoderTest.fixture("stereo-wb16k").packets().getFirst();
            assertEquals(2, MlowToc.channels(packet[0]));
            var mono = new short[1920];
            assertEquals(320, new MlowDecoder().decode(packet, 0, packet.length, mono, 0));
            var stereo = new short[3840];
            assertEquals(320, new MlowDecoder(MlowDecoderOptions.builder().channels(2).build())
                    .decode(packet, 0, packet.length, stereo, 0));
            for (var i = 0; i < 320; i++) {
                assertEquals((short) ((stereo[2 * i] + stereo[2 * i + 1] + 1) / 2), mono[i], "sample " + i);
            }
        }

        @Test
        @DisplayName("a frame table of contents announcing several frames is Malformed")
        void severalFramesFrame() throws Exception {
            var decoder = new MlowDecoder();
            var pcm = new short[1920];
            var packet = new byte[]{(byte) 0x8e, 0x01, (byte) 0x96, (byte) 0xec, 0x4d, (byte) 0xc2, (byte) 0xd9, 0x3c};
            assertThrows(MediaException.Malformed.class, () -> decoder.decode(packet, 0, packet.length, pcm, 0));
        }

        @Test
        @DisplayName("crafted frames the module would misread are Malformed, with no effect")
        void crafted() throws Exception {
            var decoder = new MlowDecoder(MlowDecoderOptions.builder().sampleRate(48000).build());
            var pcm = new short[5760];
            var longFrame = new byte[40];
            var head = new byte[]{(byte) 0x8a, 0x01, 0x5a, (byte) 0x96, (byte) 0xec, 0x61, (byte) 0xac, 0x01, 0x3d,
                    0x28, (byte) 0xa9, (byte) 0xdc, 0x29, 0x0d, (byte) 0xda, (byte) 0x92, (byte) 0x97, 0x19,
                    (byte) 0xcd, 0x6c, (byte) 0x89, 0x75, (byte) 0xfa, 0x7f};
            System.arraycopy(head, 0, longFrame, 0, head.length);
            assertThrows(MediaException.Malformed.class,
                    () -> decoder.recover(longFrame, 0, longFrame.length, pcm, 0, 5760));
            var celtInside = new byte[]{(byte) 0x9e, 0x01, (byte) 0xd4, 0x4e, (byte) 0xd5, 0x68};
            assertThrows(MediaException.Malformed.class,
                    () -> decoder.decode(celtInside, 0, celtInside.length, pcm, 0));
        }

        @Test
        @DisplayName("concealment before the first packet is silence and leaves the state untouched")
        void concealFirst() throws Exception {
            var packets = packets();
            var a = new MlowDecoder();
            var b = new MlowDecoder();
            var x = new short[1920];
            var y = new short[1920];
            Arrays.fill(x, (short) 1);
            assertEquals(960, a.conceal(x, 0, 960));
            for (var i = 0; i < 960; i++) {
                assertEquals(0, x[i]);
            }
            a.decode(new Packet(0, new byte[0], 0, 0, Packet.UNKNOWN_DURATION, true));
            var block = a.poll();
            for (var i = 0; i < block.frames(); i++) {
                assertEquals(0.0f, block.plane(0)[i]);
            }
            assertNull(a.poll());
            for (var p = 0; p < packets.length; p++) {
                var n = a.decode(packets[p], 0, packets[p].length, x, 0);
                assertEquals(n, b.decode(packets[p], 0, packets[p].length, y, 0));
                assertArrayEquals(Arrays.copyOf(y, n), Arrays.copyOf(x, n), "packet " + p);
            }
        }

        @Test
        @DisplayName("an interrupted call has no effect")
        void interrupted() throws Exception {
            var packets = packets();
            var a = new MlowDecoder();
            var b = new MlowDecoder();
            var x = new short[1920];
            var y = new short[1920];
            for (var p = 0; p < packets.length; p++) {
                var packet = packets[p];
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, () -> a.decode(packet, 0, packet.length, x, 0));
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, () -> a.conceal(x, 0, 960));
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, () -> a.recover(packet, 0, packet.length, x, 0, 960));
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, () -> a.conceal(960));
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, a::finish);
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, a::poll);
                assertTrue(!Thread.currentThread().isInterrupted());
                if (p == 3) {
                    // A poll interrupted while a block is due leaves it due.
                    var c = new MlowDecoder();
                    c.decode(new Packet(0, packet, 0, 0, Packet.UNKNOWN_DURATION, true));
                    Thread.currentThread().interrupt();
                    assertThrows(InterruptedException.class, c::poll);
                    assertEquals(want(packets, 3), c.poll().frames());
                }
                var n = a.decode(packet, 0, packet.length, x, 0);
                assertEquals(n, b.decode(packet, 0, packet.length, y, 0));
                assertArrayEquals(Arrays.copyOf(y, n), Arrays.copyOf(x, n), "packet " + p);
            }
        }

        @Test
        @DisplayName("copyFrom checkpoints the state")
        void checkpoint() throws Exception {
            var packets = packets();
            var a = new MlowDecoder();
            var b = new MlowDecoder();
            var x = new short[1920];
            var y = new short[1920];
            for (var p = 0; p < packets.length; p++) {
                if (p == 15) {
                    b.copyFrom(a);
                }
                var n = a.decode(packets[p], 0, packets[p].length, x, 0);
                if (p >= 15) {
                    assertEquals(n, b.decode(packets[p], 0, packets[p].length, y, 0));
                    assertArrayEquals(Arrays.copyOf(x, n), Arrays.copyOf(y, n), "packet " + p);
                }
            }
        }

        @Test
        @DisplayName("bad arguments are rejected before any effect")
        void arguments() {
            var decoder = new MlowDecoder();
            assertThrows(IllegalArgumentException.class, () -> decoder.decode(new byte[1], 0, 0, new short[1920], 0));
            assertThrows(IllegalArgumentException.class, () -> decoder.conceal(new short[1920], 0, 50));
            assertThrows(IllegalArgumentException.class, () -> decoder.conceal(new short[4000], 0, 1960));
            assertThrows(IndexOutOfBoundsException.class, () -> decoder.decode(new byte[3], 0, 3, new short[100], 0));
            assertThrows(IllegalArgumentException.class, () -> MlowDecoderOptions.builder().sampleRate(44100));
            assertThrows(IllegalArgumentException.class, () -> MlowDecoderOptions.builder().postfilterMode(8));
            assertThrows(IllegalArgumentException.class, () -> MlowDecoderOptions.builder().cutoff(20000));
            assertThrows(IllegalArgumentException.class, () -> MlowDecoderOptions.builder().neuralBitrate(-1));
            assertThrows(IllegalArgumentException.class, () -> MlowDecoderOptions.builder().neuralMargin(-1));
            var neural = MlowDecoderOptions.builder().neuralBitrate(20000).neuralMargin(5000).build();
            assertEquals(neural, neural.toBuilder().build());
            assertEquals(neural.hashCode(), neural.toBuilder().build().hashCode());
            assertTrue(!neural.equals(MlowDecoderOptions.defaults()));
            assertTrue(!neural.equals(neural.toBuilder().neuralMargin(2000).build()));
            assertEquals(15000, MlowDecoderOptions.defaults().neuralBitrate());
            assertEquals(2000, MlowDecoderOptions.defaults().neuralMargin());
            assertThrows(IllegalArgumentException.class, () -> new MlowDecoder(neural).copyFrom(decoder));
            assertSame(MlowDecoderOptions.defaults(), new MlowDecoder().options());
        }
    }

    private static int want(byte[][] packets, int p) throws Exception {
        return MlowPackets.duration(packets[p], 0, packets[p].length, 16000);
    }

    @Test
    @DisplayName("decoding, concealing and recovering allocate nothing once warm")
    void allocation() throws Exception {
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        assertTrue(threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled(),
                "per-thread allocation counting");
        var stream = FixtureStream.load("fec-speech");
        var packets = stream.packets().toArray(new byte[0][]);
        var wideband = new MlowDecoder(MlowDecoderOptions.builder().postfilterMode(1).build());
        var fullband = new MlowDecoder(MlowDecoderOptions.builder().postfilterMode(1).sampleRate(48000).build());
        var pulled = new MlowDecoder();
        var decoders = new MlowDecoder[]{wideband, fullband};
        // The 32 kHz layout, through the upsampler and through the resampler with the cutoff's low-pass, with
        // 16 kHz packets mixed in (internal rate changes both ways).
        var wide = FixtureStream.load("swb48k-speech-dtx").packets().toArray(new byte[0][]);
        var upsampled = new MlowDecoder(MlowDecoderOptions.builder().postfilterMode(1).sampleRate(48000).build());
        var lowpassed = new MlowDecoder(MlowDecoderOptions.builder().postfilterMode(0).cutoff(12000).build());
        var wideDecoders = new MlowDecoder[]{upsampled, lowpassed};
        // CELT packets, the switches and redundancy frames, with CELT concealment.
        var celt = FixtureStream.load("redundancy-celt-spike").packets().toArray(new byte[0][]);
        var celtDecoders = new MlowDecoder[]{new MlowDecoder(),
                new MlowDecoder(MlowDecoderOptions.builder().sampleRate(48000).build())};
        // Two coded channels into stereo and mono output, with the switches between one and two, and stereo CELT.
        var stereo = FixtureStream.load("stereo-switch-celt").packets().toArray(new byte[0][]);
        var stereoDecoders = new MlowDecoder[]{
                new MlowDecoder(MlowDecoderOptions.builder().sampleRate(48000).channels(2).build()),
                new MlowDecoder(MlowDecoderOptions.builder().channels(2).postfilterMode(7).build()),
                new MlowDecoder(MlowDecoderOptions.builder().sampleRate(24000).build())};
        var stereoPulled = new MlowDecoder(MlowDecoderOptions.builder().channels(2).build());
        var stereoWrapped = new Packet[stereo.length];
        for (var p = 0; p < stereo.length; p++) {
            stereoWrapped[p] = new Packet(0, stereo[p], 0, 0, Packet.UNKNOWN_DURATION, true);
        }
        var pcm = new short[2 * 5760];
        var floats = new float[2 * 5760];
        var wrapped = new Packet[packets.length];
        for (var p = 0; p < packets.length; p++) {
            wrapped[p] = new Packet(0, packets[p], 0, 0, Packet.UNKNOWN_DURATION, true);
        }
        Runnable run = () -> {
            try {
                for (var p = 0; p + 1 < packets.length; p++) {
                    for (var decoder : decoders) {
                        var span = decoder.sampleRate() * 60 / 1000;
                        if (p % 7 == 3) {
                            decoder.recover(packets[p + 1], 0, packets[p + 1].length, pcm, 0, span);
                        } else if (p % 7 == 5) {
                            decoder.conceal(floats, 0, span);
                        } else if (p % 7 == 6) {
                            decoder.decode(packets[p], 0, packets[p].length, floats, 0);
                        } else {
                            decoder.decode(packets[p], 0, packets[p].length, pcm, 0);
                        }
                    }
                    if (p % 7 == 4) {
                        pulled.conceal(960);
                    } else {
                        pulled.decode(wrapped[p]);
                    }
                    while (pulled.poll() != null) {
                        continue;
                    }
                }
                for (var p = 0; p + 1 < celt.length; p++) {
                    for (var decoder : celtDecoders) {
                        var span = decoder.sampleRate() * 60 / 1000;
                        if (p % 7 == 3) {
                            decoder.conceal(pcm, 0, span);
                        } else if (p % 13 == 5) {
                            decoder.recover(celt[p + 1], 0, celt[p + 1].length, pcm, 0, span);
                        } else {
                            decoder.decode(celt[p], 0, celt[p].length, floats, 0);
                        }
                    }
                }
                for (var p = 0; p + 1 < stereo.length; p++) {
                    for (var decoder : stereoDecoders) {
                        var span = decoder.sampleRate() * 20 / 1000;
                        if (p % 7 == 3) {
                            decoder.recover(stereo[p + 1], 0, stereo[p + 1].length, pcm, 0, span);
                        } else if (p % 7 == 5) {
                            decoder.conceal(floats, 0, span / 2);
                        } else {
                            decoder.decode(stereo[p], 0, stereo[p].length, pcm, 0);
                        }
                    }
                    if (p % 7 == 4) {
                        stereoPulled.conceal(320);
                    } else {
                        stereoPulled.decode(stereoWrapped[p]);
                    }
                    while (stereoPulled.poll() != null) {
                        continue;
                    }
                }
                for (var p = 0; p + 1 < wide.length; p++) {
                    for (var decoder : wideDecoders) {
                        var span = decoder.sampleRate() * 60 / 1000;
                        if (p % 7 == 3) {
                            decoder.recover(wide[p + 1], 0, wide[p + 1].length, pcm, 0, span);
                        } else if (p % 7 == 5) {
                            decoder.conceal(pcm, 0, span);
                        } else if (p % 11 == 6) {
                            var q = packets[p % packets.length];
                            decoder.decode(q, 0, q.length, floats, 0);
                        } else {
                            decoder.decode(wide[p], 0, wide[p].length, pcm, 0);
                        }
                    }
                }
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        };
        for (var i = 0; i < 3; i++) {
            run.run();
        }
        var id = Thread.currentThread().threadId();
        var before = threads.getThreadAllocatedBytes(id);
        run.run();
        var after = threads.getThreadAllocatedBytes(id);
        assertEquals(0, after - before, "bytes allocated over " + packets.length + " packets");
    }
}
