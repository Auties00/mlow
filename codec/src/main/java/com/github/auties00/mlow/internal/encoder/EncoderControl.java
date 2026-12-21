/* Implements MLow per spec/encoder/opus-layer.md and spec/encoder/rate.md. */
package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.internal.math.Libm;

/**
 * The settings and per-packet values the Opus layer hands the MLow encoder, and the values the encoder writes back:
 * the module's {@code encControl} record (at offset 76268 of the Opus encoder), one field per word at the byte
 * offset its documentation gives. The defaults are those of a new encoder.
 *
 * <p>Instances are not thread-safe.
 */
public final class EncoderControl {
    /** The input channels (+0). */
    public int channels;
    /** The coded channels (+4). */
    public int streamChannels;
    /** The input sample rate (+8). */
    public int apiRate;
    /** The highest internal rate the next packets may use (+12), set from the bandwidth requests. */
    public int maxInternalRate;
    /** The frame duration in ms (+20). */
    public int frameMs;
    /** The target bitrate in bits per second (+24). */
    public int bitrate;
    /** The main stream's share of the bitrate (+32), set by the rate split. */
    public int primaryBitrate;
    /** The in-band redundancy's share of the bitrate (+36), set by the rate split. */
    public int fecBitrate;
    /** The expected packet loss in percent (+40, request 4014). */
    public int loss;
    /** The complexity, 0 to 10 (+44, request 4010). */
    public int complexity;
    /** Whether in-band redundancy is on (+52, request 4012). */
    public boolean inbandFec;
    /** The fixed redundancy bitrate, 0 or 4500 to 30000 (+56, request 4082). */
    public int fecFixedBitrate;
    /** Whether the last packet carries redundancy (+60), set by the frame encoder. */
    public boolean redundancy;
    /** Whether discontinuous transmission is on (+64, request 4016). */
    public boolean dtx;
    /** The bits the packet may take (+72). */
    public int maxBits;
    /** The input high-pass cutoff in Hz, 0 or less for none (+88, request 4052). */
    public int highpassCutoff;
    /** Request 4060 over 100, the subframe importance factor (+92). */
    public float importance;
    /** Request 4062, the speech activity flatness switch (+96). */
    public boolean flatness;
    /** Request 4076: whether active packets keep the internal rate limit of the previous packets (+100). */
    public boolean holdRate;
    /** Request 4064, the voice detector's noise adaptation, 0 to 100 (+104). */
    public int vadNoise;
    /** Request 4066, the voice detector's activity slope, 0 to 100 (+108). */
    public int vadSlope;
    /** Request 4068, the voice detector's low-band high-pass, 0 to 100 (+112). */
    public int vadLowCut;
    /** Request 4072 (+116). */
    public boolean request4072;
    /** Request 4070, which selects the faster bit-rate feedback (+120). */
    public boolean constrained;
    /** The internal rate of the packet, 16000 or 32000 (+124), set by the encoder. */
    public int internalRate;
    /** The internal rate of the previous packet (+128), set by the frame encoder. */
    public int previousInternalRate;
    /** Request 4090 over 100, the activity threshold of the voice detector (+152). */
    public float vadThreshold;
    /** Request 4080, the DTX hangover in ms, 1 to 200 (+156). */
    public int hangover;

    /**
     * Creates the record of a new encoder.
     *
     * @param apiRate the input sample rate
     * @param channels the input channels
     */
    public EncoderControl(int apiRate, int channels) {
        this.apiRate = apiRate;
        this.channels = channels;
        reset();
    }

    /**
     * Returns every field but the rate and the channels to its value in a new encoder.
     */
    public void reset() {
        streamChannels = channels;
        maxInternalRate = apiRate;
        frameMs = 20;
        bitrate = 25000;
        primaryBitrate = 0;
        fecBitrate = 0;
        loss = 0;
        complexity = 9;
        inbandFec = false;
        fecFixedBitrate = 0;
        redundancy = false;
        dtx = false;
        maxBits = 0;
        highpassCutoff = 35;
        importance = 0.2f;
        flatness = false;
        holdRate = false;
        vadNoise = 0;
        vadSlope = 0;
        vadLowCut = 0;
        request4072 = false;
        constrained = false;
        internalRate = 0;
        previousInternalRate = 0;
        vadThreshold = 0.05f;
        hangover = 60;
    }

    /**
     * Copies every field of another record.
     *
     * @param other the record to copy
     */
    public void copyFrom(EncoderControl other) {
        channels = other.channels;
        streamChannels = other.streamChannels;
        apiRate = other.apiRate;
        maxInternalRate = other.maxInternalRate;
        frameMs = other.frameMs;
        bitrate = other.bitrate;
        primaryBitrate = other.primaryBitrate;
        fecBitrate = other.fecBitrate;
        loss = other.loss;
        complexity = other.complexity;
        inbandFec = other.inbandFec;
        fecFixedBitrate = other.fecFixedBitrate;
        redundancy = other.redundancy;
        dtx = other.dtx;
        maxBits = other.maxBits;
        highpassCutoff = other.highpassCutoff;
        importance = other.importance;
        flatness = other.flatness;
        holdRate = other.holdRate;
        vadNoise = other.vadNoise;
        vadSlope = other.vadSlope;
        vadLowCut = other.vadLowCut;
        request4072 = other.request4072;
        constrained = other.constrained;
        internalRate = other.internalRate;
        previousInternalRate = other.previousInternalRate;
        vadThreshold = other.vadThreshold;
        hangover = other.hangover;
    }

    /**
     * Splits the bitrate between the main stream and the in-band redundancy ({@code mlow_rate_control}).
     */
    void splitRate() {
        int fec;
        int primary;
        if (!inbandFec || loss <= 0) {
            primary = bitrate;
            fec = 0;
        } else if (fecFixedBitrate != 0) {
            fec = bitrate >= fecFixedBitrate << 1 ? fecFixedBitrate : 0;
            primary = bitrate - fec;
        } else {
            var x = ((float) loss + -2.0f) / 18.0f;
            x = x < 1.0f ? x : 1.0f;
            x = x > 0.0f ? x : 0.0f;
            var low = Libm.truncate(x * -7500.0f + 12000.0f);
            var rest = bitrate - low;
            var small = rest < 4500;
            var share = Libm.truncate(Libm.roundf((x * 0.25f + 0.25f) * (float) bitrate));
            share = share <= 4500 ? 4500 : share;
            var lowFirst = low > bitrate - share;
            primary = lowFirst ? (small ? bitrate : low) : bitrate - share;
            fec = lowFirst ? (small ? 0 : rest) : share;
            if (primary - fec <= 1000) {
                fec = bitrate / 2;
                primary = bitrate - fec;
            }
        }
        fec = fec >= 30000 ? 30000 : fec;
        fecBitrate = fec > 0 ? fec : 0;
        primary = primary >= 30000 ? 30000 : primary;
        primaryBitrate = primary <= 3000 ? 3000 : primary;
    }
}
