/* Implements MLow per spec/encoder/excitation.md. */
package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.internal.decoder.Filters;
import com.github.auties00.mlow.internal.decoder.Lsf;
import com.github.auties00.mlow.internal.math.Libm;
import com.github.auties00.mlow.internal.math.Musl;
import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;

import java.util.Arrays;

/**
 * The subframe encoder of one frame, after the quantization of its line spectral frequencies: the subframe filters
 * (with an alternative interpolation tried at higher complexities), the residual, the per-subframe pulse budgets
 * from the bitrate and the signal, the long-term predictor's tap search, the pulse search, the joint search of the
 * gain and long-term indices, the gains of a frame that is not voiced, and the local decoding of the low band that
 * the high band of the 32 kHz layout is coded against.
 *
 * <p>The encoder fills the main frame's parameter record and, when the redundant copy has a pulse budget, the
 * redundant record. An instance holds scratch space only (zero allocation per call); the state lives in
 * {@link SubframeState}. Instances are not thread-safe.
 */
public final class SubframeEncoder {
    private static final int MAX_FRAME = 320;
    private static final int TAPS = SearchSetup.MAX_ORDER + 1;
    /** The bandwidth-expansion factors of the weighting filters: voiced, then other, each wideband then low. */
    private static final int WEIGHTING_GAMMA_VOICED = Tables.rodata(1157144);
    private static final int WEIGHTING_GAMMA = Tables.rodata(1157152);
    private static final int INTERPOLATION_ALT_2 = Tables.rodata(1157176);
    private static final int INTERPOLATION_ALT_4 = Tables.rodata(1157200);
    private static final int BUDGET_CURVE = Tables.rodata(1157376);
    private static final int BUDGET_CURVE_REDUNDANT = Tables.rodata(1157408);
    private static final int BUDGET_KNEE = Tables.rodata(1157632);
    private static final int COMPLEXITY_SCALE = Tables.rodata(1157712);
    private static final int ENERGY_SHAPE_TABLE = Tables.rodata(1204576);
    private static final int VOICED = TableRoles.VOICED;
    private static final float E = 0x1.5bf0a8p+1f;

    private final Lsf lsf = new Lsf();
    private final LpcAnalysis lpc = new LpcAnalysis();
    private final PulseSearch search = new PulseSearch();

    /** The subframe filters, 17 floats each. */
    public final float[] filters = new float[4 * 17];
    /** The interpolated frequencies of each subframe, 16 floats each. */
    public final float[] subframeLsf = new float[4 * 16];
    /** The frame's excitation (pulses times gain plus the long-term prediction), the local decoder's input. */
    public final float[] excitation = new float[MAX_FRAME];
    /**
     * The low band the local decoder rebuilt (32 kHz layout), after 16 samples of the synthesis memory it started
     * from; the high-band encoder's input.
     */
    public final float[] lowBand = new float[16 + MAX_FRAME];
    /** Whether the last call ran the local decoder and the high band is due. */
    public boolean highbandDue;

    private final float[] residual = new float[MAX_FRAME];
    private final float[] residual2 = new float[MAX_FRAME];
    private final float[] rms = new float[4];
    private final float[] rms2 = new float[4];
    private final float[] filters2 = new float[4 * 17];
    private final float[] subframeLsf2 = new float[4 * 16];
    private final float[] savedLsf = new float[16];
    private final float[] weighting = new float[4 * TAPS];
    private final float[] measure = new float[4];
    private final float[] unvoicedEnergy = new float[4];
    private final float[] energies = new float[25];
    private final short[] budget = new short[2];
    private final float[] perPulse = new float[2];
    private final short[] schedule = new short[PulseSearch.MAX_PULSES];
    private final short[] counts = new short[2];
    private final short[] ltp = new short[2];
    private final short[] gainIndex = new short[2];
    private final short[] pulses = new short[2 * PulseSearch.MAX_PULSES];
    private final float[] gains = new float[2];
    private final float[] pulseEnergies = new float[2];
    private final float[] logGains = new float[4];

    /** The weighted impulse response, after 16 samples of synthesis memory. */
    private final float[] impulse = new float[16 + PulseSearch.MAX_LENGTH];
    private final float[] reversed = new float[2 * TAPS + PulseSearch.MAX_LENGTH];
    private final float[] d = new float[PulseSearch.MAX_LENGTH];
    private final float[] dLtp = new float[PulseSearch.MAX_LENGTH];
    private final float[] zir = new float[TAPS + 16 + TAPS];
    private final float[] zirFiltered = new float[TAPS];
    private final float[] zirBack = new float[TAPS];
    private final float[] acb = new float[2 * PulseSearch.MAX_LENGTH];
    private final float[] hAcb = new float[2 * PulseSearch.MAX_LENGTH];
    private final float[] ltpOut = new float[PulseSearch.MAX_LENGTH];
    private final float[] taps = new float[2];
    private final float[] target = new float[TAPS + PulseSearch.MAX_LENGTH + TAPS];
    private final float[] filtered = new float[PulseSearch.MAX_LENGTH + TAPS];
    private final float[] raw = new float[PulseSearch.MAX_LENGTH];
    private final float[] scaled = new float[PulseSearch.MAX_LENGTH];
    private final float[] exc = new float[PulseSearch.MAX_LENGTH];
    private final float[] err = new float[PulseSearch.MAX_LENGTH];
    private final int[] gainCandidate = new int[2];
    private final float[] gainValue = new float[2];
    private final float[] gainRate = new float[2];
    private final float[] localIn = new float[PulseSearch.MAX_LENGTH];
    private final float[] localNoise = new float[PulseSearch.MAX_LENGTH];
    private final float[] localEmphasized = new float[PulseSearch.MAX_LENGTH];

