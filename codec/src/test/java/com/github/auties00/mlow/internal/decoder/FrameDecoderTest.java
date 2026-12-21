package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.fixtures.FixtureStream;
import com.github.auties00.mlow.internal.bitstream.RangeDecoder;
import com.github.auties00.mlow.internal.framing.PacketParser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("the MLow frame decoder, end to end, bit for bit")
class FrameDecoderTest {
    // Decodes every packet of a pass the way the module's Opus layer drives its MLow decoder, and compares the
    // samples.
    static void decodePass(String recipe, String passName) throws Exception {
        decodePass(recipe, passName, 3);
    }

    static void decodePass(String recipe, String passName, int postfilterMode) throws Exception {
        decodePass(recipe, passName, postfilterMode, 16000, 24000);
    }

    static void decodePass(String recipe, String passName, int postfilterMode, int rate, int cutoff)
            throws Exception {
        var stream = FixtureStream.load(recipe);
        var pass = stream.passes().get(rate + " " + passName);
        assertTrue(pass != null, recipe + " has no pass " + rate + " " + passName);
        var decoder = new FrameDecoder(rate);
        decoder.postfilterMode = postfilterMode;
        decoder.cutoff = cutoff;
        var perMs = rate / 1000;
        var toc = new Toc();
        var ec = new RangeDecoder();
        var offsets = new int[PacketParser.MAX_FRAMES];
        var sizes = new int[PacketParser.MAX_FRAMES];
        var pcm = new short[5760 * 2];
        var frameSamples = pass.outputs().getFirst().pcm().length;
        for (var p = 0; p < stream.packets().size(); p++) {
            var output = pass.outputs().get(p);
            var n = 0;
            if (output.lost()) {
                if (output.recovered()) {
                    var next = stream.packets().get(p + 1);
                    PacketParser.parse(next, 0, next.length, offsets, sizes);
                    toc.read(next[offsets[0]] & 0xFF);
                    if (sizes[0] - 1 <= 1) {
                        n = conceal(decoder, toc, frameSamples, pcm, rate);
                    } else if (toc.redundancy) {
                        ec.init(next, offsets[0] + 1, sizes[0] - 1);
                        decoder.parse(toc, ec, FrameDecoder.RECOVER, !toc.stereo);
                        n = decoder.synthesize(toc, FrameDecoder.RECOVER, 0, pcm, 0);
                    } else {
                        n = decoder.synthesize(toc, FrameDecoder.LOST, toc.durationMs * perMs, pcm, 0);
                    }
                } else {
                    n = conceal(decoder, toc, frameSamples, pcm, rate);
                }
                compare(recipe, p, output.pcm(), pcm, n);
                continue;
            }
            var packet = stream.packets().get(p);
            var count = PacketParser.parse(packet, 0, packet.length, offsets, sizes);
            for (var f = 0; f < count; f++) {
                toc.read(packet[offsets[f]] & 0xFF);
                if (sizes[f] - 1 <= 1) {
                    var remaining = toc.durationMs;
                    while (remaining > 0) {
                        var chunk = remaining >= 20 ? 20 : remaining > 10 ? 10 : remaining;
                        n += decoder.synthesize(toc, FrameDecoder.LOST, chunk * perMs, pcm, n);
                        remaining -= chunk;
                    }
                } else {
                    ec.init(packet, offsets[f] + 1, sizes[f] - 1);
                    decoder.parse(toc, ec, FrameDecoder.NORMAL, !toc.stereo);
                    n += decoder.synthesize(toc, FrameDecoder.NORMAL, 0, pcm, n);
                }
            }
            compare(recipe, p, output.pcm(), pcm, n);
        }
    }

    // Conceals a lost packet of its own duration as the module's Opus layer does: a 10 ms packet in one call, longer
    // ones in 20 ms calls (PacketDecoder holds the general rule).
    static int conceal(FrameDecoder decoder, Toc toc, int frameSamples, short[] pcm) {
        return conceal(decoder, toc, frameSamples, pcm, 16000);
    }

