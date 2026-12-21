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
    private final int channels;
    private final int postfilterMode;
    private final int cutoff;
    private final int neuralBitrate;
    private final int neuralMargin;

    private MlowDecoderOptions(Builder builder) {
        this.sampleRate = builder.sampleRate;
        this.channels = builder.channels;
        this.postfilterMode = builder.postfilterMode;
        this.cutoff = builder.cutoff;
        this.neuralBitrate = builder.neuralBitrate;
        this.neuralMargin = builder.neuralMargin;
    }

    /**
     * Returns the default options: 16 kHz mono output, postfilter mode 3, a cutoff of 24000 Hz, and mode 7's bitrate of
     * 15000 and margin of 2000 bits per second.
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
        builder.channels = channels;
        builder.postfilterMode = postfilterMode;
        builder.cutoff = cutoff;
        builder.neuralBitrate = neuralBitrate;
        builder.neuralMargin = neuralMargin;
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
     * Returns the output channels. A packet of two coded channels is decoded channel by channel, and the output takes
     * each channel to its side or, mono, their average: {@code (a + b + 1) / 2} of the two channels' 16-bit samples,
     * the quotient truncated toward zero. A packet of one coded channel, its concealment, and a mono CELT packet give
     * the same samples on both sides of a stereo output, and a stereo CELT packet is mixed down for a mono output.
     * Stereo samples are interleaved, left first, in the array methods.
     *
     * @return 1 (the default) or 2
     */
    public int channels() {
        return channels;
    }

    /**
     * Returns the LPC postfilter mode, as WhatsApp's {@code decode.mlow_post_filter} setting carries it.
     *
     * <p>Mode 1 and 2 postfilter every packet coded at 16 kHz, mode 4 only those of the low-bitrate layout; modes 0
     * and 3 (the default), and the neural modes 5 to 7, leave packets coded at 16 kHz unfiltered. Packets coded at
     * 32 kHz are postfiltered in modes 0 and 1, which also scale their high band by the filter's response; modes 5
     * and 6, and mode 7 while the measured bitrate of active packets stays low ({@link #neuralBitrate()} and
     * {@link #neuralMargin()}), attenuate the high band of frames coded at a low bitrate in packets longer than
     * 10 ms.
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

    /**
     * Returns the bitrate below which postfilter mode 7 turns its attenuation on, as WhatsApp's
     * {@code mlow_dnn_pf_activating_bitrate} setting carries it (the reference codec's request 4096).
     *
     * <p>The decoder measures the bitrate of the active packets it decodes, from 4000 to 30000 bits per second, and
     * smooths it. In mode 7 the attenuation turns on once the measure falls below this bitrate, and off once it
     * rises above this bitrate plus {@link #neuralMargin()}, that sum taken in 32-bit two's complement arithmetic.
     * As WhatsApp's codec does, the decoder tests these conditions twice for every MLow frame it decodes and every
     * piece of an MLow concealment (a lost span is concealed in pieces of at most 20 ms, 5 ms concealed as 10 for
     * mono output), once for a concealed piece of silence (2.5 or 7.5 ms, and 5 ms for stereo output), and never for
     * CELT packets or the spans concealed after them. The second test changes nothing unless the sum wraps to a
     * negative value: then each test reverses the state, so the attenuation keeps its state except at a concealed
     * piece of silence, which reverses it. With two coded channels each channel has its own measure and state; the
     * first test reads the first channel's and copies a change to the second, and the second test is each
     * channel's own. Other modes ignore it.
     *
     * @return the bitrate in bits per second, 0 or more; 15000 by default
     */
    public int neuralBitrate() {
        return neuralBitrate;
    }

    /**
     * Returns the margin above {@link #neuralBitrate()} at which postfilter mode 7 turns its attenuation off, as
     * WhatsApp's {@code mlow_dnn_pf_margin} setting carries it (the reference codec's request 4098). Other modes
     * ignore it.
     *
     * @return the margin in bits per second, 0 or more; 2000 by default
     */
    public int neuralMargin() {
        return neuralMargin;
    }

    @Override
    public boolean equals(Object object) {
        return object instanceof MlowDecoderOptions other && sampleRate == other.sampleRate
                && channels == other.channels && postfilterMode == other.postfilterMode && cutoff == other.cutoff
                && neuralBitrate == other.neuralBitrate && neuralMargin == other.neuralMargin;
    }

    @Override
    public int hashCode() {
        return Objects.hash(sampleRate, channels, postfilterMode, cutoff, neuralBitrate, neuralMargin);
    }

    @Override
    public String toString() {
        return "MlowDecoderOptions[sampleRate=" + sampleRate + ", channels=" + channels + ", postfilterMode="
                + postfilterMode + ", cutoff=" + cutoff + ", neuralBitrate=" + neuralBitrate + ", neuralMargin="
                + neuralMargin + "]";
    }

    /**
     * Builds {@link MlowDecoderOptions}. Instances are not thread-safe.
     */
    public static final class Builder {
        private int sampleRate = 16000;
        private int channels = 1;
        private int postfilterMode = 3;
        private int cutoff = 24000;
        private int neuralBitrate = 15000;
        private int neuralMargin = 2000;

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
         * Sets the output channels; see {@link MlowDecoderOptions#channels()}.
         *
         * @param channels 1 or 2
         * @return this builder
         * @throws IllegalArgumentException if {@code channels} is neither 1 nor 2
         */
        public Builder channels(int channels) {
            if (channels != 1 && channels != 2) {
                throw new IllegalArgumentException("output channels " + channels + " is neither 1 nor 2");
            }
            this.channels = channels;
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
         * Sets the bitrate below which postfilter mode 7 turns its attenuation on.
         *
         * @param neuralBitrate the bitrate in bits per second, 0 or more
         * @return this builder
         * @throws IllegalArgumentException if {@code neuralBitrate} is negative
         * @see MlowDecoderOptions#neuralBitrate()
         */
        public Builder neuralBitrate(int neuralBitrate) {
            if (neuralBitrate < 0) {
                throw new IllegalArgumentException("negative mode 7 bitrate: " + neuralBitrate);
            }
            this.neuralBitrate = neuralBitrate;
            return this;
        }

        /**
         * Sets the margin above the bitrate at which postfilter mode 7 turns its attenuation off.
         *
         * @param neuralMargin the margin in bits per second, 0 or more
         * @return this builder
         * @throws IllegalArgumentException if {@code neuralMargin} is negative
         * @see MlowDecoderOptions#neuralMargin()
         */
        public Builder neuralMargin(int neuralMargin) {
            if (neuralMargin < 0) {
                throw new IllegalArgumentException("negative mode 7 margin: " + neuralMargin);
            }
            this.neuralMargin = neuralMargin;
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
