/* Implements MLow per spec/encoder/parameters.md. */
package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.internal.bitstream.RangeEncoder;
import com.github.auties00.mlow.internal.math.Musl;
import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;

/**
 * Encodes the parameters of one MLow frame with the range encoder, the mirror of the decoder's parameter decoding:
 * the signal type, the LSF indices, the pulses, and either the long-term predictor, gain and pitch indices of a voiced
 * frame or the energy and shape indices of the others; the high-band indices of the 32 kHz layout; the table of
 * contents byte; and the cost in bits of a pitch contour and its lags, which the pitch search weighs.
 *
 * <p>The encoder predicts some indices from the previous frame of the same signal type, as the decoder does; the
 * prediction state lives in the instance's public fields so that the frame encoder can reset and save them. An
 * instance holds scratch space for one frame; instances are not thread-safe.
 */
public final class ParameterEncoder {
    private static final int T_LSF = TableRoles.LSF;
    private static final int T_PULSES = TableRoles.PULSES;
    private static final int T_VOICED = TableRoles.VOICED;
    private static final int T_UNVOICED = TableRoles.UNVOICED;
    private static final int T_PITCH = TableRoles.PITCH;
    private static final int T_HIGHBAND_SECOND = TableRoles.HIGHBAND_SECOND;
    private static final int T_HIGHBAND_FIRST = TableRoles.HIGHBAND_FIRST;

    /** The previous long-term predictor index, or -1 (offset 12 of the module's state). */
    public int ltp = -1;
    /** The previous gain index, or -1 (offset 16). */
    public int gain = -1;
    /** The previous coarse lag, or -1 (offset 20). */
    public int coarseLag = -1;
    /** The previous lag, or -1 (offset 24). */
    public int lag = -1;
    /** Set to -1 with the others when a frame does not continue, never read, 0 after initialization (offset 28). */
    public int unused;
    /** The previous second high-band index (offset 1792 of the high-band state). */
    public int highband;

    /** The pulse count of each subframe. */
    private final short[] counts = new short[4];
    /** The sample index of each pulse position, in order. */
    private final short[] positions = new short[ParameterRecord.MAX_SAMPLES];

    /**
     * Puts the prediction state in the state the module's encoder initialization leaves.
     */
    public void reset() {
        ltp = -1;
        gain = -1;
        coarseLag = -1;
        lag = -1;
        unused = 0;
        highband = 0;
    }

    /**
     * Copies the prediction state of another encoder.
     *
     * @param other the encoder to copy
     */
    public void copyFrom(ParameterEncoder other) {
        ltp = other.ltp;
        gain = other.gain;
        coarseLag = other.coarseLag;
        lag = other.lag;
        unused = other.unused;
        highband = other.highband;
    }

