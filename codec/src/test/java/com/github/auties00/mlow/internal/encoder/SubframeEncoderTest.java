package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.fixtures.FixtureStream;
import com.github.auties00.mlow.internal.decoder.ExcitationRecords;
import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@DisplayName("the subframe encoder of each frame, bit for bit")
class SubframeEncoderTest {
    static final String ENTER = "mlow_encode_subframes enter arg8, arg9, arg10, arg11, mem(arg1,u8,160), "
            + "mem(arg2+24,f32,7), mem(arg2+52,i32,1), mem(arg3,i32,1), mem(arg4,u8,32), mem(arg7,u8,36), "
            + "mem(arg0+984,f32,2000), mem(arg0+24800,u8,3928), mem(arg0+28728,u8,640), mem(arg0+29404,u8,704), "
            + "mem(arg0+30112,u8,3484), mem(arg0+41392,u8,8648), mem(arg0+50104,i32,1), mem(arg5,u8,1416)";
    static final String EXIT = "mlow_encode_subframes exit mem(arg0+24800,u8,3928), mem(arg0+28728,u8,640), "
            + "mem(arg0+29404,u8,704), mem(arg0+30112,u8,3484), mem(arg0+41392,u8,8648), mem(arg5,u8,1416)";
    static final String LSF = "mlow_lsf_quantize exit mem(arg8,f32,16), mem(arg12,f32,16)";
    static final String HIGHBAND = "mlow_encode_highband enter mem(arg6,f32,320)";
    /** The same probe for 10 ms frames, whose low band is 160 samples. */
    static final String HIGHBAND_10 = "mlow_encode_highband enter mem(arg6,f32,160)";
    /** The encoder-state regions the probes capture at the entry, by offset; the exit captures the last five. */
    static final int[] ENTER_REGIONS = {984, 24800, 28728, 29404, 30112, 41392, 50104};
    static final int[] EXIT_REGIONS = {24800, 28728, 29404, 30112, 41392};

    /** Rebuilds the captured regions of the encoder state at their offsets, the rest zero. */
    static ByteBuffer state(List<ByteBuffer> captures, int first, int[] regions) {
        var m = ByteBuffer.allocate(52000).order(ByteOrder.LITTLE_ENDIAN);
        for (var i = 0; i < regions.length; i++) {
            var c = le(captures.get(first + i));
            for (var k = 0; k < c.capacity(); k++) {
                m.put(regions[i] + k, c.get(k));
            }
        }
        return m;
    }

    // Offsets in the encoder state of build nov.
    static final int SIGNAL = 1048;
    static final int PREVIOUS_LSF = 24800;
    static final int LOCAL_SYNTHESIS = 24928;
    static final int AUTOCORRELATION = 25464;
    static final int PITCH = 28728;
    static final int LAGS = 28920;
    static final int CONTOUR = 29112;
    static final int VOICING = 29136;
    static final int VOICED = 29160;
    static final int RESIDUAL_ENERGY = 29184;
    static final int ENERGY_HISTORY = 29280;
    static final int RATE = 29320;
    static final int STATE = 29400;
    static final int LOCAL_EXCITATION = 41392;
    static final int LOCAL_EMPHASIS = 41504;
    static final int REDUNDANT = 41544;
    static final int LAST_VOICED = 50104;

    static ByteBuffer le(ByteBuffer b) {
        return b.duplicate().order(ByteOrder.LITTLE_ENDIAN);
    }

    static float[] floats(ByteBuffer b) {
        var out = new float[b.capacity() / 4];
        for (var i = 0; i < out.length; i++) {
            out[i] = b.getFloat(4 * i);
        }
        return out;
    }

    static int[] ints(ByteBuffer b) {
        var out = new int[b.capacity() / 4];
        for (var i = 0; i < out.length; i++) {
            out[i] = b.getInt(4 * i);
        }
        return out;
    }

