/* Implements MLow per spec/encoder/excitation.md. */
package com.github.auties00.mlow.internal.encoder;

import java.util.Arrays;

/**
 * The analysis-by-synthesis pulse search of one subframe: a greedy search when the beam is one wide, otherwise a
 * beam search over sets of signed unit pulses that keeps the best candidates of each stage, drops sets already seen
 * (by a hash of their positions) and, at low bitrate, models a pitch-periodic continuation of every pulse. The
 * search answers two pulse budgets at once: the main frame's and a smaller one for the redundant copy.
 *
 * <p>The criterion of a set is {@code c^2 / e}, with {@code c} the correlation of the pulses with the target
 * (the target filtered back through the weighted synthesis filter) and {@code e} the energy of
 * their filtered sum, built from the symmetric autocorrelation of the weighted impulse response
 * ({@link #symmetric}). A further pulse is accepted only when it raises the criterion by more than the budget's
 * per-pulse cost.
 *
 * <p>An instance is the search's workspace (zero allocation per call); instances are not thread-safe.
 */
public final class PulseSearch {
    /** The longest subframe. */
    public static final int MAX_LENGTH = 160;
    /** The index of lag zero in {@link #symmetric}. */
    public static final int CENTRE = 160;
    /** The most candidates kept between stages. */
    static final int CANDIDATES = 8;
    /** The most children one stage makes. */
    static final int CHILDREN = 64;
    /** The most pulses of one subframe and budget. */
    public static final int MAX_PULSES = 40;

    /** The autocorrelation of the windowed weighted impulse response, lags 0 to the subframe length. */
    public final float[] autocorrelation = new float[MAX_LENGTH];
    /** The same autocorrelation mirrored: lag {@code j} at {@code CENTRE + j} and {@code CENTRE - j}, zero beyond. */
    public final float[] symmetric = new float[2 * MAX_LENGTH];

    // The candidate records of the current stage: criterion, pulses before the newest, newest position and sign,
    // hash of the positions, slot of the pulses before the newest.
    private final float[] candScore = new float[CANDIDATES];
    private final int[] candCount = new int[CANDIDATES];
    private final int[] candPos = new int[CANDIDATES];
    private final float[] candSign = new float[CANDIDATES];
    private final long[] candHash = new long[CANDIDATES];
    private final int[] candSlot = new int[CANDIDATES];
    private final int[] candPad = new int[CANDIDATES];
    private int candidates;

    private final float[] childScore = new float[CHILDREN];
    private final int[] childCount = new int[CHILDREN];
    private final int[] childPos = new int[CHILDREN];
    private final float[] childSign = new float[CHILDREN];
    private final long[] childHash = new long[CHILDREN];
    private final int[] childSlot = new int[CHILDREN];
    private final int[] childPad = new int[CHILDREN];
    private int children;

    private final long[] seen = new long[CHILDREN];
    private int seenCount;

    // Two banks of eight slots: the positions and signs of a set's pulses, and the running correlation and energy of
    // adding a pulse at each position to it.
    private final int[] slotPos = new int[2 * CANDIDATES * MAX_LENGTH];
    private final float[] slotSign = new float[2 * CANDIDATES * MAX_LENGTH];
    private final float[] slotCorr = new float[2 * CANDIDATES * MAX_LENGTH];
    private final float[] slotEnergy = new float[2 * CANDIDATES * MAX_LENGTH];
    private int current;
    private int next;

    // The best set of each budget: its record and its slot.
    private final float[] bestScore = new float[2];
    private final int[] bestCount = new int[2];
    private final int[] bestPos = new int[2];
    private final float[] bestSign = new float[2];
    private final long[] bestHash = new long[2];
    private final int[] bestSlotIndex = new int[2];
    private final int[] bestPad = new int[2];
    private final int[] bestSlotPos = new int[2 * MAX_LENGTH];
    private final float[] bestSlotSign = new float[2 * MAX_LENGTH];
    private final float[] bestSlotCorr = new float[2 * MAX_LENGTH];
    private final float[] bestSlotEnergy = new float[2 * MAX_LENGTH];

