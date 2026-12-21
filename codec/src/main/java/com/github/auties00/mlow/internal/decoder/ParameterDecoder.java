/* Implements MLow per spec/decoder/parameters.md. */
package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.internal.bitstream.RangeDecoder;
import com.github.auties00.mlow.internal.bitstream.Symbols;
import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;
import com.github.auties00.smalt.exception.MediaException;

/**
 * Decodes the parameters of one MLow frame from the range decoder: the signal type, the LSF indices, the pulse
 * counts, positions and signs, and either the pitch lags, long-term predictor and gain indices of a voiced frame or
 * the energy and shape indices of the others.
 *
 * <p>The decoder predicts some indices from the previous frame of the same signal type; the prediction state
 * ({@link State}) is reset whenever the type changes or the caller says the frame does not continue the previous
 * one.
 */
final class ParameterDecoder {
    private static final int T_LSF = TableRoles.LSF;
    private static final int T_PULSES = TableRoles.PULSES;
    private static final int T_VOICED = TableRoles.VOICED;
    private static final int T_UNVOICED = TableRoles.UNVOICED;
    private static final int T_PITCH = TableRoles.PITCH;
    private static final int T_HIGHBAND_SECOND = TableRoles.HIGHBAND_SECOND;
    private static final int T_HIGHBAND_FIRST = TableRoles.HIGHBAND_FIRST;
    private static final int HIGHBAND_FIRST_ENTRIES = TableRoles.HIGHBAND_FIRST_ENTRIES;
    private static final int HIGHBAND_SECOND_ENTRIES = TableRoles.HIGHBAND_SECOND_ENTRIES;
    private static final int HIGHBAND_CONTEXT_UNVOICED = TableRoles.HIGHBAND_CONTEXT_UNVOICED;
    private static final int HIGHBAND_CONTEXT_VOICED = TableRoles.HIGHBAND_CONTEXT_VOICED;

    private static final int CDF_TYPE = TableRoles.CDF_TYPE;
    private static final int CDF_LSF_FIRST_VOICED = TableRoles.CDF_LSF_FIRST_VOICED;
    private static final int CDF_LSF_FIRST = TableRoles.CDF_LSF_FIRST;
    private static final int CDF_LSF_FIRST_VOICED_CONTINUED = TableRoles.CDF_LSF_FIRST_VOICED_CONTINUED;
    private static final int CDF_LSF_FIRST_CONTINUED = TableRoles.CDF_LSF_FIRST_CONTINUED;
    private static final int CDF_INTERPOLATION = TableRoles.CDF_INTERPOLATION;
    private static final int MAX_PULSES = TableRoles.MAX_PULSES;
    private static final int LTP_STEPS_LOW = TableRoles.LTP_TAPS_LOW;
    private static final int LTP_STEPS = TableRoles.LTP_TAPS;
    private static final int CONTOUR_WINDOWS = TableRoles.CONTOUR_WINDOWS;
    private static final int ENERGY_SCALE = TableRoles.ENERGY_SCALE;
    private static final int ENERGY_SHAPES_4 = TableRoles.ENERGY_SHAPES_4;
    private static final int ENERGY_SHAPES = TableRoles.ENERGY_SHAPES;

    /** The Q14 offset of the energy indices. */
    private static final int ENERGY_OFFSET = 1392640;

    private ParameterDecoder() {
    }

    /**
     * The prediction state the parameter decoder keeps from frame to frame.
     */
    static final class State {
        /** The previous long-term predictor index, or -1. */
        int ltp = -1;
        /** The previous gain index, or -1. */
        int gain = -1;
        /** The previous coarse lag, or -1. */
        int coarseLag = -1;
        /** The previous lag, or -1. */
        int lag = -1;
        /** Cleared with the others; not read by the decoder. */
        int unused = -1;
        /** The previous signal type. */
        int type;
        /** The previous second high-band index. */
        int highband;

        void reset() {
            ltp = -1;
            gain = -1;
            coarseLag = -1;
            lag = -1;
            unused = -1;
            type = 0;
            highband = 0;
        }

