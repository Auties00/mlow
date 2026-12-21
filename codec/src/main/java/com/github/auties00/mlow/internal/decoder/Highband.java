/* Implements MLow per spec/decoder/highband.md. */
package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.internal.math.Libm;
import com.github.auties00.mlow.internal.math.Musl;
import com.github.auties00.mlow.internal.tables.TableRoles;
import com.github.auties00.mlow.internal.tables.Tables;

import java.util.Arrays;

/**
 * The high band of the 32 kHz layout: per frame, an order-4 spectral envelope and a level per 80 samples, decoded
 * or carried over from the last frame, shape noise (modulated by the low band's excitation in active frames) into
 * the band from 8 to 16 kHz, critically sampled at 16 kHz; per packet, the band is delayed by 48 samples, may be
 * low-passed or cleared by the decoder's cutoff, and is merged with the low band into a 32 kHz signal by a pair of
 * allpass filters.
 *
 * <p>The state carries across packets; instances are not thread-safe.
 */
final class Highband {
    /** The samples of the band the next packet starts with: the last 48 of the previous one. */
    static final int DELAY = 48;

    private static final float EPSILON = 0x1.197998p-40f;
    private static final float TINY = 0x1.4484cp-100f;

    /** The previous frame's frequencies, the interpolation's start (order 4). */
    final float[] previousLsf = new float[4];
    /** The last nine samples of the low band, the memory of its 10-tap measuring filter. */
    final float[] measureMemory = new float[9];
    /** The memory of the band's order-4 synthesis. */
    final float[] synthesisMemory = new float[4];
    /** The memory of the band's first-order output filter. */
    final float[] firMemory = new float[1];
    /** The last magnitude of the low band's excitation envelope. */
    final float[] envelope = new float[1];
    /** The band's last 48 samples, the start of the next packet. */
    final float[] tail = new float[DELAY];
    /** The band's noise generator. */
    final int[] seed = new int[1];
    /** The level of the last decoded block of 80 samples. */
    float lastLevel;
    /** The fading of the level while packets are lost; 1 after every decoded packet. */
    float decay;
    /** The last decoded subframe's envelope filter. */
    final float[] lastFilter = new float[5];
    /** The two allpass sections that merge the bands: each a 3-tap FIR memory, then a 2-pole IIR memory. */
    final float[] mergeMemory = new float[8];
    /** The memories of the cutoff's low-pass: two sections, each a 3-tap FIR then a 2-pole IIR. */
    final float[] lowpassMemory = new float[8];

    /** The envelope filters of the current frame, five floats per subframe (or per block, concealed). */
    final float[] filters = new float[4 * 5];
    /** The current frame's energy per block of 80 samples, as background noise remembers it. */
    final float[] blockEnergy = new float[4];

    private final Lsf lsf = new Lsf();
    private final float[] frameLsf = new float[4];
    private final float[] levels = new float[4];
    private final float[] measured = new float[9 + 320];
    private final float[] noise = new float[4 + 80];
    private final float[] magnitudes = new float[80];
    private final float[] impulse = new float[4 + 16];
    private final float[] response = new float[16];
    private final float[] sum = new float[1920];
    private final float[] difference = new float[1920];
    private final float[] fir = new float[1920];
    private final float[] stage = new float[320];

    void reset() {
        Arrays.fill(previousLsf, 0.0f);
        Arrays.fill(measureMemory, 0.0f);
        Arrays.fill(synthesisMemory, 0.0f);
        firMemory[0] = 0.0f;
        envelope[0] = 0.0f;
        Arrays.fill(tail, 0.0f);
        seed[0] = 0;
        lastLevel = 0.0f;
        decay = 0.0f;
        Arrays.fill(lastFilter, 0.0f);
        Arrays.fill(mergeMemory, 0.0f);
        Arrays.fill(lowpassMemory, 0.0f);
        Arrays.fill(filters, 0.0f);
        Arrays.fill(blockEnergy, 0.0f);
    }