    private final float[] cost = new float[MAX_LENGTH];
    private final float[] energy = new float[MAX_LENGTH];
    private final float[] corr = new float[MAX_LENGTH];
    private final float[] sign = new float[MAX_LENGTH];
    private final float[] magnitude = new float[MAX_LENGTH];
    private final float[] periodic = new float[MAX_LENGTH];
    private final float[] spread = new float[MAX_LENGTH];
    private final int[] chosen = new int[MAX_PULSES + 1];
    private final int[] top = new int[CANDIDATES];
    private final Tournament tournament = new Tournament();

    /** The criterion of the result of each budget, zero when it has no pulse. */
    final float[] score = new float[2];

    /**
     * Runs the search of one subframe.
     *
     * @param target the target's correlation with the weighted impulse response, {@code length} values
     * @param targetOffset the index of the first value
     * @param length the subframe length
     * @param order the length of the weighted impulse response
     * @param budget the most pulses of each budget, the redundant copy's first
     * @param schedule the number of candidates kept after each stage, from the first
     * @param cost0 the per-pulse cost of the redundant copy's budget
     * @param cost1 the per-pulse cost of the main budget
     * @param lag the pitch lag of a periodic continuation, in samples
     * @param lowBitrate whether the subframe uses the low-bitrate layout (which forces the beam search)
     * @param zobrist the hash of each position
     * @param counts receives the number of pulses of each budget
     * @param pulses receives each budget's pulses, {@code MAX_PULSES} entries per budget: the position plus one,
     *               negated for a negative pulse
     * @param gains receives each budget's gain (correlation over energy)
     * @param energies receives each budget's energy
     */
    public void search(float[] target, int targetOffset, int length, int order, short[] budget, short[] schedule,
                       float cost0, float cost1, int lag, boolean lowBitrate, long[] zobrist, short[] counts,
                       short[] pulses, float[] gains, float[] energies) {
        var budget1 = budget[1];
        if (budget1 <= 0) {
            return;
        }
        if (budget1 != 1 && schedule[budget1 - 2] == 1 && !lowBitrate) {
            greedy(target, targetOffset, length, order, budget, cost0, cost1, counts, pulses, gains, energies);
        } else {
            beam(target, targetOffset, length, order, budget, schedule, cost0, cost1, lag, lowBitrate ? 1 : 0,
                    zobrist, counts, pulses, gains, energies);
        }
    }