    /**
     * Encodes the parameters of one frame.
     *
     * <p>A voiced 10 ms frame must not find a previous coarse lag (the contour model of 10 ms frames has no window
     * for one: the module's range coder would never return). The module meets this by coding each 10 ms frame alone
     * in its packet, as a frame that does not continue.
     *
     * @param ec the range encoder
     * @param r the frame's parameters
     * @param frameLength the frame length in samples at 16 kHz: 160 or 320
     * @param subframes the number of subframes: 1, 2 or 4
     * @param active 1 when the frame is coded as active speech, else 0
     * @param continues whether the frame continues the previous one with the same signal type; when it does not,
     *     the prediction state is reset first
     * @param lowBitrate whether the frame uses the low-bitrate layout
     * @param notFirst whether the frame is not the first of its packet
     * @param previousVoiced whether the previous frame was voiced
     * @param comfortNoise whether the frame is a comfort-noise update, which codes no pulses
     */
    public void encode(RangeEncoder ec, ParameterRecord r, int frameLength, int subframes, int active,
                       boolean continues, boolean lowBitrate, boolean notFirst, boolean previousVoiced,
                       boolean comfortNoise) {
        var low = lowBitrate ? 1 : 0;
        var type = r.type;
        if (active != 0) {
            var row = TableRoles.CDF_TYPE + 6 * (notFirst ? (previousVoiced ? 2 : 1) : 0);
            ec.encode(Tables.u16(row + 2 * type), Tables.u16(row + 2 * type + 2), Tables.u16(row + 4));
        }
        int first;
        int entries;
        if (!continues) {
            ltp = -1;
            gain = -1;
            coarseLag = -1;
            lag = -1;
            unused = -1;
            entries = 16;
            first = type != 0 ? TableRoles.CDF_LSF_FIRST_VOICED : TableRoles.CDF_LSF_FIRST;
        } else {
            entries = 17;
            first = type != 0 ? TableRoles.CDF_LSF_FIRST_VOICED_CONTINUED : TableRoles.CDF_LSF_FIRST_CONTINUED;
        }
        var index = r.lsfIndex[0];
        ec.encode(Tables.u16(first + 2 * index), Tables.u16(first + 2 * index + 2), Tables.u16(first + 2 * entries));
        var lsfTables = T_LSF + type * 8704 + low * 4352 + (index << 8);
        for (var k = 0; k < 16; k++) {
            var entry = lsfTables + 4 * k;
            var table = Tables.i32(entry + 76232);
            var symbol = r.lsfIndex[k + 1];
            ec.encode(Tables.u16(table + 2 * symbol), Tables.u16(table + 2 * symbol + 2),
                    Tables.u16(table + 2 * Tables.i32(entry + 76040)));
        }
        if (active != 0 && subframes >= 2) {
            var at = TableRoles.CDF_INTERPOLATION + 2 * r.interpolation;
            ec.encode(Tables.u16(at), Tables.u16(at + 2), 7);
        }
        if (!comfortNoise) {
            encodePulses(ec, r, frameLength, subframes, active + type, low);
        } else {
            counts[0] = 0;
            counts[1] = 0;
            counts[2] = 0;
            counts[3] = 0;
        }
        if (active != 0 && type == 1) {
            encodeVoiced(ec, r, frameLength, subframes, low);
        } else {
            encodeUnvoiced(ec, r, subframes);
        }
    }