        void copyFrom(State other) {
            ltp = other.ltp;
            gain = other.gain;
            coarseLag = other.coarseLag;
            lag = other.lag;
            unused = other.unused;
            type = other.type;
            highband = other.highband;
        }
    }

    /**
     * Decodes the parameters of one frame.
     *
     * @param state the prediction state
     * @param ec the range decoder
     * @param frameLength the frame length in samples at 16 kHz: 160 or 320
     * @param subframes the number of subframes: 1, 2 or 4
     * @param active whether the frame is coded as active speech
     * @param continues whether the frame continues the previous one; updated to whether it keeps its signal type
     * @param lowBitrate whether the frame uses the low-bitrate layout
     * @param frameIndex the index of the frame in its packet
     * @param comfortNoise whether the frame is a comfort-noise update, which has no pulses
     * @param out receives the parameters; cleared by the caller
     * @return whether {@code continues} holds after the frame
     * @throws MediaException.Malformed if a symbol falls in a range of no frequency
     */
    static boolean decode(State state, RangeDecoder ec, int frameLength, int subframes, boolean active,
                          boolean continues, boolean lowBitrate, int frameIndex, boolean comfortNoise,
                          FrameParameters out) throws MediaException.Malformed {
        var low = lowBitrate ? 1 : 0;
        var type = 0;
        if (active) {
            var context = frameIndex != 0 ? (state.type != 0 ? 2 : 1) : 0;
            type = Symbols.cdf(ec, CDF_TYPE + 6 * context, 3);
        }
        out.type = type;
        continues &= type == state.type;
        if (!continues) {
            state.ltp = -1;
            state.gain = -1;
            state.coarseLag = -1;
            state.lag = -1;
            state.unused = -1;
        }
        state.type = type;
        var first = Symbols.cdf(ec, continues ? (type != 0 ? CDF_LSF_FIRST_VOICED_CONTINUED : CDF_LSF_FIRST_CONTINUED)
                : (type != 0 ? CDF_LSF_FIRST_VOICED : CDF_LSF_FIRST), continues ? 18 : 17);
        out.lsfIndex[0] = (byte) first;
        var lsfTables = T_LSF + type * 8704 + low * 4352 + (out.lsfIndex[0] << 8);
        for (var k = 0; k < 16; k++) {
            var entry = lsfTables + 4 * k;
            out.lsfIndex[k + 1] = (byte) Symbols.cdf(ec, Tables.i32(entry + 76232), Tables.i32(entry + 76040) + 1);
        }
        if (active && subframes >= 2) {
            out.interpolation = Symbols.cdf(ec, CDF_INTERPOLATION, 3);
        }
        if (!comfortNoise) {
            decodePulses(ec, frameLength, subframes, active, low, type, out);
        } else {
            out.subframePulses[0] = 0;
            out.subframePulses[1] = 0;
            out.subframePulses[2] = 0;
            out.subframePulses[3] = 0;
            out.pulses = 0;
        }
        if (active && type == 1) {
            decodeVoiced(state, ec, frameLength, subframes, low, out);
        } else {
            decodeUnvoiced(ec, subframes, out);
        }
        return continues;
    }

