/* Implements MLow per spec/decoder/highband.md (the 32-to-48 kHz upsampler). */
package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;

import java.util.Arrays;

/**
 * Converts 32 kHz signals to 48 kHz 16-bit samples in blocks of 10 ms: a pair of first-order allpass filters doubles
 * the rate to 64 kHz, then three 12-tap filters take three samples from every four.
 *
 * <p>The state carries across blocks; instances are not thread-safe.
 */
final class Upsampler {
    /** The two allpass memories, then the last ten samples at 64 kHz. */
    final float[] state = new float[12];

    private final float[] buffer = new float[10 + 640];
    private final float[] output = new float[480];

    void reset() {
        Arrays.fill(state, 0.0f);
    }

    void copyFrom(Upsampler o) {
        System.arraycopy(o.state, 0, state, 0, state.length);
    }

    /**
     * Upsamples whole blocks of 320 samples.
     *
     * @param x the 32 kHz signal
     * @param length the number of samples; only whole blocks of 320 are converted
     * @param pcm receives {@code 3/2} as many 16-bit samples
     * @param pcmOffset the index of the first sample
     */
    void process(float[] x, int length, short[] pcm, int pcmOffset) {
        var a = Tables.f32(TableRoles.UPSAMPLE_ALLPASS);
        var b = Tables.f32(TableRoles.UPSAMPLE_ALLPASS + 4);
        var phases = TableRoles.UPSAMPLE_PHASES;
        for (var block = 0; block < length / 320; block++) {
            var in = 320 * block;
            var s1 = state[1];
            var s0 = state[0];
            var bNeg = -(b + (b * b));
            var bSquare = b * b;
            var aNeg = -(a + (a * a));
            var aSquare = a * a;
            for (var n = 0; n < 320; n += 2) {
                var next = x[in + n + 1];
                var cur = x[in + n];
                var db = b * (cur - s1);
                buffer[10 + 2 * n + 1] = s1 + db;
                var da = a * (cur - s0);
                buffer[10 + 2 * n] = s0 + da;
                s0 = (aSquare * s0) + ((a * next) + (cur * aNeg));
                buffer[10 + 2 * n + 2] = (cur + da) + s0;
                s1 = (bSquare * s1) + ((b * next) + (cur * bNeg));
                buffer[10 + 2 * n + 3] = (cur + db) + s1;
                s1 = next + s1;
                s0 = next + s0;
            }
            state[1] = s1;
            state[0] = s0;
            System.arraycopy(state, 2, buffer, 0, 10);
            System.arraycopy(buffer, 640, state, 2, 10);
            for (var k = 0; k < 160; k++) {
                var at = 4 * k;
                var acc = 0.0f;
                for (var p = 0; p < 12; p++) {
                    acc = buffer[at + p] * Tables.f32(phases + 4 * p) + acc;
                }
                output[3 * k] = acc;
                acc = 0.0f;
                for (var p = 0; p < 12; p++) {
                    acc = buffer[at + 1 + p] * Tables.f32(phases + 48 + 4 * p) + acc;
                }
                output[3 * k + 1] = acc;
                acc = 0.0f;
                for (var p = 0; p < 12; p++) {
                    acc = buffer[at + 2 + p] * Tables.f32(phases + 96 + 4 * p) + acc;
                }
                output[3 * k + 2] = acc;
            }
            Filters.toShorts(output, 0, pcm, pcmOffset + 480 * block, 480);
        }
    }
}
