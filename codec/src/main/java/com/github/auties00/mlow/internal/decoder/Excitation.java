/* Implements MLow per spec/decoder/excitation.md. */
package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.internal.math.Musl;
import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;

import java.util.Arrays;

/**
 * The noise excitation the decoder adds to each subframe's pulses: a shaped noise whose level follows the subframe's
 * gain and the energy already present, a second, decaying noise layer, and a spectral tilt driven by the subframe's
 * first two line spectral frequencies.
 *
 * <p>The state carries across subframes and frames; {@link #copyFrom(Excitation)} checkpoints it. Instances are
 * not thread-safe.
 */
public final class Excitation {
    /** The float state, indexed by the constants below (the module keeps it as one 56-byte record). */
    final float[] f = new float[11];
    /** The smoothed magnitude of the last subframe (magnitude smoother state). */
    static final int MAGNITUDE = 0;
    /** The noise gain carried from the last subframe. */
    static final int GAIN = 1;
    /** The memory of the tilt's first-order FIR filter. */
    static final int TILT_FIR = 2;
    /** The memory of the tilt's first-order IIR filter. */
    static final int TILT_IIR = 3;
    /** The memory of the output's second-order shaping filter, two entries. */
    static final int SHAPE = 4;
    /** The smoothed autocorrelation of voiced subframes at lags 0 to 2, three entries. */
    static final int CORRELATION = 6;
    /** The memory of the voiced noise's three-tap filter, two entries. */
    static final int VOICED_FIR = 9;
    /** Whether the last subframe was voiced (1) or not (0). */
    int previousVoiced;
    /** The number of consecutive voiced subframes, zero after an unvoiced one. */
    int count;
    /** The noise generator's state, one entry. */
    final int[] seed = new int[1];

    private final float[] projection = new float[3];
    private final float[] correlation = new float[3];
    private final float[] weights = new float[16];
    private final float[] transformed = new float[16];
    private final float[] magnitude = new float[160];
    private final float[] noise = new float[160];
    private final float[] noise2 = new float[160];
    private final float[] shaped = new float[160];
    private final float[] scratch = new float[160];
    private final float[] taps = new float[3];

    private static final int T_EXCITATION = TableRoles.EXCITATION;
    private static final int T_SHAPE = TableRoles.PULSE_GAIN;

    /**
     * Clears the state.
     */
    public void reset() {
        Arrays.fill(f, 0.0f);
        previousVoiced = 0;
        count = 0;
        seed[0] = 0;
    }

    /**
     * Copies the state of another instance.
     *
     * @param other the instance to copy
     */
    public void copyFrom(Excitation other) {
        System.arraycopy(other.f, 0, f, 0, f.length);
        previousVoiced = other.previousVoiced;
        count = other.count;
        seed[0] = other.seed[0];
    }