    void copyFrom(Highband o) {
        System.arraycopy(o.previousLsf, 0, previousLsf, 0, 4);
        System.arraycopy(o.measureMemory, 0, measureMemory, 0, 9);
        System.arraycopy(o.synthesisMemory, 0, synthesisMemory, 0, 4);
        firMemory[0] = o.firMemory[0];
        envelope[0] = o.envelope[0];
        System.arraycopy(o.tail, 0, tail, 0, DELAY);
        seed[0] = o.seed[0];
        lastLevel = o.lastLevel;
        decay = o.decay;
        System.arraycopy(o.lastFilter, 0, lastFilter, 0, 5);
        System.arraycopy(o.mergeMemory, 0, mergeMemory, 0, 8);
        System.arraycopy(o.lowpassMemory, 0, lowpassMemory, 0, 8);
        System.arraycopy(o.filters, 0, filters, 0, filters.length);
        System.arraycopy(o.blockEnergy, 0, blockEnergy, 0, 4);
    }

    /**
     * Clears the frame's filters and block energies, as the module does before every frame at either rate.
     */
    void clearFrame() {
        Arrays.fill(filters, 0.0f);
        Arrays.fill(blockEnergy, 0.0f);
    }

    /**
     * Synthesizes one frame of the band.
     *
     * @param low the frame's low band after the output high-pass
     * @param lowOffset the index of its first sample
     * @param frameLength the frame length, 160 or 320
     * @param excitation the low band's excitation of the frame, from index 0
     * @param rec the frame's parameters (decoded frames)
     * @param decoded whether the frame was decoded from its parameters, rather than concealed or continued
     * @param lastComfortNoise whether the last decoded packet was comfort noise
     * @param lowBitrate whether the frame uses the low-bitrate layout
     * @param active whether the packet is coded as active
     * @param subframes the number of subframes
     * @param log2 the binary logarithm of the number of subframes, the interpolation index's shift
     * @param interpolation the arena address of the interpolation weights of the frame's layout
     * @param gain the band's gain: 1, or less after the LPC postfilter or a neural postfilter mode
     * @param out the packet's band; the frame goes at {@code outOffset}
     * @param outOffset the index of the frame's first sample
     */
    void frame(float[] low, int lowOffset, int frameLength, float[] excitation, FrameParameters rec, boolean decoded,
               boolean lastComfortNoise, boolean lowBitrate, boolean active, int subframes, int log2,
               int interpolation, float gain, float[] out, int outOffset) {
        var blocks = frameLength / 80;
        var lowEnergy = measure(low, lowOffset, frameLength);
        var type = rec.type;
        var lowRate = lowBitrate ? 1 : 0;
        if (decoded) {
            var codebook = Tables.i32(TableRoles.HIGHBAND_SECOND + 8 * type + 4 * lowRate + 44);
            for (var k = 0; k < 4; k++) {
                frameLsf[k] = Tables.f32(codebook + 4 * (k + 4 * rec.highband[1]));
            }
            lsf.interpolate(frameLsf, previousLsf, interpolation + 4 * (rec.interpolation << log2), subframes,
                    filters, null, 4);
            for (var s = 0; s < Math.max(subframes, 1); s++) {
                var c = 0x1.f5c29p-1f;
                for (var k = 1; k <= 4; k++) {
                    filters[5 * s + k] = c * filters[5 * s + k];
                    c = c * 0x1.f5c29p-1f;
                }
            }
            var four = blocks == 4 ? 16 : 0;
            var scale = Tables.f32(TableRoles.HIGHBAND_LEVEL_SCALE + 8 * type + four + 4 * lowRate);
            var gains = Tables.i32(TableRoles.HIGHBAND_FIRST + 4 * lowRate + 8 * type + four + 4)
                    + 4 * rec.highband[0] * blocks;
            for (var j = 0; j < blocks; j++) {
                var e = 0.0f;
                for (var n = 0; n < 80; n++) {
                    var v = measured[9 + 80 * j + n];
                    e = v * v + e;
                }
                var g = Musl.powf((Tables.f32(gains + 4 * j) * 0x1.99999ap-3f) + 1.0f, 5.0f);
                g = g < 2.0f ? g : 2.0f;
                e = (e / 80.0f) + EPSILON;
                var ratio = lowEnergy / e;
                var v = (scale * (float) (Float.floatToRawIntBits(ratio) - 1064866805)) + 0x1.fbc4ap+29f;
                levels[j] = (e * Float.intBitsToFloat(Libm.truncate(v))) * g;
            }
            lastLevel = levels[blocks - 1];
            System.arraycopy(filters, 5 * (subframes - 1), lastFilter, 0, 5);
        } else if (lastComfortNoise) {
            for (var s = 0; s < subframes; s++) {
                System.arraycopy(lastFilter, 0, filters, 5 * s, 5);
            }
            for (var j = 0; j < blocks; j++) {
                levels[j] = lastLevel;
            }
        } else {
            var d = decay;
            for (var j = 0; j < blocks; j++) {
                d = d * 0x1.99999ap-1f;
                levels[j] = d * lastLevel;
                filters[5 * j] = 1.0f;
                System.arraycopy(lastFilter, 1, filters, 5 * j + 1, 4);
            }
            decay = d;
        }
        synthesize(excitation, type, active, lowBitrate, blocks, subframes, gain, out, outOffset);
    }

