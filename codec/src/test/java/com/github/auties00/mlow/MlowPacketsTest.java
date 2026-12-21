package com.github.auties00.mlow;

import com.github.auties00.mlow.fixtures.FixtureStream;
import com.github.auties00.mlow.internal.framing.PacketParser;
import com.github.auties00.smalt.exception.MediaException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("MLow framing: table of contents and packet helpers")
class MlowPacketsTest {
    @Nested
    @DisplayName("against the module")
    class AgainstModule {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"wb16k-speech-dtx", "wb16k-silence-dtx", "lr8k-speech-dtx", "f120-speech-dtx",
                "fec-speech", "swb48k-speech-dtx", "celt-spike-64k", "switch-celt-spike", "switch-speech-dtx",
                "f20-speech-dtx", "f10-lr-speech"})
        @DisplayName("the duration of every packet is the module's sample count")
        void duration(String recipe) throws Exception {
            var stream = FixtureStream.load(recipe);
            for (var pass : stream.passes().values()) {
                for (var out : pass.outputs()) {
                    if (out.lost()) {
                        continue;
                    }
                    var packet = stream.packets().get(out.packet());
                    assertEquals(out.result(), MlowPackets.duration(packet, 0, packet.length, pass.rate()),
                            pass.name() + " packet " + out.packet());
                }
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"wb16k-speech-dtx", "lr8k-speech-dtx", "swb48k-speech-dtx"})
        @DisplayName("the fields of every table of contents the decoder parsed")
        void tocFields(String recipe) throws Exception {
            var stream = FixtureStream.load(recipe);
            var probes = stream.probes("mlow_toc_parse exit mem(arg1,i32,8)");
            assertFalse(probes.isEmpty());
            for (var probe : probes) {
                var packet = stream.packets().get(probe.packet());
                var toc = packet[0];
                var f = probe.captures().getFirst();
                var where = "packet " + probe.packet();
                assertEquals(f.getInt(0), MlowToc.isComfortNoise(toc) ? 1 : 0, where);
                assertEquals(f.getInt(4), MlowToc.isActive(toc) ? 1 : 0, where);
                assertEquals(f.getInt(8), MlowToc.voiceActivity(toc) ? 1 : 0, where);
                assertEquals(f.getInt(12), MlowToc.isLowBitrate(toc) ? 1 : 0, where);
                assertEquals(f.getInt(16), MlowToc.codedRate(toc), where);
                assertEquals(f.getInt(20), MlowToc.frameDurationMicros(toc) / 1000, where);
                assertEquals(f.getInt(24), MlowToc.hasRedundancy(toc) ? 1 : 0, where);
                assertEquals(f.getInt(28), MlowToc.channels(toc) - 1, where);
            }
        }
    }

    @Nested
    @DisplayName("table of contents")
    class Toc {
        @Test
        @DisplayName("MLow fields")
        void mlow() {
            assertEquals(MlowMode.MLOW, MlowToc.mode(0x50));
            assertEquals(60_000, MlowToc.frameDurationMicros(0x50));
            assertEquals(120_000, MlowToc.frameDurationMicros(0x58));
            assertEquals(960, MlowToc.frameSamples(0x50, 16_000));
            assertEquals(32_000, MlowToc.codedRate(0x70));
            assertTrue(MlowToc.voiceActivity(0x50));
            assertTrue(MlowToc.hasRedundancy(0x52));
            assertFalse(MlowToc.hasRedundancy(0x12));
            assertTrue(MlowToc.isActive(0x12));
            assertTrue(MlowToc.isComfortNoise(0x90));
            assertTrue(MlowToc.isLowBitrate(0x54));
            assertTrue(MlowToc.isMultiframe(0x92));
            assertEquals(2, MlowToc.channels(0x51));
        }

        @Test
        @DisplayName("CELT fields")
        void celt() {
            assertEquals(MlowMode.CELT, MlowToc.mode(0xDD));
            assertEquals(16_000, MlowToc.codedRate(0xDD));
            assertEquals(20_000, MlowToc.frameDurationMicros(0xDD));
            assertEquals(960, MlowToc.frameSamples(0xDD, 48_000));
            assertTrue(MlowToc.isMultiframe(0xDD));
            assertEquals(1, MlowToc.channels(0xDD));
            assertFalse(MlowToc.hasRedundancy(0xDD));
            assertTrue(MlowToc.voiceActivity(0xDD));
        }

        @Test
        @DisplayName("an unsupported counting rate is refused")
        void badRate() {
            assertThrows(IllegalArgumentException.class, () -> MlowToc.frameSamples(0x50, 44_100));
        }
    }

    @Nested
    @DisplayName("packets")
    class Packets {
        @Test
        @DisplayName("a packet of several frames is split with each frame's table of contents")
        void multiframe() throws Exception {
            // Two 20 ms frames: the first 3 bytes long, the second the rest.
            byte[] packet = {(byte) 0x8A, 2, 3, 0x48, 1, 2, 0x4A, 9, 9};
            assertEquals(2, MlowPackets.frames(packet, 0, packet.length));
            assertEquals(640, MlowPackets.duration(packet, 0, packet.length, 16_000));
            assertTrue(MlowPackets.voiceActivity(packet, 0, packet.length));
            assertFalse(MlowPackets.hasRedundancy(packet, 0, packet.length));
            var offsets = new int[PacketParser.MAX_FRAMES];
            var sizes = new int[PacketParser.MAX_FRAMES];
            assertEquals(2, PacketParser.parse(packet, 0, packet.length, offsets, sizes));
            assertEquals(3, offsets[0]);
            assertEquals(3, sizes[0]);
            assertEquals(6, offsets[1]);
            assertEquals(3, sizes[1]);
        }

        @Test
        @DisplayName("malformed framing is MediaException.Malformed")
        void malformed() {
            byte[] noCount = {(byte) 0x92};
            assertThrows(MediaException.Malformed.class, () -> MlowPackets.frames(noCount, 0, 1));
            byte[] zeroCount = {(byte) 0x92, 0, 0x50};
            assertThrows(MediaException.Malformed.class, () -> MlowPackets.frames(zeroCount, 0, 3));
            byte[] tooMany = {(byte) 0x92, 19, 0x50};
            assertThrows(MediaException.Malformed.class, () -> MlowPackets.frames(tooMany, 0, 3));
            byte[] truncated = {(byte) 0x92, 2, (byte) 252};
            assertThrows(MediaException.Malformed.class, () -> MlowPackets.hasRedundancy(truncated, 0, 3));
            byte[] nested = {(byte) 0x92, 2, 1, (byte) 0x92, 0x50};
            assertThrows(MediaException.Malformed.class, () -> MlowPackets.voiceActivity(nested, 0, 5));
            byte[] tooLong = {(byte) 0x9A, 2, 1, 0x58, 0x58};
            assertThrows(MediaException.Malformed.class, () -> MlowPackets.duration(tooLong, 0, 5, 16_000));
        }

        @Test
        @DisplayName("a packet of at most one payload byte is discontinuous transmission")
        void dtx() {
            assertTrue(MlowPackets.isDtx(new byte[] {0x10}, 0, 1));
            assertTrue(MlowPackets.isDtx(new byte[] {0x10, 0}, 0, 2));
            assertFalse(MlowPackets.isDtx(new byte[] {0x50, 1, 2}, 0, 3));
            assertFalse(MlowPackets.isDtx(new byte[] {(byte) 0xDD}, 0, 1));
        }

        @Test
        @DisplayName("an empty span is the caller's mistake")
        void empty() {
            assertThrows(IllegalArgumentException.class, () -> MlowPackets.frames(new byte[1], 0, 0));
            assertThrows(IndexOutOfBoundsException.class, () -> MlowPackets.frames(new byte[1], 1, 1));
        }
    }
}