    /**
     * Computes the noise excitation of one subframe.
     *
     * @param x the subframe's excitation so far (pulses and adaptive codebook); read only
     * @param xOffset the index of its first sample
     * @param length the subframe length, 80 or 160
     * @param voiced whether the frame is voiced
     * @param pulses the number of pulses in the subframe
     * @param gain the subframe's gain
     * @param gainIndex the subframe's gain or shape index
     * @param lsf the subframe's line spectral frequencies
     * @param lsfOffset the index of the first frequency
     * @param voicing the frame's voicing weight, in {@code [0, 1]}
     * @param out receives the noise excitation, {@code length} samples
     */
    public void subframe(float[] x, int xOffset, int length, boolean voiced, int pulses, float gain, int gainIndex,
                  float[] lsf, int lsfOffset, float voicing, float[] out) {
        var st = f;
        var mag = magnitude;
        float l23;
        float p5;
        float p8;
        if (voiced) {
            for (var k = 0; k < 3; k++) {
                var acc = 0.0f;
                for (var i = 0; i < length - k; i++) {
                    acc = x[xOffset + i] * x[xOffset + i + k] + acc;
                }
                correlation[k] = acc;
            }
            correlation[0] = correlation[0] + 0x1.197998p-40f;
            p5 = correlation[0];
            p8 = length == 160 ? 0x1.99999ap-2f : 0x1.47ae14p-3f;
            for (var k = 0; k < 3; k++) {
                var s = st[CORRELATION + k];
                st[CORRELATION + k] = p8 * (correlation[k] - s) + s;
            }
            p5 = (p5 * 0x1.f5c28ep-4f) / st[CORRELATION];
            for (var k = 0; k < 3; k++) {
                projection[k] = p5 * st[CORRELATION + k];
            }
            projection[1] = projection[1] + projection[1];
            projection[2] = projection[2] + projection[2];
            transform3(projection, transformed);
            var max = transformed[0];
            for (var j = 1; j < 16; j++) {
                var v = transformed[j];
                max = v > max ? v : max;
            }
            p5 = max * 1.5f;
            for (var j = 0; j < 16; j++) {
                weights[j] = p5 - transformed[j];
            }
            for (var r = 0; r < 3; r++) {
                var acc = 0.0f;
                var row = T_EXCITATION + 64 * r;
                for (var j = 0; j < 16; j++) {
                    acc = Tables.f32(row + 4 * j) * weights[j] + acc;
                }
                projection[r] = acc;
            }
            Filters.noise(noise, 0, length, seed);
            if (previousVoiced == 0) {
                st[MAGNITUDE] = st[GAIN];
            }
            Filters.magnitudes(x, xOffset, length, 0x1.e66666p-1f, st, MAGNITUDE, mag);
            var energy = 0.0f;
            for (var i = 0; i < length; i++) {
                noise[i] = mag[i] * noise[i];
            }
            for (var i = 0; i < length; i++) {
                var v = noise[i];
                energy = v * v + energy;
            }
            energy = energy + 0x1.197998p-40f;
            voicedTaps(1.0f / energy);
            Filters.fir2(noise, 0, length, taps[0], taps[1], taps[2], st, VOICED_FIR, shaped, 0);
            if (previousVoiced == 0) {
                Filters.noise(noise2, 0, length, seed);
                var g = st[GAIN] * 0x1.fae148p-1f;
                var i = 0;
                do {
                    noise2[i] = g * noise2[i];
                    noise2[i + 1] = (g * 0x1.fae148p-1f) * noise2[i + 1];
                    g = g * 0x1.f5cfacp-1f;
                    i += 2;
                } while (i < length);
            } else if (count <= 1) {
                Arrays.fill(noise2, 0, length, 0.0f);
            }
            st[GAIN] = mag[length - 1];
            l23 = 1.0f;
        } else {
            st[CORRELATION] = 0.0f;
            st[CORRELATION + 1] = 0.0f;
            st[CORRELATION + 2] = 0.0f;
            st[VOICED_FIR] = 0.0f;
            st[VOICED_FIR + 1] = 0.0f;
            Arrays.fill(shaped, 0, length, 0.0f);
            p5 = gain;
            p8 = voicing;
            l23 = 0.0f;
            if (pulses > 0) {
                var energy = 0.0f;
                for (var i = 0; i < length; i++) {
                    var v = x[xOffset + i];
                    energy = v * v + energy;
                }
                Filters.magnitudes(x, xOffset, length, 0x1.fd70a4p-1f, st, MAGNITUDE, mag);
                p8 = p8 * 20.0f + 10.0f;
                l23 = energy / (p5 + 0x1.79ca1p-67f);
                p5 = (Musl.logf(Musl.expf(p8 * (1.0f - l23)) + 1.0f) * p5) / p8;
            } else {
                p8 = (st[MAGNITUDE] + 0x1.5798eep-27f) * 0x1.fd70a4p-1f;
                mag[0] = p8;
                mag[1] = p8;
                var last = length - 2;
                if (length > 4) {
                    for (var i = 2; i < last; i += 4) {
                        var next = p8 * 0x1.fae48ep-1f;
                        mag[i + 2] = next;
                        mag[i + 3] = next;
                        p8 = p8 * 0x1.fd70a4p-1f;
                        mag[i + 1] = p8;
                        mag[i] = p8;
                        p8 = next;
                    }
                }
                p8 = mag[length - 3] * 0x1.fd70a4p-1f;
                mag[length - 1] = p8;
                mag[last] = p8;
                st[MAGNITUDE] = p8;
            }
            unvoiced(x, xOffset, length, pulses, p5, gainIndex);
        }
        if (previousVoiced != 0 || voiced) {
            var c = TableRoles.SHAPE_FILTER;
            Filters.fir2(shaped, 0, length, Tables.f32(c), Tables.f32(c + 4), Tables.f32(c + 8), st, SHAPE, out, 0);
        } else {
            Arrays.fill(out, 0, length, 0.0f);
        }
        if (voiced && count > 1) {
            previousVoiced = 1;
            st[TILT_FIR] = 0.0f;
            st[TILT_IIR] = 0.0f;
            count = count + 1;
            return;
        }
        var lo = lsf[lsfOffset];
        var hi = lsf[lsfOffset + 1];
        var s = (0x1.99999ap-3f / ((hi - lo) + 0x1.4484cp-100f)) + -3.0f;
        float logistic;
        if (s > 80.0f) {
            logistic = 1.0f;
        } else if (s < -80.0f) {
            logistic = 0.0f;
        } else {
            logistic = 1.0f / (Musl.expf(-s) + 1.0f);
        }
        var limit = (l23 * 0x1.99999ap-2f) + 0x1.333334p-1f;
        limit = limit > 1.0f ? 800.0f : limit * 800.0f;
        var corner = ((((lo + hi) * 16000.0f) / 0x1.921fb6p+3f) * 3.0f) * logistic;
        corner = corner < limit ? limit : corner;
        var pole = corner < 1500.0f ? (corner * 6.0f) / 16000.0f : 0x1.2p-1f;
        var c1 = pole + -1.0f;
        var c0 = ((pole * -0.5f) + 1.0f) * 0x1.99999ap-1f;
        Filters.fir1(noise2, 0, length, c0, -c0, st, TILT_FIR, scratch, 0);
        Filters.iir1(scratch, 0, length, c1, st, TILT_IIR, noise2, 0);
        for (var i = 0; i < length; i++) {
            out[i] = noise2[i] + out[i];
        }
        previousVoiced = voiced ? 1 : 0;
        count = voiced ? count + 1 : 0;
    }

