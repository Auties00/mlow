/* Implements MLow per spec/encoder/pitch.md. */
package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.internal.decoder.Filters;
import com.github.auties00.mlow.internal.math.Libm;
import com.github.auties00.mlow.internal.math.Musl;
import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;

import java.util.Arrays;

/**
 * The open-loop pitch search of the MLow encoder, run once per active frame on the frame's residual: a coarse search
 * of normalized correlations on the signal decimated by two, a choice of pitch contour models by their fit to the
 * coarse correlations, a fine search of the lags of each candidate contour, and the choice of one contour by a score
 * that weighs the correlation, the harmonic structure of the spectrum, the lag jumps, the continuity with the
 * previous frame and the contour's cost in bits.
 *
 * <p>The instance holds the search's state from frame to frame in its public fields, and its outputs for the last
 * frame; its scratch space is sized for the longest frame. Instances are not thread-safe.
 */
public final class PitchAnalysis {
    /** The samples of the residual the search reads before the frame. */
    public static final int HISTORY = 332;
    /** The samples of the residual the search reads after the frame. */
    public static final int LOOKAHEAD = 7;

    private static final float FLOOR = 0x1.12e0bep-30f;
    private static final float TINY = 0x1.4484cp-100f;
    private static final int T_PITCH = TableRoles.PITCH;
    private static final int HALF_BAND = Tables.rodata(1204608);
    private static final int DIFFERENCE = Tables.rodata(1204668);
    private static final int EMPHASIS = Tables.rodata(1204676);
    private static final int INTERPOLATOR = Tables.rodata(1204688);

    // Areas of the work space, in floats from its start (the module's offsets divided by four).
    private static final int NORMALIZED = 5024;
    private static final int ENERGIES = 10048;
    private static final int SEGMENT_ENERGY = 15072;
    private static final int SMOOTHED = 15080;
    private static final int FILTERED = 27016;
    private static final int DECIMATED = 27976;

    /** The lag value of the last segment of the previous frame, in samples (offset 4 of the module's state). */
    public float previousLagValue;
    /** The best normalized correlation of the previous frame (offset 8). */
    public float previousCorrelation;
    /**
     * The coarse lag of the last segment of the previous frame, or -1 (offset 12); -1 before a 10 ms frame, whose
     * contour model cannot code a continuation (the frame encoder resets it after each call and each frame it does
     * not mark voiced).
     */
    public int previousCoarse = -1;
    /** The lag of the last segment of the previous frame, or -1 (offset 16). */
    public int previousLag = -1;
    /** The offset of the first lag of the upsampled correlations, written by each search (offset 20). */
    public int offset;
    /** The number of contour models kept from the coarse search, 1 to 64 (offset 24; see {@link #configure}). */
    public int candidates = 8;
    /** Whether the low-bitrate layout weighs the contour cost (offset 28). */
    public int lowBitrate;
    /** Whether the fast search interpolates by averaging and refines every correlation (offset 32). */
    public int fast;

    /** The harmonic measure at the lag of the most energetic segment, of the last frame. */
    public float harmonic;
    /** The lag value of the most energetic segment of the last frame, in samples. */
    public float lagValue;
    /** The best normalized correlation of the last frame. */
    public float correlation;
    /** The number of candidate contours of the last frame. */
    int contours;

    private final Tournament tournament = new Tournament();
    private final float[] work = new float[28672];
    private final int[] lagCandidates = new int[217 * 8];
    private final byte[] contourCandidates = new byte[217];
    private final byte[] bestBand = new byte[1024];
    private final float[] filterMemory = new float[2];
    private final float[] bandMax = new float[8 * 9];
    private final float[] share = new float[8];
    private final float[] modelScore = new float[Tournament.MAX_VALUES];
    private final int[] models = new int[64];
    private final int[] bandMask = new int[8];
    private final float[] lagSum = new float[64];
    private final float[] scratch = new float[257];
    private final float[] weighted = new float[257];
    private final float[] harmonics = new float[50];
    private final float[] energyScratch = new float[1024];
    private final float[] harmonicScratch = new float[36];