    private void greedy(float[] d, int dOffset, int length, int order, short[] budget, float cost0, float cost1,
                        short[] counts, short[] pulses, float[] gains, float[] energies) {
        counts[0] = 0;
        counts[1] = 0;
        if (length > 0) {
            for (var i = 0; i < length; i++) {
                var v = d[dOffset + i];
                var positive = v > 0.0f;
                sign[i] = positive ? 1.0f : -1.0f;
                magnitude[i] = positive ? v : -v;
            }
            var e0 = autocorrelation[0] + 0x1.cd2b2ap-54f;
            for (var i = 0; i < length; i++) {
                energy[i] = e0;
            }
        }
        System.arraycopy(magnitude, 0, corr, 0, length);
        var last = tournament.argmax(corr, 0, length);
        chosen[0] = last;
        var run0 = 0.0f;
        var first = corr[last];
        var firstEnergy = energy[last];
        var firstGain = first / firstEnergy;
        first = first * firstGain;
        var floor1 = cost1 + 0.0f;
        var accepted = floor1 < first;
        if (accepted) {
            counts[1] = 1;
            score[1] = first;
            score[0] = first;
            gains[1] = firstGain;
            gains[0] = firstGain;
            energies[1] = firstEnergy;
            energies[0] = firstEnergy;
            if (budget[0] > 0) {
                counts[0] = 1;
                score[0] = score[1];
                gains[0] = gains[1];
                energies[0] = energies[1];
            }
        }
        var run1 = accepted ? first : floor1;
        if (budget[1] >= 2) {
            var previous = 0;
            for (var n = 1; n < budget[1]; n++) {
                var lastSign = sign[last];
                if (length > 0) {
                    var m = magnitude[last];
                    for (var i = 0; i < length; i++) {
                        corr[i] = m + corr[i];
                    }
                }
                var end = order + last;
                var startBelow = last - order < 0;
                var base = CENTRE - last;
                var cross = 0.0f;
                if (n > 1) {
                    for (var j = 0; j < previous; j++) {
                        var p = chosen[j];
                        cross = symmetric[base + p] * sign[p] + cross;
                    }
                }
                var start = startBelow ? 0 : last - order + 1;
                var twice = lastSign + lastSign;
                if (length > 0) {
                    var add = twice * cross + symmetric[CENTRE];
                    for (var i = 0; i < length; i++) {
                        energy[i] = add + energy[i];
                    }
                }
                end = end < length ? end : length;
                for (var i = start; i < end; i++) {
                    energy[i] = (twice * sign[i]) * symmetric[base + i] + energy[i];
                }
                for (var i = 0; i < length; i++) {
                    var c = corr[i];
                    cost[i] = (c * c) / energy[i];
                }
                last = tournament.argmax(cost, 0, length);
                chosen[n] = last;
                var best = cost[last];
                run1 = run1 + cost1;
                var better1 = run1 < best;
                if (better1) {
                    counts[1] = (short) (n + 1);
                    score[1] = best;
                    var e = energy[last];
                    gains[1] = corr[last] / e;
                    energies[1] = e;
                }
                if (n <= budget[0]) {
                    run0 = run0 + cost0;
                    if (run0 < best) {
                        counts[0] = (short) (n + 1);
                        score[0] = best;
                        var e = energy[last];
                        gains[0] = corr[last] / e;
                        energies[0] = e;
                        run0 = best;
                    }
                }
                run1 = better1 ? best : run1;
                previous++;
            }
        }
        for (var v = 0; v < 2; v++) {
            if ((v == 0 ? run0 : run1) > 0.0f) {
                for (var j = 0; j < counts[v]; j++) {
                    var p = chosen[j];
                    pulses[v * MAX_PULSES + j] = (short) (sign[p] > 0.0f ? p + 1 : ~p);
                }
            } else {
                score[v] = 0.0f;
                gains[v] = 0.0f;
                energies[v] = 0.0f;
                counts[v] = 0;
            }
        }
    }

