/* Implements MLow per spec/decoder/output.md. */
package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;

import java.util.Arrays;

/**
 * The output high-pass of the MLow decoder: a fixed first-order pole, an adaptive biquad whose corner follows the
 * frame's pitch, and a fixed first-order zero. When the pitch measure moves by more than a quarter, the biquad is
 * redesigned and its old and new outputs are cross-faded over the frame. Instances are not thread-safe.
 */
final class Highpass {
    private static final float FIXED_C0 = Tables.f32(TableRoles.HIGHPASS);
    private static final float FIXED_C1 = Tables.f32(TableRoles.HIGHPASS + 4);
    private static final int FADES = TableRoles.HIGHPASS_FADES;

    /** The fixed pole's memory, then the fixed zero's. */
    final float[] fixedMemory = new float[2];
    /** The biquad's numerator memory, two entries. */
    final float[] firMemory = new float[2];
    /** The biquad's denominator memory, two entries. */
    final float[] iirMemory = new float[2];
    /** The pitch measure the biquad was designed for; negative before the first design. */
    float design;
    /** The previous frame's input to the biquad. */
    final float[] previous = new float[320];
    /** The biquad's numerator, three coefficients. */
    final float[] numerator = new float[3];
    /** The biquad's denominator, three coefficients ({@code 1, a1, a2}). */
    final float[] denominator = new float[3];

    private final float[] oldOutput = new float[320];
    private final float[] newOutput = new float[320];

    void reset() {
        Arrays.fill(fixedMemory, 0.0f);
        Arrays.fill(firMemory, 0.0f);
        Arrays.fill(iirMemory, 0.0f);
        design = -1.0f;
        Arrays.fill(previous, 0.0f);
        Arrays.fill(numerator, 0.0f);
        Arrays.fill(denominator, 0.0f);
    }

    void copyFrom(Highpass other) {
        System.arraycopy(other.fixedMemory, 0, fixedMemory, 0, 2);
        System.arraycopy(other.firMemory, 0, firMemory, 0, 2);
        System.arraycopy(other.iirMemory, 0, iirMemory, 0, 2);
        design = other.design;
        System.arraycopy(other.previous, 0, previous, 0, previous.length);
        System.arraycopy(other.numerator, 0, numerator, 0, 3);
        System.arraycopy(other.denominator, 0, denominator, 0, 3);
    }

    /**
     * Filters one frame in place.
     *
     * @param x the frame; replaced by the filtered frame
     * @param offset the index of its first sample
     * @param length the frame length, 160 or 320
     * @param pitch the frame's pitch values, one per 40 samples (zero when unvoiced)
     * @param pitchOffset the index of the first pitch value
     * @param pitchCount the number of pitch values
     */
    void filter(float[] x, int offset, int length, float[] pitch, int pitchOffset, int pitchCount) {
        Filters.iir1(x, offset, length, FIXED_C1, fixedMemory, 0, x, offset);
        float measure;
        if (!(pitch[pitchOffset] > 0.0f)) {
            measure = 0.0f;
        } else if (pitchCount <= 0) {
            measure = Float.NaN;
        } else {
            var sum = 0.0f;
            var squares = 0.0f;
            for (var i = 0; i < pitchCount; i++) {
                var p = pitch[pitchOffset + i];
                sum = sum + p;
                squares = p * p + squares;
            }
            measure = squares / sum;
        }
        var out = newOutput;
        var crossFade = false;
        if (!(design < 0.0f) && ((measure * 1.25f < design) | (measure > design * 1.25f))) {
            biquad(x, offset, length, oldOutput);
            redesign(measure);
            design = measure;
            biquad(previous, 0, length, out);
            System.arraycopy(x, offset, previous, 0, length);
            biquad(x, offset, length, out);
            var fade = FADES + (length == 320 ? 4 : 1284);
            for (var i = 0; i < length; i++) {
                var n = out[i];
                out[i] = (oldOutput[i] - n) * Tables.f32(fade + 4 * i) + n;
            }
            crossFade = true;
        } else if (design < 0.0f || measure != design) {
            redesign(measure);
            design = measure;
        }
        if (!crossFade) {
            System.arraycopy(x, offset, previous, 0, length);
            biquad(x, offset, length, out);
        }
        Filters.fir1(out, 0, length, FIXED_C0, FIXED_C1, fixedMemory, 1, x, offset);
    }

    private void biquad(float[] x, int offset, int length, float[] y) {
        Filters.fir2(x, offset, length, numerator[0], numerator[1], numerator[2], firMemory, 0, y, 0);
        Filters.iir2(y, 0, length, denominator[1], denominator[2], iirMemory, 0, y, 0);
    }

    /** Designs the biquad for a pitch measure (none when not positive). */
    private void redesign(float measure) {
        if (measure > 0.0f) {
            design(0x1.37534cp-1f, 0x1.229172p-4f, -0x1.17fc16p+1f, 0x1.25407ep+1f, 1.0f / measure);
        } else {
            design(0x1.74ff08p-1f, 0x1.e776fep-2f, -0x1.17489p+2f, 0x1.0e23acp+3f, 0x1.99999ap-9f);
        }
    }

    private void design(float a0, float a1, float b0, float b1, float x) {
        numerator[2] = 1.0f;
        numerator[0] = 1.0f;
        var w = x * 0x1.41b2f8p-1f;
        numerator[1] = (((w * -0.5f) * w) + 1.0f) * -2.0f;
        denominator[0] = 1.0f;
        var r = (b0 * x) + ((b1 * x) * x);
        var d2 = ((r + r) + (r * r)) + 1.0f;
        denominator[2] = d2;
        var c = ((a0 * x) + ((a1 * x) * x)) * 0x1.921fb6p+2f;
        var d1 = (r + 1.0f) * ((((c * -0.5f) * c) + 1.0f) * -2.0f);
        denominator[1] = d1;
        var g = (d2 + (1.0f - d1)) / ((1.0f - numerator[1]) + numerator[2]);
        for (var k = 0; k < 3; k++) {
            numerator[k] = g * numerator[k];
        }
    }
}