    /**
     * Puts the search in the state the module's encoder initialization leaves.
     */
    public void reset() {
        previousLagValue = 0.0f;
        previousCorrelation = 0.0f;
        previousCoarse = -1;
        previousLag = -1;
        offset = 0;
        candidates = 8;
        lowBitrate = 0;
        fast = 0;
        harmonic = 0.0f;
        lagValue = 0.0f;
        correlation = 0.0f;
        contours = 0;
    }

    /**
     * Sets the search's settings for one call of the frame encoder, as the module does before its frames: the
     * number of kept contour models by complexity (4 up to 1, 7 at 2, 10 at 3, 16 at 4, 24 up to 8, 30 above), the
     * fast search below complexity 2, and the low-bitrate weighting.
     *
     * @param complexity the encoder complexity
     * @param lowBitrate whether the call codes the low-bitrate layout
     */
    public void configure(int complexity, boolean lowBitrate) {
        int kept;
        if (complexity <= 1) {
            kept = 4;
        } else if (complexity == 2) {
            kept = 7;
        } else if (Integer.compareUnsigned(complexity, 3) <= 0) {
            kept = 10;
        } else if (complexity == 4) {
            kept = 16;
        } else if (Integer.compareUnsigned(complexity, 8) <= 0) {
            kept = 24;
        } else {
            kept = 30;
        }
        candidates = kept;
        fast = complexity < 2 ? 1 : 0;
        this.lowBitrate = lowBitrate ? 1 : 0;
    }

    /**
     * Copies the state of another search.
     *
     * @param other the search to copy
     */
    public void copyFrom(PitchAnalysis other) {
        previousLagValue = other.previousLagValue;
        previousCorrelation = other.previousCorrelation;
        previousCoarse = other.previousCoarse;
        previousLag = other.previousLag;
        offset = other.offset;
        candidates = other.candidates;
        lowBitrate = other.lowBitrate;
        fast = other.fast;
        harmonic = other.harmonic;
        lagValue = other.lagValue;
        correlation = other.correlation;
        contours = other.contours;
    }

