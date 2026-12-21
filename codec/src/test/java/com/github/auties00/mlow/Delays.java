package com.github.auties00.mlow;

import com.github.auties00.mlow.internal.resampler.Resampler;
import com.github.auties00.mlow.internal.resampler.ResamplerState;

/** Measures the lag of a decoded signal and the phase delay of the resamplers, for the encoder's delay. */
final class Delays {
    private Delays() {
    }

    /**
     * Returns the lag, in samples and with a parabolic fraction, at which the cross-correlation of the output with
     * the input peaks, both pre-emphasized ({@code x[n] - 0.9 x[n-1]}) to weigh the speech band over its lowest
     * frequencies.
     */
    static double correlationPeak(short[] input, short[] output, int maxLag) {
        var x = emphasized(input);
        var y = emphasized(output);
        var end = Math.min(x.length, y.length) - maxLag;
        var c = new double[maxLag + 1];
        var best = 0;
        for (var lag = 0; lag <= maxLag; lag++) {
            var sum = 0.0;
            for (var n = maxLag; n < end; n++) {
                sum += x[n - lag] * y[n];
            }
            c[lag] = sum;
            if (sum > c[best]) {
                best = lag;
            }
        }
        if (best == 0 || best == maxLag) {
            return best;
        }
        return best + (c[best - 1] - c[best + 1]) / (2 * (c[best - 1] - 2 * c[best] + c[best + 1]));
    }

    /**
     * Returns the phase delay in seconds of SILK's resampler between two rates, the encoder's or the decoder's, at
     * 300 Hz, where it equals its delay across the speech band to within 2 microseconds: the phase of a sine through
     * the resampler, fitted after 100 ms.
     */
    static double resamplerPhaseDelay(int from, int to, boolean encoder) {
        var state = new ResamplerState();
        Resampler.resamplerInit(state, from, to, encoder ? 1 : 0);
        var f = 300.0;
        var blocks = 100;
        var in = new short[from / 100];
        var out = new short[blocks * to / 100];
        for (var b = 0; b < blocks; b++) {
            for (var i = 0; i < in.length; i++) {
                in[i] = (short) Math.round(10000 * Math.sin(2 * Math.PI * f * (b * in.length + i) / from));
            }
            Resampler.resampler(state, out, b * to / 100, in, 0, in.length);
        }
        var s = 0.0;
        var c = 0.0;
        for (var n = to / 10; n < out.length; n++) {
            var w = 2 * Math.PI * f * n / to;
            s += out[n] * Math.sin(w);
            c += out[n] * Math.cos(w);
        }
        var phase = Math.atan2(-c, s);
        if (phase < 0) {
            phase += 2 * Math.PI;
        }
        return phase / (2 * Math.PI * f);
    }

    private static double[] emphasized(short[] x) {
        var y = new double[x.length];
        for (var i = 1; i < x.length; i++) {
            y[i] = x[i] - 0.9 * x[i - 1];
        }
        return y;
    }
}