    /**
     * Solves for the three taps that shape the voiced noise toward the subframe's spectral weights: two
     * Newton-like refinements of a normalized solution, then a scale that keeps the energy.
     */
    private void voicedTaps(float inverseEnergy) {
        var proj = projection;
        for (var k = 0; k < 3; k++) {
            proj[k] = inverseEnergy * proj[k];
        }
        proj[0] = proj[0] + 0x1.4484cp-100f;
        var l19 = proj[0];
        var l27 = proj[1];
        var l28 = proj[2];
        var l29 = 1.0f / l19;
        var p5 = l28 * l29;
        var p8 = l27 / (l19 * (p5 + 1.0f));
        float l18;
        var again = true;
        while (true) {
            l18 = (p5 * p5) + ((p8 * p8) + 1.0f);
            var l22 = -2.0f / l18;
            var l23 = p8 * l22;
            var l20 = p5 * l23;
            var l26 = (p8 * p5) + p8;
            var l21 = (l26 * l23) + (p5 + 1.0f);
            var l24 = (p8 + p8) + (l18 * l23);
            var l30 = (l20 * l20) + ((l21 * l21) + (l24 * l24));
            var l25 = p5 * l22;
            l23 = (p5 * l25) + 1.0f;
            l22 = (l26 * l25) + p8;
            l25 = (p5 + p5) + (l18 * l25);
            var l31 = (l23 * l23) + ((l22 * l22) + (l25 * l25));
            l24 = (l20 * l23) + ((l21 * l22) + (l24 * l25));
            l25 = (l30 * l31) - (l24 * l24);
            if (l25 < 0x1.a36e2ep-14f) {
                break;
            }
            l24 = -l24;
            var a = l29 * l18;
            var oldL20 = l20;
            l20 = (a * l28) - p5;
            var b = (a * l27) - l26;
            l21 = (oldL20 * l20) + (b * l21);
            var c = (l23 * l20) + (b * l22);
            var inv = 1.0f / l25;
            p5 = (((l24 * l21) + (c * l30)) * inv) + p5;
            p8 = (((l31 * l21) + (c * l24)) * inv) + p8;
            if (!again) {
                l18 = (p5 * p5) + ((p8 * p8) + 1.0f);
                break;
            }
            again = false;
        }
        var scale = (float) Math.sqrt(l19 / l18);
        taps[0] = scale;
        taps[2] = p5 * scale;
        taps[1] = p8 * scale;
    }