    /**
     * Searches the pitch of one frame, or for a frame that is not active, writes the outputs of no pitch and resets
     * the continuity state.
     *
     * <p>The search writes {@code frameLength / 40} lag values and lags; the module's frame encoder clears all eight
     * lag values of the frame before it, so the caller clears the entries a 10 ms frame leaves.
     *
     * @param x the residual: {@link #HISTORY} samples before the frame, the frame, {@link #LOOKAHEAD} after
     * @param xOffset the index of the first of them
     * @param frameLength the frame length at 16 kHz: 160 or 320
     * @param spectrum the frame's 257-bin power spectrum
     * @param spectrumOffset the index of its first bin
     * @param active whether the frame is active speech
     * @param lagValues receives the lag of each 2.5 ms segment, in samples
     * @param lagValuesOffset the index of the first one
     * @param lags receives the lag of each segment as coded: the coarse lag times 64 plus the fine lag
     * @param lagsOffset the index of the first one
     * @param contour receives the chosen contour index
     * @param contourOffset the index it is written at
     */
    public void analyze(float[] x, int xOffset, int frameLength, float[] spectrum, int spectrumOffset, boolean active,
                        float[] lagValues, int lagValuesOffset, int[] lags, int lagsOffset, int[] contour,
                        int contourOffset) {
        var segments = frameLength / 40;
        harmonic = 0.0f;
        lagValue = 0.0f;
        correlation = 0.0f;
        if (!active) {
            for (var s = 0; s < segments; s++) {
                lagValues[lagValuesOffset + s] = 32.0f;
                lags[lagsOffset + s] = 0;
            }
            lagValue = 32.0f;
            contour[contourOffset] = 0;
            previousCoarse = -1;
            previousLag = -1;
            previousLagValue = 0.0f;
            previousCorrelation = 0.0f;
            return;
        }
        var w = work;
        var table = segments == 8 ? T_PITCH + 22276 : T_PITCH;
        var total = frameLength + HISTORY + LOOKAHEAD;
        var kept = total - 7;

        // Emphasis, then the copy at full rate and the half-band decimation in place.
        Arrays.fill(w, DECIMATED, DECIMATED + 7, 0.0f);
        filterMemory[0] = 0.0f;
        filterMemory[1] = 0.0f;
        Filters.fir1(x, xOffset, total, Tables.f32(DIFFERENCE), Tables.f32(DIFFERENCE + 4), filterMemory, 0, w,
                DECIMATED + 7);
        Filters.iir1(w, DECIMATED + 7, total, Tables.f32(EMPHASIS + 4), filterMemory, 1, w, DECIMATED + 7);
        System.arraycopy(w, DECIMATED + 7, w, FILTERED, kept);
        var half = kept / 2;
        if (total >= 9) {
            var n = Math.max(half, 1);
            for (var i = 0; i < n; i++) {
                var acc = w[DECIMATED + 2 * i + 7] * 0.5f;
                for (var k = 0; k < 7; k += 2) {
                    acc = (w[DECIMATED + k + 2 * i] + w[DECIMATED + 2 * i + 14 - k]) * Tables.f32(HALF_BAND + 4 * k)
                            + acc;
                }
                w[DECIMATED + i] = acc;
            }
        }

        // Coarse correlations of 20-sample segments over 157 lags, at half rate.
        energies(w, ENERGIES, w, DECIMATED, half, segments, 10, 166, 20, energyScratch);
        var from = half - 20 * segments;
        for (var s = 0; s < segments; s++) {
            var base = DECIMATED + from;
            for (var l = 0; l < 157; l++) {
                var other = base - 10 - l;
                var acc = 0.0f;
                for (var j = 0; j < 20; j++) {
                    acc = w[base + j] * w[other + j] + acc;
                }
                w[l + 157 * s] = acc;
            }
            w[SEGMENT_ENERGY + s] = energy(w, base, 20);
            from += 20;
        }
        for (var s = 0; s < segments; s++) {
            for (var l = 0; l < 157; l++) {
                scratch[l] = w[ENERGIES + l + 157 * s] + TINY;
            }
            for (var l = 0; l < 157; l++) {
                scratch[l] = sqrt(scratch[l]);
            }
            var own = sqrt(w[SEGMENT_ENERGY + s] + TINY);
            for (var l = 0; l < 157; l++) {
                var m = (own + scratch[l]) * 0.5f;
                w[SMOOTHED + l + 157 * s] = m * m;
            }
        }
        int correlationStart;
        int correlationLength;
        if (fast != 0) {
            correlationLength = upsample(segments, 157, w, 0);
            correlationStart = 20;
        } else {
            for (var s = segments; s > 0; s--) {
                var src = s * 157 - 5;
                var dst = s * 306 - 1;
                for (var j = 0; j < 150; j++) {
                    var acc = 0.0f;
                    for (var k = 0; k < 4; k++) {
                        acc = (w[src + k - 3] + w[src + 4 - k]) * Tables.f32(INTERPOLATOR + 4 * k) + acc;
                    }
                    w[dst] = acc;
                    w[dst - 1] = w[src];
                    dst -= 2;
                    src--;
                }
            }
            correlationStart = 20;
            correlationLength = 306;
        }
        var energyLength = upsample(segments, 157, w, SMOOTHED);
        var energyStart = 20;
        var corrOffset = 32 - correlationStart;
        var energyOffset = 32 - energyStart;
        for (var s = 0; s < segments; s++) {
            var out = NORMALIZED + s * 288;
            var e = SMOOTHED + s * energyLength + energyOffset;
            var c = s * correlationLength + corrOffset;
            for (var j = 0; j < 288; j++) {
                w[out + j] = w[c + j] / w[e + j];
            }
        }

        // The fit of each contour model: the best coarse correlation of its band in each segment, by energy share.
        for (var s = 0; s < segments; s++) {
            for (var b = 0; b < 9; b++) {
                var at = NORMALIZED + s * 288 + b * 32;
                var best = w[at];
                for (var j = 1; j < 32; j++) {
                    var v = w[at + j];
                    best = v > best ? v : best;
                }
                bandMax[s * 9 + b] = best;
            }
        }
        var sum = 0.0f;
        for (var s = 0; s < segments; s++) {
            sum = sum + w[SEGMENT_ENERGY + s];
        }
        for (var s = 0; s < segments; s++) {
            share[s] = w[SEGMENT_ENERGY + s] / sum;
        }
        var count = Tables.i32(table + 22236);
        for (var c = 0; c < count; c++) {
            var model = table + c * 40;
            var fit = 0.0f;
            for (var s = 0; s < segments; s++) {
                fit = bandMax[s * 9 + Tables.i32(model + 4 * s)] * share[s] + fit;
            }
            modelScore[c] = (Tables.f32(model + 36) * -0x1.ae147cp-4f + 1.0f / (1.1f - fit))
                    + ((320.0f / ((Tables.f32(model + 32) + 1.5f) * 32.0f) + -1.0f) * 0.04f);
        }
        var keep = candidates;
        tournament.topK(modelScore, 0, count, models, 0, keep);

        // Fine correlations at full rate, in the bands the kept models use.
        energies(w, ENERGIES, w, FILTERED, kept, segments, energyStart, energyStart + energyLength - 1, 40,
                energyScratch);
        Arrays.fill(bandMask, 0);
        for (var t = 0; t < keep; t++) {
            var model = table + models[t] * 40;
            for (var s = 0; s < segments; s++) {
                bandMask[s] = (bandMask[s] | (1 << Tables.i32(model + 4 * s))) & 0xFFFF;
            }
        }
        var threshold = fast != 0 ? 0.0f : 0.25f;
        for (var s = 0; s < segments; s++) {
            var seg = FILTERED + (s - segments) * 40 + kept;
            var energy = energy(w, seg, 40);
            var smooth = SMOOTHED + s * energyLength + energyOffset;
            var normalized = NORMALIZED + s * 288;
            var energiesAt = ENERGIES + s * energyLength + energyOffset;
            var corr = s * correlationLength + corrOffset;
            w[SEGMENT_ENERGY + s] = energy;
            var own = sqrt(energy + TINY);
            var mask = bandMask[s];
            var bit = 1;
            for (var b = 0; b < 9; b++) {
                if ((bit & mask) != 0) {
                    var o = b * 32;
                    for (var j = 0; j < 33; j++) {
                        scratch[j] = w[energiesAt + j + o] + TINY;
                    }
                    for (var j = 0; j < 33; j++) {
                        scratch[j] = sqrt(scratch[j]);
                    }
                    for (var j = 0; j < 33; j++) {
                        var m = (own + scratch[j]) * 0.5f;
                        w[smooth + j + o] = m * (m * 0.5f);
                    }
                    for (var j = 0; j < 32; j++) {
                        var l = j + o;
                        if (threshold < w[normalized + l]) {
                            var other = seg - 32 - l;
                            var acc = 0.0f;
                            for (var k = 0; k < 40; k++) {
                                acc = w[seg + k] * w[other + k] + acc;
                            }
                            w[corr + l] = acc * 0.5f;
                        }
                    }
                }
                bit = (bit << 1) & 131070;
            }
        }
        var stride = 608 - energyStart;
        var corrStride = 608 - correlationStart;
        for (var s = segments - 1; s >= 0; s--) {
            var out = NORMALIZED + s * 576;
            var corrIn = 31 + s * correlationLength + corrOffset;
            var corrOut = s * corrStride + corrOffset;
            var energyIn = 31 + s * energyLength + energyOffset + SMOOTHED;
            var energyOut = stride * s + energyOffset + SMOOTHED;
            var mask = bandMask[s];
            var bit = 256;
            for (var b = 8; b >= 0; b--) {
                if ((bit & mask) != 0) {
                    var src = energyIn + b * 32;
                    var dst = energyOut + b * 64 + 63;
                    for (var j = 0; j < 32; j++) {
                        w[dst] = (w[src] + w[src + 1]) * 0.5f;
                        w[dst - 1] = w[src];
                        dst -= 2;
                        src--;
                    }
                    var denominators = energyOut + b * 64;
                    src = corrIn + b * 32;
                    var numerators = corrOut + b * 64;
                    dst = numerators + 63;
                    if (fast != 0) {
                        for (var j = 0; j < 32; j++) {
                            w[dst] = (w[src] + w[src + 1]) * 0.5f;
                            w[dst - 1] = w[src];
                            dst -= 2;
                            src--;
                        }
                    } else {
                        for (var j = 0; j < 32; j++) {
                            var acc = 0.0f;
                            for (var k = 0; k < 4; k++) {
                                acc = (w[src + k - 3] + w[src + 4 - k]) * Tables.f32(INTERPOLATOR + 4 * k) + acc;
                            }
                            w[dst] = acc;
                            w[dst - 1] = w[src];
                            dst -= 2;
                            src--;
                        }
                    }
                    for (var j = 0; j < 64; j++) {
                        w[out + j + b * 64] = w[numerators + j] / w[denominators + j];
                    }
                }
                bit >>>= 1;
            }
        }

        // The lags of each candidate contour: per segment run, the best fine lag around the contour's coarse lag.
        Arrays.fill(bestBand, (byte) -1);
        var found = 0;
        if (keep > 0) {
            var pairs = Tables.i32(table + 22256);
            for (var t = 0; t < keep; t++) {
                var at = models[t] * 2;
                if (Tables.u8(pairs + at + 1) == 0) {
                    continue;
                }
                var j = 0;
                do {
                    var c = (Tables.u8(pairs + at) + j) & 0xFF;
                    contourCandidates[found] = (byte) c;
                    var entry = table + c * 68;
                    var runs = Tables.i32(entry + 7544);
                    var start = 0;
                    for (var r = 0; r < runs; r++) {
                        var repeat = Tables.i32(entry + 7512 + 4 * r);
                        var coarse = Tables.i32(entry + 7480 + 4 * r);
                        var cache = (repeat << 4) + (start << 7) + coarse;
                        int fine = bestBand[cache];
                        if (fine == -1) {
                            Arrays.fill(lagSum, 0.0f);
                            if (repeat > 0) {
                                for (var q = start; q < repeat + start; q++) {
                                    var row = NORMALIZED + q * 576 + (coarse << 6);
                                    var e = w[SEGMENT_ENERGY + q];
                                    for (var k = 0; k < 64; k++) {
                                        lagSum[k] = w[row + k] * e + lagSum[k];
                                    }
                                }
                            }
                            fine = tournament.argmax(lagSum, 0, 64);
                            bestBand[cache] = (byte) fine;
                        }
                        for (var q = start; q < repeat + start; q++) {
                            lagCandidates[found * 8 + q] = (coarse << 6) + fine;
                        }
                        start += repeat;
                    }
                    found++;
                    j++;
                } while (Tables.u8(pairs + at + 1) > (j & 0xFF));
            }
        }

        contours = found;

        // The choice of one contour.
        var previousLowBitrate = lowBitrate;
        weighted[0] = 0.0f;
        weighted[1] = 0.0f;
        for (var k = 2; k < 257; k++) {
            weighted[k] = spectrum[spectrumOffset + k] * (float) (k + 3);
        }
        var loudest = tournament.argmax(share, 0, segments);
        var best = 0.0f;
        var maxCorrelation = 0.0f;
        var chosen = 0;
        if (found > 0) {
            var bitWeight = previousLowBitrate != 0 ? 0x1.cac084p-6f : 0x1.6872bp-6f;
            for (var c = 0; c < found; c++) {
                var num = 0.0f;
                var den = 0.0f;
                for (var s = 0; s < segments; s++) {
                    var v = lagCandidates[c * 8 + s];
                    num = num + w[s * corrStride + corrOffset + v];
                    den = den + w[s * stride + energyOffset + v + SMOOTHED];
                }
                var cost = ParameterEncoder.contourCost(table, null, contourCandidates[c] & 0xFF, lagCandidates,
                        c * 8, previousCoarse, previousLag, 1);
                var bonus = 0.0f;
                var lagAt = (float) lagCandidates[c * 8 + loudest] * 0.5f + 32.0f;
                var distance = (float) lagCandidates[c * 8] * 0.5f + 32.0f - previousLagValue;
                distance = distance < 0.0f ? -distance : distance;
                var near = previousLagValue * 0x1.333334p-3f;
                if (distance < near) {
                    bonus = (1.0f - distance / near) * previousCorrelation * 0x1.666666p-1f;
                }
                var h = harmonic(lagAt, weighted, 0, harmonics, c == 0, harmonicScratch) * 2.5f;
                var jumps = 0;
                var last = lagCandidates[c * 8];
                for (var s = 1; s < segments; s++) {
                    var v = lagCandidates[c * 8 + s];
                    var d = v - last;
                    var sign = d >> 31;
                    jumps = ((d ^ sign) - sign) + jumps;
                    last = v;
                }
                var ratio = num / den;
                var score = (bonus + ((h + ((float) jumps * -0x1.333334p-8f + 1.0f / (1.1f - ratio))) + 0.0f))
                        - bitWeight * cost;
                var take = c == 0 || score > best;
                best = take ? score : best;
                maxCorrelation = c != 0 ? (ratio > maxCorrelation ? ratio : maxCorrelation) : ratio;
                chosen = take ? c : chosen;
            }
        }
        for (var s = 0; s < segments; s++) {
            var v = lagCandidates[chosen * 8 + s];
            lagValues[lagValuesOffset + s] = (float) v * 0.5f + 32.0f;
            lags[lagsOffset + s] = v;
        }
        lagValue = (float) lagCandidates[chosen * 8 + loudest] * 0.5f + 32.0f;
        harmonic = harmonic(lagValue, weighted, 0, harmonics, false, harmonicScratch);
        previousCorrelation = maxCorrelation;
        previousLagValue = lagValues[lagValuesOffset + segments - 1];
        previousLag = lagCandidates[chosen * 8 + segments - 1];
        previousCoarse = previousLag / 64;
        correlation = maxCorrelation;
        contour[contourOffset] = contourCandidates[chosen] & 0xFF;
        offset = corrOffset;
    }

