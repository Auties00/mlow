/* Implements MLow per spec/encoder/settings.md (the encoder's settings). */
package com.github.auties00.mlow;

import java.util.Objects;
import java.util.OptionalInt;

/**
 * Holds the settings of an {@link MlowEncoder}. Instances are immutable and thread-safe; create them with
 * {@link #builder()} or take {@link #defaults()}.
 */
public final class MlowEncoderOptions {
    /** The highest explicit bitrate: every frame up to it is coded as MLow. */
    static final int MAX_BITRATE = 51000;

    /** The options of {@link #defaults()}. */
    private static final MlowEncoderOptions DEFAULTS = new Builder().build();

    private final int sampleRate;
    private final int channels;
    private final int frameDurationMillis;
    private final int bitrate;
    private final int complexity;
    private final boolean inbandFec;
    private final int packetLossPercent;
    private final int fecBitrate;
    private final boolean dtx;
    private final int dtxHangoverMillis;
    private final int vadThreshold;
    private final int vadNonBinary;
    private final int vadHighpassSharpness;
    private final boolean speechActivityFlatness;
    private final int subframeImportance;

    private MlowEncoderOptions(Builder builder) {
        this.sampleRate = builder.sampleRate;
        this.channels = builder.channels;
        this.frameDurationMillis = builder.frameDurationMillis;
        this.bitrate = builder.bitrate;
        this.complexity = builder.complexity;
        this.inbandFec = builder.inbandFec;
        this.packetLossPercent = builder.packetLossPercent;
        this.fecBitrate = builder.fecBitrate;
        this.dtx = builder.dtx;
        this.dtxHangoverMillis = builder.dtxHangoverMillis;
        this.vadThreshold = builder.vadThreshold;
        this.vadNonBinary = builder.vadNonBinary;
        this.vadHighpassSharpness = builder.vadHighpassSharpness;
        this.speechActivityFlatness = builder.speechActivityFlatness;
        this.subframeImportance = builder.subframeImportance;
    }

    /**
     * Returns the default options: 16 kHz mono input, complexity 1, as WhatsApp's call codec sets it, 60 ms frames and
     * the automatic bitrate, and the codec's own defaults for the other settings.
     *
     * @return the default options
     */
    public static MlowEncoderOptions defaults() {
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
        builder.frameDurationMillis = frameDurationMillis;
        builder.bitrate = bitrate;
        builder.complexity = complexity;
        builder.inbandFec = inbandFec;
        builder.packetLossPercent = packetLossPercent;
        builder.fecBitrate = fecBitrate;
        builder.dtx = dtx;
        builder.dtxHangoverMillis = dtxHangoverMillis;
        builder.vadThreshold = vadThreshold;
        builder.vadNonBinary = vadNonBinary;
        builder.vadHighpassSharpness = vadHighpassSharpness;
        builder.speechActivityFlatness = speechActivityFlatness;
        builder.subframeImportance = subframeImportance;
        return builder;
    }

    /**
     * Returns the rate of the input. Input at 8 or 12 kHz is resampled to 16 kHz and coded in the 16 kHz layout, as
     * is 16 kHz input; input at 24 or 48 kHz is resampled to 32 kHz and coded in the 32 kHz layout, which adds a high
     * band above 8 kHz. The encoder cannot change it while it runs.
     *
     * @return the rate in hertz: 8000, 12000, 16000 (the default), 24000 or 48000
     */
    public int sampleRate() {
        return sampleRate;
    }

    /**
     * Returns the channels of the input, as WhatsApp's call codec takes the call's channel count. Two channels are
     * coded as two MLow channels, each at half the bitrate, while the bitrate exceeds 17999 bits per second: below
     * 14001, and from 14001 to 17999 after one packet faded toward their mix, the encoder codes the mix
     * {@code (l + r + 1) / 2} as one channel, and it keeps one channel up to 22000, returning to two above, from a
     * packet faded from the mix. Packets of two coded channels have no DTX: every frame is coded. The encoder cannot
     * change it while it runs.
     *
     * @return 1 (the default) or 2; stereo samples are interleaved, left first, in the array methods
     */
    public int channels() {
        return channels;
    }