    static long[] zobrist(ByteBuffer m) {
        var z = new long[160];
        for (var i = 0; i < 160; i++) {
            z[i] = m.getLong(STATE + 912 + 8 * i);
        }
        return z;
    }

    static void loadState(ByteBuffer m, SubframeState st) {
        var s = STATE;
        for (var i = 0; i < 176; i++) {
            st.error[i] = m.getFloat(s + 4 + 4 * i);
        }
        for (var i = 0; i < 16; i++) {
            st.errorMemory[i] = m.getFloat(s + 712 + 4 * i);
        }
        for (var i = 0; i < 32; i++) {
            st.setup.window[i] = m.getFloat(s + 776 + 4 * i);
        }
        for (var i = 0; i < st.history.length; i++) {
            st.history[i] = m.getFloat(s + 2192 + 4 * i);
        }
        st.setup.span = m.getInt(s + 4144);
        st.setup.markers[0] = m.getInt(s + 4148);
        st.setup.markers[1] = m.getInt(s + 4152);
        st.setup.markers[2] = m.getInt(s + 4156);
        st.setup.markers[3] = m.getInt(s + 4160);
        st.setup.count = m.getInt(s + 4164);
        st.setup.subframeUnits = m.getInt(s + 4168);
        st.setup.subframeLength = m.getInt(s + 4172);
        st.setup.order = m.getInt(s + 4176);
        st.setup.lowBitrate = m.getInt(s + 4180);
        st.setup.layoutValue = m.getInt(s + 4184);
        st.lastGain = m.getFloat(s + 4188);
        // The function-table index of the FIR filter (+4196) differs between builds and is not captured.
        st.setup.kernel = st.setup.order == 10 ? AnalysisFilters.KERNEL_FIR10 : AnalysisFilters.KERNEL_FIR;
        for (var i = 0; i < 16; i++) {
            st.previousLsf[i] = m.getFloat(PREVIOUS_LSF + 4 * i);
            st.localSynthesis[i] = m.getFloat(LOCAL_SYNTHESIS + 4 * i);
        }
        for (var i = 0; i < 5; i++) {
            st.energyHistory[i] = m.getFloat(ENERGY_HISTORY + 4 * i);
        }
        st.rateVoiced = m.getInt(RATE);
        st.rateEnergy = m.getFloat(RATE + 4);
        st.rateBudget[0] = m.getFloat(RATE + 8);
        st.rateBudget[1] = m.getFloat(RATE + 12);
        st.rateBitrate[0] = m.getFloat(RATE + 24);
        st.rateBitrate[1] = m.getFloat(RATE + 28);
        ExcitationRecords.load(m, LOCAL_EXCITATION, st.localExcitation);
        st.localEmphasis[0] = m.getFloat(LOCAL_EMPHASIS);
        st.localEmphasis[1] = m.getFloat(LOCAL_EMPHASIS + 4);
    }

    static void loadRecord(ByteBuffer m, int at, ParameterRecord r) {
        r.type = m.getInt(at);
        for (var s = 0; s < 4; s++) {
            r.gainIndex[s] = m.getShort(at + 4 + 2 * s);
            r.ltpIndex[s] = m.getShort(at + 12 + 2 * s);
            r.gain[s] = m.getInt(at + 104 + 4 * s);
            r.subframePulses[s] = m.getShort(at + 1408 + 2 * s);
        }
        for (var i = 0; i < 17; i++) {
            r.lsfIndex[i] = m.get(at + 20 + i);
        }
        r.interpolation = m.getInt(at + 40);
        r.contour = m.getInt(at + 44);
        for (var i = 0; i < 14; i++) {
            r.lag[i] = m.getInt(at + 48 + 4 * i);
        }
        for (var i = 0; i < ParameterRecord.MAX_SAMPLES; i++) {
            r.pulse[i] = m.getShort(at + 120 + 2 * i);
        }
        r.pulses = m.getInt(at + 1404);
    }

