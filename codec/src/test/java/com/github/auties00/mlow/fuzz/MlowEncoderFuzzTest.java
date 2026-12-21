package com.github.auties00.mlow.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.auties00.mlow.MlowDecoder;
import com.github.auties00.mlow.MlowEncodeResult;
import com.github.auties00.mlow.MlowEncoder;
import com.github.auties00.mlow.MlowEncoderOptions;
import com.github.auties00.mlow.MlowPackets;
import com.github.auties00.mlow.MlowToc;
import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Packet;

import java.util.Arrays;

/**
 * Fuzz target of the MLow encoder's entry points, after Smalt's contract (its {@code tools/fuzz/README.md}): only
 * the documented argument and state exceptions ({@link IllegalArgumentException}, {@link IllegalStateException},
 * {@link IndexOutOfBoundsException}) and {@link InterruptedException} may end a call, and a call they end leaves the
 * encoder as it was. Anything else escaping is a finding: another exception, an {@link AssertionError} from the
 * checks below, an {@link Error}.
 *
 * <p>{@link #calls} drives two encoders: the target gets every call, its twin only the calls the target accepted.
 * Every packet, result and final range of the two must be equal, so a rejected or interrupted call that changed the
 * target, or a state the checkpoints miss (now and then the twin is replaced by an encoder with another history that
 * took its state through {@code copyFrom}), shows in a later call. Every packet must carry a table of contents that
 * matches the options and the result, and must decode. Interrupts come before a call (which must then throw and have
 * no effect) or from another thread at any time (a call they end is made again). The input is three settings bytes
 * (frame duration, complexity, DTX, in-band FEC, bitrate, loss), then commands: a byte whose low four bits pick the
 * call, two bytes of length, and that many bytes of payload (samples, setter values). A normal build replays the
 * inputs under {@code MlowEncoderFuzzTestInputs}; a fuzzing run mutates them.
 */
class MlowEncoderFuzzTest {
    private static final int[] DURATIONS = {10, 20, 60, 120};
    private static final int[] RATES = {16000, 48000, 8000, 24000, 12000};
    /** The most commands one input runs. */
    private static final int MAX_COMMANDS = 48;

    /** A call that may be interrupted. */
    private interface Call<T> {
        T run() throws Exception;
    }