    /**
     * Encodes the subframes of one frame.
     *
     * @param st the state
     * @param in the frame's inputs
     * @param record receives the main frame's parameters (type, gain, long-term and energy indices, interpolation
     *               flag, pitch, pulses); cleared by the caller, as the pulse counts are added to it
     * @param redundant receives the redundant copy's pulses and indices when it has a pulse budget; cleared by the
     *                  caller, as the pulse counts are added to it
     */
    public void encode(SubframeState st, SubframeInputs in, ParameterRecord record, ParameterRecord redundant) {
        var subframes = in.subframes;
        var length = in.subframeLength;
        var low = in.lowBitrate;
        System.arraycopy(st.previousLsf, 0, savedLsf, 0, 16);
        lsf.interpolate(in.lsf, st.previousLsf, subframes == 4 ? TableRoles.INTERPOLATION_4
                : subframes == 2 ? TableRoles.INTERPOLATION_2 : TableRoles.INTERPOLATION_1, subframes, filters,
                subframeLsf);
        analysisResidual(in, filters, residual);
        var alternative = 0;
        if (in.retryInterpolation != 0 && subframes >= 2 && in.anySpeech != 0) {
            subframeRms(residual, length, subframes, rms);
            lsf.interpolate(in.lsf, savedLsf, subframes == 4 ? INTERPOLATION_ALT_4 : INTERPOLATION_ALT_2, subframes,
                    filters2, subframeLsf2);
            analysisResidual(in, filters2, residual2);
            subframeRms(residual2, length, subframes, rms2);
            var sum2 = rms2[0];
            for (var s = 1; s < subframes; s++) {
                sum2 = sum2 + rms2[s];
            }
            var sum = rms[0];
            for (var s = 1; s < subframes; s++) {
                sum = sum + rms[s];
            }
            if (sum2 < sum * 0x1.fef9dcp-1f) {
                System.arraycopy(savedLsf, 0, st.previousLsf, 0, 16);
                System.arraycopy(subframeLsf2, 0, subframeLsf, 0, 16 * subframes);
                System.arraycopy(filters2, 0, filters, 0, 17 * subframes);
                System.arraycopy(residual2, 0, residual, 0, in.frameLength);
                alternative = 1;
            }
        }
        var order = in.order;
        var gamma = Tables.f32((in.voiced != 1 ? WEIGHTING_GAMMA : WEIGHTING_GAMMA_VOICED) + 4 * low);
        for (var s = 0; s < subframes; s++) {
            lpc.emphasizedLpc(in.autocorrelation, in.autocorrelationOffset + 34 * s, gamma, weighting, TAPS * s,
                    order);
        }
        st.setup.init(length, (in.packetMillis << 4) / length, order, in.noFeedback, low);
        var threshold = threshold(in);
        transientMeasure(st, in, threshold);
        var voiced = in.voiced;
        for (var s = 0; s < subframes; s++) {
            subframe(st, in, s, threshold, record, redundant);
        }
        if (voiced == 0) {
            unvoicedGains(in, record);
        }
        record.interpolation = alternative;
        record.type = voiced;
        System.arraycopy(in.lags, in.lagsOffset, record.lag, 0, 8);
        record.contour = in.contour;
        // The 32 kHz layout: the main encoder (the only one in scope) decodes the low band locally and the caller
        // then runs the high-band encoder on it. The module's secondary (RED) encoder, out of scope, skips the local
        // decoder and passes no low band.
        highbandDue = in.internalRate >= 16001;
        if (highbandDue) {
            localDecode(st, in, record);
        }
    }

    /** The residual of the frame through each subframe's filter: {@code x[n] + sum_{k=1..16} a[k] x[n - k]}. */
    private static void analysisResidual(SubframeInputs in, float[] a, float[] out) {
        var x = in.signal;
        for (var s = 0; s < in.subframes; s++) {
            var at = in.signalOffset + s * in.subframeLength;
            for (var n = 0; n < in.subframeLength; n++) {
                var acc = x[at + n];
                for (var k = 1; k < 17; k++) {
                    acc = a[17 * s + k] * x[at + n - k] + acc;
                }
                out[s * in.subframeLength + n] = acc;
            }
        }
    }

    private static void subframeRms(float[] r, int length, int subframes, float[] out) {
        for (var s = 0; s < subframes; s++) {
            var e = 0.0f;
            for (var n = 0; n < length; n++) {
                var v = r[s * length + n];
                e = v * v + e;
            }
            out[s] = (float) StrictMath.sqrt(e + 0x1.4484cp-100f);
        }
    }

    /** The transient threshold below which a subframe of an unvoiced pair of frames gets no pulse. */
    private static float threshold(SubframeInputs in) {
        int rate;
        if (in.flatness != 0) {
            if (in.lowBitrate != 0) {
                return 0.5f;
            }
            var bitrate = in.bitrate;
            var a = in.activity;
            if (!(a < 1.0f)) {
                rate = bitrate;
            } else {
                rate = Libm.truncate((float) StrictMath.sqrt(a + 0x1.197998p-40f) * (float) bitrate);
            }
        } else {
            if (in.lowBitrate != 0) {
                return 0.5f;
            }
            rate = in.bitrate;
        }
        var x = (float) rate * -0x1.0624dep-14f + 1.125f;
        var below = x < 0.5f;
        var positive = x > 0.0f;
        var clipped = positive ? (below ? 0.0f : 0.5f) : 0.0f;
        return positive ? (below ? x : clipped) : clipped;
    }

