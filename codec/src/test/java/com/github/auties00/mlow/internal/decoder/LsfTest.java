package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.fixtures.FixtureStream;
import com.github.auties00.mlow.internal.bitstream.RangeDecoder;
import com.github.auties00.mlow.internal.framing.PacketParser;
import com.github.auties00.mlow.internal.tables.Tables;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@DisplayName("LSF decode, interpolation and conversion to filters, bit for bit")
class LsfTest {
    private static void assertFloats(ByteBuffer expected, float[] actual, int offset, int count, String where) {
        for (var i = 0; i < count; i++) {
            var want = expected.getFloat(4 * i);
            assertEquals(Float.floatToRawIntBits(want), Float.floatToRawIntBits(actual[offset + i]),
                    where + " [" + i + "]: " + want + " vs " + actual[offset + i]);
        }
    }

    @Test
    @DisplayName("frequencies to a filter: every call the module made")
    void toFilter() throws Exception {
        var stream = FixtureStream.load("wb16k-speech-dtx");
        var enter = stream.probes("mlow_nlsf_to_lpc enter arg2, mem(arg1,f32,arg2)");
        var exit = stream.probes("mlow_nlsf_to_lpc exit mem(arg0,f32,arg2+1)");
        assertFalse(enter.isEmpty());
        assertEquals(enter.size(), exit.size());
        var lsf = new Lsf();
        var in = new float[16];
        var out = new float[17];
        for (var i = 0; i < enter.size(); i++) {
            assertEquals(16, enter.get(i).captures().get(0).getInt(0));
            enter.get(i).captures().get(1).asFloatBuffer().get(in);
            lsf.toFilter(in, out, 0);
            assertFloats(exit.get(i).captures().getFirst(), out, 0, 17, enter.get(i).section() + " call " + i);
        }
    }