    @FuzzTest(maxDuration = "60s")
    void calls(byte[] data) throws Exception {
        if (data.length < 3) {
            return;
        }
        var settings = data[0] & 0xFF;
        var rate = data[1] & 0xFF;
        // the input rate from the top bits of the loss byte: 16 kHz below 32
        var builder = MlowEncoderOptions.builder().sampleRate(RATES[((data[2] & 0xFF) >> 5) % RATES.length])
                .frameDurationMillis(DURATIONS[settings & 3])
                .complexity(((settings >> 2) & 15) % 11).dtx((settings & 0x40) != 0).inbandFec((settings & 0x80) != 0)
                .packetLossPercent((data[2] & 0xFF) % 101)
                // stereo input for odd lengths
                .channels(1 + (data.length & 1));
        if (rate != 0) {
            builder.bitrate(Math.min(51000, 300 + 200 * rate));
        } else if ((data.length & 1) != 0 && RATES[((data[2] & 0xFF) >> 5) % RATES.length] == 48000) {
            // stereo at 48 kHz takes an explicit bitrate
            builder.bitrate(40000);
        }
        var options = builder.build();
        var target = new MlowEncoder(options);
        var twin = new MlowEncoder(options);
        var spare = new MlowEncoder(options.toBuilder().complexity(10).dtx(true).build());
        var other = new MlowEncoder(options.toBuilder()
                .frameDurationMillis(DURATIONS[(settings + 1) & 3]).build());
        var scratch = new MlowEncoder(options.toBuilder().complexity(0).bitrate(6000).build());
        var decoder = new MlowDecoder();
        var channels = options.channels();
        var layout = channels == 2 ? ChannelLayout.STEREO : ChannelLayout.MONO;
        // interleaved samples per frame
        var frame = target.frameSize() * channels;
        var a = new byte[1400];
        var b = new byte[1400];
        Thread interrupter = null;
        try {
            var at = 3;
            for (var command = 0; command < MAX_COMMANDS && at + 2 < data.length; command++) {
                var op = data[at] & 15;
                var flags = (data[at] & 0xFF) >> 4;
                var length = ((data[at + 1] & 0xFF) << 8 | (data[at + 2] & 0xFF)) % 8192;
                at += 3;
                var end = Math.min(data.length, at + length);
                var payload = Arrays.copyOfRange(data, at, end);
                at = end;
                var offset = length % 7;
                var shorts = shorts(payload, offset + frame);
                var floats = floats(payload, offset + frame, flags);
                var maxBytes = (flags & 8) != 0 ? length % 48 : 1276 + offset;
                var t = target;
                var w = twin;
                switch (op) {
                    case 0, 1 -> {
                        MlowEncodeResult r;
                        try {
                            r = retry(() -> op == 0 ? t.encode(shorts, offset, a, 3, maxBytes)
                                    : t.encode(floats, offset, a, 3, maxBytes));
                        } catch (IllegalArgumentException | IllegalStateException | IndexOutOfBoundsException e) {
                            continue;
                        }
                        var s = retry(() -> op == 0 ? w.encode(shorts, offset, b, 3, maxBytes)
                                : w.encode(floats, offset, b, 3, maxBytes));
                        if (r != s || !Arrays.equals(a, 3, 3 + r.bytes(), b, 3, 3 + s.bytes())
                                || t.finalRange() != w.finalRange()) {
                            throw new AssertionError("the encoder and its twin diverged at command " + command);
                        }
                        check(Arrays.copyOfRange(a, 3, 3 + r.bytes()), r, options, decoder);
                    }
                    case 2 -> {
                        var n = payload.length / 2 / channels;
                        var block = new AudioBuffer(layout, options.sampleRate(), Math.max(1, n));
                        var values = floats(payload, n * channels, flags);
                        for (var c = 0; c < channels; c++) {
                            for (var i = 0; i < n; i++) {
                                block.plane(c)[i] = values[i * channels + c];
                            }
                        }
                        block.setFrames(n);
                        try {
                            retry(() -> {
                                t.encode(block);
                                return null;
                            });
                        } catch (IllegalStateException e) {
                            continue;
                        }
                        retry(() -> {
                            w.encode(block);
                            return null;
                        });
                    }
                    case 3 -> drain(t, w, options, decoder, command);
                    case 4 -> {
                        retry(() -> {
                            t.finish();
                            return null;
                        });
                        retry(() -> {
                            w.finish();
                            return null;
                        });
                    }
                    case 5 -> {
                        var which = payload.length > 0 ? payload[0] & 0xFF : 0;
                        var value = payload.length > 2 ? (short) ((payload[1] & 0xFF) << 8 | (payload[2] & 0xFF))
                                : length;
                        try {
                            set(t, which, value);
                        } catch (IllegalArgumentException | IllegalStateException e) {
                            // a value out of range, or the automatic bitrate of stereo at 48 kHz
                            continue;
                        }
                        set(w, which, value);
                    }
                    case 6 -> {
                        try {
                            t.reset();
                        } catch (IllegalStateException e) {
                            continue;
                        }
                        w.reset();
                    }
                    case 7 -> {
                        // An interrupt before the call: it throws (after any argument or state exception) and has
                        // no effect.
                        Thread.currentThread().interrupt();
                        try {
                            switch (length % 5) {
                                case 0 -> t.encode(shorts, offset, a, 3, maxBytes);
                                case 1 -> t.encode(floats, offset, a, 3, maxBytes);
                                case 2 -> t.encode(new AudioBuffer(layout, options.sampleRate(), 16));
                                case 3 -> t.poll();
                                default -> t.finish();
                            }
                            throw new AssertionError("an interrupted call went on at command " + command);
                        } catch (InterruptedException | IllegalArgumentException | IllegalStateException
                                 | IndexOutOfBoundsException e) {
                            // An argument or state exception comes first and leaves the interrupt pending.
                            Thread.interrupted();
                        }
                    }
                    case 8 -> {
                        spare.copyFrom(twin);
                        var swap = twin;
                        twin = spare;
                        spare = swap;
                    }
                    case 9 -> {
                        var bits = payload.length >= 8 ? java.nio.ByteBuffer.wrap(payload).getLong() : length * 13L;
                        try {
                            t.setTargetBitrate(bits);
                        } catch (IllegalArgumentException e) {
                            continue;
                        }
                        w.setTargetBitrate(bits);
                    }
                    case 10 -> {
                        if (interrupter == null || !interrupter.isAlive()) {
                            var main = Thread.currentThread();
                            var delay = (length % 4000) * 1000L;
                            interrupter = Thread.ofPlatform().start(() -> {
                                java.util.concurrent.locks.LockSupport.parkNanos(delay);
                                main.interrupt();
                            });
                        }
                    }
                    case 11 -> {
                        try {
                            t.copyFrom(other);
                            throw new AssertionError("copyFrom accepted another frame duration");
                        } catch (IllegalArgumentException e) {
                            continue;
                        }
                    }
                    default -> {
                        // A round trip through an encoder of another history leaves the target as it was.
                        scratch.copyFrom(t);
                        t.copyFrom(scratch);
                    }
                }
            }
            var t = target;
            var w = twin;
            retry(() -> {
                t.finish();
                return null;
            });
            retry(() -> {
                w.finish();
                return null;
            });
            drain(t, w, options, decoder, MAX_COMMANDS);
        } finally {
            while (interrupter != null) {
                try {
                    interrupter.join();
                    interrupter = null;
                } catch (InterruptedException e) {
                    continue;
                }
            }
            Thread.interrupted();
        }
    }

