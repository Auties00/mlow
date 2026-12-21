/* Implements MLow per spec/encoder/lpc.md. */
package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.internal.math.Musl;

import java.util.Arrays;

/**
 * The set-up fields of the excitation search's state that the module refreshes before each frame's subframes: the
 * sine window of the weighting filter's order, the analysis filter it selects, and the layout values the search
 * reads. The window and the filter are recomputed only when the order changes, and the four markers are reset only
 * when the subframes-per-frame value changes.
 *
 * <p>Instances are not thread-safe.
 */
public final class SearchSetup {
    /** The largest weighting order. */
    public static final int MAX_ORDER = 32;

    /** The sine window, {@code sin((i + order + 1) pi / 65)} for {@code i < order} (the module's record +776). */
    public final float[] window = new float[MAX_ORDER];
    /** The subframe length plus 328 (+4144). */
    public int span;
    /** Four markers, reset to -1 (+4148). */
    public final int[] markers = new int[4];
    /** A counter, reset to 0 with the markers (+4164). */
    public int count;
    /** The number of subframes per 16 frame units (+4168). */
    public int subframeUnits;
    /** The subframe length (+4172). */
    public int subframeLength;
    /** The weighting order (+4176). */
    public int order;
    /** The low-bitrate flag (+4180). */
    public int lowBitrate;
    /** The value of the layout's third word (+4184). */
    public int layoutValue;
    /** The analysis filter, a function-table element of {@link AnalysisFilters} (+4196). */
    public int kernel;

    /**
     * Creates a cleared set-up, as a new encoder holds it.
     */
    public SearchSetup() {
    }

    /**
     * Clears the set-up, as a new encoder holds it: every field and window entry zero.
     */
    public void reset() {
        Arrays.fill(window, 0.0f);
        span = 0;
        Arrays.fill(markers, 0);
        count = 0;
        subframeUnits = 0;
        subframeLength = 0;
        order = 0;
        lowBitrate = 0;
        layoutValue = 0;
        kernel = 0;
    }

    /**
     * Copies another set-up into this one.
     *
     * @param o the set-up to copy
     */
    public void copyFrom(SearchSetup o) {
        System.arraycopy(o.window, 0, window, 0, MAX_ORDER);
        span = o.span;
        System.arraycopy(o.markers, 0, markers, 0, 4);
        count = o.count;
        subframeUnits = o.subframeUnits;
        subframeLength = o.subframeLength;
        order = o.order;
        lowBitrate = o.lowBitrate;
        layoutValue = o.layoutValue;
        kernel = o.kernel;
    }

    /**
     * Refreshes the set-up.
     *
     * @param subframeLength the subframe length
     * @param subframeUnits the frame duration in ms times 16 divided by the subframe length
     * @param order the weighting order, at most {@link #MAX_ORDER}
     * @param layoutValue the layout's third word
     * @param lowBitrate the low-bitrate flag
     */
    public void init(int subframeLength, int subframeUnits, int order, int layoutValue, int lowBitrate) {
        span = subframeLength + 328;
        if (order != this.order) {
            for (var i = 0; i < order; i++) {
                window[i] = Musl.sinf(((float) (i + order + 1) * 0x1.921fb6p+1f) * 0x1.f81f82p-7f);
            }
            kernel = order == 10 ? AnalysisFilters.KERNEL_FIR10 : AnalysisFilters.KERNEL_FIR;
        }
        if (subframeUnits != this.subframeUnits) {
            count = 0;
            markers[0] = -1;
            markers[1] = -1;
            markers[2] = -1;
            markers[3] = -1;
        }
        this.layoutValue = layoutValue;
        this.order = order;
        this.subframeLength = subframeLength;
        this.lowBitrate = lowBitrate;
        this.subframeUnits = subframeUnits;
    }
}