    /** The energy of {@code n} samples, or a floor when it is below the floor (summed twice, as the module does). */
    private static float energy(float[] x, int at, int n) {
        var acc = 0.0f;
        for (var j = 0; j < n; j++) {
            acc = x[at + j] * x[at + j] + acc;
        }
        var e = FLOOR;
        if (acc > FLOOR) {
            e = 0.0f;
            for (var j = 0; j < n; j++) {
                e = x[at + j] * x[at + j] + e;
            }
        }
        return e;
    }

    private static float sqrt(float x) {
        return (float) StrictMath.sqrt(x);
    }

    /**
     * Computes the sliding energies of the segments of a signal over a range of lags ({@code mlow_pitch_energy}): for
     * segment {@code s} of {@code count} (the last one ending {@code from} samples before the signal's end), the
     * energy of the {@code length} samples {@code from} to {@code to} samples before it, floored, from the nearest lag
     * outward.
     *
     * @param out receives {@code count} rows of {@code to - from + 1} energies
     * @param outOffset the index of the first
     * @param x the signal
     * @param xOffset the index of its first sample
     * @param n the number of samples
     * @param count the number of segments
     * @param from the first lag
     * @param to the last lag
     * @param length the segment length
     * @param scratch scratch space of at least {@code (count - 1) * length + to - from + 1} floats
     */
    static void energies(float[] out, int outOffset, float[] x, int xOffset, int n, int count, int from, int to,
                         int length, float[] scratch) {
        var last = count - 1;
        var top = last * length + to;
        var s0 = xOffset + n - (from + length);
        var e = FLOOR;
        if (length > 0) {
            var acc = 0.0f;
            for (var j = 0; j < length; j++) {
                acc = x[s0 + j] * x[s0 + j] + acc;
            }
            if (acc > FLOOR) {
                e = 0.0f;
                for (var j = 0; j < length; j++) {
                    e = x[s0 + j] * x[s0 + j] + e;
                }
            }
        }
        scratch[0] = e;
        if (from < top) {
            var limit = top - from;
            for (var p = 1; p <= limit; p++) {
                var a = x[s0 - p];
                var b = x[s0 + length - p];
                var v = a * a + e - b * b;
                e = v > FLOOR ? v : FLOOR;
                scratch[p] = e;
            }
        }
        var width = to - from;
        if (width >= 0) {
            for (var p = 0; p < count; p++) {
                System.arraycopy(scratch, (last - p) * length, out, outOffset + (width + 1) * p, width + 1);
            }
        }
    }