    private static void decodePulses(RangeDecoder ec, int frameLength, int subframes, boolean active, int low,
                                     int type, FrameParameters out) throws MediaException.Malformed {
        out.pulses = 0;
        var context = (active ? 1 : 0) + type;
        var max = Tables.u8(MAX_PULSES + context + 3 * low) * frameLength / 320;
        var perSubframe = max / subframes;
        var subframeLength = frameLength / subframes;
        if (low != 0) {
            var entry = T_PULSES + 8 * context;
            out.pulses = Symbols.cdf(ec, Tables.i32(entry + 4568), Tables.i32(entry + 4572));
        } else {
            decodeTriangular(ec, max, out);
        }
        out.positions = 0;
        for (var k = 0; k < subframes; k++) {
            out.subframePulses[k] = 0;
        }
        var total = out.pulses;
        if (total == 0) {
            return;
        }
        var counts = out.subframePulses;
        switch (subframes) {
            case 4 -> {
                var half = Math.max(total - 2 * perSubframe, 0);
                var floor = total > 80 ? total - 80 : 0;
                if (half < floor) {
                    // The module leaves the counts at zero and the positions unset.
                    return;
                }
                var span = total - floor;
                if (half < span) {
                    half = Symbols.cdf(ec, Tables.i32(T_PULSES + 8 * total + 3280) + 2 * half - 2 * floor,
                            span - half + 2) + half;
                }
                if (half > 0) {
                    var part = Symbols.bounded(ec, half, perSubframe, T_PULSES + 3288);
                    counts[0] = (short) part;
                    counts[1] = (short) (half - part);
                }
                if (half < total) {
                    var part = Symbols.bounded(ec, total - half, perSubframe, T_PULSES + 3288);
                    counts[2] = (short) part;
                    counts[3] = (short) (total - (part + half));
                }
                if (counts[0] == -1 || counts[2] == -1) {
                    clearCounts(out, subframes);
                }
            }
            case 2 -> {
                var part = Symbols.bounded(ec, total, perSubframe, T_PULSES + 3288);
                counts[0] = (short) part;
                counts[1] = (short) (total - part);
                if (counts[0] == -1) {
                    clearCounts(out, subframes);
                }
            }
            default -> counts[0] = (short) total;
        }
        decodePositions(ec, subframes, subframeLength, out);
    }

    private static void clearCounts(FrameParameters out, int subframes) {
        for (var k = 0; k < subframes; k++) {
            out.subframePulses[k] = 0;
        }
        out.pulses = 0;
    }

    /**
     * Decodes the pulse total of the wideband layout, whose distribution over {@code 0..max} is given by a formula
     * rather than a table.
     */
    private static void decodeTriangular(RangeDecoder ec, int max, FrameParameters out) {
        var values = max + 1;
        var total = (((max + 2) * values) - (((max - 1) * (max + 131070)) >>> 1)) & 0xFFFF;
        var target = ec.decode(total);
        var limit = Math.max(values, 0);
        var high = 0;
        var k = 0;
        while (true) {
            var low = high;
            if (k == limit) {
                // No symbol holds the target: the module leaves the total at zero and the decoder untouched.
                return;
            }
            high = (((k + 2) * values) - (((k - 1) * (k + 131070)) >>> 1)) & 0xFFFF;
            if (low <= target && target < high) {
                out.pulses = k;
                ec.decUpdate(low, high, total);
                return;
            }
            k++;
        }
    }

    private static void decodePositions(RangeDecoder ec, int subframes, int subframeLength, FrameParameters out)
            throws MediaException.Malformed {
        var last = -1;
        for (var k = 0; k < subframes; k++) {
            var count = out.subframePulses[k];
            if (count <= 0) {
                continue;
            }
            var remaining = count & 0xFFFF;
            var position = subframeLength * k;
            var free = subframeLength;
            for (var j = 0; j < out.subframePulses[k]; j++) {
                var group = (free + 7) / 8 * 164 + T_PULSES;
                remaining--;
                var table = Tables.i32(group + 4 * remaining - 160) + 2 * (Tables.i32(group) - free);
                var step = Symbols.cdf(ec, table, free + 1);
                if (step > 0 || j == 0) {
                    last++;
                    position += step;
                    out.position[last] = (short) position;
                    out.amplitude[last] = 1;
                    free -= step;
                } else {
                    out.amplitude[last]++;
                }
            }
        }
        var positions = last + 1;
        if (last >= 0) {
            var p = 0;
            do {
                var left = positions - p;
                var bits = Math.min(left, 15);
                var signs = ec.decodeBin(bits);
                ec.decUpdate(signs, signs + 1, 1 << bits);
                if (left > 0) {
                    var window = signs << (16 - bits);
                    var end = Math.max(bits, 1) + p;
                    for (; p != end; p++) {
                        out.amplitude[p] = (short) (out.amplitude[p] * (((window >>> 14) & 2) - 1));
                        window <<= 1;
                    }
                }
            } while (p <= last);
        }
        out.positions = positions;
    }

