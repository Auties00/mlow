/* Implements MLow per spec/encoder/frame.md. */
package com.github.auties00.mlow.internal.encoder;

/**
 * The subframe encoder of one channel as the frame encoder calls it ({@code mlow_encode_subframes}): the LSF
 * quantization of the frame's filter, the excitation search of {@link SubframeEncoder} on the frame's analysis, and
 * in the 32 kHz layout the high band's indices against the locally decoded low band.
 *
 * <p>Instances are not thread-safe.
 */
final class ExcitationStage implements FrameEncoder.Subframes {
    /**
     * The hash of each pulse position: musl's {@code rand} from its initial seed, two draws per position
     * ({@code (rand() << 31) + rand()}), as a new encoder of a fresh module draws them. The search compares sums of
     * hashes only, so any distinct values give the same result.
     */
    private static final long[] ZOBRIST = zobrist();

    final SubframeState state;
    private final SubframeEncoder encoder = new SubframeEncoder();
    private final SubframeInputs in = new SubframeInputs();

    /**
     * Creates the subframe encoder of a first (or only) coded channel.
     */
    ExcitationStage() {
        state = new SubframeState(ZOBRIST);
    }

    /**
     * Creates the subframe encoder of a second coded channel, which borrows the first's noise-feedback buffer once
     * its state is copied from the first's ({@link SubframeState#borrow()}).
     *
     * @param first the first coded channel's subframe encoder
     */
    ExcitationStage(ExcitationStage first) {
        state = new SubframeState(ZOBRIST, first.state);
    }

    @Override
    public void encode(FrameEncoder f, EncoderControl c, Vad vad, int frame, boolean continues) {
        f.quantizeLsf(c, frame, continues, state.previousLsf);
        in.frameMillis = c.frameMs;
        in.bitrate = c.primaryBitrate;
        in.redundancyBitrate = c.fecBitrate;
        in.complexity = c.complexity;
        in.dtx = c.dtx ? 1 : 0;
        in.importance = c.importance;
        in.flatness = c.flatness ? 1 : 0;
        in.redundancyCurve = c.request4072 ? 1 : 0;
        in.internalRate = c.internalRate;
        in.activity = vad.chunkActivity[frame];
        in.anySpeech = vad.anySpeech ? 1 : 0;
        in.silent = vad.dtx ? 1 : 0;
        in.retryInterpolation = f.complexityBlock[1];
        in.noFeedback = f.complexityBlock[2];
        in.pulseBudget[0] = f.complexityBlock[4];
        in.pulseBudget[1] = f.complexityBlock[5];
        in.order = f.analysisOrder;
        in.packetMillis = f.packetMs;
        in.frameLength = f.frameLength;
        in.subframeLength = f.subframeLength;
        in.subframes = f.subframeCount;
        in.blocks = f.segmentsPerSubframe;
        in.lowBitrate = f.lowBitrate;
        in.signal = f.signal;
        in.signalOffset = f.frameStart;
        in.autocorrelation = f.subframeAutocorrelation;
        in.autocorrelationOffset = frame * 136;
        in.pitch = f.lagValues;
        in.pitchOffset = frame * 8;
        in.lags = f.lags;
        in.lagsOffset = frame * 8;
        in.contour = f.contour[frame];
        in.voicing = f.voicing[frame];
        in.voiced = f.voiced[frame];
        in.previousVoiced = frame != 0 ? f.voiced[frame - 1] : f.lastVoiced;
        in.residualEnergy = f.residualEnergy;
        in.residualEnergyOffset = frame * 4;
        in.rateFactor[0] = f.rate.factor[0];
        in.rateFactor[1] = f.rate.factor[1];
        System.arraycopy(f.quantizedLsf, 0, in.lsf, 0, LsfQuantizer.ORDER);
        System.arraycopy(f.lsfWeights, 0, in.lsfShape, 0, LsfQuantizer.ORDER);
        encoder.encode(state, in, f.record, f.fecRecords[frame]);
        if (encoder.highbandDue) {
            f.encodeHighband(c, frame, continues, in.voiced, encoder.lowBand, 16);
        }
    }

    @Override
    public void reset() {
        state.reset();
    }

    @Override
    public void copyFrom(FrameEncoder.Subframes other) {
        state.copyFrom(((ExcitationStage) other).state);
    }

    private static long[] zobrist() {
        var out = new long[PulseSearch.MAX_LENGTH];
        var seed = 0L;
        for (var i = 0; i < out.length; i++) {
            seed = seed * 6364136223846793005L + 1L;
            var a = (int) (seed >>> 33);
            seed = seed * 6364136223846793005L + 1L;
            var b = (int) (seed >>> 33);
            out[i] = ((long) a << 31) + b;
        }
        return out;
    }
}