    private void encodePulses(RangeEncoder ec, ParameterRecord r, int frameLength, int subframes, int context,
                              int low) {
        var pulse = r.pulse;
        for (var k = 0; k < subframes; k++) {
            counts[k] = 0;
        }
        var subframeLength = frameLength / subframes;
        var found = 0;
        for (var k = 0; k < subframes; k++) {
            var from = k * subframeLength;
            for (var n = 0; n < subframeLength; n++) {
                int v = pulse[from + n];
                if (v != 0) {
                    var sign = v >> 15;
                    counts[k] = (short) (counts[k] + ((v ^ sign) - sign));
                    positions[found++] = (short) (n + from);
                }
            }
        }
        var total = 0;
        for (var k = 0; k < subframes; k++) {
            total += counts[k];
        }
        var max = frameLength * Tables.u8(TableRoles.MAX_PULSES + context + 3 * low) / 320;
        var perSubframe = max / subframes;
        if (low != 0) {
            var entry = T_PULSES + 8 * context;
            var table = Tables.i32(entry + 4568);
            ec.encode(Tables.u16(table + 2 * total), Tables.u16(table + 2 * total + 2),
                    Tables.u16(table + 2 * (Tables.i32(entry + 4572) - 1)));
        } else {
            var values = max + 1;
            var fl = total != 0 ? triangular(total, values) : 0;
            var fh = triangular(total + 1, values);
            var ft = (((max + 2) * values) - (((max - 1) * (max + 131070)) >>> 1)) & 0xFFFF;
            ec.encode(fl, fh, ft);
        }
        if (total == 0) {
            return;
        }
        var lists = T_PULSES + 3288;
        switch (subframes) {
            case 4 -> {
                var half = counts[1] + counts[0];
                var top = Math.max(total, 80);
                var floor = top - 80;
                var span = total - floor;
                var least = Math.max(total - 2 * perSubframe, 0);
                if (span > least) {
                    var table = Tables.i32(T_PULSES + 8 * total + 3280);
                    var base = Tables.u16(table + 2 * (least - floor));
                    ec.encode(Tables.u16(table + 2 * (half - floor)) - base,
                            Tables.u16(table + 2 * (half - floor) + 2) - base,
                            Tables.u16(table + 2 * (span - top) + 162) - base);
                }
                if (half > 0) {
                    bounded(ec, half, counts[0], perSubframe, lists);
                }
                if (total > half) {
                    bounded(ec, total - half, counts[2], perSubframe, lists);
                }
            }
            case 2 -> bounded(ec, total, counts[0], perSubframe, lists);
            default -> {
                counts[0] = (short) total;
                if (subframes <= 0) {
                    encodeSigns(ec, pulse, found);
                    return;
                }
            }
        }
        var next = 0;
        for (var k = 0; k < subframes; k++) {
            if (counts[k] <= 0) {
                continue;
            }
            var remaining = counts[k] & 0xFFFF;
            var start = k * subframeLength;
            var previous = 1;
            var free = subframeLength;
            do {
                int amplitude = pulse[positions[next]];
                if (amplitude != 0) {
                    var at = positions[next] - start;
                    var position = at + 1;
                    var sign = amplitude >> 31;
                    var times = (amplitude ^ sign) - sign;
                    var after = subframeLength - at;
                    for (var t = 0; t < times; t++) {
                        var group = (free + 7) / 8 * 164 + T_PULSES;
                        var size = Tables.i32(group);
                        var skip = size - free;
                        var symbol = skip + (position - previous);
                        var table = Tables.i32(group + 4 * --remaining - 160);
                        if (skip > 0) {
                            var base = Tables.u16(table + 2 * skip);
                            ec.encode(Tables.u16(table + 2 * symbol) - base, Tables.u16(table + 2 * symbol + 2) - base,
                                    Tables.u16(table + 2 * size) - base);
                        } else {
                            ec.encode(Tables.u16(table + 2 * symbol), Tables.u16(table + 2 * symbol + 2),
                                    Tables.u16(table + 2 * size));
                        }
                        free = after;
                        previous = position;
                    }
                }
                next++;
            } while (remaining > 0);
        }
        encodeSigns(ec, pulse, found);
    }

    /** The cumulative count below symbol {@code k} of the wideband pulse total, over {@code values} symbols. */
    private static int triangular(int k, int values) {
        return ((k + 1) * values - (((k + 131070) * (k + 131069)) >>> 1)) & 0xFFFF;
    }

    private void encodeSigns(RangeEncoder ec, short[] pulse, int found) {
        if (found <= 0) {
            return;
        }
        var bits = 0;
        var window = 0;
        var p = 0;
        do {
            window = (window << 1) | (pulse[positions[p]] > 0 ? 1 : 0);
            bits++;
            p++;
            if (bits == 15) {
                ec.encode(window & 0xFFFF, (window & 0xFFFF) + 1, 32768);
                bits = 0;
                window = 0;
                if (p == found) {
                    return;
                }
            }
        } while (p != found);
        ec.encode(window & 0xFFFF, (window & 0xFFFF) + 1, 1 << bits);
    }

    /**
     * Encodes the first part of the split of a count into two parts of at most {@code max} each
     * ({@code mlow_enc_bounded_symbol}).
     *
     * @param ec the range encoder
     * @param count the count to split
     * @param part the first part
     * @param max the largest part
     * @param lists the address of the list of split tables, one per count, eight bytes apart
     */
    static void bounded(RangeEncoder ec, int count, int part, int max, int lists) {
        var high = Math.min(count, max);
        var low = Math.max(count - max, 0);
        if (high != low) {
            var table = Tables.i32(lists + 8 * count - 8);
            var base = Tables.u16(table + 2 * low);
            ec.encode(Tables.u16(table + 2 * part) - base, Tables.u16(table + 2 * part + 2) - base,
                    Tables.u16(table + 2 * high + 2) - base);
        }
    }

