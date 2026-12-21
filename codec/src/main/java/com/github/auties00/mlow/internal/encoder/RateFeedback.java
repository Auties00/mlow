/* Implements MLow per spec/encoder/rate.md. */
package com.github.auties00.mlow.internal.encoder;

/**
 * The encoder's bit-rate feedback: after each frame, compares the bits the frame took with the target rate and
 * updates a smoothed relative deviation and a rate factor that the next frames' quantizers apply, for the main stream
 * and for the in-band redundancy.
 *
 * <p>Entry 0 of each array belongs to the redundancy, entry 1 to the main stream. Instances are not thread-safe.
 */
public final class RateFeedback {
    /** The smoothed relative deviation of the bits from the target (offsets 16 and 20 of the module's state). */
    public final float[] deviation = new float[2];
    /** The rate factor derived from the deviation, at least zero (offsets 32 and 36). */
    public final float[] factor = {1.0f, 1.0f};

    /**
     * Puts the state in the state the module's encoder initialization leaves: no deviation, factors 1.
     */
    public void reset() {
        deviation[0] = 0.0f;
        deviation[1] = 0.0f;
        factor[0] = 1.0f;
        factor[1] = 1.0f;
    }

    /**
     * Copies the state of another instance.
     *
     * @param other the instance to copy
     */
    public void copyFrom(RateFeedback other) {
        deviation[0] = other.deviation[0];
        deviation[1] = other.deviation[1];
        factor[0] = other.factor[0];
        factor[1] = other.factor[1];
    }

    /**
     * Updates the state after a frame.
     *
     * @param bitrate the main stream's target rate in bits per second (encoder control offset 32)
     * @param redundancyBitrate the redundancy's target rate, or 0 without redundancy (encoder control offset 36)
     * @param linear the setting of request 4070 (encoder control offset 120), which selects the linear update with
     *     the wider clamp over the leaky average
     * @param frameMs the frame duration in ms: 10 or 20
     * @param frames the number of frames in the packet
     * @param bits the bits used: the redundancy's share per frame, then the frame's
     * @param active whether the frame is active speech; inactive frames only decay the deviation
     */
    public void update(int bitrate, int redundancyBitrate, boolean linear, int frameMs, int frames, float[] bits,
                       boolean active) {
        var count = (float) frames;
        var perFrame = 8.0f / count;
        float split;
        int start;
        if (redundancyBitrate == 0 || redundancyBitrate == bitrate) {
            split = 1.0f;
            start = 1;
        } else {
            split = 2.0f;
            start = 0;
        }
        var overhead = perFrame / split + 4.5f / count / split;
        var duration = (float) frameMs;
        var perSecond = 1000.0f / duration;
        var decay = duration * -0x1.47ae14p-10f + 1.0f;
        var keep = duration / -400.0f + 1.0f;
        var gain = 1.0f - keep;
        var decayRoot = (float) StrictMath.sqrt(keep);
        for (var i = start; i < 2; i++) {
            if (linear) {
                if (!active) {
                    deviation[i] = decay * deviation[i];
                    continue;
                }
                var target = (float) (i != 0 ? bitrate : redundancyBitrate);
                var v = deviation[i] + (perSecond * (overhead + bits[i]) - target) / target * 0x1.99999ap-5f
                        * duration / 20.0f;
                v = v < 0x1.ccccccp-1f ? v : 0x1.ccccccp-1f;
                v = v > -0x1.333334p-2f ? v : -0x1.333334p-2f;
                deviation[i] = v;
                var f = 1.0f - v;
                factor[i] = f > 0.0f ? f : 0.0f;
            } else {
                if (!active) {
                    deviation[i] = decayRoot * deviation[i];
                    continue;
                }
                var target = (float) (i != 0 ? bitrate : redundancyBitrate);
                var v = gain * ((perSecond * (overhead + bits[i]) - target) / target) + keep * deviation[i];
                v = v < 0.25f ? v : 0.25f;
                v = v > -0.25f ? v : -0.25f;
                deviation[i] = v;
                var f = v * -1.5f + 1.0f;
                factor[i] = f > 0.0f ? f : 0.0f;
            }
        }
    }
}