    private static void decodeVoiced(State state, RangeDecoder ec, int frameLength, int subframes, int low,
                                     FrameParameters out) throws MediaException.Malformed {
        var sum = 0;
        var steps = low != 0 ? LTP_STEPS_LOW : LTP_STEPS;
        var ltpTables = T_VOICED + (low != 0 ? 192 : 770);
        for (var k = 0; k < subframes; k++) {
            var ltp = Symbols.cdf(ec, state.ltp * 34 + ltpTables + 34, 17);
            out.ltpIndex[k] = (short) ltp;
            state.ltp = (short) ltp;
            var step = steps + 4 * (short) ltp;
            var partial = sum + Tables.s16(step);
            var extra = Tables.s16(step + 2) << 1;
            if (out.subframePulses[k] > 0) {
                int gain;
                if (state.gain == -1) {
                    gain = Symbols.cdf(ec, T_VOICED + 3524, 35);
                } else {
                    var previous = state.gain;
                    gain = Symbols.cdf(ec, T_VOICED + 3660 - 2 * previous, 35) - previous + state.gain;
                }
                out.gainIndex[k] = (short) gain;
                state.gain = (short) gain;
            }
            sum = extra + partial;
        }
        var pitch = Integer.compareUnsigned(frameLength - 320, 40) < 0 ? T_PITCH + 22276 : T_PITCH;
        var average = sum / subframes;
        int code;
        if (state.coarseLag < 0) {
            code = Symbols.cdf(ec, Tables.i32(pitch + 22248), Tables.i32(pitch + 22240) + 1);
        } else {
            var window = Symbols.cdf(ec, Tables.i32(pitch + 22268) + 20 * state.coarseLag, 10) << 1;
            var from = Tables.u8(CONTOUR_WINDOWS + window);
            code = Symbols.cdf(ec, Tables.i32(pitch + 22248) + 2 * from,
                    Tables.u8(CONTOUR_WINDOWS + window + 1) - from + 2) + from;
        }
        out.contour = -1;
        var wanted = code + 1;
        var codes = Tables.i32(pitch + 22244);
        var contour = -1;
        for (var c = 0; c < 217; c++) {
            if (Tables.u8(codes + c) == wanted) {
                contour = c;
                out.contour = c;
                break;
            }
        }
        var entry = pitch + 68 * contour;
        var coarse = Tables.i32(entry + 7480);
        var segment = 0;
        var n = 0;
        var previousCoarse = state.coarseLag;
        var delta = coarse - previousCoarse;
        if (previousCoarse < 0 || delta < -1 || delta >= 3) {
            var fine = ec.decodeBin(6);
            ec.decUpdate(fine, fine + 1, 64);
            var lag = fine + (coarse << 6);
            var repeat = Tables.i32(entry + 7512);
            while (n < repeat) {
                out.lag[n++] = lag;
            }
            out.lag[n] = lag;
            state.lag = lag;
            state.coarseLag = coarse;
            previousCoarse = coarse;
            segment = 1;
        }
        var segments = Tables.i32(entry + 7544);
        if (segment >= segments) {
            return;
        }
        var lagTables = Tables.i32(pitch + 22252) + (average >= 10007 ? (average < 14085 ? 1 : 2) : 0) * 640;
        var lag = state.lag;
        do {
            var nextCoarse = Tables.i32(entry + 7480 + 4 * segment);
            var shift = ((previousCoarse << 6) - lag) + ((nextCoarse - previousCoarse) << 6);
            lag = Symbols.cdf(ec, 2 * shift + lagTables + 254, 65) + state.lag + shift;
            var repeat = Tables.i32(entry + 7512 + 4 * segment);
            for (var r = 0; r < repeat; r++) {
                out.lag[n++] = lag;
            }
            state.lag = lag;
            state.coarseLag = nextCoarse;
            previousCoarse = nextCoarse;
            segment++;
        } while (segment < segments);
    }