    private void beam(float[] d, int dOffset, int length, int order, short[] budget, short[] schedule, float cost0,
                      float cost1, int lag, int lowBitrate, long[] zobrist, short[] counts, short[] pulses,
                      float[] gains, float[] energies) {
        var gamma = (float) lowBitrate * 0x1.e66666p-1f;
        var periodicGain = 0.0f;
        if (!(lag <= 0 || gamma == 0.0f || length <= lag)) {
            System.arraycopy(d, dOffset, periodic, 0, length);
            for (var i = 0; i < length; i++) {
                var j = i + lag;
                if (length > j) {
                    var acc = periodic[i];
                    var g = gamma;
                    do {
                        acc = g * d[dOffset + j] + acc;
                        g = g * gamma;
                        j += lag;
                    } while (j < length);
                    periodic[i] = acc;
                }
            }
            for (var i = 0; i < length; i++) {
                var v = periodic[i];
                var positive = v > 0.0f;
                magnitude[i] = positive ? v : -v;
                sign[i] = positive ? 1.0f : -1.0f;
            }
            periodicGain = gamma;
        } else {
            for (var i = 0; i < length; i++) {
                var v = d[dOffset + i];
                var positive = v > 0.0f;
                sign[i] = positive ? 1.0f : -1.0f;
                magnitude[i] = positive ? v : -v;
            }
        }
        current = 0;
        next = 1;
        clearBest();
        // The root set (no pulse) lives in bank 1, slot 0.
        var root = slotBase(1, 0);
        System.arraycopy(magnitude, 0, slotCorr, root, length);
        if (periodicGain == 0.0f) {
            if (length > 0) {
                var e0 = autocorrelation[0] + 0x1.cd2b2ap-54f;
                for (var i = 0; i < length; i++) {
                    slotEnergy[root + i] = e0;
                }
            }
            swap();
            System.arraycopy(slotCorr, root, cost, 0, length);
        } else if (length <= 0) {
            swap();
        } else {
            var position = length - 1;
            for (var start = length - 1; start >= 0; start -= lag) {
                var e = 0x1.cd2b2ap-54f;
                if (start < length) {
                    var ga = 1.0f;
                    for (var a = start; a < length; a += lag) {
                        var gb = 1.0f;
                        for (var b = start; b < length; b += lag) {
                            e = (ga * gb) * symmetric[CENTRE - a + b] + e;
                            gb = periodicGain * gb;
                        }
                        ga = periodicGain * ga;
                    }
                }
                var run = position + 1;
                run = run < lag ? run : lag;
                for (var k = 0; k < run; k++) {
                    slotEnergy[root + position - k] = e;
                }
                position -= run;
            }
            swap();
            for (var i = 0; i < length; i++) {
                var c = slotCorr[root + i];
                cost[i] = (c * c) / slotEnergy[root + i];
            }
        }
        var keep = schedule[0];
        tournament.topK(cost, 0, length, top, 0, keep);
        candidates = 0;
        for (var n = 0; n < keep; n++) {
            var p = top[n];
            var e = slotEnergy[root + p];
            var c = slotCorr[root + p];
            var s = sign[p];
            var h = zobrist[p];
            var i = candidates++;
            candPad[i] = 0;
            candSlot[i] = 0;
            candHash[i] = h;
            candSign[i] = s;
            candPos[i] = p;
            candCount[i] = 0;
            candScore[i] = (c * c) / e;
        }
        var run0 = 0.0f;
        var run1 = cost1 + 0.0f;
        var lead = candScore[0];
        if (lead > run1) {
            keepBest(1, 0, current);
            run1 = lead;
        }
        if (budget[0] > 0) {
            run0 = cost0 + 0.0f;
            if (lead > run0) {
                keepBest(0, 0, current);
                run0 = lead;
            }
        }
        var stages = budget[1];
        if (stages > 1) {
            if (stages != 2) {
                for (var stage = 2; stage < stages; stage++) {
                    seenCount = 0;
                    children = 0;
                    int made;
                    int beam;
                    if (candidates <= 0) {
                        swap();
                        beam = stage - 1;
                        made = 0;
                    } else {
                        beam = stage - 1;
                        for (var c = 0; c < candidates; c++) {
                            extend(c, magnitude, sign, schedule[beam], c, lag, periodicGain, length, order, zobrist);
                        }
                        swap();
                        made = children;
                        for (var i = 0; i < made; i++) {
                            cost[i] = childScore[i];
                        }
                    }
                    var width = schedule[beam];
                    tournament.topK(cost, 0, made, top, 0, width);
                    candidates = 0;
                    for (var n = 0; n < width; n++) {
                        var from = top[n];
                        var i = candidates++;
                        candScore[i] = childScore[from];
                        candCount[i] = childCount[from];
                        candPos[i] = childPos[from];
                        candSign[i] = childSign[from];
                        candHash[i] = childHash[from];
                        candSlot[i] = childSlot[from];
                        candPad[i] = childPad[from];
                    }
                    lead = candScore[0];
                    run1 = run1 + cost1;
                    if (lead > run1) {
                        keepBest(1, 0, current);
                        run1 = lead;
                    }
                    if (stage <= budget[0]) {
                        run0 = run0 + cost0;
                        if (lead > run0) {
                            keepBest(0, 0, current);
                            run0 = lead;
                        }
                    }
                }
            }
            seenCount = 0;
            children = 0;
            var winner = 0;
            if (candidates > 0) {
                for (var c = 0; c < candidates; c++) {
                    extend(c, magnitude, sign, 1, c, lag, periodicGain, length, order, zobrist);
                }
                swap();
                if (children >= 2) {
                    var best = childScore[0];
                    for (var i = 1; i < children; i++) {
                        var v = childScore[i];
                        var greater = v > best;
                        best = greater ? v : best;
                        winner = greater ? i : winner;
                    }
                }
            } else {
                swap();
            }
            if (childScore[winner] > run1 + cost1) {
                bestScore[1] = childScore[winner];
                bestCount[1] = childCount[winner];
                bestPos[1] = childPos[winner];
                bestSign[1] = childSign[winner];
                bestHash[1] = childHash[winner];
                bestSlotIndex[1] = childSlot[winner];
                bestPad[1] = childPad[winner];
                copySlot(slotBase(current, childSlot[winner]), MAX_LENGTH);
            }
        }
        for (var v = 0; v < 2; v++) {
            var n = bestCount[v];
            var slot = v * MAX_LENGTH;
            for (var j = 0; j < n; j++) {
                var p = bestSlotPos[slot + j];
                pulses[v * MAX_PULSES + j] = (short) (bestSlotSign[slot + j] > 0.0f ? p + 1 : ~p);
            }
            var p = bestPos[v];
            pulses[v * MAX_PULSES + n] = (short) (bestSign[v] > 0.0f ? p + 1 : ~p);
            var s = 0.0f;
            var gain = 0.0f;
            var e = 0.0f;
            var count = 0;
            var b = bestScore[v];
            if (b > 0.0f) {
                e = bestSlotEnergy[slot + p];
                gain = bestSlotCorr[slot + p] / e;
                count = n + 1;
                s = b;
            }
            score[v] = s;
            gains[v] = gain;
            energies[v] = e;
            counts[v] = (short) count;
        }
    }

