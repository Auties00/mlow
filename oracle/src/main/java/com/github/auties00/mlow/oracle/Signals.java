/* Implements the oracle's synthetic signals, new for mlow (formant synthesis, SplitMix64). */
package com.github.auties00.mlow.oracle;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The synthetic inputs of the derivations: seeded, deterministic mono signals. There is no recorded speech.
 *
 * <p>A signal is named by a spec, {@code <kind> key=value ...}, for example {@code speech seed=1 seconds=4}. The
 * samples depend only on the spec and the rate: the generator uses its own SplitMix64 and {@link StrictMath}, so
 * the bytes are the same on every JVM and platform, and the manifest records their SHA-256. The kinds:
 * <ul>
 *   <li>{@code speech}: voiced segments (a glottal pulse train with pitch contours between 60 and 400 Hz, through
 *       four moving formant resonators), fricative noise, plosive bursts, pauses with near-silence, onsets and
 *       offsets, at varying levels;</li>
 *   <li>{@code tones}: pure and dual tones, linear and exponential sweeps, a square wave;</li>
 *   <li>{@code silence}: digital silence, one-LSB dither, noise at -60 dBFS;</li>
 *   <li>{@code noise}: white, pink and brown noise, and noise bursts;</li>
 *   <li>{@code ramp}: speech under a level ramp from -60 to -1 dBFS;</li>
 *   <li>{@code clip}: speech driven about 24 dB into clipping, DC offsets, full-scale square waves;</li>
 *   <li>{@code mixed}: abrupt and faded transitions between speech, silence, noise and tones;</li>
 *   <li>{@code spike}: the input of the spike ({@link SpikeSignal}), which drives the encoder into CELT at
 *       high bitrates; 16 kHz only.</li>
 * </ul>
 * Every kind takes {@code seed} (default 1) and {@code seconds} (default 4).
 *
 * <p>The formant targets are the classic Peterson and Barney vowel averages, and the pink noise is Paul Kellet's
 * published three-pole filter.
 *
 * <p>This class is thread-safe.
 */
public final class Signals {
    private static final double[][] VOWELS = {
            {730, 1090, 2440, 3400}, {270, 2290, 3010, 3500}, {300, 870, 2240, 3400}, {530, 1840, 2480, 3500},
            {570, 840, 2410, 3400}, {440, 1020, 2240, 3300}, {660, 1720, 2410, 3400}
    };
    private static final double[] BANDWIDTHS = {60, 90, 120, 150};

    private Signals() {
    }

    /**
     * Generates a signal.
     *
     * @param spec the signal spec
     * @param rate the sampling rate, in Hz
     * @return the samples
     * @throws IllegalArgumentException if the spec is malformed or names an unknown kind
     */
    public static short[] generate(String spec, int rate) {
        String[] f = spec.strip().split("\\s+");
        Map<String, String> p = new LinkedHashMap<>();
        for (int i = 1; i < f.length; i++) {
            int eq = f[i].indexOf('=');
            if (eq < 0) {
                throw new IllegalArgumentException("expected key=value: " + f[i]);
            }
            p.put(f[i].substring(0, eq), f[i].substring(eq + 1));
        }
        long seed = Long.parseLong(p.getOrDefault("seed", "1"));
        double seconds = Double.parseDouble(p.getOrDefault("seconds", "4"));
        int n = (int) StrictMath.round(seconds * rate);
        Rng rng = new Rng(seed);
        double[] x = switch (f[0]) {
            case "speech" -> speech(n, rate, rng);
            case "tones" -> tones(n, rate, rng);
            case "silence" -> silence(n, rate, rng);
            case "noise" -> noise(n, rate, rng);
            case "ramp" -> ramp(n, rate, rng);
            case "clip" -> clip(n, rate, rng);
            case "mixed" -> mixed(n, rate, rng);
            case "spike" -> {
                if (rate != SpikeSignal.RATE) {
                    throw new IllegalArgumentException("the spike signal is 16 kHz only");
                }
                yield null;
            }
            default -> throw new IllegalArgumentException("unknown signal kind " + f[0]);
        };
        if (x == null) {
            return SpikeSignal.generate(n, seed);
        }
        short[] out = new short[n];
        for (int i = 0; i < n; i++) {
            out[i] = quantize(x[i]);
        }
        return out;
    }

