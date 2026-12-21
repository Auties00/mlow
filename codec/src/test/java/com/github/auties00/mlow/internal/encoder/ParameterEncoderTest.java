package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.internal.bitstream.RangeEncoder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("the encoder's parameter coding, bit for bit")
class ParameterEncoderTest {
    static final String ENTER = "mlow_encode_parameters enter arg3, arg4, arg5, arg6, arg7, arg8, arg9, arg10, "
            + "mem(arg0+12,u8,20), mem(arg1+4,u8,44), mem(arg2,u8,760)";
    static final String EXIT = "mlow_encode_parameters exit mem(arg0+12,u8,20), mem(arg1+4,u8,44)";
    static final String HB_ENTER = "mlow_encode_highband_parameters enter arg3, arg4, arg5, arg6, "
            + "mem(arg1+1792,i32,1), mem(arg2,i32,2), mem(arg0+4,u8,44)";
    static final String HB_EXIT = "mlow_encode_highband_parameters exit mem(arg0+4,u8,44), mem(arg1+1792,i32,1)";
    static final String DONE_ENTER = "ec_enc_done enter mem(arg0+4,u8,44)";
    static final String DONE_EXIT = "ec_enc_done exit mem(arg0+4,u8,44)";
    static final String TOC_ENTER = "mlow_toc_build enter mem(arg0,i32,8)";
    static final String TOC_EXIT = "mlow_toc_build exit ret";
    static final String COST_ENTER = "mlow_vq_rd_search enter arg0, arg1, arg2, arg4, arg5, arg6, mem(arg3,i32,14)";
    static final String COST_EXIT = "mlow_vq_rd_search exit ret";

    static String[] recipes() {
        return Probes.RECIPES;
    }

    static String[] development() {
        return Probes.DEVELOPMENT;
    }

    static void loadState(ByteBuffer b, ParameterEncoder e) {
        e.ltp = b.getInt(0);
        e.gain = b.getInt(4);
        e.coarseLag = b.getInt(8);
        e.lag = b.getInt(12);
        e.unused = b.getInt(16);
    }

    static void assertState(ByteBuffer b, ParameterEncoder e, String where) {
        assertEquals(b.getInt(0), e.ltp, where + " ltp");
        assertEquals(b.getInt(4), e.gain, where + " gain");
        assertEquals(b.getInt(8), e.coarseLag, where + " coarse lag");
        assertEquals(b.getInt(12), e.lag, where + " lag");
        assertEquals(b.getInt(16), e.unused, where + " unused");
    }

    /** Runs one recorded call of the parameter coder on a Java encoder already in the entry state. */
    static void run(List<ByteBuffer> in, ParameterEncoder e, RangeEncoder ec, ParameterRecord r) {
        Probes.loadRecord(in.get(10), r);
        e.encode(ec, r, in.get(0).getInt(0), in.get(1).getInt(0), in.get(2).getInt(0), in.get(3).getInt(0) != 0,
                in.get(4).getInt(0) != 0, in.get(5).getInt(0) != 0, in.get(6).getInt(0) != 0,
                in.get(7).getInt(0) != 0);
    }

    @Nested
    @DisplayName("mlow_encode_parameters")
    class Parameters {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.internal.encoder.ParameterEncoderTest#recipes")
        @DisplayName("every call from the initial state: the range encoder and the prediction state after it")
        void calls(String recipe) throws Exception {
            var stream = Probes.load(recipe);
            var enter = stream.probes(ENTER);
            var exit = stream.probes(EXIT);
            assertFalse(enter.isEmpty());
            assertEquals(enter.size(), exit.size());
            var e = new ParameterEncoder();
            var ec = new RangeEncoder();
            var r = new ParameterRecord();
            for (var c = 0; c < enter.size(); c++) {
                var in = enter.get(c).captures();
                var where = recipe + " call " + c + " packet " + enter.get(c).packet();
                // Chained from the initial state: the module's prediction state on entry is the Java state.
                assertState(in.get(8), e, where + " on entry");
                var ecIn = in.get(9);
                Probes.loadEncoder(ecIn, ec, new byte[ecIn.getInt(0)]);
                run(in, e, ec, r);
                var out = exit.get(c).captures();
                Probes.assertEncoder(out.get(1), ec, where);
                assertState(out.get(0), e, where);
            }
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.internal.encoder.ParameterEncoderTest#recipes")
        @DisplayName("every packet: the bytes of the whole payload, from the first call to the flush")
        void packets(String recipe) throws Exception {
            var stream = Probes.load(recipe);
            var enter = stream.probes(ENTER);
            var hbEnter = stream.probes(HB_ENTER);
            var done = stream.probes(DONE_ENTER);
            var doneExit = stream.probes(DONE_EXIT);
            var e = new ParameterEncoder();
            var ec = new RangeEncoder();
            var r = new ParameterRecord();
            var checked = 0;
            var p = 0;
            var h = 0;
            for (var d = 0; d < done.size(); d++) {
                var packet = done.get(d).packet();
                var calls = new ArrayList<List<ByteBuffer>>();
                while (p < enter.size() && enter.get(p).packet() == packet) {
                    calls.add(enter.get(p++).captures());
                }
                var highband = new ArrayList<List<ByteBuffer>>();
                while (h < hbEnter.size() && hbEnter.get(h).packet() == packet) {
                    highband.add(hbEnter.get(h++).captures());
                }
                if (calls.isEmpty()) {
                    continue;
                }
                var first = calls.getFirst().get(9);
                if (first.getInt(20) != 0 || first.getInt(32) != 0 || first.getInt(36) != -1) {
                    continue;
                }
                var buffer = new byte[first.getInt(0)];
                Probes.loadEncoder(first, ec, buffer);
                var where = recipe + " packet " + packet;
                for (var c = 0; c < calls.size(); c++) {
                    var in = calls.get(c);
                    assertTrue(Probes.sameEncoder(in.get(9), ec), where + " call " + c + ": encoder state on entry");
                    loadState(in.get(8), e);
                    run(in, e, ec, r);
                    if (!highband.isEmpty()) {
                        var hb = highband.get(c);
                        assertTrue(Probes.sameEncoder(hb.get(6), ec), where + " high band " + c + " on entry");
                        e.highband = hb.get(4).getInt(0);
                        e.encodeHighband(ec, hb.get(5).getInt(0), hb.get(5).getInt(4), hb.get(0).getInt(0),
                                hb.get(1).getInt(0), hb.get(2).getInt(0) != 0, hb.get(3).getInt(0) != 0);
                    }
                }
                Probes.assertEncoder(done.get(d).captures().getFirst(), ec, where + " before the flush");
                ec.encDone();
                Probes.assertEncoder(doneExit.get(d).captures().getFirst(), ec, where + " after the flush");
                var bytes = stream.packets().get(packet);
                // The packet is the table of contents and the front bytes; nothing was written at the back.
                assertEquals(0, ec.endOffs, where + " back bytes");
                var payload = Arrays.copyOfRange(bytes, 1, bytes.length);
                assertArrayEquals(payload, Arrays.copyOf(buffer, payload.length), where + " bytes");
                for (var i = payload.length; i < ec.offs; i++) {
                    assertEquals(0, buffer[i], where + " trailing byte " + i);
                }
                checked++;
            }
            assertTrue(checked > 0, "no packet checked");
        }
    }

