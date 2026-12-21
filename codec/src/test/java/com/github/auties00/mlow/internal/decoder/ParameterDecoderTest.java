package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.MlowToc;
import com.github.auties00.mlow.fixtures.FixtureStream;
import com.github.auties00.mlow.internal.bitstream.RangeDecoder;
import com.github.auties00.mlow.internal.framing.PacketParser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Parameter decode: the range decoder ends every payload in the module's final range")
class ParameterDecoderTest {
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"wb16k-speech-dtx", "wb16k-speech-nodtx", "wb16k-speech-cx1", "wb16k-speech-cx5",
            "wb16k-silence-dtx", "wb16k-noise-dtx", "wb16k-ramp-dtx", "wb16k-clip-dtx", "wb12k-tones-dtx",
            "wb24k-mixed-dtx", "wa-default-speech", "lr6k-speech-dtx", "lr8k-speech-dtx", "switch-speech-dtx",
            "f120-speech-dtx", "fec-speech", "swb48k-speech-dtx", "celt-spike-64k", "switch-celt-spike",
            "f20-speech-dtx", "f10-lr-speech", "multiframe-cbr", "multiframe-joined", "pf-swblr-m7-thr",
            "pf-swblr-m7-wrap", "fec-r4094"})
    @DisplayName("final range of every MLow packet of every pass")
    void finalRange(String recipe) throws Exception {
        var stream = FixtureStream.load(recipe);
        var offsets = new int[PacketParser.MAX_FRAMES];
        var sizes = new int[PacketParser.MAX_FRAMES];
        var checked = 0;
        for (var pass : stream.passes().values()) {
            var state = new ParameterDecoder.State();
            var parser = new FrameParser();
            var toc = new Toc();
            var ec = new RangeDecoder();
            for (var out : pass.outputs()) {
                byte[] packet;
                if (out.lost() && !out.recovered()) {
                    continue;
                }
                packet = stream.packets().get(out.recovered() ? out.packet() + 1 : out.packet());
                if (MlowToc.isCelt(packet[0])) {
                    continue;
                }
                var count = PacketParser.parse(packet, 0, packet.length, offsets, sizes);
                assertTrue(count > 0, "packet " + out.packet());
                var range = 0;
                if (out.recovered()
                        && (long) MlowToc.frameDurationMicros(packet[0]) * pass.rate() / 1000000 > out.pcm().length) {
                    // A span shorter than the next packet's frame duration is concealed whole, reading nothing.
                    assertEquals(out.finalRange(), range, pass.rate() + " " + pass.name() + " packet " + out.packet());
                    checked++;
                    continue;
                }
                for (var f = 0; f < (out.recovered() ? 1 : count); f++) {
                    if (sizes[f] - 1 <= 1) {
                        range = 0;
                        continue;
                    }
                    ec.init(packet, offsets[f] + 1, sizes[f] - 1);
                    toc.read(packet[offsets[f]] & 0xFF);
                    if (out.recovered() && !toc.redundancy) {
                        // Without redundancy the recovery is a concealment, which reads nothing.
                        range = ec.rng;
                        continue;
                    }
                    parser.parse(state, ec, toc, out.recovered(), true);
                    range = ec.rng;
                    assertTrue(parser.consumed, pass.name() + " packet " + out.packet() + " not consumed exactly");
                }
                assertEquals(out.finalRange(), range, pass.rate() + " " + pass.name() + " packet " + out.packet());
                checked++;
            }
        }
        assertTrue(checked > 0);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"wb16k-speech-dtx", "lr8k-speech-dtx", "swb48k-speech-dtx"})
    @DisplayName("the range decoder starts on the payload the module gives it")
    void payload(String recipe) throws Exception {
        var stream = FixtureStream.load(recipe);
        var probes = stream.probes("ec_dec_init enter arg2, mem(arg1,u8,arg2)");
        assertTrue(!probes.isEmpty());
        var offsets = new int[PacketParser.MAX_FRAMES];
        var sizes = new int[PacketParser.MAX_FRAMES];
        for (var probe : probes) {
            var packet = stream.packets().get(probe.packet());
            PacketParser.parse(packet, 0, packet.length, offsets, sizes);
            var length = probe.captures().get(0).getInt(0);
            var bytes = probe.captures().get(1);
            assertEquals(sizes[0] - 1, length, "packet " + probe.packet());
            for (var i = 0; i < length; i++) {
                assertEquals(packet[offsets[0] + 1 + i], bytes.get(i), "packet " + probe.packet() + " byte " + i);
            }
        }
    }
}