    /**
     * The transient measure of each subframe of an unvoiced frame (the peakiness of its 16-sample energies, with the
     * last frame's five when they are smaller, plus a twentieth of the quantizer's spectral flatness term), or the
     * threshold plus 0.1 for a voiced frame.
     */
    private void transientMeasure(SubframeState st, SubframeInputs in, float threshold) {
        var value = threshold + 0x1.99999ap-4f;
        var history = st.energyHistory;
        for (var s = 0; s < in.subframes; s++) {
            if (in.voiced == 0) {
                var length = in.subframeLength;
                Arrays.fill(energies, 0.0f);
                var blocks = length / 16;
                if (length > 15) {
                    for (var b = 0; b < blocks; b++) {
                        var e = 0.0f;
                        for (var i = 0; i < 16; i++) {
                            var v = residual[s * length + 16 * b + i];
                            e = v * v + e;
                        }
                        energies[5 + b] = e + 0x1.b7cdfep-29f;
                    }
                }
                var past = 0.0f;
                var now = 0.0f;
                for (var i = 0; i < 5; i++) {
                    past = past + history[i];
                    now = now + energies[5 + i];
                }
                int count;
                if (!(now > past)) {
                    count = blocks;
                } else {
                    System.arraycopy(history, 0, energies, 0, 5);
                    count = blocks + 5;
                }
                System.arraycopy(energies, blocks, history, 0, 5);
                var peak = -1.0f;
                if (count > 0) {
                    var start = blocks + 5 - count;
                    var sum = 0.0f;
                    for (var i = 0; i < count; i++) {
                        sum = sum + energies[start + i];
                    }
                    var sq = sum * sum;
                    if (sq > 0.0f) {
                        var e2 = 0.0f;
                        for (var i = 0; i < count; i++) {
                            var v = energies[start + i];
                            e2 = v * v + e2;
                        }
                        peak = ((e2 * (float) count) / sq) + -1.0f;
                    }
                }
                var shape = in.lsfShape;
                var sum = 0.0f;
                for (var i = 0; i < 16; i++) {
                    sum = sum + shape[i];
                }
                var sq = sum * sum;
                float flat;
                if (sq <= 0.0f) {
                    flat = -1.0f;
                } else {
                    var e2 = 0.0f;
                    for (var i = 0; i < 16; i++) {
                        var v = shape[i];
                        e2 = v * v + e2;
                    }
                    flat = ((e2 * 16.0f) / sq) + -1.0f;
                }
                value = flat * 0x1.99999ap-5f + peak;
            }
            measure[s] = value;
        }
    }