    static void assertRecord(ByteBuffer m, int at, ParameterRecord r, String where) {
        assertEquals(m.getInt(at), r.type, where + " type");
        for (var s = 0; s < 4; s++) {
            assertEquals(m.getShort(at + 4 + 2 * s), r.gainIndex[s], where + " gain index " + s);
            assertEquals(m.getShort(at + 12 + 2 * s), r.ltpIndex[s], where + " ltp index " + s);
            assertEquals(m.getInt(at + 104 + 4 * s), r.gain[s], where + " gain " + s);
            assertEquals(m.getShort(at + 1408 + 2 * s), r.subframePulses[s], where + " subframe pulses " + s);
        }
        assertEquals(m.getInt(at + 40), r.interpolation, where + " interpolation");
        assertEquals(m.getInt(at + 44), r.contour, where + " contour");
        for (var i = 0; i < 14; i++) {
            assertEquals(m.getInt(at + 48 + 4 * i), r.lag[i], where + " lag " + i);
        }
        for (var i = 0; i < ParameterRecord.MAX_SAMPLES; i++) {
            assertEquals(m.getShort(at + 120 + 2 * i), r.pulse[i], where + " pulse " + i);
        }
        assertEquals(m.getInt(at + 1404), r.pulses, where + " pulses");
    }

    static void assertFloat(ByteBuffer m, int at, float v, String where) {
        assertEquals(m.getInt(at), Float.floatToRawIntBits(v), where + ": " + m.getFloat(at) + " vs " + v);
    }

    static void assertState(ByteBuffer m, SubframeState st, String where) {
        var s = STATE;
        for (var i = 0; i < 176; i++) {
            assertFloat(m, s + 4 + 4 * i, st.error[i], where + " error " + i);
        }
        for (var i = 0; i < 16; i++) {
            assertFloat(m, s + 712 + 4 * i, st.errorMemory[i], where + " error memory " + i);
        }
        for (var i = 0; i < st.setup.order; i++) {
            assertFloat(m, s + 776 + 4 * i, st.setup.window[i], where + " window " + i);
        }
        for (var i = 0; i < st.setup.span; i++) {
            assertFloat(m, s + 2192 + 4 * i, st.history[i], where + " history " + i);
        }
        assertEquals(m.getInt(s + 4144), st.setup.span, where + " history length");
        assertEquals(m.getInt(s + 4148), st.setup.markers[0], where + " ltp 0");
        assertEquals(m.getInt(s + 4152), st.setup.markers[1], where + " ltp 1");
        assertEquals(m.getInt(s + 4156), st.setup.markers[2], where + " gain 0");
        assertEquals(m.getInt(s + 4160), st.setup.markers[3], where + " gain 1");
        assertEquals(m.getInt(s + 4164), st.setup.count, where + " counter");
        assertEquals(m.getInt(s + 4168), st.setup.subframeUnits, where + " period");
        assertEquals(m.getInt(s + 4172), st.setup.subframeLength, where + " length");
        assertEquals(m.getInt(s + 4176), st.setup.order, where + " order");
        assertEquals(m.getInt(s + 4180), st.setup.lowBitrate, where + " low bitrate");
        assertEquals(m.getInt(s + 4184), st.setup.layoutValue, where + " no feedback");
        assertFloat(m, s + 4188, st.lastGain, where + " last gain");
        for (var i = 0; i < 16; i++) {
            assertFloat(m, PREVIOUS_LSF + 4 * i, st.previousLsf[i], where + " previous lsf " + i);
            assertFloat(m, LOCAL_SYNTHESIS + 4 * i, st.localSynthesis[i], where + " local synthesis " + i);
        }
        for (var i = 0; i < 5; i++) {
            assertFloat(m, ENERGY_HISTORY + 4 * i, st.energyHistory[i], where + " energy history " + i);
        }
        assertEquals(m.getInt(RATE), st.rateVoiced, where + " rate voiced");
        assertFloat(m, RATE + 4, st.rateEnergy, where + " rate energy");
        assertFloat(m, RATE + 8, st.rateBudget[0], where + " rate budget 0");
        assertFloat(m, RATE + 12, st.rateBudget[1], where + " rate budget 1");
        assertFloat(m, RATE + 24, st.rateBitrate[0], where + " rate bitrate 0");
        assertFloat(m, RATE + 28, st.rateBitrate[1], where + " rate bitrate 1");
        ExcitationRecords.assertState(m, LOCAL_EXCITATION, st.localExcitation, where + " local");
        assertFloat(m, LOCAL_EMPHASIS, st.localEmphasis[0], where + " local emphasis 0");
        assertFloat(m, LOCAL_EMPHASIS + 4, st.localEmphasis[1], where + " local emphasis 1");
    }

