/* Implements MLow per spec/encoder/tournament.md. */
package com.github.auties00.mlow.internal.encoder;

/**
 * The encoder's maximum searches over a float array by a tournament tree, as the module runs them: the index of the
 * largest value, and the indices of the {@code k} largest values in decreasing order. Ties and NaN follow the tree's
 * comparisons, so the result is the module's whatever the input.
 *
 * <p>An instance holds the scratch tree of one search at a time; instances are not thread-safe.
 */
public final class Tournament {
    /** The most values one search takes: the 187 contour models of the pitch search's 20 ms layout. */
    public static final int MAX_VALUES = 187;

    /** The levels of the tree, bottom level first, each after the one below it. */
    private final float[] tree = new float[MAX_VALUES + 8];
    /** The times each pair of the bottom level gave a winner, in a search of the {@code k} largest. */
    private final byte[] taken = new byte[MAX_VALUES / 2 + 4];
    /** The index chosen at each level on the way down, top level first. */
    private final int[] path = new int[16];

    /**
     * Returns the index of the largest of {@code count} values.
     *
     * @param x the values
     * @param offset the index of the first value
     * @param count the number of values, 1 to {@link #MAX_VALUES}
     * @return the index of the winner, relative to {@code offset}
     */
    public int argmax(float[] x, int offset, int count) {
        var half = (count + 1) >> 1;
        var pairs = count - half;
        for (var i = 0; i < pairs; i++) {
            var a = x[offset + i];
            var b = x[offset + half + i];
            tree[i] = a > b ? a : b;
        }
        tree[pairs] = x[offset + pairs];
        var base = 0;
        var size = half;
        var levels = 0;
        if (((count + 1) & 2) == 0) {
            while (true) {
                var next = size >> 1;
                var top = base + size;
                if (size >= 2) {
                    var right = top - next;
                    var left = top - (size & 0x3FFFFFFE);
                    for (var i = 0; i < next; i++) {
                        var a = tree[left + i];
                        var b = tree[right + i];
                        tree[top + i] = a > b ? a : b;
                    }
                }
                levels++;
                var stop = (size & 2) != 0;
                base = top;
                size = next;
                if (stop) {
                    break;
                }
            }
        }
        var winner = 0;
        if (size >= 2) {
            var best = tree[base];
            for (var i = 1; i < size; i++) {
                var v = tree[base + i];
                var greater = best < v;
                best = greater ? v : best;
                winner = greater ? i : winner;
            }
        }
        for (var l = 0; l < levels; l++) {
            base -= size << 1;
            if (tree[base + winner] < tree[base + winner + size]) {
                winner += size;
            }
            size <<= 1;
        }
        var partner = size + winner;
        if (count > partner && x[offset + winner] < x[offset + partner]) {
            winner = partner;
        }
        return winner;
    }

    /**
     * Writes the indices of the {@code k} largest of {@code count} values, largest first.
     *
     * @param x the values
     * @param offset the index of the first value
     * @param count the number of values, 1 to {@link #MAX_VALUES}
     * @param out receives the indices, relative to {@code offset}
     * @param outOffset the index of the first one
     * @param k the number of indices; none is written when it is not positive
     */
    public void topK(float[] x, int offset, int count, int[] out, int outOffset, int k) {
        java.util.Arrays.fill(taken, (byte) 0);
        var half = (count + 1) >> 1;
        var pairs = count - half;
        for (var i = 0; i < pairs; i++) {
            var a = x[offset + i];
            var b = x[offset + half + i];
            tree[i] = a > b ? a : b;
        }
        tree[pairs] = x[offset + pairs];
        var base = 0;
        var size = half;
        var levels = 0;
        if (((count + 1) & 2) == 0) {
            while (true) {
                var next = size >> 1;
                var top = base + size;
                if (size >= 2) {
                    var right = top - next;
                    var left = top - (size & 0x3FFFFFFE);
                    for (var i = 0; i < next; i++) {
                        var a = tree[left + i];
                        var b = tree[right + i];
                        tree[top + i] = a > b ? a : b;
                    }
                }
                levels++;
                var stop = (size & 2) != 0;
                base = top;
                size = next;
                if (stop) {
                    break;
                }
            }
        }
        for (var n = 0; n < k; n++) {
            var node = 0;
            if (size >= 2) {
                var best = tree[base];
                for (var i = 1; i < size; i++) {
                    var v = tree[base + i];
                    var greater = best < v;
                    best = greater ? v : best;
                    node = greater ? i : node;
                }
            }
            for (var l = 0; l < levels; l++) {
                path[l] = node;
                base -= size << 1;
                if (tree[base + node] < tree[base + node + size]) {
                    node += size;
                }
                size <<= 1;
            }
            var chosen = node + size;
            var rest = -Float.MAX_VALUE;
            if (count > chosen) {
                var times = taken[node];
                taken[node] = (byte) (times + 1);
                var a = x[offset + chosen];
                var b = x[offset + node];
                if (times == 0) {
                    var right = a > b;
                    chosen = right ? chosen : node;
                    rest = right ? b : a;
                } else if (!(a <= b)) {
                    chosen = node;
                }
            } else {
                chosen = node;
            }
            out[outOffset + n] = chosen;
            if (n == k - 1) {
                return;
            }
            tree[base + node] = rest;
            for (var l = levels; l > 0; l--) {
                var up = path[l - 1];
                var below = size & -2;
                var a = tree[base + up];
                size >>= 1;
                var b = tree[base + up + size];
                tree[base + up + below] = a > b ? a : b;
                base += below;
            }
        }
    }
}