    private void subframe(SubframeState st, SubframeInputs in, int s, float threshold, ParameterRecord record,
                          ParameterRecord redundant) {
        var length = in.subframeLength;
        var low = in.lowBitrate;
        var subframes = in.subframes;
        var voiced = in.voiced;
        budgets(st, in, s);
        if (measure[s] < threshold && (voiced | in.previousVoiced) == 0) {
            budget[0] = 0;
            budget[1] = 0;
        }
        var blockStart = s * in.blocks;
        var maxPulses = (length * in.pulseBudget[low]) / 320;
        if (voiced != 0 && low != 0) {
            var p = in.pitch[in.pitchOffset + blockStart + in.blocks - 1] / (float) length;
            maxPulses = Libm.truncate(Libm.roundf((p < 1.0f ? p : 1.0f) * (float) maxPulses));
        }
        buildSchedule(maxPulses);

        var order = st.setup.order;
        var resOff = s * length;
        var pitchVoiced = in.pitch[in.pitchOffset + blockStart + 1];

        // The weighted impulse response, windowed, and its autocorrelation.
        Filters.synthesis16(weighting, TAPS * s, order, filters, 17 * s, impulse, 16);
        for (var i = 0; i < order; i++) {
            impulse[16 + i] = st.setup.window[i] * impulse[16 + i];
        }
        var rev = TAPS;
        for (var i = 0; i < order; i++) {
            reversed[rev + i] = impulse[16 + order - 1 - i];
        }
        Arrays.fill(reversed, rev - (order - 1), rev, 0.0f);
        var r = search.autocorrelation;
        AnalysisFilters.run(st.setup.kernel, reversed, rev, order, impulse, 16, order, r, 0);
        for (var i = 0; i < order / 2; i++) {
            var t = r[i];
            r[i] = r[order - 1 - i];
            r[order - 1 - i] = t;
        }
        Arrays.fill(r, order, length, 0.0f);
        var sym = search.symmetric;
        Arrays.fill(sym, 0.0f);
        sym[PulseSearch.CENTRE] = r[0];
        for (var i = 0; i <= order; i++) {
            sym[PulseSearch.CENTRE + i] = r[i];
            sym[PulseSearch.CENTRE - i] = r[i];
        }
        var kernel = PulseSearch.CENTRE - order + 1;
        Correlation.correlate(sym, kernel, order, residual, resOff, d, 0, length);

        // The noise feedback: the zero-input response of the last subframe's error through the weighted filter.
        float targetBase;
        if (st.setup.layoutValue == 0) {
            var mem = order - 1 <= 16 ? 16 : order - 1;
            var z = mem;
            Arrays.fill(zir, z, z + order, 0.0f);
            System.arraycopy(st.feedback(), 16 + length - mem, zir, z - mem, mem);
            Filters.synthesis16(zir, z, order, filters, 17 * s, zir, z);
            AnalysisFilters.run(st.setup.kernel, zir, z, order, weighting, TAPS * s, order, zirFiltered, 0);
            var zr = TAPS;
            for (var i = 0; i < order; i++) {
                reversed[zr + i] = zirFiltered[order - 1 - i];
            }
            Arrays.fill(reversed, zr - (order - 1), zr, 0.0f);
            AnalysisFilters.run(st.setup.kernel, reversed, zr, order, impulse, 16, order, zirBack, 0);
            for (var i = 0; i < order / 2; i++) {
                var t = zirBack[i];
                zirBack[i] = zirBack[order - 1 - i];
                zirBack[order - 1 - i] = t;
            }
            if (!(pitchVoiced > 0.0f)) {
                targetBase = 0.0f;
            } else {
                var a = 0.0f;
                for (var i = 0; i < length; i++) {
                    a = d[i] * residual[resOff + i] + a;
                }
                if (order <= 0) {
                    targetBase = (a + 0.0f) + 0.0f;
                } else {
                    var b = 0.0f;
                    for (var i = 0; i < order; i++) {
                        b = zirBack[i] * residual[resOff + i] + b;
                    }
                    var c = 0.0f;
                    for (var i = 0; i < order; i++) {
                        var v = zirFiltered[i];
                        c = v * v + c;
                    }
                    targetBase = ((b + b) + a) + c;
                }
            }
            for (var i = 0; i < order; i++) {
                d[i] = zirBack[i] + d[i];
            }
        } else {
            Arrays.fill(zirFiltered, 0, order, 0.0f);
            var a = 0.0f;
            if (pitchVoiced > 0.0f && length > 0) {
                for (var i = 0; i < length; i++) {
                    a = d[i] * residual[resOff + i] + a;
                }
            }
            targetBase = a;
        }

        // The long-term predictor's taps.
        ltp[0] = -1;
        ltp[1] = -1;
        var t = TAPS;
        float rAA = 0, rBA = 0, rAB = 0, rBB = 0, cA = 0, cB = 0;
        var ltpTable = st.setup.lowBitrate == 1 ? TableRoles.LTP_TAPS_LOW : TableRoles.LTP_TAPS;
        if (!(pitchVoiced > 0.0f)) {
            System.arraycopy(residual, resOff, target, t, length);
        } else {
            adaptiveCodebook(in.pitch, in.pitchOffset + blockStart, length / 40, st.history, st.setup.span, acb);
            for (var v = 0; v < 2; v++) {
                Correlation.correlate(sym, kernel, order, acb, v * length, hAcb, v * length, length);
                var aa = 0.0f;
                var ba = 0.0f;
                var cv = 0.0f;
                if (length > 0) {
                    for (var i = 0; i < length; i++) {
                        aa = acb[i] * hAcb[v * length + i] + aa;
                    }
                    for (var i = 0; i < length; i++) {
                        ba = acb[length + i] * hAcb[v * length + i] + ba;
                    }
                    for (var i = 0; i < length; i++) {
                        cv = acb[v * length + i] * d[i] + cv;
                    }
                }
                if (v == 0) {
                    rAA = aa;
                    rBA = ba;
                    cA = cv;
                } else {
                    rAB = aa;
                    rBB = ba;
                    cB = cv;
                }
            }
            var rates = VOICED + (st.setup.lowBitrate == 1 ? 1348 : 2436) + 64 * st.setup.markers[1] + 64;
            var best = 0x1.93e594p+99f;
            var index = 0;
            for (var i = 0; i < 16; i++) {
                var t0 = (float) Tables.s16(ltpTable + 4 * i) * 0x1p-14f;
                var t1 = (float) Tables.s16(ltpTable + 4 * i + 2) * 0x1p-14f;
                var c = cA * t0 + cB * t1;
                var cost = Tables.f32(rates + 4 * i) * ((targetBase + ((t0 * (rAA * t0 + rBA * t1))
                        + (t1 * (rAB * t0 + rBB * t1)))) - (c + c));
                var better = cost < best;
                best = better ? cost : best;
                index = better ? i : index;
            }
            if (length > 0) {
                var m0 = (float) (-Tables.s16(ltpTable + 4 * index)) * 0x1p-14f;
                for (var i = 0; i < length; i++) {
                    dLtp[i] = m0 * hAcb[i] + d[i];
                }
                var m1 = (float) (-Tables.s16(ltpTable + 4 * index + 2)) * 0x1p-14f;
                for (var i = 0; i < length; i++) {
                    dLtp[i] = m1 * hAcb[length + i] + dLtp[i];
                }
            }
            ltp[1] = (short) index;
            taps[0] = (float) Tables.s16(ltpTable + 4 * index) * 0x1p-14f;
            taps[1] = (float) Tables.s16(ltpTable + 4 * index + 2) * 0x1p-14f;
            applyTaps(length, acb, taps, ltpOut);
            ltp[0] = ltp[1];
            System.arraycopy(residual, resOff, target, t, length);
            for (var i = 0; i < length; i++) {
                target[t + i] = ltpOut[i] * -0x1.ccccccp-1f + target[t + i];
            }
        }
        Arrays.fill(target, t + length, t + length + order, 0.0f);
        Arrays.fill(target, t - (order - 1), t, 0.0f);
        AnalysisFilters.run(st.setup.kernel, target, t, length + order, impulse, 16, order, filtered, 0);
        for (var i = 0; i < order; i++) {
            filtered[i] = zirFiltered[i] + filtered[i];
        }
        var energy = 0.0f;
        for (var i = 0; i < length + order; i++) {
            var v = filtered[i];
            energy = v * v + energy;
        }
        var cost0 = energy / (perPulse[0] + 0x1.0624dep-10f);
        var cost1 = energy / (perPulse[1] + 0x1.0624dep-10f);

        // The pulses.
        var lag = Libm.truncate(in.pitch[in.pitchOffset + blockStart + length / 40 - 1]);
        counts[0] = 0;
        counts[1] = 0;
        gains[0] = 0.0f;
        gains[1] = 0.0f;
        pulseEnergies[0] = 0.0f;
        pulseEnergies[1] = 0.0f;
        var searchTarget = pitchVoiced > 0.0f ? dLtp : d;
        search.search(searchTarget, 0, length, order, budget, schedule, cost0, cost1, lag, st.setup.lowBitrate != 0,
                st.zobrist, counts, pulses, gains, pulseEnergies);

        // The gain and long-term indices of each budget, then the excitation of the main budget.
        gainIndex[0] = -1;
        gainIndex[1] = -1;
        var scale = 0.0f;
        for (var v = 0; v < 2; v++) {
            var n = counts[v];
            Arrays.fill(raw, 0, length, 0.0f);
            for (var j = 0; j < n; j++) {
                var p = pulses[v * PulseSearch.MAX_PULSES + j];
                var sgn = (p >> 14) | 1;
                var at = (short) (sgn * p - 1);
                raw[at] = raw[at] + (float) sgn;
            }
            System.arraycopy(raw, 0, scaled, 0, length);
            if (n <= 0) {
                continue;
            }
            int address;
            if (pitchVoiced > 0.0f) {
                if (st.setup.lowBitrate != 0 && length > lag) {
                    for (var i = lag; i < length; i++) {
                        scaled[i] = scaled[i - lag] * 0x1.e66666p-1f + scaled[i];
                    }
                }
                var g = gains[v];
                var level = Musl.log10f(g > 0.0f ? g + 0x1.cd2b2ap-54f : 0x1.cd2b2ap-54f) * 20.0f;
                level = level > -100.0f ? level : -100.0f;
                var energyV = pulseEnergies[v];
                var eA = 0.0f;
                var eB = 0.0f;
                var eD = 0.0f;
                if (length > 0) {
                    for (var i = 0; i < length; i++) {
                        eA = hAcb[i] * scaled[i] + eA;
                    }
                    for (var i = 0; i < length; i++) {
                        eB = hAcb[length + i] * scaled[i] + eB;
                    }
                    for (var i = 0; i < length; i++) {
                        eD = d[i] * scaled[i] + eD;
                    }
                }
                var first = Libm.truncate((float) Math.floor(level < 0.0f ? (level + 100.0f) / 3.0f : 0x1.0aaaaap+5f));
                first = first > 0 ? first : 0;
                first = first >= 32 ? 32 : first;
                var previous = st.setup.markers[2 + v];
                for (var j = 0; j < 2; j++) {
                    var idx = j + first;
                    gainCandidate[j] = idx;
                    gainValue[j] = Tables.f32(VOICED + 3732 + 4 * idx);
                    gainRate[j] = Tables.f32(previous == -1 ? VOICED + 4232 + 4 * idx
                            : VOICED + 4368 + 4 * (previous + 34 - idx));
                }
                var rates = VOICED + (st.setup.lowBitrate == 1 ? 1348 : 2436) + 64 * st.setup.markers[v] + 64;
                var best = 0x1.93e594p+99f;
                var bestLtp = 0;
                var bestGain = 0;
                for (var i = 0; i < 16; i++) {
                    var t0 = (float) Tables.s16(ltpTable + 4 * i) * 0x1p-14f;
                    var t1 = (float) Tables.s16(ltpTable + 4 * i + 2) * 0x1p-14f;
                    var c = cA * t0 + cB * t1;
                    var pe = eA * t0 + eB * t1;
                    var qb = rAB * t0 + rBB * t1;
                    var qa = rAA * t0 + rBA * t1;
                    var rate = Tables.f32(rates + 4 * i);
                    for (var j = 0; j < 2; j++) {
                        var g2 = gainValue[j];
                        var cc = eD * g2 + c;
                        var cost = rate * (gainRate[j] * ((targetBase + ((g2 * (energyV * g2 + pe))
                                + ((t0 * (eA * g2 + qa)) + (t1 * (eB * g2 + qb))))) - (cc + cc)));
                        if (best > cost) {
                            bestGain = gainCandidate[j];
                            bestLtp = i;
                            best = cost;
                        }
                    }
                }
                ltp[v] = (short) bestLtp;
                var gi = (short) bestGain;
                var clamped = (bestGain << 16) >= (33 << 16) ? 33 : gi > 0 ? gi : 0;
                gainIndex[v] = (short) clamped;
                address = VOICED + 3732 + 4 * clamped;
            } else {
                var level = Musl.log10f(gains[v] + 0x1.cd2b2ap-54f) * 20.0f;
                level = level > -90.0f ? level : -90.0f;
                var idx = Libm.truncate(Libm.roundf(level < 0.0f ? level + 90.0f : 90.0f));
                gainIndex[v] = (short) idx;
                address = VOICED + 3868 + 4 * idx;
            }
            scale = Tables.f32(address);
            for (var i = 0; i < length; i++) {
                scaled[i] = scale * scaled[i];
            }
        }
        System.arraycopy(scaled, 0, exc, 0, length);
        var tgt = err;
        System.arraycopy(residual, resOff, tgt, 0, length);
        if (pitchVoiced > 0.0f) {
            taps[0] = (float) Tables.s16(ltpTable + 4 * ltp[1]) * 0x1p-14f;
            taps[1] = (float) Tables.s16(ltpTable + 4 * ltp[1] + 2) * 0x1p-14f;
            applyTaps(length, acb, taps, ltpOut);
            for (var i = 0; i < length; i++) {
                exc[i] = ltpOut[i] + exc[i];
            }
        }
        var h = st.history;
        var hl = st.setup.span;
        System.arraycopy(h, length, h, 0, hl - 2 * length);
        System.arraycopy(exc, 0, h, hl - 2 * length, length);
        if (st.setup.layoutValue == 0) {
            for (var i = 0; i < length; i++) {
                tgt[i] = residual[resOff + i] - exc[i];
            }
            var feedback = st.feedback();
            System.arraycopy(st.errorMemory, 0, feedback, 0, 16);
            Filters.synthesis16(tgt, 0, length, filters, 17 * s, feedback, 16);
            System.arraycopy(feedback, length, st.errorMemory, 0, 16);
        }
        st.setup.count++;
        if (st.setup.subframeUnits != st.setup.count) {
            for (var v = 0; v < 2; v++) {
                st.setup.markers[2 + v] = pitchVoiced > 0.0f ? gainIndex[v] : -1;
                st.setup.markers[v] = pitchVoiced > 0.0f ? ltp[v] : -1;
            }
        } else {
            st.setup.count = 0;
            Arrays.fill(st.setup.markers, -1);
        }
        st.lastGain = scale;

        var offset = length * s;
        for (var v = budget[0] == 0 ? 1 : 0; v < 2; v++) {
            var rec = v == 1 ? record : redundant;
            var n = counts[v];
            rec.pulses += n;
            rec.subframePulses[s] = n;
            rec.gainIndex[s] = gainIndex[v];
            rec.ltpIndex[s] = ltp[v];
            for (var j = 0; j < n; j++) {
                var p = pulses[v * PulseSearch.MAX_PULSES + j];
                var sgn = (p >> 14) | 1;
                var at = offset + (short) (sgn * p - 1);
                rec.pulse[at] = (short) (sgn + rec.pulse[at]);
            }
        }
        System.arraycopy(exc, 0, excitation, offset, length);
        if (voiced != 0) {
            unvoicedEnergy[s] = 0.0f;
        } else {
            var e = 0.0f;
            for (var i = 0; i < length; i++) {
                var v = residual[resOff + i];
                e = v * v + e;
            }
            unvoicedEnergy[s] = e / (float) length;
        }
    }