    /**
     * The unvoiced noise: a level that brings the subframe's energy to its gain, mixed from a constant and the
     * magnitude envelope by a quadratic solve, applied to fresh noise where the subframe has no pulse.
     */
    private void unvoiced(float[] x, int xOffset, int length, int pulses, float p5, int gainIndex) {
        var st = f;
        var mag = magnitude;
        var inverseLength = 1.0f / (float) length;
        var l20 = (p5 * inverseLength) + 0x1.4484cp-100f;
        var sum = 0.0f;
        for (var i = 0; i < length; i++) {
            var v = mag[i];
            sum = v * v + sum;
        }
        var l19 = mag[0];
        var l26 = inverseLength * sum;
        var l22 = (float) Math.sqrt(l20 / l26);
        var envelope = l19 * l22;
        var flat = (float) Math.sqrt(l20);
        var p8 = st[GAIN];
        float slope;
        float offset;
        var flatBelow = flat < envelope;
        if (p8 < (flatBelow ? flat : envelope)) {
            slope = flatBelow ? 0.0f : l22;
            offset = flatBelow ? flat : 0.0f;
        } else {
            var flatAbove = flat > envelope;
            if ((flatAbove ? flat : envelope) < p8) {
                slope = flatAbove ? 0.0f : l22;
                offset = flatAbove ? flat : 0.0f;
            } else {
                offset = 0.0f;
                var mean = 0.0f;
                for (var i = 0; i < length; i++) {
                    mean = mean + mag[i];
                }
                mean = inverseLength * mean;
                var l21 = (p8 + p8) * (mean - l19);
                var l20b = ((mean * -2.0f) * l19) + ((l19 * l19) + l26);
                var disc = (l21 * l21) + (((p8 * p8) - l20) * (l20b * -4.0f));
                slope = 0.0f;
                if (!(disc < 0x1.a95a5cp-117f) && !(l20b < 0x1.ef2d1p-84f)) {
                    var half = 0.5f / l20b;
                    var root = (float) Math.sqrt(disc);
                    slope = half * (root - l21);
                    offset = p8 - (l19 * slope);
                    if (offset < 0.0f) {
                        slope = half * (-l21 - root);
                        offset = (-l19 * slope) + p8;
                    }
                }
            }
        }
        Filters.noise(noise2, 0, length, seed);
        if (pulses <= 0) {
            for (var i = 0; i < length; i++) {
                noise2[i] = noise2[i] * ((slope * mag[i]) + offset);
            }
            st[GAIN] = (slope * mag[length - 1]) + offset;
        } else {
            var cap = Tables.f32(T_SHAPE + 4 * gainIndex) * 0.5f;
            for (var i = 0; i < length; i++) {
                if (x[xOffset + i] == 0.0f) {
                    var v = (slope * mag[i]) + offset;
                    noise2[i] = noise2[i] * (cap > v ? v : cap);
                } else {
                    noise2[i] = 0.0f;
                }
            }
            var v = (slope * mag[length - 1]) + offset;
            st[GAIN] = v < cap ? v : cap;
        }
    }

    /** Multiplies three weights by the first three rows of the excitation table (16 floats each). */
    private static void transform3(float[] v, float[] out) {
        var r = v[0];
        for (var j = 0; j < 16; j++) {
            out[j] = r * Tables.f32(T_EXCITATION + 4 * j);
        }
        for (var k = 1; k < 3; k++) {
            r = v[k];
            for (var j = 0; j < 16; j++) {
                out[j] = Tables.f32(T_EXCITATION + 4 * (16 * k + j)) * r + out[j];
            }
        }
    }
}
