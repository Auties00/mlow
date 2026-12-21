/* Implements MLow per spec/decoder/synthesis.md. */
package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.internal.math.Libm;
import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;

import java.util.Arrays;

/**
 * The decoder's harmonic postfilter, run over a whole packet in blocks of 40 samples: where the block has a pitch
 * {@code L} and the signal correlates with {@code x[n - L] + x[n + L]}, a weighted harmonic sum, low-passed by a
 * symmetric 17-tap filter chosen by the pitch, is added to the signal. It looks 40 samples ahead and delays its
 * output by 48 samples. Instances are not thread-safe.
 */
final class HarmonicPostfilter {
    private static final int FILTERS = TableRoles.HARMONIC_FILTERS;
    /** The samples of history kept before a packet. */
    private static final int HISTORY = 360;
    /** The most samples of one packet: 120 ms at 16 kHz. */
    private static final int MAX_PACKET = 1920;

    /** The input memory of the 17-tap filter, 16 samples. */
    final float[] memory = new float[16];
    /** The 17-tap filter of the last block with a pitch, weighted. */
    final float[] filter = new float[17];
    /** The signal: 360 samples of history, then the packet. */
    final float[] signal = new float[HISTORY + MAX_PACKET];
    /** The pitch carried to the next block, in samples. */
    int pitch;
    /** Whether the last block had a pitch. */
    boolean filtered;

    private final float[] work = new float[16 + 320];

    void reset() {
        Arrays.fill(memory, 0.0f);
        Arrays.fill(filter, 0.0f);
        Arrays.fill(signal, 0.0f);
        pitch = 0;
        filtered = false;
    }

    void copyFrom(HarmonicPostfilter other) {
        System.arraycopy(other.memory, 0, memory, 0, memory.length);
        System.arraycopy(other.filter, 0, filter, 0, filter.length);
        System.arraycopy(other.signal, 0, signal, 0, signal.length);
        pitch = other.pitch;
        filtered = other.filtered;
    }

    /**
     * Filters a packet in place.
     *
     * @param out the packet's samples; replaced by the filtered, delayed samples
     * @param offset the index of the first sample
     * @param length the number of samples, a multiple of 40
     * @param pitches the pitch of each block of 40 samples (half-sample units as decoded, zero when unvoiced)
     * @param blocks the number of blocks
     * @param weight the weight of the harmonic sum, from the packet's voicing
     */
    void filter(float[] out, int offset, int length, float[] pitches, int blocks, float weight) {
        System.arraycopy(out, offset, signal, HISTORY, length);
        var lag = pitch;
        var block = 0;
        var position = 0;
        while (block < blocks) {
            System.arraycopy(memory, 0, work, 0, 16);
            var w = 0;
            var end = Math.min(block + 8, blocks);
            for (; block < end; block++) {
                var o = offset + position;
                var x = HISTORY - 40 + position;
                var t = 16 + w;
                var pitched = false;
                if (lag > 0) {
                    var ahead = (position - length) + lag;
                    if (ahead > 0) {
                        var head = Math.max(40 - ahead, 0);
                        if (Integer.compareUnsigned(ahead, 39) <= 0) {
                            for (var k = 0; k < head; k++) {
                                out[o + k] = signal[x + k - lag] + signal[x + k + lag];
                            }
                        }
                        var tail = Math.min(ahead, 40);
                        for (var k = 0; k < tail; k++) {
                            out[o + head + k] = signal[x + head + k - lag] + signal[x + head + k];
                        }
                    } else {
                        for (var k = 0; k < 40; k++) {
                            out[o + k] = signal[x + k - lag] + signal[x + k + lag];
                        }
                    }
                    var correlation = 0.0f;
                    for (var k = 0; k < 40; k++) {
                        correlation = signal[x + k] * out[o + k] + correlation;
                    }
                    if (correlation > 0.0f) {
                        var energy = 0.0f;
                        for (var k = 0; k < 40; k++) {
                            var v = signal[x + k];
                            energy = v * v + energy;
                        }
                        var sumEnergy = 0.0f;
                        for (var k = 0; k < 40; k++) {
                            var v = out[o + k];
                            sumEnergy = v * v + sumEnergy;
                        }
                        var quarter = sumEnergy * 0.25f;
                        var gain = (((((float) (lag - 32) / 0x1.2p+8f) * -0x1.da511ap-5f) + 1.0f) * 0x1.6d0e56p-1f)
                                * ((correlation * 0.5f) / (quarter > energy ? quarter : energy));
                        var half = gain * 0.5f;
                        for (var k = 0; k < 40; k++) {
                            out[o + k] = half * out[o + k];
                        }
                        var negative = -gain;
                        for (var k = 0; k < 40; k++) {
                            work[t + k] = (negative * signal[x + k]) + out[o + k];
                        }
                        var q = Integer.divideUnsigned(2500, (lag <= 50 ? 50 : lag) + 30);
                        var row = FILTERS + 68 * q - 476;
                        for (var k = 0; k < 17; k++) {
                            filter[k] = weight * Tables.f32(row + 4 * k);
                        }
                        fir17(work, t, 40, out, o);
                        for (var k = 0; k < 40; k++) {
                            out[o + k] = signal[x - 8 + k] + out[o + k];
                        }
                        pitched = true;
                    }
                }
                if (!pitched) {
                    Arrays.fill(work, t, t + 40, 0.0f);
                    if (filtered) {
                        fir17(work, t, 16, out, o);
                        for (var k = 0; k < 16; k++) {
                            out[o + k] = signal[x - 8 + k] + out[o + k];
                        }
                        System.arraycopy(signal, x + 8, out, o + 16, 24);
                    } else {
                        System.arraycopy(signal, x - 8, out, o, 40);
                    }
                }
                filtered = pitched;
                lag = Libm.truncate(Libm.roundf(pitches[block]));
                w += 40;
                position += 40;
            }
            System.arraycopy(work, w, memory, 0, 16);
        }
        pitch = lag;
        System.arraycopy(signal, length, signal, 0, HISTORY);
    }

    /** The symmetric 17-tap filter: {@code y[n] = c8 x[n - 8] + sum c[k] (x[n - k] + x[n - 16 + k])}, k below 8. */
    private void fir17(float[] x, int xOffset, int length, float[] y, int yOffset) {
        var c = filter;
        for (var n = 0; n < length; n++) {
            var acc = x[xOffset + n - 8] * c[8];
            for (var k = 0; k < 8; k++) {
                acc = c[k] * (x[xOffset + n - k] + x[xOffset + n - 16 + k]) + acc;
            }
            y[yOffset + n] = acc;
        }
    }
}