    /** The pulse budget and per-pulse cost of each bitrate of a subframe. */
    private void budgets(SubframeState st, SubframeInputs in, int s) {
        var subframes = in.subframes;
        var low = in.lowBitrate;
        var voiced = in.voiced;
        var activity = in.activity;
        var m = measure[s];
        var energy = in.residualEnergy[in.residualEnergyOffset + s];
        var nextEnergy = in.residualEnergy[in.residualEnergyOffset + (s < subframes - 1 ? s + 1 : s)];
        var frameLength = in.frameLength;
        var millis = in.frameMillis;
        var offset = in.internalRate <= 16000 ? 0.0f
                : (float) ((millis == 10 ? 450 : 0) + (low != 0 ? 450 : 750));
        st.rateEnergy = (energy - st.rateEnergy) * 0x1.333334p-1f + st.rateEnergy;
        var row = millis == 10 ? 0 : millis != 20 ? (millis == 60 ? 2 : 3) : 1;
        budget[0] = 0;
        budget[1] = 0;
        perPulse[0] = 0.0f;
        perPulse[1] = 0.0f;
        var version = 1;
        if (in.redundancyBitrate != 0) {
            version = in.redundancyBitrate == in.bitrate ? 1 : 0;
        }
        var notLow = low == 0 ? 1 : 0;
        var curve = BUDGET_CURVE + ((row << 6) | (notLow << 5));
        var maxIndex = low * 3 + (in.anySpeech != 0 ? (voiced == 1 ? 2 : 1) : 0);
        var knee = Tables.u16(BUDGET_KNEE + ((row << 2) | (notLow << 1)));
        var kneeF = (float) knee;
        var slope = (kneeF / -1000.0f) + 9.0f;
        var mx = m - 2.0f;
        var logistic = 1.0f / (Musl.expf(-mx) + 1.0f);
        var weight = (mx > 80.0f ? 1.0f : mx < -80.0f ? 0.0f : logistic) * 0x1.333334p-2f + 0x1.ccccccp-1f;
        var share = 320.0f / (float) frameLength;
        var redundantCurve = BUDGET_CURVE_REDUNDANT + (row << 6);
        var energyTerm = nextEnergy * 0x1.47ae14p-7f + energy;
        var root = (float) StrictMath.sqrt(activity + 0x1.197998p-40f);
        var spread = root * 0.5f + 0.5f;
        var voicing = in.voicing;
        var voicingTerm = (0x1.333334p-2f / ((voicing * 25.0f) * voicing + 1.0f)) + 0x1.ccccccp-1f;
        var count = frameLength / in.subframeLength;
        var countF = (float) count;
        var previousVoiced = st.rateVoiced;
        var energyNext = nextEnergy * 0x1.47ae14p-6f;
        var steep = knee > 8999;
        while (true) {
            var rate = (float) (version != 0 ? in.bitrate : in.redundancyBitrate);
            var capped = rate < 30000.0f ? rate : 30000.0f;
            var excess = capped - offset;
            var x = excess / 1000.0f;
            if (low == 0) {
                var c = in.complexity;
                x = x * (Integer.compareUnsigned(c - 1, 3) >= 0 ? (c == 4 ? 0x1.0295fap+0f : 1.0f)
                        : Tables.f32(COMPLEXITY_SCALE + 4 * (c - 1)));
            }
            var value = 1.0f;
            if (!(excess < kneeF)) {
                if ((version | low) == 0 && in.redundancyCurve != 0) {
                    float y;
                    var skip = false;
                    if (x >= 9.0f) {
                        y = curve(redundantCurve, x);
                    } else if (steep) {
                        y = 0.0f;
                        skip = true;
                    } else {
                        var at9 = curve9(redundantCurve);
                        y = at9 - (((9.0f - x) / slope) * (at9 + -1.0f));
                    }
                    if (!skip && y > 1.0f) {
                        value = y;
                    }
                } else {
                    var y = curve(curve, x);
                    if (y > 1.0f) {
                        value = y;
                    }
                }
            }
            if (capped != st.rateBitrate[version]) {
                var u = share * (value * 0x1p-4f);
                var l = Musl.logf(u);
                st.rateBudget[version] = (u * 26.0f) * (((l * 0x1.99999ap-2f) * l) + 1.0f);
                st.rateBitrate[version] = capped;
            }
            var rounded = Libm.truncate(Libm.roundf((value * 1.5f) / countF));
            if (in.dtx != 0 && in.silent != 0) {
                budget[version] = 0;
            } else {
                var limit = ((Tables.u8(TableRoles.MAX_PULSES + maxIndex) * frameLength) / 320) / count;
                var b = (short) Libm.truncate(Libm.roundf(spread * (float) (short) (rounded + 1)));
                budget[version] = (short) (b > limit ? limit : b);
            }
            var e = energyTerm / ((energyNext + st.rateEnergy) + 0x1.197998p-40f);
            if (voiced != 0) {
                if (capped <= 9000.0f) {
                    e = (float) StrictMath.sqrt(e + 0x1.197998p-40f);
                }
            } else {
                e = (weight * e) * 0x1.99999ap-1f;
            }
            var p = voicingTerm * (voiced == previousVoiced ? e : e * 0x1.19999ap+0f);
            var q = in.importance;
            float f;
            if (q <= 1.0f) {
                f = q * root + (1.0f - q);
            } else if (q <= 2.0f) {
                var q1 = q + -1.0f;
                f = q1 * activity + (1.0f - q1);
            } else {
                var q2 = q + -2.0f;
                f = (q2 * activity) * activity + (1.0f - q2);
            }
            p = p * f;
            perPulse[version] = p * (in.rateFactor[version] * st.rateBudget[version]);
            st.rateVoiced = voiced;
            previousVoiced = voiced;
            if (version != 0) {
                break;
            }
            version = 1;
        }
    }