    /**
     * Returns the duration of each frame, which is the duration of each packet. The encoder cannot change it while
     * it runs.
     *
     * @return the duration in milliseconds: 10, 20, 60 (the default) or 120
     */
    public int frameDurationMillis() {
        return frameDurationMillis;
    }

    /**
     * Returns the target bitrate (request 4002), which WhatsApp sends as {@code encode.bitrate} when its automatic
     * bitrate is off.
     *
     * <p>The automatic bitrate is {@code c r + 60000 / d} bits per second for {@code c} channels at {@code r} hertz in
     * frames of {@code d} milliseconds: for mono input at 16 kHz 17000 at 60 ms, from 16500 at 120 ms to 22000 at
     * 10 ms; at 48 kHz from 48500 to 54000. Stereo input at 48 kHz takes an explicit bitrate: its automatic bitrate,
     * above 96000, would leave MLow. An explicit bitrate below 500 is coded as 500.
     *
     * @return the bitrate in bits per second, from 1 to 51000, or empty for the automatic bitrate (the default)
     */
    public OptionalInt bitrate() {
        return bitrate == 0 ? OptionalInt.empty() : OptionalInt.of(bitrate);
    }

    /**
     * Returns the complexity (request 4010, WhatsApp's {@code encode.complexity}), which trades the encoder's search
     * effort for quality at the same bitrate; from 7 up, an analysis of the input also informs the voice activity
     * decision.
     *
     * @return the complexity, from 0 to 10; 1 by default, as WhatsApp's call codec sets it (the codec's own default is
     * 9)
     */
    public int complexity() {
        return complexity;
    }

    /**
     * Returns whether active packets carry in-band forward error correction (request 4012, WhatsApp's
     * {@code encode.fec}): a coarser copy of the previous packet's frames, from which a decoder rebuilds that packet
     * when it is lost. The copy's share of the bitrate is {@link #fecBitrate()} or follows
     * {@link #packetLossPercent()}.
     *
     * @return {@code true} if in-band FEC is on; {@code false} by default
     */
    public boolean inbandFec() {
        return inbandFec;
    }

    /**
     * Returns the packet loss the encoder expects (request 4014), which sets the share of the bitrate the in-band FEC
     * copy takes when {@link #fecBitrate()} is 0. The copy is coded only with a loss above 0, so in-band FEC needs
     * one. WhatsApp's call codec updates it while the call runs from its own loss estimate, not from a server
     * setting.
     *
     * @return the loss in percent, from 0 to 100; 0 by default
     */
    public int packetLossPercent() {
        return packetLossPercent;
    }

    /**
     * Returns the fixed bitrate of the in-band FEC copy (request 4082, WhatsApp's
     * {@code rc.mlow_inband_fec_fixed_bitrate}), which replaces the loss-dependent share: while in-band FEC is on and
     * the expected loss is above 0, the copy takes it out of the target bitrate when the target is at least twice as
     * high, and is not coded otherwise.
     *
     * @return the bitrate in bits per second, from 4500 to 30000, or 0 (the default) for the loss-dependent share
     */
    public int fecBitrate() {
        return fecBitrate;
    }

    /**
     * Returns whether discontinuous transmission is on (request 4016, WhatsApp's {@code rc.dtx}): frames without
     * speech then yield packets of one byte, with a coded comfort-noise update about every 400 ms.
     *
     * @return {@code true} if DTX is on; {@code false} by default
     */
    public boolean dtx() {
        return dtx;
    }

    /**
     * Returns how long frames stay coded as speech after the last active part (request 4080, WhatsApp's
     * {@code encode.mlow_dtx_hangover_ms}).
     *
     * @return the hangover in milliseconds, from 1 to 200; 60 by default
     */
    public int dtxHangoverMillis() {
        return dtxHangoverMillis;
    }

    /**
     * Returns the activity level above which a 20 ms part of a frame is active speech (request 4090, WhatsApp's
     * {@code rc.opus_vad_threshold}).
     *
     * @return the threshold in percent, from 0 to 100; 5 by default
     */
    public int vadThreshold() {
        return vadThreshold;
    }