    /** Polls both encoders until they have no packet, comparing every packet. */
    private static void drain(MlowEncoder target, MlowEncoder twin, MlowEncoderOptions options, MlowDecoder decoder,
                              int command) throws Exception {
        while (true) {
            var p = retry(target::poll);
            var q = retry(twin::poll);
            if (p == null || q == null) {
                if (p != q) {
                    throw new AssertionError("one encoder had a packet more at command " + command);
                }
                return;
            }
            if (!Arrays.equals(p.data(), q.data()) || p.pts() != q.pts() || p.duration() != q.duration()
                    || target.finalRange() != twin.finalRange()) {
                throw new AssertionError("polled packets diverged at command " + command);
            }
            if (p.duration() != target.frameSize() || p.pts() % target.frameSize() != 0 || !p.keyframe()) {
                throw new AssertionError("packet timing " + p);
            }
            var data = p.data();
            var kind = data.length == 1 ? MlowEncodeResult.Kind.NONE
                    : MlowToc.isComfortNoise(data[0]) ? MlowEncodeResult.Kind.COMFORT_NOISE
                    : MlowEncodeResult.Kind.NORMAL;
            check(data, new MlowEncodeResult(data.length, kind,
                    kind == MlowEncodeResult.Kind.NORMAL && MlowToc.voiceActivity(data[0])), options, decoder);
        }
    }

    /** Checks a packet's table of contents against the options and the result, and decodes it. */
    private static void check(byte[] packet, MlowEncodeResult result, MlowEncoderOptions options, MlowDecoder decoder)
            throws Exception {
        var toc = packet[0] & 0xFF;
        var ms = options.frameDurationMillis();
        var coded = options.sampleRate() > 16000 ? 32000 : 16000;
        if (MlowToc.isCelt(toc) || MlowToc.isMultiframe(toc) || MlowToc.codedRate(toc) != coded
                || MlowToc.channels(toc) > options.channels() || MlowToc.frameDurationMicros(toc) != ms * 1000) {
            throw new AssertionError("table of contents " + toc + " of a " + ms + " ms encoder");
        }
        switch (result.kind()) {
            case NONE -> {
                if ((toc & 0xC2) != 0) {
                    throw new AssertionError("a one-byte packet with flags " + toc);
                }
            }
            case COMFORT_NOISE -> {
                if (!MlowToc.isComfortNoise(toc) || MlowToc.voiceActivity(toc)) {
                    throw new AssertionError("comfort noise with " + toc);
                }
            }
            case NORMAL -> {
                if (MlowToc.isComfortNoise(toc) || MlowToc.voiceActivity(toc) != result.voiceActivity()) {
                    throw new AssertionError("a coded frame with " + toc + " for " + result);
                }
            }
        }
        try {
            if (MlowPackets.duration(packet, 0, packet.length, 16000) != ms * 16) {
                throw new AssertionError("packet duration");
            }
            var pcm = new short[1920];
            if (retry(() -> decoder.decode(packet, 0, packet.length, pcm, 0)) != ms * 16) {
                throw new AssertionError("decoded duration");
            }
        } catch (MediaException e) {
            throw new AssertionError("a packet the decoder refuses", e);
        }
    }

    /** Applies one live setter, the value possibly out of range. */
    private static void set(MlowEncoder e, int which, int value) {
        switch (which % 14) {
            case 0 -> e.setBitrate(value);
            case 1 -> e.setAutomaticBitrate();
            case 2 -> e.setComplexity(value);
            case 3 -> e.setInbandFec(value % 2 != 0);
            case 4 -> e.setPacketLossPercent(value);
            case 5 -> e.setFecBitrate(value);
            case 6 -> e.setDtx(value % 2 != 0);
            case 7 -> e.setDtxHangoverMillis(value);
            case 8 -> e.setVadThreshold(value);
            case 9 -> e.setVadNonBinary(value);
            case 10 -> e.setVadHighpassSharpness(value);
            case 11 -> e.setSpeechActivityFlatness(value % 2 != 0);
            case 12 -> e.setSubframeImportance(value);
            default -> e.setBitrate(Math.floorMod(value, 51000) + 1);
        }
    }

    /** Makes a call again while an interrupt from another thread ends it. */
    private static <T> T retry(Call<T> call) throws Exception {
        while (true) {
            try {
                return call.run();
            } catch (InterruptedException e) {
                continue;
            }
        }
    }

    /** Reads 16-bit samples, little-endian, from the payload; zeros past its end. */
    private static short[] shorts(byte[] payload, int count) {
        var out = new short[count];
        for (var i = 0; i < count && 2 * i + 1 < payload.length; i++) {
            out[i] = (short) ((payload[2 * i] & 0xFF) | payload[2 * i + 1] << 8);
        }
        return out;
    }

    /** Reads float samples: the 16-bit samples times {@code 2^-15}, scaled by the command's flags. */
    private static float[] floats(byte[] payload, int count, int flags) {
        var scale = switch (flags & 7) {
            case 1 -> 4.0f;
            case 2 -> 1e-5f;
            case 3 -> Float.NaN;
            case 4 -> 1e6f;
            default -> 1.0f;
        };
        var shorts = shorts(payload, count);
        var out = new float[count];
        for (var i = 0; i < count; i++) {
            var x = shorts[i] * 0x1p-15f;
            if (scale != scale) {
                out[i] = i == 11 ? Float.NaN : x;
            } else {
                out[i] = i % 97 == 5 ? x : x * scale;
            }
        }
        return out;
    }
}
