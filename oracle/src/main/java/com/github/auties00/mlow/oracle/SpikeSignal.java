/* Implements the spike's synthetic input, written for mlow. */
package com.github.auties00.mlow.oracle;

import java.util.SplittableRandom;

/**
 * The synthetic input of the spike: a seeded, deterministic 16 kHz mono signal.
 *
 * <p>An exponential chirp from 100 to 3000 Hz at -12 dBFS, with an amplitude envelope that pulses at 4 Hz, plus
 * white noise 30 dB down, and two stretches of silence (packets 40 to 49 and 80 to 84) so that voice activity
 * detection and DTX have something to decide. The samples depend only on the seed and the length.
 *
 * <p>This class is thread-safe.
 */
public final class SpikeSignal {
    /**
     * The sampling rate, in Hz.
     */
    public static final int RATE = 16000;

    private SpikeSignal() {
    }

    /**
     * Generates the signal.
     *
     * @param samples the number of samples
     * @param seed the noise seed
     * @return the samples
     */
    public static short[] generate(int samples, long seed) {
        SplittableRandom noise = new SplittableRandom(seed);
        short[] out = new short[samples];
        double duration = (double) samples / RATE;
        double k = StrictMath.log(3000.0 / 100.0) / duration;
        for (int n = 0; n < samples; n++) {
            double t = (double) n / RATE;
            double phase = 2 * StrictMath.PI * 100.0 * (StrictMath.exp(k * t) - 1) / k;
            double envelope = 0.6 + 0.4 * StrictMath.sin(2 * StrictMath.PI * 4.0 * t);
            double v = 0.25 * envelope * StrictMath.sin(phase) + 0.0079 * (noise.nextDouble() * 2 - 1);
            int packet = n / 960;
            if ((packet >= 40 && packet < 50) || (packet >= 80 && packet < 85)) {
                v = 0;
            }
            out[n] = (short) StrictMath.max(-32768, StrictMath.min(32767, StrictMath.round(v * 32768)));
        }
        return out;
    }
}