    /**
     * Decodes the high-band indices of a frame of the 32 kHz layout.
     *
     * @param state the prediction state
     * @param ec the range decoder
     * @param frameLength the frame length in samples at 16 kHz: 160 or 320
     * @param type the frame's signal type
     * @param continues whether the frame continues the previous one, as {@link #decode} left it
     * @param lowBitrate whether the frame uses the low-bitrate layout
     * @param out receives the indices
     * @throws MediaException.Malformed if a symbol falls in a range of no frequency
     */
    static void decodeHighband(State state, RangeDecoder ec, int frameLength, int type, boolean continues,
                               boolean lowBitrate, FrameParameters out) throws MediaException.Malformed {
        var low = lowBitrate ? 1 : 0;
        var row = 4 * low + 8 * type + (frameLength == 320 ? 16 : 0);
        out.highband[0] = Symbols.cdf(ec, Tables.i32(row + T_HIGHBAND_FIRST + 40),
                Tables.i32(HIGHBAND_FIRST_ENTRIES + row) + 1);
        var entries = Tables.s16(HIGHBAND_SECOND_ENTRIES + 4 * type + 2 * low) + 1;
        int table;
        if (continues && lowBitrate) {
            table = Tables.i32(4 * type + T_HIGHBAND_SECOND + 64)
                    + ((entries * Tables.s8((type != 0 ? HIGHBAND_CONTEXT_VOICED : HIGHBAND_CONTEXT_UNVOICED)
                    + state.highband)) << 1);
        } else {
            table = Tables.i32(T_HIGHBAND_SECOND + 8 * type + 4 * low + 4);
        }
        var second = Symbols.cdf(ec, table, entries);
        out.highband[1] = second;
        state.highband = second;
    }

    private static void decodeUnvoiced(RangeDecoder ec, int subframes, FrameParameters out)
            throws MediaException.Malformed {
        var scale = 0;
        var shape = 0;
        switch (subframes) {
            case 1 -> {
                var energy = Symbols.cdf(ec, T_UNVOICED + 4644, 87);
                out.energyIndex = energy;
                out.gain[0] = (energy << 14) - ENERGY_OFFSET;
            }
            case 2 -> {
                out.energyIndex = Symbols.cdf(ec, T_UNVOICED + 4818, 72);
                shape = Symbols.cdf(ec, T_UNVOICED + 4446, 23);
                out.energyShape = shape;
                scale = 1;
            }
            default -> {
                out.energyIndex = Symbols.cdf(ec, T_UNVOICED + 4962, 85);
                shape = Symbols.cdf(ec, T_UNVOICED + 4248, 99);
                out.energyShape = shape;
                scale = subframes == 4 ? 2 : -1;
            }
        }
        if (subframes != 1) {
            var shapes = subframes == 4 ? ENERGY_SHAPES_4 : ENERGY_SHAPES;
            var base = out.energyIndex * Tables.s16(ENERGY_SCALE + 2 * scale) - ENERGY_OFFSET;
            var row = subframes * shape;
            for (var k = 0; k < subframes; k++) {
                out.gain[k] = base + (Tables.s16(shapes + 2 * (k + row)) << 4);
            }
        }
        var shapeTables = T_UNVOICED + scale * 1416;
        for (var k = 0; k < subframes; k++) {
            var count = out.subframePulses[k];
            if (count > 0) {
                var level = (out.gain[k] + 8192) >> 14;
                if (level <= -85) {
                    level = -85;
                }
                var group = (count & 0xFFFF) >= 30 ? 3 : (count & 0xFFFF) / 10;
                out.gainIndex[k] = (short) Symbols.cdf(ec, shapeTables + group * 354 - 2 * Math.min(level, 0), 92);
            }
        }
    }
}