    static final String[] RECIPES = {"enc-exc-mix", "enc-exc-f20", "enc-exc-f10", "enc-exc-f120", "enc-exc-swb",
        "enc-exc-wbfec", "enc-exc-swb10", "enc-exc-swblr"};

    /** Fills the inputs of a call from its entry captures and returns the frame index. */
    static int inputs(List<ByteBuffer> cap, ByteBuffer m, List<ByteBuffer> quantizer, SubframeInputs in) {
        var frame = le(cap.get(0)).getInt(0);
        var p1 = le(cap.get(4));
        var vad = le(cap.get(5));
        var p4 = le(cap.get(8));
        var p7 = le(cap.get(9));
        in.frameMillis = p1.getInt(20);
        in.bitrate = p1.getInt(32);
        in.redundancyBitrate = p1.getInt(36);
        in.complexity = p1.getInt(44);
        in.dtx = p1.getInt(64);
        in.importance = p1.getFloat(92);
        in.flatness = p1.getInt(96);
        in.redundancyCurve = p1.getInt(116);
        in.internalRate = p1.getInt(124);
        in.activity = vad.getFloat(4 * frame);
        in.anySpeech = le(cap.get(6)).getInt(0);
        in.silent = le(cap.get(7)).getInt(0);
        in.retryInterpolation = p4.getInt(4);
        in.noFeedback = p4.getInt(8);
        in.pulseBudget[0] = p4.getInt(16);
        in.pulseBudget[1] = p4.getInt(20);
        in.order = p4.getInt(24);
        in.packetMillis = p7.getInt(0);
        in.frameLength = p7.getInt(12);
        in.subframeLength = p7.getInt(16);
        in.subframes = p7.getInt(20);
        in.blocks = p7.getInt(28);
        in.lowBitrate = p7.getInt(32);
        var all = floats(m);
        in.signal = all;
        in.signalOffset = (SIGNAL + 4 * frame * in.frameLength + (in.internalRate > 16000 ? 128 : 0)) / 4;
        in.autocorrelation = all;
        in.autocorrelationOffset = (AUTOCORRELATION + 544 * frame) / 4;
        in.pitch = all;
        in.pitchOffset = (PITCH + 32 * frame) / 4;
        in.lags = ints(m);
        in.lagsOffset = (LAGS + 32 * frame) / 4;
        in.contour = m.getInt(CONTOUR + 4 * frame);
        in.voicing = m.getFloat(VOICING + 4 * frame);
        in.voiced = m.getInt(VOICED + 4 * frame);
        in.previousVoiced = frame != 0 ? m.getInt(VOICED + 4 * frame - 4) : m.getInt(LAST_VOICED);
        in.residualEnergy = all;
        in.residualEnergyOffset = (RESIDUAL_ENERGY + 16 * frame) / 4;
        in.rateFactor[0] = m.getFloat(RATE + 32);
        in.rateFactor[1] = m.getFloat(RATE + 36);
        for (var i = 0; i < 16; i++) {
            in.lsf[i] = le(quantizer.get(0)).getFloat(4 * i);
            in.lsfShape[i] = le(quantizer.get(1)).getFloat(4 * i);
        }
        return frame;
    }