    /** Copies candidate {@code c} and its slot in bank {@code bank} as the best of budget {@code v}. */
    private void keepBest(int v, int c, int bank) {
        bestScore[v] = candScore[c];
        bestCount[v] = candCount[c];
        bestPos[v] = candPos[c];
        bestSign[v] = candSign[c];
        bestHash[v] = candHash[c];
        bestSlotIndex[v] = candSlot[c];
        bestPad[v] = candPad[c];
        copySlot(slotBase(bank, candSlot[c]), v * MAX_LENGTH);
    }

    private void copySlot(int from, int to) {
        System.arraycopy(slotPos, from, bestSlotPos, to, MAX_LENGTH);
        System.arraycopy(slotSign, from, bestSlotSign, to, MAX_LENGTH);
        System.arraycopy(slotCorr, from, bestSlotCorr, to, MAX_LENGTH);
        System.arraycopy(slotEnergy, from, bestSlotEnergy, to, MAX_LENGTH);
    }

    private void clearBest() {
        Arrays.fill(bestScore, 0.0f);
        Arrays.fill(bestCount, 0);
        Arrays.fill(bestPos, 0);
        Arrays.fill(bestSign, 0.0f);
        Arrays.fill(bestHash, 0L);
        Arrays.fill(bestSlotIndex, 0);
        Arrays.fill(bestPad, 0);
        Arrays.fill(bestSlotPos, 0);
        Arrays.fill(bestSlotSign, 0.0f);
        Arrays.fill(bestSlotCorr, 0.0f);
        Arrays.fill(bestSlotEnergy, 0.0f);
    }

    private void swap() {
        var t = current;
        current = next;
        next = t;
    }

    private static int slotBase(int bank, int slot) {
        return (bank * CANDIDATES + slot) * MAX_LENGTH;
    }

