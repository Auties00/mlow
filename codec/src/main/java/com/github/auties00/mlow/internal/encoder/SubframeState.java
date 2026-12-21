/* Implements MLow per spec/encoder/excitation.md. */
package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.internal.decoder.Excitation;

import java.util.Arrays;

/**
 * The state the subframe encoder keeps across frames: the search's layout and prediction indices
 * ({@link #setup}), the excitation history of the long-term predictor, the memory of the noise-feedback filter, the
 * interpolation start of the line spectral frequencies, the energy history of the transient measure, the pulse cost
 * of each bitrate, and the local decoder of the low band that feeds the high band of the 32 kHz layout.
 *
 * <p>{@link #copyFrom(SubframeState)} checkpoints it. Instances are not thread-safe.
 */
public final class SubframeState {
    /** The length of the long-term predictor's history, before the subframe being predicted. */
    public static final int HISTORY = 328;

    /**
     * The search's layout: history span, weighting length and window, kernel, subframe length, low-bitrate flag,
     * the noise-feedback switch ({@code layoutValue}, 1 when off), and the prediction indices ({@code markers}: the
     * long-term index of each budget, then the gain index of each budget, -1 when none) with their subframe count.
     */
    public final SearchSetup setup = new SearchSetup();
    /** The noise-feedback filter's output of the last subframe, 160 samples after 16 of memory. */
    public final float[] error = new float[16 + PulseSearch.MAX_LENGTH];
    /**
     * The state whose noise-feedback buffer this one uses once {@link #borrowed}: the first coded channel's, for the
     * second's; {@code null} for the first channel's.
     */
    private final SubframeState lender;
    /**
     * Whether the noise feedback uses the {@link #lender}'s buffer: the module keeps a pointer to the buffer in the
     * state, so a second channel's state copied from the first's points to the first's buffer until a reset.
     */
    boolean borrowed;
    /** The noise-feedback filter's memory between subframes, 16 samples. */
    public final float[] errorMemory = new float[16];
    /**
     * The hash of each pulse position; a pulse set's hash is the sum of its positions', which the beam search uses
     * only to drop sets it has already seen, so the output does not depend on the values as long as no two sets'
     * sums collide (the module draws them from its C library's generator).
     */
    public final long[] zobrist = new long[PulseSearch.MAX_LENGTH];
    /** The excitation history: {@link #HISTORY} samples, then room for the subframe the predictor builds. */
    public final float[] history = new float[HISTORY + PulseSearch.MAX_LENGTH];
    /** The gain of the last subframe's pulses. */
    public float lastGain;

    /** The interpolation start of the line spectral frequencies: the last subframe's set. */
    public final float[] previousLsf = new float[16];
    /** The pulse energies of the transient measure's last five blocks of 16 samples. */
    public final float[] energyHistory = new float[5];
    /** Whether the last frame was voiced, 0 or 1. */
    public int rateVoiced;
    /** The smoothed residual energy of the pulse budget. */
    public float rateEnergy;
    /** The pulse cost of each bitrate (the redundant copy's first). */
    public final float[] rateBudget = new float[2];
    /** The bitrate each pulse cost was computed for. */
    public final float[] rateBitrate = new float[2];

    /** The local decoder's noise excitation (32 kHz layout). */
    public final Excitation localExcitation = new Excitation();
    /** The local decoder's emphasis FIR and IIR memories (32 kHz layout). */
    public final float[] localEmphasis = new float[2];
    /** The local decoder's synthesis memory, 16 samples (32 kHz layout). */
    public final float[] localSynthesis = new float[16];

    /**
     * Creates the state as the module initializes it.
     *
     * @param zobrist the hash of each pulse position, 160 values (see {@link #zobrist})
     */
    public SubframeState(long[] zobrist) {
        this(zobrist, null);
    }

    /**
     * Creates the state as the module initializes it, able to borrow another state's noise-feedback buffer.
     *
     * @param zobrist the hash of each pulse position, 160 values (see {@link #zobrist})
     * @param lender the state whose buffer it borrows after a copy ({@link #borrowed}), or {@code null}
     */
    public SubframeState(long[] zobrist, SubframeState lender) {
        this.lender = lender;
        System.arraycopy(zobrist, 0, this.zobrist, 0, PulseSearch.MAX_LENGTH);
        reset();
    }

    /**
     * {@return the noise-feedback buffer in use: this state's {@link #error}, or its lender's once borrowed}
     */
    public float[] feedback() {
        return borrowed && lender != null ? lender.error : error;
    }

    /**
     * Makes the noise feedback use the lender's buffer, as a copy of the lender's state in the module does.
     */
    void borrow() {
        borrowed = lender != null;
    }

    /**
     * Resets the state to the module's initial state, keeping the position hashes.
     */
    public void reset() {
        // As the module's initialization: the layout of 160-sample subframes, 32 taps, the low-bitrate layout.
        var s = setup;
        Arrays.fill(s.window, 0.0f);
        s.order = 0;
        s.subframeUnits = 0;
        s.init(160, 1, 32, 0, 1);
        borrowed = false;
        Arrays.fill(error, 0.0f);
        Arrays.fill(errorMemory, 0.0f);
        Arrays.fill(history, 0.0f);
        lastGain = 0.0f;
        Arrays.fill(previousLsf, 0.0f);
        Arrays.fill(energyHistory, 0.0f);
        rateVoiced = 0;
        rateEnergy = 0.0f;
        Arrays.fill(rateBudget, 0.0f);
        Arrays.fill(rateBitrate, 0.0f);
        localExcitation.reset();
        Arrays.fill(localEmphasis, 0.0f);
        Arrays.fill(localSynthesis, 0.0f);
    }

    /**
     * Copies the state of another instance, whether it borrows its lender's noise-feedback buffer included.
     *
     * @param o the instance to copy
     */
    public void copyFrom(SubframeState o) {
        var s = setup;
        var t = o.setup;
        System.arraycopy(t.window, 0, s.window, 0, s.window.length);
        s.span = t.span;
        System.arraycopy(t.markers, 0, s.markers, 0, s.markers.length);
        s.count = t.count;
        s.subframeUnits = t.subframeUnits;
        s.subframeLength = t.subframeLength;
        s.order = t.order;
        s.lowBitrate = t.lowBitrate;
        s.layoutValue = t.layoutValue;
        s.kernel = t.kernel;
        System.arraycopy(o.error, 0, error, 0, error.length);
        borrowed = o.borrowed;
        System.arraycopy(o.errorMemory, 0, errorMemory, 0, errorMemory.length);
        System.arraycopy(o.zobrist, 0, zobrist, 0, zobrist.length);
        System.arraycopy(o.history, 0, history, 0, history.length);
        lastGain = o.lastGain;
        System.arraycopy(o.previousLsf, 0, previousLsf, 0, previousLsf.length);
        System.arraycopy(o.energyHistory, 0, energyHistory, 0, energyHistory.length);
        rateVoiced = o.rateVoiced;
        rateEnergy = o.rateEnergy;
        System.arraycopy(o.rateBudget, 0, rateBudget, 0, 2);
        System.arraycopy(o.rateBitrate, 0, rateBitrate, 0, 2);
        localExcitation.copyFrom(o.localExcitation);
        System.arraycopy(o.localEmphasis, 0, localEmphasis, 0, 2);
        System.arraycopy(o.localSynthesis, 0, localSynthesis, 0, localSynthesis.length);
    }
}