    /** The budget curve {@code c5 e^((x - c6) c7) + c4 x^4 + c3 x^3 + c2 x^2 + c1 x + c0} at {@code x}. */
    private static float curve(int table, float x) {
        var c0 = Tables.f32(table);
        var c1 = Tables.f32(table + 4);
        var c2 = Tables.f32(table + 8);
        var c3 = Tables.f32(table + 12);
        var c4 = Tables.f32(table + 16);
        var x3 = Musl.powf(x, 3.0f);
        var x4 = Musl.powf(x, 4.0f);
        return Tables.f32(table + 20) * Musl.powf(E, (x - Tables.f32(table + 24)) * Tables.f32(table + 28))
                + ((c4 * x4) + ((c3 * x3) + (((x * c2) * x) + (c0 + (c1 * x)))));
    }

    /** The budget curve at {@code x = 9}, with the powers as constants. */
    private static float curve9(int table) {
        var c0 = Tables.f32(table);
        var c1 = Tables.f32(table + 4);
        var c2 = Tables.f32(table + 8);
        var c3 = Tables.f32(table + 12);
        var c4 = Tables.f32(table + 16);
        return Tables.f32(table + 20) * Musl.powf(E, (9.0f - Tables.f32(table + 24)) * Tables.f32(table + 28))
                + ((c4 * 6561.0f) + ((c3 * 729.0f) + (((c2 * 9.0f) * 9.0f) + (c0 + (c1 * 9.0f)))));
    }