    /**
     * Measures the low band's energy above its lower frequencies: the frame through the 10-tap filter, whose output
     * stays in {@link #measured} for the levels, and its mean power.
     */
    private float measure(float[] low, int lowOffset, int frameLength) {
        System.arraycopy(measureMemory, 0, measured, 0, 9);
        System.arraycopy(low, lowOffset, measured, 9, frameLength);
        for (var n = 0; n < frameLength; n++) {
            var acc = 0.0f;
            for (var k = 0; k < 10; k++) {
                acc = Tables.f32(TableRoles.HIGHBAND_MEASURE + 4 * k) * measured[9 + n - k] + acc;
            }
            fir[n] = acc;
        }
        System.arraycopy(measured, frameLength, measureMemory, 0, 9);
        System.arraycopy(fir, 0, measured, 9, frameLength);
        var e = 0.0f;
        for (var n = 0; n < frameLength; n++) {
            var v = measured[9 + n];
            e = v * v + e;
        }
        return (e / (float) frameLength) + EPSILON;
    }

    /** Shapes and scales the noise of each block of 80 samples into the band. */
    private void synthesize(float[] excitation, int type, boolean active, boolean lowBitrate, int blocks,
                            int subframes, float gain, float[] out, int outOffset) {
        var leak = type != 0 ? 0x1.e66666p-1f : 0x1.fced92p-1f;
        var plain = !active || type != 0;
        var gain2 = gain * gain;
        for (var j = 0; j < blocks; j++) {
            var at = outOffset + 80 * j;
            Filters.noise(noise, 4, 80, seed);
            if (active) {
                Filters.magnitudes(excitation, 80 * j, 80, leak, envelope, 0, magnitudes);
                for (var n = 0; n < 80; n++) {
                    noise[4 + n] = magnitudes[n] * noise[4 + n];
                }
            } else {
                envelope[0] = 0.0f;
            }
            var filter = 5 * ((j * subframes) / blocks);
            Arrays.fill(impulse, 0.0f);
            impulse[4] = 1.0f;
            Filters.synthesis4(impulse, 4, 16, filters, filter, impulse, 4);
            for (var i = 0; i < 16; i++) {
                var acc = 0.0f;
                for (var k = 0; k < 4; k++) {
                    acc = Tables.f32(TableRoles.HIGHBAND_SHAPE + 4 * k) * impulse[4 + i - k] + acc;
                }
                response[i] = acc;
            }
            var e = 0.0f;
            for (var i = 0; i < 16; i++) {
                var v = response[i];
                e = v * v + e;
            }
            var level = levels[j];
            var noiseEnergy = 0.0f;
            for (var n = 0; n < 80; n++) {
                var v = noise[4 + n];
                noiseEnergy = v * v + noiseEnergy;
            }
            var q = (float) Math.sqrt((level / (((e * noiseEnergy) / 80.0f) + EPSILON)) + TINY) * gain;
            for (var n = 0; n < 80; n++) {
                noise[4 + n] = q * noise[4 + n];
            }
            System.arraycopy(synthesisMemory, 0, noise, 0, 4);
            Filters.synthesis4(noise, 4, 80, filters, filter, noise, 4);
            System.arraycopy(noise, 80, synthesisMemory, 0, 4);
            if (lowBitrate) {
                System.arraycopy(noise, 4, out, at, 80);
                firMemory[0] = out[at + 79];
            } else {
                Filters.fir1(noise, 4, 80, Tables.f32(TableRoles.HIGHBAND_OUTPUT),
                        Tables.f32(TableRoles.HIGHBAND_OUTPUT + 4), firMemory, 0, out, at);
            }
            blockEnergy[j] = plain ? q * q : gain2 * (level / (e + EPSILON));
        }
    }

