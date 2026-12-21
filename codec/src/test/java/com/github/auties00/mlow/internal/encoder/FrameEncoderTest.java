package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.fixtures.FixtureStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@DisplayName("the frame encoder's analysis, at each subframe encoder's entry, bit for bit")
class FrameEncoderTest {
    static final String SUBFRAMES = "mlow_encode_subframes enter arg8, mem(arg0+24748,u8,32), "
            + "mem(arg0+28728,u8,456), mem(arg2+52,i32,2), mem(arg0+600,f32,2128), mem(arg0+9112,f32,1000)";
    static final String SPECTRUM = "mlow_lpc_analysis exit arg5, mem(arg6,f32,257)";
    static final String PITCH_INPUT = "mlow_fir1 enter arg1, mem(arg0,f32,arg1)";
    static final String CONTROL = "mlow_encode exit ret, mem(arg1,u8,176), mem(arg6,i32,1)";

    /** Checks the frame encoder's state where the module calls the subframe encoder. */
    static final class Checker implements FrameEncoder.Subframes {
        final String name;
        final List<FixtureStream.Probe> entries;
        final List<FixtureStream.Probe> spectra;
        final List<FixtureStream.Probe> inputs;
        int call;
        int spectrum;
        int input;

        Checker(FixtureStream stream, String name) throws java.io.IOException {
            this.name = name;
            entries = stream.probes(SUBFRAMES);
            spectra = stream.probes(SPECTRUM);
            inputs = stream.probes(PITCH_INPUT);
        }

        @Override
        public void encode(FrameEncoder f, EncoderControl c, Vad vad, int frame, boolean continues) {
            if (call >= entries.size()) {
                return;
            }
            var p = entries.get(call++);
            var where = name + " packet " + p.packet() + " frame " + frame;
            var caps = p.captures();
            assertEquals(caps.get(0).getInt(0), frame, where + " frame index");
            floats(caps.get(4), f.signal, 0, 2128, where + " analysis buffer");
            if (c.internalRate > 16000) {
                floats(caps.get(5), f.high, 0, f.packetMs * 16, where + " high band");
            }
            while (spectrum < spectra.size() && spectra.get(spectrum).captures().get(0).getInt(0) != 16) {
                spectrum++;
            }
            if (spectrum < spectra.size()) {
                floats(spectra.get(spectrum++).captures().get(1), f.spectrum, 0, 257, where + " spectrum");
            }
            if (vad.anySpeech) {
                var n = f.frameLength;
                var pitchLength = n + PitchAnalysis.HISTORY + PitchAnalysis.LOOKAHEAD;
                while (input < inputs.size() && inputs.get(input).captures().get(0).getInt(0) != pitchLength) {
                    input++;
                }
                if (input < inputs.size()) {
                    floats(inputs.get(input++).captures().get(1), f.residual, FrameEncoder.RESIDUAL_END - n
                            - PitchAnalysis.HISTORY, n + PitchAnalysis.HISTORY + PitchAnalysis.LOOKAHEAD,
                            where + " residual");
                }
            }
            var st = caps.get(1);
            assertEquals(st.getInt(0), Float.floatToRawIntBits(f.pitch.previousLagValue), where + " lag value");
            assertEquals(st.getInt(4), Float.floatToRawIntBits(f.pitch.previousCorrelation), where + " correlation");
            assertEquals(st.getInt(8), f.pitch.previousCoarse, where + " coarse lag");
            assertEquals(st.getInt(12), f.pitch.previousLag, where + " lag");
            var r = caps.get(2);
            for (var i = 0; i < FrameEncoder.MAX_FRAMES * 8; i++) {
                assertEquals(r.getInt(4 * i), Float.floatToRawIntBits(f.lagValues[i]), where + " lag value " + i);
                assertEquals(r.getInt(192 + 4 * i), f.lags[i], where + " lag " + i);
            }
            for (var i = 0; i < FrameEncoder.MAX_FRAMES; i++) {
                assertEquals(r.getInt(384 + 4 * i), f.contour[i], where + " contour " + i);
                assertEquals(r.getInt(408 + 4 * i), Float.floatToRawIntBits(f.voicing[i]), where + " voicing " + i);
                assertEquals(r.getInt(432 + 4 * i), f.voiced[i], where + " voiced " + i);
            }
        }

        static void floats(ByteBuffer b, float[] x, int offset, int count, String where) {
            for (var i = 0; i < count; i++) {
                if (b.getInt(4 * i) != Float.floatToRawIntBits(x[offset + i])) {
                    assertEquals(b.getFloat(4 * i), x[offset + i], where + " " + i);
                    assertEquals(b.getInt(4 * i), Float.floatToRawIntBits(x[offset + i]), where + " " + i);
                }
            }
        }

        @Override
        public void reset() {
        }

        @Override
        public void copyFrom(FrameEncoder.Subframes other) {
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"trunk-swb48k-cx3", "trunk-swblr-cx1", "trunk-lr8k-cx1", "trunk-f10-cx2",
            "trunk-f20-cx4", "trunk-f120-cx5", "trunk-fec-cx6", "trunk-fecfix-cx1", "trunk-nb8k-cx1",
            "trunk-wb24k-cx0", "trunk-tuned-cx2"})
    @DisplayName("input, high-pass, band split, analysis buffer, LPC, residual, pitch, voicing and rate split")
    void analysis(String name) throws Exception {
        var stream = PacketEncoderTest.fixture(name);
        var recipe = EncoderRecipe.load(name);
        var checker = new Checker(stream, name);
        assertFalse(checker.entries.isEmpty());
        var exits = stream.probes(CONTROL);
        var e = new PacketEncoder(recipe.rate(), checker);
        recipe.apply(e);
        var input = stream.input();
        var frame = recipe.rate() * recipe.frameMs() / 1000;
        var out = new byte[1276];
        var packets = stream.packets();
        for (var p = 0; p < packets.size() && checker.call < checker.entries.size(); p++) {
            recipe.applyScheduled(e, p);
            e.encode(input, p * frame, frame, out, 0, 4000);
            var where = name + " packet " + p;
            assertEquals(packets.get(p)[0], out[0], where + " TOC");
            var x = exits.get(p).captures().get(1);
            var c = e.control();
            assertEquals(x.getInt(24), c.bitrate, where + " bitrate");
            assertEquals(x.getInt(32), c.primaryBitrate, where + " primary bitrate");
            assertEquals(x.getInt(36), c.fecBitrate, where + " redundancy bitrate");
            assertEquals(x.getInt(60), c.redundancy ? 1 : 0, where + " redundancy");
            assertEquals(x.getInt(72), c.maxBits, where + " bits");
            assertEquals(x.getInt(124), c.internalRate, where + " internal rate");
            assertEquals(x.getInt(128), c.previousInternalRate, where + " previous internal rate");
        }
        assertEquals(checker.entries.size(), checker.call, name + " subframe encoder calls");
    }
}