    private void encodeVoiced(RangeEncoder ec, ParameterRecord r, int frameLength, int subframes, int low) {
        var sum = 0;
        if (subframes > 0) {
            var steps = low != 0 ? TableRoles.LTP_TAPS_LOW : TableRoles.LTP_TAPS;
            var ltpTables = T_VOICED + (low != 0 ? 192 : 770);
            var absolute = T_VOICED + 3524;
            var relative = T_VOICED + 3660;
            for (var k = 0; k < subframes; k++) {
                var row = ltp * 34 + ltpTables;
                int index = r.ltpIndex[k];
                ec.encode(Tables.u16(row + 2 * index + 34), Tables.u16(row + 2 * index + 36), Tables.u16(row + 66));
                ltp = index;
                var step = steps + 4 * index;
                var partial = sum + Tables.s16(step);
                var extra = Tables.s16(step + 2) << 1;
                if (counts[k] > 0) {
                    int g = r.gainIndex[k];
                    if (gain == -1) {
                        ec.encode(Tables.u16(absolute + 2 * g), Tables.u16(absolute + 2 * g + 2),
                                Tables.u16(T_VOICED + 3592));
                    } else {
                        var base = Tables.u16(relative - 2 * gain);
                        var at = relative + 2 * (g - gain);
                        ec.encode(Tables.u16(at) - base, Tables.u16(at + 2) - base,
                                Tables.u16(relative + 2 * (34 - gain)) - base);
                    }
                    gain = r.gainIndex[k];
                }
                sum = extra + partial;
            }
        }
        var table = pitchTable(frameLength);
        var average = sum / subframes;
        contourCost(table, ec, r.contour, r.lag, 0, coarseLag, lag,
                average >= 10007 ? (average < 14085 ? 1 : 2) : 0);
        var entry = table + 68 * r.contour;
        coarseLag = Tables.i32(entry + 4 * Tables.i32(entry + 7544) + 7476);
        lag = r.lag[frameLength / 40 - 1];
    }

    /**
     * Returns the pitch contour model of a frame length: one for 20 ms subframe layouts of 320 to 359 samples, the
     * other for the rest.
     *
     * @param frameLength the frame length in samples at 16 kHz
     * @return the address of the model in {@link Tables}
     */
    public static int pitchTable(int frameLength) {
        return Integer.compareUnsigned(frameLength - 320, 40) < 0 ? T_PITCH + 22276 : T_PITCH;
    }

    private void encodeUnvoiced(RangeEncoder ec, ParameterRecord r, int subframes) {
        var shapes = 0;
        switch (subframes) {
            case 1 -> encodeEntry(ec, T_UNVOICED + 4644, r.lag[ParameterRecord.ENERGY_INDEX], T_UNVOICED + 4816);
            case 2 -> {
                shapes = 1;
                encodeEntry(ec, T_UNVOICED + 4818, r.lag[ParameterRecord.ENERGY_INDEX], T_UNVOICED + 4960);
                encodeEntry(ec, T_UNVOICED + 4446, r.lag[ParameterRecord.ENERGY_SHAPE], T_UNVOICED + 4490);
            }
            default -> {
                encodeEntry(ec, T_UNVOICED + 4962, r.lag[ParameterRecord.ENERGY_INDEX], T_UNVOICED + 5130);
                encodeEntry(ec, T_UNVOICED + 4248, r.lag[ParameterRecord.ENERGY_SHAPE], T_UNVOICED + 4444);
                if (subframes <= 0) {
                    return;
                }
                shapes = subframes == 4 ? 2 : -1;
            }
        }
        var shapeTables = T_UNVOICED + shapes * 1416;
        for (var k = 0; k < subframes; k++) {
            int count = counts[k];
            if (count > 0) {
                var level = (r.gain[k] + 8192) >> 14;
                if (level <= -85) {
                    level = -85;
                }
                var group = (count & 0xFFFF) >= 30 ? 3 : (count & 0xFFFF) / 10;
                var row = shapeTables + group * 354 - 2 * ((level >> 31) & level);
                var base = Tables.u16(row);
                var at = row + 2 * r.gainIndex[k];
                ec.encode(Tables.u16(at) - base, Tables.u16(at + 2) - base, Tables.u16(row + 182) - base);
            }
        }
    }