    /**
     * Runs every probed call; when {@code chained}, one state runs through all the calls from the initial state and
     * must equal the module's at each entry, otherwise each call starts from the module's entry state.
     */
    static void run(String recipe, boolean chained) throws Exception {
        Skip.unless(Files.exists(FixtureStream.FIXTURES.resolve(recipe + ".mlfx.gz")), "opt-in:dev-fixtures",
                "development recipe " + recipe + " is not derived into the committed fixtures");
        var stream = FixtureStream.load(recipe);
        var enter = stream.probes(ENTER);
        var exit = stream.probes(EXIT);
        var lsf = stream.probes(LSF);
        var highband = stream.probes(HIGHBAND).isEmpty() ? stream.probes(HIGHBAND_10) : stream.probes(HIGHBAND);
        var highbandCall = 0;
        assertFalse(enter.isEmpty());
        assertEquals(0, enter.getFirst().packet(), "the probes start at the first packet");
        var encoder = new SubframeEncoder();
        var in = new SubframeInputs();
        var record = new ParameterRecord();
        var redundant = new ParameterRecord();
        var failures = new ArrayList<String>();
        var voicedCalls = 0;
        SubframeState st = null;
        for (var c = 0; c < Math.min(enter.size(), exit.size()); c++) {
            var cap = enter.get(c).captures();
            var m = state(cap, 10, ENTER_REGIONS);
            var frame = inputs(cap, m, lsf.get(c).captures(), in);
            var where = "call " + c + " (packet " + enter.get(c).packet() + ", frame " + frame + ", voiced "
                    + in.voiced + ")";
            if (st == null || !chained) {
                st = new SubframeState(zobrist(m));
                if (!chained) {
                    loadState(m, st);
                }
            }
            if (chained) {
                try {
                    assertState(m, st, where + " entry");
                } catch (AssertionError e) {
                    failures.add(e.getMessage());
                    break;
                }
            }
            loadRecord(le(cap.get(17)), 0, record);
            loadRecord(m, REDUNDANT + 1416 * frame, redundant);
            encoder.encode(st, in, record, redundant);
            var out = exit.get(c).captures();
            var mo = state(out, 0, EXIT_REGIONS);
            if (in.voiced != 0) {
                voicedCalls++;
            }
            try {
                assertRecord(le(out.get(5)), 0, record, where + " record");
                if (encoder.highbandDue) {
                    var low = le(highband.get(highbandCall++).captures().get(0));
                    for (var i = 0; i < in.frameLength; i++) {
                        assertFloat(low, 4 * i, encoder.lowBand[16 + i], where + " low band " + i);
                    }
                }
                assertRecord(mo, REDUNDANT + 1416 * frame, redundant, where + " redundant");
                assertState(mo, st, where);
            } catch (AssertionError e) {
                failures.add(e.getMessage());
                if (chained) {
                    break;
                }
            }
        }
        assertEquals(List.of(), failures.subList(0, Math.min(failures.size(), 8)),
                failures.size() + " failing calls of " + enter.size() + " (" + voicedCalls + " voiced)");
        assertEquals(highband.size(), highbandCall, "every low band handed to the high-band encoder is checked");
    }

    @Nested
    @DisplayName("against the module's calls")
    class Calls {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.internal.encoder.SubframeEncoderTest#recipes")
        @DisplayName("every call, from the module's entry state")
        void each(String recipe) throws Exception {
            run(recipe, false);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.internal.encoder.SubframeEncoderTest#recipes")
        @DisplayName("every call in sequence, from the initial state, the state equal to the module's at each entry")
        void chained(String recipe) throws Exception {
            run(recipe, true);
        }
    }

    static String[] recipes() {
        return RECIPES;
    }
}
