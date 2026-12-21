/* Implements MLow per spec/encoder/opus-layer.md and spec/encoder/vad.md (the outcome of one encoded frame). */
package com.github.auties00.mlow;

import java.util.Objects;

/**
 * The outcome of one frame coded by {@link MlowEncoder}: the length of the packet written, its kind and the voice
 * activity decision.
 *
 * <p>The encoder returns one shared instance per outcome, so coding a frame allocates no result. The packet's other
 * parameters (frame duration, coded rate, the low-bitrate layout, in-band redundancy) are in its table of contents,
 * the first byte written, which {@link MlowToc} reads.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param bytes the length of the packet written, from 1 to 1276
 * @param kind the kind of packet
 * @param voiceActivity whether a 20 ms part of the frame was active speech; always {@code false} for the two kinds
 * of discontinuous transmission
 */
public record MlowEncodeResult(int bytes, Kind kind, boolean voiceActivity) {
    /**
     * The kinds of packet a frame yields.
     */
    public enum Kind {
        /**
         * A coded frame: speech, its hangover, or any frame while discontinuous transmission is off.
         */
        NORMAL,
        /**
         * A comfort-noise update of discontinuous transmission: a coded frame of the background noise, with bit 7 of
         * its table of contents set.
         */
        COMFORT_NOISE,
        /**
         * A frame of discontinuous transmission without update: the packet is its table of contents alone, one byte,
         * which the caller may leave unsent; a decoder conceals the frame.
         */
        NONE
    }

    /** The longest packet: 1275 bytes of payload after the table of contents. */
    static final int MAX_BYTES = 1276;

    /** Every valid result, by {@link #index(int, Kind, boolean)}, created when the class is initialized. */
    private static final MlowEncodeResult[] SHARED = new MlowEncodeResult[(MAX_BYTES + 1) * 6];

    static {
        SHARED[index(1, Kind.NONE, false)] = new MlowEncodeResult(1, Kind.NONE, false);
        for (var bytes = 2; bytes <= MAX_BYTES; bytes++) {
            SHARED[index(bytes, Kind.NORMAL, false)] = new MlowEncodeResult(bytes, Kind.NORMAL, false);
            SHARED[index(bytes, Kind.NORMAL, true)] = new MlowEncodeResult(bytes, Kind.NORMAL, true);
            SHARED[index(bytes, Kind.COMFORT_NOISE, false)] = new MlowEncodeResult(bytes, Kind.COMFORT_NOISE, false);
        }
    }

    /**
     * Validates a result.
     *
     * @throws IllegalArgumentException if {@code bytes} is outside 1 to 1276, a {@link Kind#NONE} packet is not one
     * byte long, or a packet of discontinuous transmission reports voice activity
     */
    public MlowEncodeResult {
        Objects.requireNonNull(kind, "kind");
        if (bytes < 1 || bytes > MAX_BYTES) {
            throw new IllegalArgumentException("packet length " + bytes + " is not in [1, 1276]");
        }
        if ((kind == Kind.NONE) != (bytes == 1)) {
            throw new IllegalArgumentException("only a packet of one byte is the table of contents alone");
        }
        if (kind != Kind.NORMAL && voiceActivity) {
            throw new IllegalArgumentException("a packet of discontinuous transmission has no voice activity");
        }
    }

    /**
     * Returns the shared result of an outcome.
     *
     * @param bytes the length of the packet, from 1 to 1276
     * @param kind the kind of packet
     * @param voiceActivity whether a 20 ms part of the frame was active speech
     * @return the result
     */
    static MlowEncodeResult of(int bytes, Kind kind, boolean voiceActivity) {
        return SHARED[index(bytes, kind, voiceActivity)];
    }

    /** {@return the index of an outcome in the table of shared results} */
    private static int index(int bytes, Kind kind, boolean voiceActivity) {
        return (bytes * 3 + kind.ordinal()) * 2 + (voiceActivity ? 1 : 0);
    }
}