    private static void encodeEntry(RangeEncoder ec, int table, int symbol, int total) {
        ec.encode(Tables.u16(table + 2 * symbol), Tables.u16(table + 2 * symbol + 2), Tables.u16(total));
    }

    /**
     * Encodes the two high-band indices of a frame of the 32 kHz layout.
     *
     * @param ec the range encoder
     * @param first the first index
     * @param second the second index
     * @param frameLength the frame length in samples at 16 kHz: 160 or 320
     * @param type the frame's signal type
     * @param continues whether the frame continues the previous one
     * @param lowBitrate whether the frame uses the low-bitrate layout
     */
    public void encodeHighband(RangeEncoder ec, int first, int second, int frameLength, int type, boolean continues,
                               boolean lowBitrate) {
        var low = lowBitrate ? 1 : 0;
        var row = 4 * low + 8 * type + (frameLength == 320 ? 16 : 0);
        var table = Tables.i32(row + T_HIGHBAND_FIRST + 40);
        ec.encode(Tables.u16(table + 2 * first), Tables.u16(table + 2 * first + 2),
                Tables.u16(table + 2 * Tables.i32(TableRoles.HIGHBAND_FIRST_ENTRIES + row)));
        var last = Tables.s16(TableRoles.HIGHBAND_SECOND_ENTRIES + 4 * type + 2 * low);
        int cdf;
        if (continues && lowBitrate) {
            var context = type != 0 ? TableRoles.HIGHBAND_CONTEXT_VOICED : TableRoles.HIGHBAND_CONTEXT_UNVOICED;
            cdf = Tables.i32(4 * type + T_HIGHBAND_SECOND + 64) + ((Tables.s8(context + highband) * (last + 1)) << 1);
        } else {
            cdf = Tables.i32(T_HIGHBAND_SECOND + 8 * type + 4 * low + 4);
        }
        ec.encode(Tables.u16(cdf + 2 * second), Tables.u16(cdf + 2 * second + 2), Tables.u16(cdf + 2 * last));
        highband = second;
    }

    /**
     * Encodes a pitch contour and its lags, or returns their cost in bits without encoding
     * ({@code mlow_vq_rd_search}).
     *
     * @param table the pitch contour model ({@link #pitchTable})
     * @param ec the range encoder, or {@code null} for the cost
     * @param contour the contour index
     * @param lags the lag of each segment of the frame
     * @param lagsOffset the index of the first lag
     * @param previousCoarse the previous coarse lag, or a negative value; negative with the 10 ms model, whose
     *     windows give a symbol of no frequency (an infinite cost, and an encoder that never returns)
     * @param previousLag the previous lag
     * @param lagClass the class of the lag tables, 0 to 2
     * @return the cost in bits; 0 when encoding
     */
    public static float contourCost(int table, RangeEncoder ec, int contour, int[] lags, int lagsOffset,
                                    int previousCoarse, int previousLag, int lagClass) {
        var entry = table + contour * 68;
        var code = Tables.u8(Tables.i32(table + 22244) + contour);
        var coarse0 = Tables.i32(entry + 7480);
        float cost;
        if (previousCoarse < 0) {
            var cdf = Tables.i32(table + 22248);
            cost = symbol(ec, Tables.u16(cdf + 2 * code - 2), Tables.u16(cdf + 2 * code),
                    Tables.u16(cdf + 2 * Tables.i32(table + 22240))) + 0.0f;
        } else {
            var window = Tables.i32(table + 22268) + previousCoarse * 20;
            var windowCost = symbol(ec, Tables.u16(window + 2 * coarse0), Tables.u16(window + 2 * coarse0 + 2),
                    Tables.u16(window + 18)) + 0.0f;
            var from = Tables.u8(TableRoles.CONTOUR_WINDOWS + 2 * coarse0);
            var to = Tables.u8(TableRoles.CONTOUR_WINDOWS + 2 * coarse0 + 1);
            var cdf = Tables.i32(table + 22248);
            var base = Tables.u16(cdf + 2 * from);
            cost = windowCost + symbol(ec, (Tables.u16(cdf + 2 * (code - 1)) - base) & 0xFFFF,
                    (Tables.u16(cdf + 2 * code) - base) & 0xFFFF, (Tables.u16(cdf + 2 * (to + 1)) - base) & 0xFFFF);
        }
        var coarse = coarse0;
        var segment = 0;
        var at = 0;
        var lag = previousLag;
        var delta = coarse0 - previousCoarse;
        if (previousCoarse >= 0 && delta >= -1 && delta < 3) {
            coarse = previousCoarse;
        } else {
            if (ec != null) {
                var fine = lags[lagsOffset] - (coarse0 << 6);
                ec.encode(fine, fine + 1, 64);
            } else {
                cost += 6.0f;
            }
            at = Tables.i32(entry + 7512);
            lag = lags[lagsOffset];
            segment = 1;
        }
        var segments = Tables.i32(entry + 7544);
        if (segment < segments) {
            var lagTables = Tables.i32(table + 22252) + lagClass * 640;
            do {
                var repeat = Tables.i32(entry + 7512 + 4 * segment);
                var next = Tables.i32(entry + 7480 + 4 * segment);
                var row = (((coarse << 6) - lag) + ((next - coarse) << 6)) * 2 + lagTables;
                lag = lags[lagsOffset + at];
                var symbolAt = row + 254 + 2 * (lag - (next << 6));
                var base = Tables.u16(row + 254);
                cost += symbol(ec, (Tables.u16(symbolAt) - base) & 0xFFFF, (Tables.u16(symbolAt + 2) - base) & 0xFFFF,
                        (Tables.u16(row + 382) - base) & 0xFFFF);
                at += repeat;
                coarse = next;
                segment++;
            } while (segment < segments);
        }
        return cost;
    }