    /** The number of candidates kept after each stage of the pulse search. */
    private void buildSchedule(int maxPulses) {
        var n = budget[1];
        if (n > 1) {
            for (var i = 0; i < n; i++) {
                schedule[i] = 1;
            }
            var step = (maxPulses - n) / (n - 1);
            step = step >= 3 ? 3 : step;
            for (var i = 0; i < n - 1; i++) {
                schedule[i] = (short) (schedule[i] + step);
            }
            var i = n - 2;
            var total = (n - 1) * step + n;
            while (maxPulses > total) {
                if (schedule[i] <= 3) {
                    schedule[i] = (short) (schedule[i] + 1);
                    total++;
                }
                if (i <= 0) {
                    break;
                }
                i--;
            }
        } else {
            schedule[0] = 1;
        }
    }

    /** {@code out = t0 A + t1 B} over a subframe of the two adaptive codebook vectors. */
    private static void applyTaps(int length, float[] acb, float[] taps, float[] out) {
        var t0 = taps[0];
        for (var i = 0; i < length; i++) {
            out[i] = t0 * acb[i];
        }
        var t1 = taps[1];
        for (var i = 0; i < length; i++) {
            out[i] = t1 * acb[length + i] + out[i];
        }
    }

    /**
     * The adaptive codebook of a subframe, as the decoder builds it: for each 40-sample block, the history one pitch
     * period back (whole or half-sample lags) into the first vector and the sum of its two neighbours into the
     * second, extending the history in place.
     */
    private static void adaptiveCodebook(float[] pitch, int pitchOffset, int count, float[] history, int span,
                                         float[] acb) {
        var cursor = span - 40 * count;
        for (var b = 0; b < count; b++) {
            var p = pitch[pitchOffset + b];
            var lag = Libm.truncate((float) Math.floor(p));
            var first = 40 * b;
            var second = 40 * (count + b);
            if ((float) lag == p) {
                for (var n = 0; n < 40; n++) {
                    history[cursor + n] = history[cursor + n - lag];
                }
                System.arraycopy(history, cursor, acb, first, 40);
                for (var n = 0; n < 40; n++) {
                    acb[second + n] = history[cursor - lag - 1 + n] + history[cursor - lag + 1 + n];
                }
            } else {
                var head = 0.0f;
                for (var k = 0; k < 16; k++) {
                    head = history[cursor - 9 - lag + k] * Tables.f32(TableRoles.HALF_SAMPLE + 4 * k) + head;
                }
                halfSample(history, cursor - lag - 8, history, cursor, 40);
                var tail = 0.0f;
                for (var k = 0; k < 16; k++) {
                    tail = history[cursor + 32 - lag + k] * Tables.f32(TableRoles.HALF_SAMPLE + 4 * k) + tail;
                }
                System.arraycopy(history, cursor, acb, first, 40);
                acb[second] = head + history[cursor + 1];
                for (var n = 0; n < 38; n++) {
                    acb[second + 1 + n] = history[cursor + n] + history[cursor + n + 2];
                }
                acb[second + 39] = tail + history[cursor + 38];
            }
            cursor += 40;
        }
    }