    /**
     * Doubles the resolution of {@code count} rows of {@code length} values in place by inserting the mean of each
     * pair of neighbours ({@code mlow_upsample2_avg}); the last value of each row is dropped, so a row becomes
     * {@code 2 * (length - 1)} values long.
     *
     * @param count the number of rows
     * @param length the row length
     * @param x the rows, one after the other; rewritten at the new row length
     * @param offset the index of the first row
     * @return the new row length
     */
    static int upsample(int count, int length, float[] x, int offset) {
        var inner = length - 1;
        var doubled = inner << 1;
        if (length >= 2) {
            for (var r = count; r > 0; r--) {
                var src = offset + r * length - 2;
                var dst = offset + r * doubled - 1;
                for (var j = 0; j < inner; j++) {
                    x[dst] = (x[src] + x[src + 1]) * 0.5f;
                    x[dst - 1] = x[src];
                    dst -= 2;
                    src--;
                }
            }
        }
        return doubled;
    }

    /**
     * Measures the harmonic structure of a spectrum at a pitch lag ({@code mlow_harmonic_analysis}), caching the
     * measure by the rounded harmonic spacing.
     *
     * @param lag the pitch lag in samples at 16 kHz
     * @param spectrum the weighted power spectrum, 257 bins
     * @param offset the index of its first bin
     * @param cache 50 cached measures, {@code -10000} for none
     * @param reset whether to clear the cache first
     * @param scratch scratch space of 36 floats
     * @return the measure
     */
    static float harmonic(float lag, float[] spectrum, int offset, float[] cache, boolean reset, float[] scratch) {
        if (reset) {
            Arrays.fill(cache, 0, 50, -10000.0f);
        }
        var bins = 16000.0f / lag;
        var index = Libm.truncate(Libm.roundf((bins + bins) * 0x1.0624dep-5f));
        var cached = cache[index];
        if (cached > -10000.0f) {
            return cached;
        }
        var result = 0x1.99999ap-4f;
        var spacing = bins * 0x1.0624dep-5f;
        if ((double) spacing > 0x1.f851eb851eb85p+0) {
            var inverse = 1.0f / spacing;
            // scratch[0..4): band weights; [4..24): window or log ratios; [24..33): level per half harmonic.
            for (var h = 0; h < 9; h++) {
                var center = spacing * ((float) h * 0.5f);
                var first = Libm.truncate((float) StrictMath.ceil(center));
                var floor = (float) StrictMath.floor(spacing + center);
                var width = Libm.truncate(floor) - first;
                var sum = 0.0f;
                var norm = floor;
                if (width >= 0) {
                    var start = (float) first - center;
                    for (var k = 0; k <= width; k++) {
                        var t = inverse * (start + (float) k);
                        t = t - t * t;
                        scratch[4 + k] = t * t;
                    }
                    for (var k = 0; k <= width; k++) {
                        sum = spectrum[offset + first + k] * scratch[4 + k] + sum;
                    }
                    norm = scratch[4];
                    for (var k = 1; k <= width; k++) {
                        norm = norm + scratch[4 + k];
                    }
                }
                scratch[24 + h] = sqrt(sum / norm + TINY);
            }
            for (var k = 0; k < 4; k++) {
                var a = scratch[24 + 2 * k];
                var b = scratch[24 + 2 * k + 1];
                var c = scratch[24 + 2 * k + 2];
                var num = c + (a + b * 10.0f);
                var den = c * 5.0f + (a * 5.0f + (b + b));
                scratch[4 + k] = Musl.logf(num / den);
                scratch[k] = sqrt(num + den + TINY);
            }
            var acc = 0.0f;
            for (var k = 0; k < 4; k++) {
                acc = scratch[k] * scratch[4 + k] + acc;
            }
            var norm = scratch[0];
            for (var k = 1; k < 4; k++) {
                norm = norm + scratch[k];
            }
            result = acc / norm;
        }
        cache[index] = result;
        return result;
    }
}