    /**
     * Encodes a symbol, or returns its cost in bits without encoding ({@code mlow_symbol_cost}).
     *
     * @param ec the range encoder, or {@code null} for the cost
     * @param fl the low cumulative frequency
     * @param fh the high cumulative frequency
     * @param ft the total frequency
     * @return {@code 0} when encoding, else {@code -log2(frequency / total)}
     */
    static float symbol(RangeEncoder ec, int fl, int fh, int ft) {
        if (ec != null) {
            ec.encode(fl, fh, ft);
            return 0.0f;
        }
        return -Musl.log2f((float) (fh - fl) / (float) Integer.toUnsignedLong(ft));
    }

    /**
     * Builds the table-of-contents byte of an MLow packet ({@code mlow_toc_build}); the arguments are the eight words
     * of the module's argument record, in order.
     *
     * @param comfortNoise 1 for a comfort-noise (SID) packet (bit 7)
     * @param hangover 1 for a hangover packet coded as active (bit 1 without voice activity)
     * @param activity the voice activity (bit 6)
     * @param lowBitrate the low-bitrate layout (bit 2)
     * @param rate the internal rate: 16000, or another value for the 32 kHz layout (bit 5)
     * @param duration the duration in ms: 20, 60 and 120 set bits 4-3, any other value leaves them clear
     * @param redundancy 1 when the packet carries in-band redundancy (bit 1)
     * @param second the second coded channel (bit 0), added to the byte
     * @return the byte, {@code 0} to {@code 255}
     */
    public static int toc(int comfortNoise, int hangover, int activity, int lowBitrate, int rate, int duration,
                          int redundancy, int second) {
        var b = ((activity << 6) + (comfortNoise << 7)) | ((rate != 16000 ? 1 : 0) << 5);
        switch (duration) {
            case 120 -> b |= 24;
            case 60 -> b = (b & 224) | 16;
            case 20 -> b = (b & 224) | 8;
            default -> {
            }
        }
        int flag;
        if (redundancy == 1) {
            flag = 2;
        } else if (activity != 0) {
            flag = 0;
        } else {
            flag = hangover == 1 ? 2 : 0;
        }
        return (second + (flag + ((lowBitrate << 2) + b))) & 255;
    }
}