    /** Rounds half to even and clamps to 16 bits; the input is in units of full scale. */
    private static short quantize(double v) {
        double s = StrictMath.rint(v * 32768.0);
        return (short) StrictMath.max(-32768.0, StrictMath.min(32767.0, s));
    }

    /** SplitMix64: a fixed, documented generator, so the samples never depend on a JDK class. */
    private static final class Rng {
        private long state;

        Rng(long seed) {
            state = seed;
        }

        long next() {
            long z = (state += 0x9E3779B97F4A7C15L);
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            return z ^ (z >>> 31);
        }

        /** A uniform double in [0, 1). */
        double uniform() {
            return (next() >>> 11) * 0x1.0p-53;
        }

        double range(double lo, double hi) {
            return lo + (hi - lo) * uniform();
        }

        /** A uniform double in [-1, 1). */
        double signed() {
            return uniform() * 2 - 1;
        }

        int below(int bound) {
            return (int) (uniform() * bound);
        }
    }

    private static double db(double decibels) {
        return StrictMath.pow(10.0, decibels / 20.0);
    }

    /** A two-pole resonator with a time-varying centre frequency and a fixed bandwidth. */
    private static final class Resonator {
        private double y1;
        private double y2;

        double step(double x, double frequency, double bandwidth, int rate) {
            double r = StrictMath.exp(-StrictMath.PI * bandwidth / rate);
            double a1 = -2 * r * StrictMath.cos(2 * StrictMath.PI * frequency / rate);
            double a2 = r * r;
            double y = (1 - r) * x - a1 * y1 - a2 * y2;
            y2 = y1;
            y1 = y;
            return y;
        }
    }

    private static double envelope(int i, int length, int attack, int release) {
        if (i < attack) {
            return 0.5 - 0.5 * StrictMath.cos(StrictMath.PI * i / attack);
        }
        if (i >= length - release) {
            return 0.5 - 0.5 * StrictMath.cos(StrictMath.PI * (length - i) / release);
        }
        return 1;
    }