    /**
     * Returns how gradually the activity level follows the signal-to-noise ratio (request 4066, WhatsApp's
     * {@code encode.mlow_vad_non_binary}); 0 gives the steepest, most binary decision.
     *
     * @return the setting, from 0 to 100; 0 by default
     */
    public int vadNonBinary() {
        return vadNonBinary;
    }

    /**
     * Returns the sharpness of the high-pass on the lowest band of the voice activity detector (request 4068,
     * WhatsApp's {@code encode.mlow_vad_hp_sharpness}).
     *
     * @return the setting, from 0 to 100; 0 by default
     */
    public int vadHighpassSharpness() {
        return vadHighpassSharpness;
    }

    /**
     * Returns whether the encoder's rate allocation uses the flat speech activity measure (request 4062, WhatsApp's
     * {@code rc.mlow_use_sp_act_flat}).
     *
     * @return {@code true} if the flat measure is used; {@code false} by default
     */
    public boolean speechActivityFlatness() {
        return speechActivityFlatness;
    }

    /**
     * Returns the subframe importance factor of the encoder's rate allocation (request 4060, WhatsApp's
     * {@code rc.mlow_sf_imp_factor}), in hundredths.
     *
     * @return the factor in hundredths, from 0 to 300; 20 by default
     */
    public int subframeImportance() {
        return subframeImportance;
    }

    @Override
    public boolean equals(Object object) {
        return object instanceof MlowEncoderOptions o && sampleRate == o.sampleRate && channels == o.channels
                && frameDurationMillis == o.frameDurationMillis
                && bitrate == o.bitrate && complexity == o.complexity && inbandFec == o.inbandFec
                && packetLossPercent == o.packetLossPercent && fecBitrate == o.fecBitrate && dtx == o.dtx
                && dtxHangoverMillis == o.dtxHangoverMillis && vadThreshold == o.vadThreshold
                && vadNonBinary == o.vadNonBinary && vadHighpassSharpness == o.vadHighpassSharpness
                && speechActivityFlatness == o.speechActivityFlatness && subframeImportance == o.subframeImportance;
    }

    @Override
    public int hashCode() {
        return Objects.hash(sampleRate, channels, frameDurationMillis, bitrate, complexity, inbandFec,
                packetLossPercent, fecBitrate, dtx, dtxHangoverMillis, vadThreshold, vadNonBinary, vadHighpassSharpness,
                speechActivityFlatness, subframeImportance);
    }

    @Override
    public String toString() {
        return "MlowEncoderOptions[sampleRate=" + sampleRate + ", channels=" + channels + ", frameDurationMillis="
                + frameDurationMillis + ", bitrate=" + (bitrate == 0 ? "automatic" : Integer.toString(bitrate))
                + ", complexity=" + complexity
                + ", inbandFec=" + inbandFec + ", packetLossPercent=" + packetLossPercent + ", fecBitrate="
                + fecBitrate + ", dtx=" + dtx + ", dtxHangoverMillis=" + dtxHangoverMillis + ", vadThreshold="
                + vadThreshold + ", vadNonBinary=" + vadNonBinary + ", vadHighpassSharpness=" + vadHighpassSharpness
                + ", speechActivityFlatness=" + speechActivityFlatness + ", subframeImportance=" + subframeImportance
                + "]";
    }

    /**
     * Builds {@link MlowEncoderOptions}. Each setter checks its argument. Instances are not thread-safe.
     */
    public static final class Builder {
        private int sampleRate = 16000;
        private int channels = 1;
        private int frameDurationMillis = 60;
        private int bitrate;
        private int complexity = 1;
        private boolean inbandFec;
        private int packetLossPercent;
        private int fecBitrate;
        private boolean dtx;
        private int dtxHangoverMillis = 60;
        private int vadThreshold = 5;
        private int vadNonBinary;
        private int vadHighpassSharpness;
        private boolean speechActivityFlatness;
        private int subframeImportance = 20;

        private Builder() {
        }