    /**
     * Applies the decoder's cutoff to a packet's band: 8000 clears it, 12000 low-passes it in blocks of at most 320
     * samples, other cutoffs leave it.
     *
     * @param band the band
     * @param length the number of samples
     * @param cutoff the cutoff in hertz
     */
    void cutoff(float[] band, int length, int cutoff) {
        if (cutoff == 8000) {
            Arrays.fill(band, 0, length, 0.0f);
            return;
        }
        if (cutoff != 12000) {
            return;
        }
        var chunk = Math.min(length, 320);
        var count = length / chunk;
        for (var c = 0; c < count; c++) {
            var at = chunk * c;
            var t = TableRoles.CUTOFF_LOWPASS;
            Filters.fir2(band, at, chunk, Tables.f32(t), Tables.f32(t + 4), Tables.f32(t + 8), lowpassMemory, 0,
                    stage, 0);
            Filters.iir2(stage, 0, chunk, Tables.f32(t + 36), Tables.f32(t + 40), lowpassMemory, 2, band, at);
            Filters.fir2(band, at, chunk, Tables.f32(t + 12), Tables.f32(t + 16), Tables.f32(t + 20),
                    lowpassMemory, 4, stage, 0);
            Filters.iir2(stage, 0, chunk, Tables.f32(t + 48), Tables.f32(t + 52), lowpassMemory, 6, band, at);
        }
    }

    /**
     * Merges the low band and the band into a 32 kHz signal: their sum and their difference each through an allpass
     * section, interleaved.
     *
     * @param low the low band
     * @param lowOffset the index of its first sample
     * @param band the band, from index 0
     * @param length the number of samples of each
     * @param out receives {@code 2 length} samples
     */
    void merge(float[] low, int lowOffset, float[] band, int length, float[] out) {
        for (var n = 0; n < length; n++) {
            sum[n] = low[lowOffset + n] + band[n];
        }
        allpass(sum, length, TableRoles.MERGE_ALLPASS_EVEN, 0, fir);
        for (var n = 0; n < length; n++) {
            difference[n] = low[lowOffset + n] - band[n];
        }
        allpass(difference, length, TableRoles.MERGE_ALLPASS_ODD, 4, sum);
        for (var n = 0; n < length; n++) {
            out[2 * n] = fir[n];
            out[2 * n + 1] = sum[n];
        }
    }

    /**
     * One allpass section: the 3-tap FIR {@code (c2, c1, 1)} then the 2-pole IIR {@code (c1, c2)} of the section's
     * coefficients {@code (1, c1, c2)}.
     */
    private void allpass(float[] x, int length, int coefficients, int memory, float[] y) {
        var c1 = Tables.f32(coefficients + 4);
        var c2 = Tables.f32(coefficients + 8);
        Filters.fir2(x, 0, length, c2, c1, 1.0f, mergeMemory, memory, y, 0);
        Filters.iir2(y, 0, length, c1, c2, mergeMemory, memory + 2, y, 0);
    }
}
