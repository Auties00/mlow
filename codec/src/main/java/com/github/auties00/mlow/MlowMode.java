/* Implements MLow per spec/bitstream.md. */
package com.github.auties00.mlow;

/**
 * The coding mode of an MLow packet, named by the two top bits of its table-of-contents byte.
 */
public enum MlowMode {
    /**
     * Linear-predictive speech coding at a 16 or 32 kHz internal rate, in 10, 20, 60 or 120 ms frames: a
     * table-of-contents byte below {@code 0xC0}.
     */
    MLOW,

    /**
     * Transform coding of the Opus CELT layer, in 2.5, 5, 10 or 20 ms frames: a table-of-contents byte from
     * {@code 0xC0}.
     */
    CELT
}