        /**
         * Sets the rate of the input; see {@link MlowEncoderOptions#sampleRate()}.
         *
         * @param sampleRate the rate in hertz: 8000, 12000, 16000, 24000 or 48000
         * @return this builder
         * @throws IllegalArgumentException if {@code sampleRate} is not one of those
         */
        public Builder sampleRate(int sampleRate) {
            if (sampleRate != 8000 && sampleRate != 12000 && sampleRate != 16000 && sampleRate != 24000
                    && sampleRate != 48000) {
                throw new IllegalArgumentException("sample rate " + sampleRate + " Hz is not 8000, 12000, 16000,"
                        + " 24000 or 48000");
            }
            this.sampleRate = sampleRate;
            return this;
        }

        /**
         * Sets the channels of the input; see {@link MlowEncoderOptions#channels()}.
         *
         * @param channels 1 or 2
         * @return this builder
         * @throws IllegalArgumentException if {@code channels} is neither 1 nor 2
         */
        public Builder channels(int channels) {
            if (channels != 1 && channels != 2) {
                throw new IllegalArgumentException("input channels " + channels + " is neither 1 nor 2");
            }
            this.channels = channels;
            return this;
        }

        /**
         * Sets the duration of each frame; see {@link MlowEncoderOptions#frameDurationMillis()}.
         *
         * @param millis the duration in milliseconds: 10, 20, 60 or 120
         * @return this builder
         * @throws IllegalArgumentException if {@code millis} is not one of those
         */
        public Builder frameDurationMillis(int millis) {
            if (millis != 10 && millis != 20 && millis != 60 && millis != 120) {
                throw new IllegalArgumentException("frame duration " + millis + " ms is not 10, 20, 60 or 120");
            }
            this.frameDurationMillis = millis;
            return this;
        }

        /**
         * Sets an explicit target bitrate; see {@link MlowEncoderOptions#bitrate()}.
         *
         * @param bitsPerSecond the bitrate in bits per second, from 1 to 51000
         * @return this builder
         * @throws IllegalArgumentException if {@code bitsPerSecond} is outside 1 to 51000
         */
        public Builder bitrate(int bitsPerSecond) {
            this.bitrate = checkBitrate(bitsPerSecond);
            return this;
        }

        /**
         * Selects the automatic bitrate; see {@link MlowEncoderOptions#bitrate()}.
         *
         * @return this builder
         */
        public Builder automaticBitrate() {
            this.bitrate = 0;
            return this;
        }

        /**
         * Sets the complexity; see {@link MlowEncoderOptions#complexity()}.
         *
         * @param complexity the complexity, from 0 to 10
         * @return this builder
         * @throws IllegalArgumentException if {@code complexity} is outside 0 to 10
         */
        public Builder complexity(int complexity) {
            this.complexity = checkRange("complexity", complexity, 0, 10);
            return this;
        }

        /**
         * Sets whether active packets carry in-band forward error correction; see
         * {@link MlowEncoderOptions#inbandFec()}.
         *
         * @param inbandFec {@code true} to turn it on
         * @return this builder
         */
        public Builder inbandFec(boolean inbandFec) {
            this.inbandFec = inbandFec;
            return this;
        }

        /**
         * Sets the expected packet loss; see {@link MlowEncoderOptions#packetLossPercent()}.
         *
         * @param percent the loss in percent, from 0 to 100
         * @return this builder
         * @throws IllegalArgumentException if {@code percent} is outside 0 to 100
         */
        public Builder packetLossPercent(int percent) {
            this.packetLossPercent = checkRange("packet loss", percent, 0, 100);
            return this;
        }

        /**
         * Sets the fixed bitrate of the in-band FEC copy; see {@link MlowEncoderOptions#fecBitrate()}.
         *
         * @param bitsPerSecond the bitrate in bits per second, from 4500 to 30000, or 0 for the loss-dependent share
         * @return this builder
         * @throws IllegalArgumentException if {@code bitsPerSecond} is neither 0 nor in 4500 to 30000
         */
        public Builder fecBitrate(int bitsPerSecond) {
            this.fecBitrate = checkFecBitrate(bitsPerSecond);
            return this;
        }

        /**
         * Sets whether discontinuous transmission is on; see {@link MlowEncoderOptions#dtx()}.
         *
         * @param dtx {@code true} to turn it on
         * @return this builder
         */
        public Builder dtx(boolean dtx) {
            this.dtx = dtx;
            return this;
        }

