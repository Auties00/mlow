/* Implements MLow per spec/decoder/parameters.md. */
package com.github.auties00.mlow.internal.bitstream;

import com.github.auties00.mlow.internal.tables.Tables;
import com.github.auties00.smalt.exception.MediaException;

/**
 * Decodes MLow's symbols from the range decoder: symbols of a cumulative table of unsigned 16-bit counts, whose total
 * need not be a power of two, and the bounded split of a count into two parts.
 *
 * <p>A cumulative table of {@code n} entries codes {@code n - 1} symbols: symbol {@code k} has the frequency range
 * {@code [c[k] - c[0], c[k + 1] - c[0])} out of {@code c[n - 1] - c[0]}, and the decoder takes the first symbol whose
 * upper bound exceeds the decoded value.
 */
public final class Symbols {
    private Symbols() {
    }

    /**
     * Decodes a symbol of a cumulative table held in the tables.
     *
     * @param ec the range decoder
     * @param table the address of the table's first entry in {@link Tables}
     * @param entries the number of entries, at least 2
     * @return the symbol, {@code 0} to {@code entries - 2}
     * @throws MediaException.Malformed if the symbols of the range have no frequency
     */
    public static int cdf(RangeDecoder ec, int table, int entries) throws MediaException.Malformed {
        var first = Tables.u16(table);
        var total = Tables.u16(table + 2 * (entries - 1)) - first;
        if (total <= 0) {
            // The module divides by the total and traps; no stream it decodes reaches this.
            throw new MediaException.Malformed("MLow symbol of an empty range");
        }
        // The target lies below the last entry, so the search stops at entry entries - 2 at the latest.
        var target = first + ec.decode(total);
        var k = 0;
        int high;
        while (target >= (high = Tables.u16(table + 2 * (k + 1)))) {
            k++;
        }
        ec.decUpdate(Tables.u16(table + 2 * k) - first, high - first, total);
        return k;
    }

    /**
     * Decodes the first part of a count split in two, each part at most {@code max}: the table for the count
     * {@code count} (one of a list of tables indexed by count) restricted to the parts that respect the bound.
     *
     * @param ec the range decoder
     * @param count the count to split, at least 1
     * @param max the most each part may hold
     * @param tables the address in {@link Tables} of the list of table addresses, whose entries are 8 bytes apart
     * @return the first part, or {@code -1} when no split respects the bound
     * @throws MediaException.Malformed if the symbols of the range have no frequency
     */
    public static int bounded(RangeDecoder ec, int count, int max, int tables) throws MediaException.Malformed {
        var high = Math.min(count, max);
        var low = Math.max(count - max, 0);
        if (high < low) {
            return -1;
        }
        if (low == high) {
            return low;
        }
        return cdf(ec, Tables.i32(tables + 8 * (count - 1)) + 2 * low, high - low + 2) + low;
    }
}