    private static double[] speech(int n, int rate, Rng rng) {
        double[] out = new double[n];
        int at = 0;
        double nyquistGuard = 0.45 * rate;
        while (at < n) {
            double choice = rng.uniform();
            int length;
            double level = db(rng.range(-30, -8));
            if (choice < 0.55) {
                length = (int) (rng.range(0.15, 0.6) * rate);
                double f0Start = rng.range(80, 300);
                double f0End = StrictMath.max(60, StrictMath.min(400, f0Start * rng.range(0.6, 1.5)));
                double[] from = VOWELS[rng.below(VOWELS.length)];
                double[] to = VOWELS[rng.below(VOWELS.length)];
                double vibrato = rng.range(4, 6);
                Resonator[] formants = {new Resonator(), new Resonator(), new Resonator(), new Resonator()};
                double phase = 0;
                double previous = 0;
                int attack = (int) (rng.range(0.01, 0.03) * rate);
                int release = (int) (rng.range(0.02, 0.06) * rate);
                for (int i = 0; i < length && at + i < n; i++) {
                    double t = (double) i / length;
                    double f0 = (f0Start + (f0End - f0Start) * t)
                            * (1 + 0.02 * StrictMath.sin(2 * StrictMath.PI * vibrato * i / rate));
                    phase += f0 / rate;
                    phase -= StrictMath.floor(phase);
                    double g;
                    if (phase < 0.4) {
                        g = 0.5 * (1 - StrictMath.cos(StrictMath.PI * phase / 0.4));
                    } else if (phase < 0.56) {
                        g = StrictMath.cos(StrictMath.PI * (phase - 0.4) / 0.32);
                    } else {
                        g = 0;
                    }
                    double excitation = (g - previous) * 4 + 0.02 * rng.signed();
                    previous = g;
                    double y = 0;
                    for (int k = 0; k < 4; k++) {
                        double fk = StrictMath.min(nyquistGuard, from[k] + (to[k] - from[k]) * t);
                        y += formants[k].step(excitation, fk, BANDWIDTHS[k], rate) * (k == 0 ? 1.0 : 0.7 / k);
                    }
                    out[at + i] = 3 * level * y * envelope(i, length, attack, release);
                }
            } else if (choice < 0.7) {
                length = (int) (rng.range(0.06, 0.25) * rate);
                double centre = StrictMath.min(nyquistGuard, rng.range(3500, 6500));
                Resonator shape = new Resonator();
                int ramp = (int) (0.015 * rate);
                for (int i = 0; i < length && at + i < n; i++) {
                    out[at + i] = 2 * level * shape.step(rng.signed(), centre, 1800, rate)
                            * envelope(i, length, ramp, ramp);
                }
            } else if (choice < 0.85) {
                length = (int) (rng.range(0.1, 0.4) * rate);
                boolean digital = rng.uniform() < 0.5;
                for (int i = 0; i < length && at + i < n; i++) {
                    out[at + i] = digital ? 0 : db(-70) * rng.signed();
                }
            } else if (choice < 0.9) {
                int gap = (int) (0.03 * rate);
                length = gap + (int) (rng.range(0.01, 0.03) * rate);
                for (int i = gap; i < length && at + i < n; i++) {
                    out[at + i] = level * 2 * rng.signed() * StrictMath.exp(-6.0 * (i - gap) / (length - gap));
                }
            } else {
                length = (int) (rng.range(0.1, 0.3) * rate);
                double f0 = rng.range(90, 220);
                Resonator fricative = new Resonator();
                Resonator formant = new Resonator();
                double centre = StrictMath.min(nyquistGuard, rng.range(3000, 5000));
                int ramp = (int) (0.02 * rate);
                for (int i = 0; i < length && at + i < n; i++) {
                    double pulse = StrictMath.sin(2 * StrictMath.PI * f0 * i / rate) > 0.95 ? 1 : 0;
                    double y = formant.step(pulse, 500, 100, rate) + 0.5 * fricative.step(rng.signed(), centre, 1500,
                            rate);
                    out[at + i] = 2 * level * y * envelope(i, length, ramp, ramp);
                }
            }
            at += length;
        }
        return out;
    }

    private static double[] tones(int n, int rate, Rng rng) {
        double[] out = new double[n];
        int segment = rate / 2;
        double top = StrictMath.min(7000, 0.45 * rate);
        double phase = 0;
        for (int start = 0, k = 0; start < n; start += segment, k++) {
            int kind = k % 6;
            double f1 = StrictMath.exp(rng.range(StrictMath.log(80), StrictMath.log(top)));
            double f2 = StrictMath.exp(rng.range(StrictMath.log(80), StrictMath.log(top)));
            double level = db(rng.range(-24, -6));
            for (int i = 0; i < segment && start + i < n; i++) {
                double t = (double) i / segment;
                double v;
                switch (kind) {
                    case 0 -> {
                        phase += f1 / rate;
                        v = StrictMath.sin(2 * StrictMath.PI * phase);
                    }
                    case 1 -> {
                        phase += f1 / rate;
                        v = 0.5 * StrictMath.sin(2 * StrictMath.PI * phase)
                                + 0.5 * StrictMath.sin(2 * StrictMath.PI * f2 * i / rate);
                    }
                    case 2 -> {
                        phase += (100 + (top - 100) * t) / rate;
                        v = StrictMath.sin(2 * StrictMath.PI * phase);
                    }
                    case 3 -> {
                        phase += 100 * StrictMath.pow(top / 100, t) / rate;
                        v = StrictMath.sin(2 * StrictMath.PI * phase);
                    }
                    case 4 -> v = StrictMath.sin(2 * StrictMath.PI * 200.0 * i / rate) >= 0 ? 0.25 : -0.25;
                    default -> v = i < segment / 5 ? 0 : StrictMath.sin(2 * StrictMath.PI * 1000.0 * i / rate);
                }
                phase -= StrictMath.floor(phase);
                out[start + i] = level * v * envelope(i, segment, rate / 200, rate / 200);
            }
        }
        return out;
    }

