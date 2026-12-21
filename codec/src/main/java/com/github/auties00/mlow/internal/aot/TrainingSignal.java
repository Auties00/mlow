/* Implements the AOT training input: synthetic, written for mlow. */
package com.github.auties00.mlow.internal.aot;

/**
 * The synthetic input of the training workloads: two seconds of 16 kHz mono that alternates voiced segments (a
 * gliding fundamental with decaying harmonics and a syllable envelope), unvoiced noise, and silence, so that a round
 * takes the voiced, unvoiced, comfort-noise and transition paths of the coder. Deterministic: every run trains on the
 * same samples.
 */
public final class TrainingSignal {
    /** The sample rate. */
    public static final int RATE = 16000;
    /** The length in samples: two seconds. */
    public static final int LENGTH = 2 * RATE;

    private TrainingSignal() {
    }

    /**
     * {@return a new copy of the signal}
     */
    public static short[] samples() {
        var out = new short[LENGTH];
        var seed = 0x9E3779B97F4A7C15L;
        var phase = 0.0;
        for (var i = 0; i < LENGTH; i++) {
            seed = seed * 6364136223846793005L + 1442695040888963407L;
            var noise = (int) (seed >>> 48) - 32768;
            // 400 ms segments: voiced, unvoiced, voiced, silence, voiced
            var segment = i / (RATE * 2 / 5) % 5;
            var t = (double) (i % (RATE * 2 / 5)) / (RATE * 2 / 5);
            var envelope = StrictMath.sin(StrictMath.PI * t);
            double sample;
            switch (segment) {
                case 1 -> sample = 0.08 * envelope * noise;
                case 3 -> sample = 0.0005 * noise;
                default -> {
                    var f0 = 110.0 + 90.0 * t + 20.0 * segment;
                    phase += 2 * StrictMath.PI * f0 / RATE;
                    var voiced = 0.0;
                    for (var h = 1; h <= 12; h++) {
                        voiced += StrictMath.sin(h * phase) / h;
                    }
                    sample = 6000.0 * envelope * voiced + 0.002 * noise;
                }
            }
            out[i] = (short) StrictMath.max(-32768, StrictMath.min(32767, StrictMath.round(sample)));
        }
        return out;
    }
}