    static int conceal(FrameDecoder decoder, Toc toc, int frameSamples, short[] pcm, int rate) {
        var f20 = rate / 50;
        assertTrue(frameSamples == f20 / 2 || frameSamples % f20 == 0, "10 ms or a whole number of 20 ms");
        var n = 0;
        while (n < frameSamples) {
            n += decoder.synthesize(toc, FrameDecoder.LOST, Math.min(f20, frameSamples), pcm, n);
        }
        return n;
    }

    static void compare(String recipe, int p, short[] want, short[] got, int n) {
        assertEquals(want.length, n, recipe + " packet " + p + " samples");
        for (var i = 0; i < n; i++) {
            assertEquals(want[i], got[i], recipe + " packet " + p + " sample " + i);
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"wb16k-speech-nodtx", "wb16k-speech-dtx", "lr8k-speech-dtx", "stages-wb16k",
            "stages-lr8k", "lr6k-speech-dtx", "wb12k-tones-dtx", "wb16k-noise-dtx", "wb16k-ramp-dtx",
            "wb16k-silence-dtx", "wb16k-clip-dtx", "wb24k-mixed-dtx", "f20-speech-dtx", "f120-speech-dtx",
            "f10-lr-speech", "wa-default-speech", "wb16k-speech-cx1", "wb16k-speech-cx5", "f10-wb-speech",
            "f20-lr-speech", "cutoff-wb16k-8000", "cutoff-wb16k-12000", "cutoff-wb16k-16000"})
    @DisplayName("the plain pass")
    void plain(String recipe) throws Exception {
        decodePass(recipe, "plain");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"f120-speech-dtx:every 5 2", "f20-speech-dtx:every 7 3", "fec-speech:every 7 3",
            "lr8k-speech-dtx:every 7 3", "wa-default-speech:every 7 3", "wb16k-silence-dtx:every 7 3",
            "wb16k-speech-cx1:every 7 3", "wb16k-speech-dtx:every 7 3", "wb24k-mixed-dtx:random 5 10",
            "switch-speech-dtx:every 7 3", "f10-wb-speech:every 7 3", "f20-lr-speech:every 7 3",
            "stages-exc-wb16k:every 7 3", "stages-exc-lr8k:every 7 3", "cutoff-wb16k-8000:every 7 3",
            "cutoff-wb16k-12000:every 7 3", "cutoff-wb16k-16000:every 7 3"})
    @DisplayName("the loss patterns, concealed")
    void lost(String spec) throws Exception {
        var colon = spec.indexOf(':');
        decodePass(spec.substring(0, colon), spec.substring(colon + 1));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"fec-speech:plain", "fec-speech:fec 7 3"})
    @DisplayName("in-band redundancy, decoded and recovered")
    void recovered(String spec) throws Exception {
        var colon = spec.indexOf(':');
        decodePass(spec.substring(0, colon), spec.substring(colon + 1));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"wb16k-m0", "wb16k-m1", "wb16k-m2", "wb16k-m3", "wb16k-m4", "wb16k-m5", "wb16k-m6",
            "wb16k-m7", "lr8k-m0", "lr8k-m1", "lr8k-m2", "lr8k-m3", "lr8k-m4", "lr8k-m5", "lr8k-m6", "lr8k-m7"})
    @DisplayName("every LPC postfilter mode on each 16 kHz layout, plain and with losses")
    void postfilter(String layout) throws Exception {
        var mode = layout.charAt(layout.length() - 1) - '0';
        decodePass("pf-" + layout, "plain", mode);
        decodePass("pf-" + layout, "every 7 3", mode);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"swb48k-speech-dtx:48000", "swb48k-speech-dtx:16000"})
    @DisplayName("the 32 kHz layout at 48 and 16 kHz, plain and with losses")
    void wideband32(String spec) throws Exception {
        var colon = spec.indexOf(':');
        var recipe = spec.substring(0, colon);
        var rate = Integer.parseInt(spec.substring(colon + 1));
        decodePass(recipe, "plain", 3, rate, 24000);
        decodePass(recipe, "every 7 3", 3, rate, 24000);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"fec-swb48k 48000 24000 3 plain", "fec-swb48k 48000 24000 3 every 7 3",
            "fec-swb48k 48000 24000 3 fec 7 3", "fec-swb48k 16000 24000 3 fec 7 3",
            "switch-swb48k 48000 24000 3 plain", "switch-swb48k 48000 24000 3 every 7 3",
            "switch-swb48k 24000 24000 3 plain", "switch-swb48k 24000 24000 3 every 7 3",
            "switch-swb48k 16000 24000 3 plain", "switch-swb48k 16000 24000 3 every 7 3",
            "switch-swb48k-12000 48000 12000 3 plain", "switch-swb48k-12000 48000 12000 3 every 7 3",
            "switch-swb48k-12000 16000 12000 3 plain", "switch-swb48k-12000 16000 12000 3 every 7 3",
            "pf-swblr8k-m1 48000 24000 1 plain", "pf-swblr8k-m1 16000 24000 1 every 7 3",
            "pf-swblr8k-m3 48000 24000 3 plain", "pf-swblr8k-m3 16000 24000 3 every 7 3",
            "pf-swblr8k-m5 48000 24000 5 plain", "pf-swblr8k-m5 48000 24000 5 every 7 3",
            "pf-swblr8k-m6 48000 24000 6 plain", "pf-swblr8k-m6 16000 24000 6 every 7 3",
            "pf-swblr8k-m7 48000 24000 7 plain", "pf-swblr8k-m7 16000 24000 7 every 7 3",
            "pf-swblr-m7-rates 48000 24000 7 plain", "pf-swblr-m7-rates 48000 24000 7 every 7 3",
            "pf-swblr-m7-hyst 48000 24000 7 plain", "pf-swblr-m7-hyst 48000 24000 7 every 7 3",
            "f10-swb-speech 48000 24000 3 plain", "f10-swb-speech 48000 24000 3 every 7 3",
            "f10-swb-speech 8000 24000 3 plain", "f10-swb-speech 8000 24000 3 every 7 3",
            "f10-swblr-speech 48000 12000 3 plain", "f10-swblr-speech 48000 12000 3 every 7 3",
            "f10-swblr-speech 16000 12000 3 plain", "f10-swblr-speech 16000 12000 3 every 7 3",
            "f20-swb-speech 48000 24000 3 plain", "f20-swb-speech 48000 24000 3 every 7 3",
            "f20-swb-speech 24000 24000 3 plain", "f20-swb-speech 24000 24000 3 every 7 3",
            "f120-swb-speech 48000 24000 3 plain", "f120-swb-speech 48000 24000 3 every 5 2",
            "f120-swb-speech 16000 24000 3 plain", "f120-swb-speech 16000 24000 3 every 5 2"})
    @DisplayName("the 32 kHz layout with in-band redundancy, internal rate switches and neural postfilter modes")
    void more32(String spec) throws Exception {
        var f = spec.split(" ", 5);
        decodePass(f[0], f[4], Integer.parseInt(f[3]), Integer.parseInt(f[1]), Integer.parseInt(f[2]));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"8000", "12000", "16000"})
    @DisplayName("the 32 kHz layout under each cutoff, at 48 and 16 kHz, plain and with losses")
    void cutoff32(String cutoff) throws Exception {
        var c = Integer.parseInt(cutoff);
        for (var rate : new int[]{48000, 16000}) {
            decodePass("cutoff-swb48k-" + cutoff, "plain", 3, rate, c);
            decodePass("cutoff-swb48k-" + cutoff, "every 7 3", 3, rate, c);
        }
    }

    @ParameterizedTest(name = "mode {0}")
    @ValueSource(ints = {0, 1, 2, 3, 4, 5, 6, 7})
    @DisplayName("every LPC postfilter mode on the 32 kHz layout, at 48 and 16 kHz, plain and with losses")
    void postfilter32(int mode) throws Exception {
        for (var rate : new int[]{48000, 16000}) {
            decodePass("pf-swb48k-m" + mode, "plain", mode, rate, 24000);
            decodePass("pf-swb48k-m" + mode, "every 7 3", mode, rate, 24000);
        }
    }

    @Test
    @DisplayName("a checkpoint taken mid-stream continues bit for bit like the original")
    void checkpoint() throws Exception {
        var stream = FixtureStream.load("wb16k-speech-dtx");
        var original = new FrameDecoder();
        var copy = new FrameDecoder();
        var toc = new Toc();
        var ec = new RangeDecoder();
        var offsets = new int[PacketParser.MAX_FRAMES];
        var sizes = new int[PacketParser.MAX_FRAMES];
        var a = new short[1920];
        var b = new short[1920];
        for (var p = 0; p < stream.packets().size(); p++) {
            if (p == 20) {
                copy.copyFrom(original);
            }
            var packet = stream.packets().get(p);
            PacketParser.parse(packet, 0, packet.length, offsets, sizes);
            toc.read(packet[offsets[0]] & 0xFF);
            var lost = p % 7 == 3 || sizes[0] - 1 <= 1;
            int n;
            if (lost) {
                n = conceal(original, toc, 960, a);
            } else {
                ec.init(packet, offsets[0] + 1, sizes[0] - 1);
                original.parse(toc, ec, FrameDecoder.NORMAL, true);
                n = original.synthesize(toc, FrameDecoder.NORMAL, 0, a, 0);
            }
            if (p >= 20) {
                int m;
                if (lost) {
                    m = conceal(copy, toc, 960, b);
                } else {
                    ec.init(packet, offsets[0] + 1, sizes[0] - 1);
                    copy.parse(toc, ec, FrameDecoder.NORMAL, true);
                    m = copy.synthesize(toc, FrameDecoder.NORMAL, 0, b, 0);
                }
                assertEquals(n, m);
                for (var i = 0; i < n; i++) {
                    assertEquals(a[i], b[i], "packet " + p + " sample " + i);
                }
            }
        }
    }

    @Test
    @DisplayName("a lost span below 10 ms is silence (spec reading, no module fixture)")
    void shortLoss() throws Exception {
        var stream = FixtureStream.load("wb16k-speech-nodtx");
        var decoder = new FrameDecoder();
        var toc = new Toc();
        var ec = new RangeDecoder();
        var packet = stream.packets().get(5);
        toc.read(packet[0] & 0xFF);
        ec.init(packet, 1, packet.length - 1);
        decoder.parse(toc, ec, FrameDecoder.NORMAL, true);
        var pcm = new short[1920];
        decoder.synthesize(toc, FrameDecoder.NORMAL, 0, pcm, 0);
        java.util.Arrays.fill(pcm, (short) 1);
        assertEquals(80, decoder.synthesize(toc, FrameDecoder.LOST, 80, pcm, 0));
        for (var i = 0; i < 80; i++) {
            assertEquals(0, pcm[i]);
        }
    }

    @Test
    @DisplayName("a payload with bytes past what its frames consume decodes to silence (spec reading, no module "
            + "fixture)")
    void unconsumed() throws Exception {
        var stream = FixtureStream.load("wb16k-speech-nodtx");
        var toc = new Toc();
        var ec = new RangeDecoder();
        var control = new FrameDecoder();
        var original = stream.packets().getFirst();
        toc.read(original[0] & 0xFF);
        ec.init(original, 1, original.length - 1);
        control.parse(toc, ec, FrameDecoder.NORMAL, true);
        var reference = new short[1920];
        var m = control.synthesize(toc, FrameDecoder.NORMAL, 0, reference, 0);
        var want = stream.passes().get("16000 plain").outputs().getFirst().pcm();
        assertEquals(want.length, m);
        for (var i = 0; i < m; i++) {
            assertEquals(want[i], reference[i], "control sample " + i);
        }
        var decoder = new FrameDecoder();
        var packet = java.util.Arrays.copyOf(original, original.length + 8);
        toc.read(packet[0] & 0xFF);
        ec.init(packet, 1, packet.length - 1);
        decoder.parse(toc, ec, FrameDecoder.NORMAL, true);
        var pcm = new short[1920];
        java.util.Arrays.fill(pcm, (short) 1);
        var n = decoder.synthesize(toc, FrameDecoder.NORMAL, 0, pcm, 0);
        assertEquals(960, n);
        for (var i = 0; i < n; i++) {
            assertEquals(0, pcm[i]);
        }
    }
}