    @Nested
    @DisplayName("mlow_encode_highband_parameters")
    class Highband {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.internal.encoder.ParameterEncoderTest#recipes")
        @DisplayName("every call: the range encoder and the previous index after it")
        void calls(String recipe) throws Exception {
            var stream = Probes.load(recipe);
            var enter = stream.probes(HB_ENTER);
            var exit = stream.probes(HB_EXIT);
            assertEquals(enter.size(), exit.size());
            var e = new ParameterEncoder();
            var ec = new RangeEncoder();
            for (var c = 0; c < enter.size(); c++) {
                var in = enter.get(c).captures();
                var ecIn = in.get(6);
                Probes.loadEncoder(ecIn, ec, new byte[ecIn.getInt(0)]);
                if (c == 0) {
                    assertEquals(in.get(4).getInt(0), e.highband, recipe + " initial previous index");
                }
                e.highband = in.get(4).getInt(0);
                e.encodeHighband(ec, in.get(5).getInt(0), in.get(5).getInt(4), in.get(0).getInt(0),
                        in.get(1).getInt(0), in.get(2).getInt(0) != 0, in.get(3).getInt(0) != 0);
                var where = recipe + " call " + c;
                var out = exit.get(c).captures();
                Probes.assertEncoder(out.get(0), ec, where);
                assertEquals(out.get(1).getInt(0), e.highband, where + " previous index");
            }
        }
    }

    @Nested
    @DisplayName("mlow_vq_rd_search in cost mode")
    class Cost {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.internal.encoder.ParameterEncoderTest#development")
        @DisplayName("every call without an encoder: the cost by raw bits")
        void calls(String recipe) throws Exception {
            var stream = Probes.load(recipe);
            var enter = stream.probes(COST_ENTER);
            var exit = stream.probes(COST_EXIT);
            assertEquals(enter.size(), exit.size());
            var table = ParameterEncoder.pitchTable(Probes.frameLength(recipe));
            var checked = 0;
            for (var c = 0; c < enter.size(); c++) {
                var in = enter.get(c).captures();
                if (in.get(1).getInt(0) != 0) {
                    continue;
                }
                var lags = Probes.ints(in.get(6));
                var cost = ParameterEncoder.contourCost(table, null, in.get(2).getInt(0), lags, 0,
                        in.get(3).getInt(0), in.get(4).getInt(0), in.get(5).getInt(0));
                assertEquals(exit.get(c).captures().getFirst().getInt(0), Float.floatToRawIntBits(cost),
                        recipe + " call " + c);
                checked++;
            }
            assertTrue(checked > 0);
        }
    }

    @Nested
    @DisplayName("mlow_toc_build")
    class TableOfContents {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.internal.encoder.ParameterEncoderTest#recipes")
        @DisplayName("every call")
        void calls(String recipe) throws Exception {
            var stream = Probes.load(recipe);
            var enter = stream.probes(TOC_ENTER);
            var exit = stream.probes(TOC_EXIT);
            assertFalse(enter.isEmpty());
            assertEquals(enter.size(), exit.size());
            for (var c = 0; c < enter.size(); c++) {
                var a = Probes.ints(enter.get(c).captures().getFirst());
                var toc = ParameterEncoder.toc(a[0], a[1], a[2], a[3], a[4], a[5], a[6], a[7]);
                assertEquals(exit.get(c).captures().getFirst().getInt(0), toc, recipe + " call " + c);
            }
        }
    }
}