    /**
     * Returns the arena address of the interpolation weights of a frame decoded from its packet.
     */
    private static int interpolationTable(Toc toc, FrameParameters p) {
        var longFrames = toc.durationMs > 10 ? 1 : 0;
        var low = toc.lowBitrate ? 1 : 0;
        var log2 = longFrames - low + 1;
        if (toc.comfortNoise) {
            return Tables.rodata(log2 == 2 ? 1157232 : low == longFrames ? 1157220 : 1157216);
        }
        return Tables.rodata(log2 == 2 ? 1157184 : low == longFrames ? 1157168 : 1157160)
                + 4 * (p.interpolation << log2);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"stages-wb16k", "stages-lr8k"})
    @DisplayName("parameters, frequencies and filters of every frame, from the packets")
    void frames(String recipe) throws Exception {
        var stream = FixtureStream.load(recipe);
        var records = stream.probes("mlow_decode_parameters exit mem(arg9,u8,1416)");
        var enter = stream.probes("mlow_lsf_interpolate_to_lpc enter mem(arg0,f32,16), mem(arg1,f32,16), arg4");
        assertFalse(records.isEmpty());
        var offsets = new int[PacketParser.MAX_FRAMES];
        var sizes = new int[PacketParser.MAX_FRAMES];
        var state = new ParameterDecoder.State();
        var parser = new FrameParser();
        var toc = new Toc();
        var ec = new RangeDecoder();
        var lsf = new Lsf();
        var previousLsf = new float[16];
        var frameLsf = new float[16];
        var decoded = new ArrayList<FrameParameters>();
        var frameTocs = new ArrayList<Toc>();
        var lsfs = new ArrayList<float[]>();
        for (var p = 0; p < stream.packets().size(); p++) {
            var packet = stream.packets().get(p);
            var count = PacketParser.parse(packet, 0, packet.length, offsets, sizes);
            for (var f = 0; f < count; f++) {
                if (sizes[f] - 1 <= 1) {
                    continue;
                }
                ec.init(packet, offsets[f] + 1, sizes[f] - 1);
                toc.read(packet[offsets[f]] & 0xFF);
                parser.parse(state, ec, toc, false, true);
                for (var i = 0; i < parser.count; i++) {
                    if (toc.comfortNoise && i > 0) {
                        continue;
                    }
                    var copy = new FrameParameters();
                    copy.copyFrom(parser.frames[i]);
                    decoded.add(copy);
                    var t = new Toc();
                    t.copyFrom(toc);
                    frameTocs.add(t);
                    lsf.decode(copy, toc.lowBitrate, previousLsf, frameLsf);
                    lsfs.add(frameLsf.clone());
                }
            }
        }
        assertEquals(records.size(), decoded.size(), "frames");
        for (var i = 0; i < records.size(); i++) {
            assertRecord(records.get(i).captures().getFirst(), decoded.get(i), "frame " + i + " packet "
                    + records.get(i).packet());
        }
        // Each decoded frame's frequencies reach the interpolation, in order, among the calls of concealment and
        // comfort noise; there the filters and the new start set must match too.
        var exit = stream.probes(recipe.equals("stages-wb16k")
                ? "mlow_lsf_interpolate_to_lpc exit mem(arg5,f32,68), mem(arg1,f32,16)"
                : "mlow_lsf_interpolate_to_lpc exit mem(arg5,f32,34), mem(arg1,f32,16)");
        assertEquals(enter.size(), exit.size());
        var n = 0;
        var in = new float[16];
        var start = new float[16];
        var filters = new float[68];
        for (var c = 0; c < enter.size() && n < lsfs.size(); c++) {
            var e = enter.get(c);
            e.captures().get(0).asFloatBuffer().get(in);
            if (!java.util.Arrays.equals(floatBits(in), floatBits(lsfs.get(n)))) {
                continue;
            }
            e.captures().get(1).asFloatBuffer().get(start);
            var subframes = e.captures().get(2).getInt(0);
            assertEquals(parser.subframes, subframes);
            lsf.interpolate(in, start, interpolationTable(frameTocs.get(n), decoded.get(n)), subframes, filters,
                    null);
            var where = "call " + c + " frame " + n;
            assertFloats(exit.get(c).captures().get(0), filters, 0, 17 * subframes, where + " filters");
            assertFloats(exit.get(c).captures().get(1), start, 0, 16, where + " start");
            n++;
        }
        assertEquals(lsfs.size(), n, "frames whose frequencies reach the interpolation unchanged");
    }

    private static int[] floatBits(float[] f) {
        var out = new int[f.length];
        for (var i = 0; i < f.length; i++) {
            out[i] = Float.floatToRawIntBits(f[i]);
        }
        return out;
    }

    /**
     * Compares a parameter record with the module's, field by field at the module's offsets.
     */
    private static void assertRecord(ByteBuffer r, FrameParameters p, String where) {
        assertEquals(r.getInt(0), p.type, where + " type");
        for (var k = 0; k < 4; k++) {
            assertEquals(r.getShort(4 + 2 * k), p.gainIndex[k], where + " gain index " + k);
            assertEquals(r.getShort(12 + 2 * k), p.ltpIndex[k], where + " ltp index " + k);
            assertEquals(r.getInt(104 + 4 * k), p.gain[k], where + " gain " + k);
            assertEquals(r.getShort(1408 + 2 * k), p.subframePulses[k], where + " pulses " + k);
        }
        for (var k = 0; k < 17; k++) {
            assertEquals(r.get(20 + k), p.lsfIndex[k], where + " lsf index " + k);
        }
        assertEquals(r.getInt(40), p.interpolation, where + " interpolation");
        assertEquals(r.getInt(44), p.contour, where + " contour");
        if (p.type == 1 && p.contour >= 0) {
            for (var k = 0; k < 8; k++) {
                assertEquals(r.getInt(48 + 4 * k), p.lag[k], where + " lag " + k);
            }
        } else {
            assertEquals(r.getInt(80), p.energyIndex, where + " energy");
            assertEquals(r.getInt(84), p.energyShape, where + " energy shape");
        }
        assertEquals(r.getInt(1400), p.positions, where + " positions");
        assertEquals(r.getInt(1404), p.pulses, where + " pulses");
        for (var k = 0; k < p.positions; k++) {
            assertEquals(r.getShort(760 + 2 * k), p.position[k], where + " position " + k);
            assertEquals(r.getShort(1080 + 2 * k), p.amplitude[k], where + " amplitude " + k);
        }
    }
}