    private static void halfSample(float[] x, int xOffset, float[] y, int yOffset, int length) {
        Filters.halfSample(x, xOffset, y, yOffset, length);
    }

    /** The log gains of a frame that is not voiced: a scalar level, then a shape vector for two or four subframes. */
    private void unvoicedGains(SubframeInputs in, ParameterRecord record) {
        var n = in.subframes;
        var sum = 0.0f;
        for (var s = 0; s < n; s++) {
            var v = Musl.log10f(unvoicedEnergy[s] + 0x1.b29ecp-29f) * 10.0f;
            v = v < 0.0f ? v : 0.0f;
            logGains[s] = v;
            sum = sum + v;
        }
        var select = Integer.compareUnsigned(n - 1, 3) <= 0 ? Tables.i32(ENERGY_SHAPE_TABLE + 4 * (n - 1)) : -1;
        var step = Tables.s16(TableRoles.ENERGY_SCALE + 2 * select);
        var level = Libm.truncate(Libm.roundf(((sum / (float) n) + 85.0f) / ((float) step * 0x1p-14f)));
        record.lag[ParameterRecord.ENERGY_INDEX] = level;
        var base = step * level - 1392640;
        if (n > 0) {
            var shift = (float) base * -0x1p-14f;
            for (var s = 0; s < n; s++) {
                logGains[s] = shift + logGains[s];
            }
            if (n == 1) {
                record.gain[0] = base;
                return;
            }
        }
        var book = n == 4 ? TableRoles.ENERGY_SHAPES_4 : TableRoles.ENERGY_SHAPES;
        var entries = n == 4 ? 98 : 22;
        var best = 0x1.93e594p+99f;
        var index = 0;
        for (var e = 0; e < entries; e++) {
            if (n > 0) {
                var dist = 0.0f;
                for (var s = 0; s < n; s++) {
                    var diff = logGains[s] + (float) Tables.s16(book + 2 * (e * n + s)) * -0x1p-10f;
                    dist = diff * diff + dist;
                }
                var better = dist < best;
                index = better ? e : index;
                best = better ? dist : best;
            } else {
                var better = best > 0.0f;
                index = better ? e : index;
                best = better ? 0.0f : best;
            }
        }
        record.lag[ParameterRecord.ENERGY_SHAPE] = index;
        if (n > 0) {
            for (var s = 0; s < n; s++) {
                record.gain[s] = (Tables.s16(book + 2 * (index * n + s)) << 4) + base;
            }
        }
    }

    /**
     * The local decoder of the low band (32 kHz layout): the frame's excitation with the decoder's noise excitation,
     * the unvoiced pulse emphasis and the synthesis filters, into {@link #lowBand}.
     */
    private void localDecode(SubframeState st, SubframeInputs in, ParameterRecord record) {
        var n = in.subframes;
        var total = 0;
        for (var s = 0; s < n; s++) {
            total = total + record.subframePulses[s];
        }
        var x = ((Musl.log2f(((float) (in.frameLength * total) / 320.0f) + 1.0f)) * 0x1.666666p+0f) + -6.5f;
        var voicing = x > 80.0f ? 1.0f : x < -80.0f ? 0.0f : 1.0f / (Musl.expf(-x) + 1.0f);
        System.arraycopy(st.localSynthesis, 0, lowBand, 0, 16);
        var length = in.subframeLength;
        var voiced = in.voiced;
        for (var s = 0; s < n; s++) {
            System.arraycopy(excitation, s * length, localIn, 0, length);
            var u = (((float) record.gain[s] * 0x1p-14f) * 0x1.99999ap-4f) * 0x1.a76c0cp+24f + 0x1.fbc4ap+29f;
            var g = Float.intBitsToFloat(Libm.truncate(u)) + -0x1.b29ecp-29f;
            var gain = (g > 0.0f ? g : 0.0f) * (float) length;
            var pulsesS = record.subframePulses[s];
            st.localExcitation.subframe(localIn, 0, length, voiced == 1, pulsesS, gain, record.gainIndex[s],
                    subframeLsf, 16 * s, voicing, localNoise);
            var emphasis = TableRoles.PULSE_EMPHASIS + 16 * in.lowBitrate;
            if (voiced == 0 && pulsesS > 0 && Tables.f32(emphasis) < 1.0f) {
                Filters.fir1(localIn, 0, length, Tables.f32(emphasis), Tables.f32(emphasis + 4), st.localEmphasis, 0,
                        localEmphasized, 0);
                Filters.iir1(localEmphasized, 0, length, Tables.f32(emphasis + 12), st.localEmphasis, 1, localIn, 0);
            } else {
                st.localEmphasis[0] = 0.0f;
                st.localEmphasis[1] = 0.0f;
            }
            for (var i = 0; i < length; i++) {
                localIn[i] = localNoise[i] + localIn[i];
            }
            Filters.synthesis16(localIn, 0, length, filters, 17 * s, lowBand, 16 + s * length);
        }
        System.arraycopy(lowBand, in.frameLength, st.localSynthesis, 0, 16);
    }
}