    private static double[] silence(int n, int rate, Rng rng) {
        double[] out = new double[n];
        int quarter = n / 4;
        for (int i = 0; i < n; i++) {
            int part = StrictMath.min(3, i / StrictMath.max(1, quarter));
            out[i] = switch (part) {
                case 1 -> (rng.uniform() - rng.uniform()) / 32768.0;
                case 2 -> db(-60) * rng.signed();
                default -> 0;
            };
        }
        return out;
    }

    private static double[] noise(int n, int rate, Rng rng) {
        double[] out = new double[n];
        int quarter = StrictMath.max(1, n / 4);
        double b0 = 0;
        double b1 = 0;
        double b2 = 0;
        double brown = 0;
        int burst = rate / 20;
        for (int i = 0; i < n; i++) {
            double w = rng.signed();
            int part = StrictMath.min(3, i / quarter);
            out[i] = switch (part) {
                case 0 -> db(-20) * w;
                case 1 -> {
                    b0 = 0.99765 * b0 + w * 0.0990460;
                    b1 = 0.96300 * b1 + w * 0.2965164;
                    b2 = 0.57000 * b2 + w * 1.0526913;
                    yield db(-20) * 0.3 * (b0 + b1 + b2 + w * 0.1848);
                }
                case 2 -> {
                    brown = 0.995 * brown + 0.05 * w;
                    yield db(-14) * brown;
                }
                default -> (i / burst) % 2 == 0 ? db(-16) * w : 0;
            };
        }
        return out;
    }

    private static double[] ramp(int n, int rate, Rng rng) {
        double[] x = speech(n, rate, rng);
        double peak = 1e-9;
        for (double v : x) {
            peak = StrictMath.max(peak, StrictMath.abs(v));
        }
        for (int i = 0; i < n; i++) {
            x[i] = x[i] / peak * db(-60 + 59.0 * i / StrictMath.max(1, n - 1));
        }
        return x;
    }

    private static double[] clip(int n, int rate, Rng rng) {
        double[] x = speech(n, rate, rng);
        int quarter = StrictMath.max(1, n / 4);
        for (int i = 0; i < n; i++) {
            int part = StrictMath.min(3, i / quarter);
            x[i] = switch (part) {
                case 0 -> StrictMath.max(-1, StrictMath.min(1, x[i] * db(12) * 4));
                case 1 -> 0.25 + 0.2 * StrictMath.sin(2 * StrictMath.PI * 300.0 * i / rate);
                case 2 -> StrictMath.sin(2 * StrictMath.PI * 150.0 * i / rate) >= 0 ? 1 : -1;
                default -> i % (rate / 2) < rate / 4 ? -1 : x[i];
            };
        }
        return x;
    }

    private static double[] mixed(int n, int rate, Rng rng) {
        double[] s = speech(n, rate, rng);
        double[] w = noise(n, rate, rng);
        double[] t = tones(n, rate, rng);
        double[] out = new double[n];
        int sixth = StrictMath.max(1, n / 6);
        int fade = rate / 10;
        for (int i = 0; i < n; i++) {
            int part = StrictMath.min(5, i / sixth);
            int local = i - part * sixth;
            double in = StrictMath.min(1, (double) local / fade);
            out[i] = switch (part) {
                case 0 -> s[i];
                case 1 -> 0;
                case 2 -> w[i] * in;
                case 3 -> t[i];
                case 4 -> s[i] * 2;
                default -> db(-66) * rng.signed();
            };
        }
        return out;
    }
}