    /**
     * Extends candidate {@code c} by its newest pulse into slot {@code newSlot} of the next bank (the running
     * correlation and energy of a further pulse at every position) and adds the {@code k} best further pulses not
     * seen before as children.
     */
    private void extend(int c, float[] magnitude, float[] sign, int k, int newSlot, int lag, float gamma, int length,
                        int order, long[] zobrist) {
        var parent = slotBase(current, candSlot[c]);
        var child = slotBase(next, newSlot);
        var pos = candPos[c];
        if (length > 0) {
            var m = magnitude[pos];
            for (var i = 0; i < length; i++) {
                slotCorr[child + i] = slotCorr[parent + i] + m;
            }
        }
        System.arraycopy(slotEnergy, parent, slotEnergy, child, length);
        var count = candCount[c];
        var base = CENTRE - pos;
        if (gamma == 0.0f) {
            var endBelow = order + pos < length;
            var startBelow = pos - order < 0;
            var cross = 0.0f;
            for (var j = 0; j < count; j++) {
                cross = symmetric[base + slotPos[parent + j]] * slotSign[parent + j] + cross;
            }
            var start = startBelow ? 0 : pos - order + 1;
            if (length > 0) {
                var s = candSign[c];
                var add = symmetric[CENTRE] + cross * (s + s);
                for (var i = 0; i < length; i++) {
                    slotEnergy[child + i] = add + slotEnergy[child + i];
                }
            }
            var end = endBelow ? order + pos : length;
            for (var i = start; i < end; i++) {
                var s = candSign[c];
                slotEnergy[child + i] = ((s + s) * sign[i]) * symmetric[base + i] + slotEnergy[child + i];
            }
        } else {
            var cross = 0.0f;
            if (length <= pos) {
                var s = candSign[c];
                cross = (s + s) * 0.0f;
            } else {
                var ga = 1.0f;
                for (var a = pos; a < length; a += lag) {
                    var rowBase = CENTRE - a;
                    for (var j = 0; j < count; j++) {
                        var b = slotPos[parent + j];
                        if (length > b) {
                            var s = slotSign[parent + j];
                            var g = ga;
                            do {
                                cross = (g * symmetric[rowBase + b]) * s + cross;
                                g = g * gamma;
                                b += lag;
                            } while (b < length);
                        }
                    }
                    ga = ga * gamma;
                }
                var s = candSign[c];
                cross = cross * (s + s);
                ga = 1.0f;
                for (var a = pos; a < length; a += lag) {
                    var rowBase = CENTRE - a;
                    var g = ga;
                    for (var b = pos; b < length; b += lag) {
                        cross = g * symmetric[rowBase + b] + cross;
                        g = g * gamma;
                    }
                    ga = ga * gamma;
                }
            }
            for (var i = 0; i < length; i++) {
                slotEnergy[child + i] = cross + slotEnergy[child + i];
            }
            Arrays.fill(spread, 0, length, 0.0f);
            if (pos < length) {
                var ga = 1.0f;
                for (var a = pos; a < length; a += lag) {
                    if (length > 0) {
                        var hi = a + order;
                        hi = hi < length ? hi : length;
                        var lo = a - order;
                        lo = lo >= 0 ? lo + 1 : 0;
                        var rowBase = CENTRE - a;
                        var g = ga;
                        for (var b = 0; b < length; b += lag) {
                            var from = lo - b;
                            from = from > 0 ? from : 0;
                            var to = hi - b;
                            for (var i = from; i < to; i++) {
                                spread[i] = g * symmetric[rowBase + i + b] + spread[i];
                            }
                            g = g * gamma;
                        }
                    }
                    ga = ga * gamma;
                }
            }
            for (var i = 0; i < length; i++) {
                var s = candSign[c];
                slotEnergy[child + i] = ((s + s) * sign[i]) * spread[i] + slotEnergy[child + i];
            }
        }
        System.arraycopy(slotPos, parent, slotPos, child, count);
        slotPos[child + count] = pos;
        System.arraycopy(slotSign, parent, slotSign, child, count);
        slotSign[child + count] = candSign[c];
        candSlot[c] = newSlot;
        candCount[c] = count + 1;
        for (var i = 0; i < length; i++) {
            var v = slotCorr[child + i];
            spread[i] = (v * v) / slotEnergy[child + i];
        }
        tournament.topK(spread, 0, length, top, 0, k);
        if (k > 0) {
            var parentHash = candHash[c];
            for (var n = 0; n < k; n++) {
                var p = top[n];
                var h = zobrist[p] + parentHash;
                candHash[c] = h;
                var found = false;
                for (var j = 0; j < seenCount; j++) {
                    if (seen[j] == h) {
                        found = true;
                        break;
                    }
                }
                if (found) {
                    continue;
                }
                candPos[c] = p;
                candSign[c] = sign[p];
                candScore[c] = spread[p];
                var i = children++;
                childScore[i] = candScore[c];
                childCount[i] = candCount[c];
                childPos[i] = candPos[c];
                childSign[i] = candSign[c];
                childHash[i] = candHash[c];
                childSlot[i] = candSlot[c];
                childPad[i] = candPad[c];
                seen[seenCount++] = h;
            }
        }
    }
}