        /**
         * Sets the hangover after the last active part; see {@link MlowEncoderOptions#dtxHangoverMillis()}.
         *
         * @param millis the hangover in milliseconds, from 1 to 200
         * @return this builder
         * @throws IllegalArgumentException if {@code millis} is outside 1 to 200
         */
        public Builder dtxHangoverMillis(int millis) {
            this.dtxHangoverMillis = checkRange("DTX hangover", millis, 1, 200);
            return this;
        }

        /**
         * Sets the activity threshold; see {@link MlowEncoderOptions#vadThreshold()}.
         *
         * @param percent the threshold in percent, from 0 to 100
         * @return this builder
         * @throws IllegalArgumentException if {@code percent} is outside 0 to 100
         */
        public Builder vadThreshold(int percent) {
            this.vadThreshold = checkRange("VAD threshold", percent, 0, 100);
            return this;
        }

        /**
         * Sets how gradually the activity level follows the signal-to-noise ratio; see
         * {@link MlowEncoderOptions#vadNonBinary()}.
         *
         * @param value the setting, from 0 to 100
         * @return this builder
         * @throws IllegalArgumentException if {@code value} is outside 0 to 100
         */
        public Builder vadNonBinary(int value) {
            this.vadNonBinary = checkRange("VAD non-binariness", value, 0, 100);
            return this;
        }

        /**
         * Sets the sharpness of the activity detector's low-band high-pass; see
         * {@link MlowEncoderOptions#vadHighpassSharpness()}.
         *
         * @param value the setting, from 0 to 100
         * @return this builder
         * @throws IllegalArgumentException if {@code value} is outside 0 to 100
         */
        public Builder vadHighpassSharpness(int value) {
            this.vadHighpassSharpness = checkRange("VAD high-pass sharpness", value, 0, 100);
            return this;
        }

        /**
         * Sets whether the rate allocation uses the flat speech activity measure; see
         * {@link MlowEncoderOptions#speechActivityFlatness()}.
         *
         * @param flat {@code true} to use the flat measure
         * @return this builder
         */
        public Builder speechActivityFlatness(boolean flat) {
            this.speechActivityFlatness = flat;
            return this;
        }

        /**
         * Sets the subframe importance factor; see {@link MlowEncoderOptions#subframeImportance()}.
         *
         * @param hundredths the factor in hundredths, from 0 to 300
         * @return this builder
         * @throws IllegalArgumentException if {@code hundredths} is outside 0 to 300
         */
        public Builder subframeImportance(int hundredths) {
            this.subframeImportance = checkRange("subframe importance", hundredths, 0, 300);
            return this;
        }

        /**
         * Builds the options.
         *
         * @return the options
         * @throws IllegalArgumentException if the automatic bitrate is selected for stereo input at 48 kHz
         */
        public MlowEncoderOptions build() {
            if (bitrate == 0 && automaticBitrateLeavesMlow(sampleRate, channels)) {
                throw new IllegalArgumentException("stereo input at 48 kHz takes an explicit bitrate");
            }
            return new MlowEncoderOptions(this);
        }
    }

    /** Tells whether the automatic bitrate of an input exceeds what keeps every frame MLow: stereo at 48 kHz. */
    static boolean automaticBitrateLeavesMlow(int sampleRate, int channels) {
        return channels == 2 && sampleRate == 48000;
    }

    static int checkBitrate(long bitsPerSecond) {
        if (bitsPerSecond < 1 || bitsPerSecond > MAX_BITRATE) {
            throw new IllegalArgumentException("bitrate " + bitsPerSecond + " is not in [1, 51000]");
        }
        return (int) bitsPerSecond;
    }

    static int checkFecBitrate(int bitsPerSecond) {
        if (bitsPerSecond != 0 && (bitsPerSecond < 4500 || bitsPerSecond > 30000)) {
            throw new IllegalArgumentException("FEC bitrate " + bitsPerSecond + " is neither 0 nor in [4500, 30000]");
        }
        return bitsPerSecond;
    }

    static int checkRange(String name, int value, int min, int max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + " " + value + " is not in [" + min + ", " + max + "]");
        }
        return value;
    }
}
