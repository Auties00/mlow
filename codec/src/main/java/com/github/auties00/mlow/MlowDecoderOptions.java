/* Implements MLow per spec/decoder/frame.md, spec/decoder/postfilter.md and spec/decoder/highband.md (the decoder's
   settings). */
package com.github.auties00.mlow;

import java.util.Objects;

/**
 * Holds the settings of an {@link MlowDecoder}. Instances are immutable and thread-safe; create them with
 * {@link #builder()} or take {@link #defaults()}.
 */
public final class MlowDecoderOptions {
    /** The options of {@link #defaults()}. */
    private static final MlowDecoderOptions DEFAULTS = new Builder().build();

    private final int sampleRate;
    private final int postfilterMode;
    private final int cutoff;

    private MlowDecoderOptions(Builder builder) {
        this.sampleRate = builder.sampleRate;
        this.postfilterMode = builder.postfilterMode;
        this.cutoff = builder.cutoff;
    }

    /**
     * Returns the default options: 16 kHz output, postfilter mode 3 and a cutoff of 24000 Hz.
     *
     * @return the default options
     */
    public static MlowDecoderOptions defaults() {
        return DEFAULTS;
    }

    /**
     * Returns a builder initialized with the default options.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns a builder initialized with these options.
     *
     * @return a new builder
     */
    public Builder toBuilder() {
        var builder = new Builder();
        builder.sampleRate = sampleRate;
        builder.postfilterMode = postfilterMode;
        builder.cutoff = cutoff;
        return builder;
    }

    /**
     * Returns the output sampling rate. Packets are coded at 16 kHz, or at 32 kHz with a high band; other rates are
     * resampled as the module resamples them.
     *
     * @return the rate in hertz: 8000, 16000, 24000 or 48000
     */
    public int sampleRate() {
        return sampleRate;
    }

    /**
     * Returns the LPC postfilter mode, as WhatsApp's {@code decode.mlow_post_filter} setting carries it.
     *
     * <p>Mode 1 and 2 postfilter every packet coded at 16 kHz, mode 4 only those of the low-bitrate layout; modes 0
     * and 3 (the default), and the neural modes 5 to 7, leave packets coded at 16 kHz unfiltered. Packets coded at
     * 32 kHz are postfiltered in modes 0 and 1, which also scale their high band by the filter's response; modes 5
     * and 6, and mode 7 while the measured bitrate of active packets stays low, attenuate the high band of frames
     * coded at a low bitrate in packets longer than 10 ms.
     *
     * @return the mode, from 0 to 7
     */
    public int postfilterMode() {
        return postfilterMode;
    }

    /**
     * Returns the low-pass cutoff of packets coded at 32 kHz, as WhatsApp's {@code decode.mlow_dec_cutoff_hz} setting
     * carries it.
     *
     * <p>At 8000 Hz the high band is dropped; at 12000 Hz it is low-passed; at 16000 Hz it is kept whole; at 24000 Hz
     * (the default) it is kept whole too, and a 48 kHz output is converted from 32 kHz by a different filter than at
     * the other cutoffs, so 16000 and 24000 Hz differ at 48 kHz only. Packets coded at 16 kHz are not affected.
     *
     * @return the cutoff in hertz: 8000, 12000, 16000 or 24000
     */
    public int cutoff() {
        return cutoff;
    }

    @Override
    public boolean equals(Object object) {
        return object instanceof MlowDecoderOptions other && sampleRate == other.sampleRate
                && postfilterMode == other.postfilterMode && cutoff == other.cutoff;
    }

    @Override
    public int hashCode() {
        return Objects.hash(sampleRate, postfilterMode, cutoff);
    }

    @Override
    public String toString() {
        return "MlowDecoderOptions[sampleRate=" + sampleRate + ", postfilterMode=" + postfilterMode + ", cutoff="
                + cutoff + "]";
    }

    /**
     * Builds {@link MlowDecoderOptions}. Instances are not thread-safe.
     */
    public static final class Builder {
        private int sampleRate = 16000;
        private int postfilterMode = 3;
        private int cutoff = 24000;

        private Builder() {
        }

        /**
         * Sets the output sampling rate.
         *
         * @param sampleRate the rate in hertz: 8000, 16000, 24000 or 48000
         * @return this builder
         * @throws IllegalArgumentException if {@code sampleRate} is not one of those
         */
        public Builder sampleRate(int sampleRate) {
            if (sampleRate != 8000 && sampleRate != 16000 && sampleRate != 24000 && sampleRate != 48000) {
                throw new IllegalArgumentException("unsupported MLow output rate: " + sampleRate);
            }
            this.sampleRate = sampleRate;
            return this;
        }

        /**
         * Sets the LPC postfilter mode.
         *
         * @param postfilterMode the mode, from 0 to 7
         * @return this builder
         * @throws IllegalArgumentException if {@code postfilterMode} is outside 0 to 7
         */
        public Builder postfilterMode(int postfilterMode) {
            if (postfilterMode < 0 || postfilterMode > 7) {
                throw new IllegalArgumentException("postfilter mode outside 0 to 7: " + postfilterMode);
            }
            this.postfilterMode = postfilterMode;
            return this;
        }

        /**
         * Sets the low-pass cutoff of packets coded at 32 kHz.
         *
         * @param cutoff the cutoff in hertz: 8000, 12000, 16000 or 24000
         * @return this builder
         * @throws IllegalArgumentException if {@code cutoff} is not one of those
         */
        public Builder cutoff(int cutoff) {
            if (cutoff != 8000 && cutoff != 12000 && cutoff != 16000 && cutoff != 24000) {
                throw new IllegalArgumentException("unsupported MLow cutoff: " + cutoff);
            }
            this.cutoff = cutoff;
            return this;
        }

        /**
         * Builds the options.
         *
         * @return the options
         */
        public MlowDecoderOptions build() {
            return new MlowDecoderOptions(this);
        }
    }
}
