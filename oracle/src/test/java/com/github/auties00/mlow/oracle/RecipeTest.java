package com.github.auties00.mlow.oracle;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Recipe")
class RecipeTest {
    @Nested
    @DisplayName("parses")
    class Parse {
        @Test
        @DisplayName("settings, schedule, passes and probes")
        void all() throws IOException {
            Recipe r = Recipe.parse("t", """
                    # comment
                    signal = speech seed=3 seconds=2
                    encoder.ctl = 4050=1 4002=16000
                    encoder.schedule = 10:4002=8000 20:4002=16000 4016=1
                    decoder.rate = 16000
                    decoder.rate = 48000
                    decode = plain
                    decode = fec 7 3
                    probe = mlow_toc_parse exit ret, arg0, mem(arg1,i32,arg2+1)
                    probe.limit = 5
                    """);
            assertEquals("stream", r.kind());
            assertEquals(2, r.encoderCtl().size());
            assertEquals(8000, r.schedule().get(10).get(0)[1]);
            assertEquals(2, r.schedule().get(20).size());
            assertEquals(List.of(16000, 48000), r.decoderRates());
            assertEquals(2, r.passes().size());
            Recipe.Probe p = r.probes().get(0);
            assertTrue(p.exit());
            assertEquals(3, p.captures().size());
            Recipe.Capture mem = p.captures().get(2);
            assertEquals("mem", mem.kind());
            assertEquals(2, mem.countArg());
            assertEquals(1, mem.count());
            assertEquals(4, mem.elementSize());
            assertEquals(5, r.probeLimit());
        }

        @Test
        @DisplayName("given packets, a stereo input and output, appends and drops, and fractional frame durations")
        void inputs() throws IOException {
            Recipe r = Recipe.parse("t", """
                    signal = spike seed=1
                    signal.right = noise seed=2
                    encoder.frame_ms = 2.5
                    encoder.append = 3:5 4:-2
                    decoder.rate = 16000
                    decoder.channels = 2
                    decoder.packet = 7 9a02c1
                    decoder.packet = 9 00
                    decode = plain
                    """);
            assertEquals("noise seed=2", r.rightSignal());
            assertEquals(2, r.decoderChannels());
            assertEquals(25, r.frameTenths());
            assertEquals(40, r.frameSamples(16000));
            assertEquals("2.5", r.frameMsText());
            assertEquals(-2, r.encoderAppend().get(4));
            assertEquals(List.of(7, 9), List.copyOf(r.decoderPackets().keySet()));
            assertEquals(List.of((byte) 0x9a, (byte) 0x02, (byte) 0xc1),
                    List.of(r.decoderPackets().get(7)[0], r.decoderPackets().get(7)[1], r.decoderPackets().get(7)[2]));
            Recipe plain = Recipe.parse("t", "signal = speech\ndecoder.rate = 16000\ndecode = plain\n");
            assertEquals("", plain.rightSignal());
            assertEquals(1, plain.decoderChannels());
            assertEquals("60", plain.frameMsText());
            assertEquals(960, plain.frameSamples(16000));
        }

        @Test
        @DisplayName("refuses frame durations opus_encode does not take, malformed given packets and channels")
        void refusesInputs() {
            String base = "signal = speech\ndecoder.rate = 16000\ndecode = plain\n";
            assertThrows(IOException.class, () -> Recipe.parse("t", base + "encoder.frame_ms = 3\n"));
            assertThrows(IOException.class, () -> Recipe.parse("t", base + "encoder.frame_ms = 2.25\n"));
            assertThrows(IOException.class, () -> Recipe.parse("t", base + "decoder.packet = 1 9a0\n"));
            assertThrows(IOException.class, () -> Recipe.parse("t", base + "decoder.packet = 1\n"));
            assertThrows(IOException.class,
                    () -> Recipe.parse("t", base + "decoder.packet = 1 00\ndecoder.packet = 1 01\n"));
            assertThrows(IOException.class, () -> Recipe.parse("t", base + "decoder.channels = 3\n"));
            assertThrows(IOException.class,
                    () -> Recipe.parse("t", base + "decoder.channels = 2\ndecoder.channels = 2\n"));
        }

        @Test
        @DisplayName("every recipe of the index")
        void index() throws IOException {
            List<String> names = Recipe.names();
            assertFalse(names.isEmpty());
            for (String name : names) {
                Recipe r = Recipe.load(name);
                assertEquals(name, r.name());
            }
        }

        @Test
        @DisplayName("refuses ret at the entry and an incomplete stream")
        void refuses() {
            assertThrows(IOException.class, () -> Recipe.parse("t", "signal = speech\ndecoder.rate = 16000\n"
                    + "decode = plain\nprobe = x enter ret\n"));
            assertThrows(IOException.class, () -> Recipe.parse("t", "signal = speech\n"));
        }
    }

    @Nested
    @DisplayName("loss patterns")
    class Loss {
        @Test
        @DisplayName("every, burst and fec lose the packets they name")
        void fixed() throws IOException {
            Recipe r = Recipe.parse("t", "signal = speech\ndecoder.rate = 16000\ndecode = every 7 3\n"
                    + "decode = burst 10 2\ndecode = fec 5 0\n");
            assertTrue(r.passes().get(0).lost(10));
            assertFalse(r.passes().get(0).lost(11));
            assertTrue(r.passes().get(1).lost(11));
            assertFalse(r.passes().get(1).lost(12));
            assertTrue(r.passes().get(2).lost(15));
        }

        @Test
        @DisplayName("random loses about the given share, the same way every time")
        void random() throws IOException {
            Recipe.Pass p = Recipe.parse("t", "signal = speech\ndecoder.rate = 16000\ndecode = random 5 10\n")
                    .passes().get(0);
            int lost = 0;
            for (int i = 0; i < 10000; i++) {
                lost += p.lost(i) ? 1 : 0;
            }
            assertTrue(lost > 800 && lost < 1200, "lost " + lost);
            assertEquals(p.lost(1234), p.lost(1234));
        }
    }
}
