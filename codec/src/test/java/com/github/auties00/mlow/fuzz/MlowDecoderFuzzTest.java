package com.github.auties00.mlow.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.auties00.mlow.MlowDecoder;
import com.github.auties00.mlow.MlowDecoderOptions;
import com.github.auties00.mlow.MlowPackets;
import com.github.auties00.mlow.MlowToc;
import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Packet;

import java.util.Arrays;

/**
 * Fuzz targets of the MLow decoder's entry points, after Smalt's contract (its {@code tools/fuzz/README.md}): only a
 * {@link MediaException} may escape, and a call it rejects leaves the decoder as it was. Anything else escaping is a
 * finding: an unchecked exception, an {@link AssertionError} from the checks below, an {@link Error}.
 *
 * <p>{@link #calls} drives two decoders: the target gets every call, its twin only the calls the target accepted.
 * Every output of the two must be equal, so a rejected call that changed the target, or a state the checkpoints miss
 * (now and then the twin is replaced by a decoder with another history that took its state through
 * {@code copyFrom}), shows in a later call. Its input is a settings byte (output rate, postfilter mode, cutoff), then
 * commands: a byte whose low three bits pick the call and whose upper bits with the next byte give a length, and a
 * packet's bytes. A normal build replays the inputs under
 * {@code MlowDecoderFuzzTestInputs}; a fuzzing run mutates them.
 */
class MlowDecoderFuzzTest {
    private static final int[] RATES = {8000, 16000, 24000, 48000};
    private static final int[] CUTOFFS = {8000, 12000, 16000, 24000};
    /** The most commands one input runs. */
    private static final int MAX_COMMANDS = 64;
    /** The longest packet a command carries: past a CELT frame's 1275 bytes and a redundancy frame's. */
    private static final int MAX_PACKET = 2600;

    @FuzzTest(maxDuration = "60s")
    void calls(byte[] data) throws Exception {
        if (data.length < 1) {
            return;
        }
        var settings = data[0] & 0xFF;
        // the output channels from the input's length: stereo for odd lengths
        var builder = MlowDecoderOptions.builder().sampleRate(RATES[settings & 3]).postfilterMode((settings >> 2) & 7)
                .cutoff(CUTOFFS[(settings >> 5) & 3]).channels(1 + (data.length & 1));
        if ((settings & 0x80) != 0) {
            // Mode 7's thresholds with a sum that wraps.
            builder.neuralBitrate(Integer.MAX_VALUE).neuralMargin(2);
        }
        var options = builder.build();
        var target = new MlowDecoder(options);
        var twin = new MlowDecoder(options);
        var spare = new MlowDecoder(options);
        var rate = options.sampleRate();
        var unit = rate / 400;
        var channels = options.channels();
        var size = 3 * rate / 25 * channels;
        var a = new short[size + 7];
        var b = new short[size + 7];
        var fa = new float[size + 7];
        var fb = new float[size + 7];
        var at = 1;
        for (var command = 0; command < MAX_COMMANDS && at + 1 < data.length; command++) {
            var op = data[at] & 7;
            var length = (((data[at] & 0xF8) << 5) | (data[at + 1] & 0xFF)) % MAX_PACKET;
            at += 2;
            var end = Math.min(data.length, at + length);
            var packet = Arrays.copyOfRange(data, at, end);
            at = end;
            var span = unit * (1 + length % 48);
            var offset = length % 7;
            int n;
            try {
                n = call(target, op, packet, span, offset, a, fa);
            } catch (MediaException e) {
                continue;
            }
            var m = call(twin, op, packet, span, offset, b, fb);
            var values = n * channels;
            if (n != m || !Arrays.equals(a, offset, offset + values, b, offset, offset + values)
                    || !Arrays.equals(fa, offset, offset + values, fb, offset, offset + values)) {
                throw new AssertionError("the decoder and its twin diverged at command " + command);
            }
            if (command % 9 == 4) {
                // A checkpoint carries the whole state: the twin continues as the copy, which had another history
                // (none, or an older one), so a field copyFrom misses shows in a later call.
                spare.copyFrom(twin);
                var swap = twin;
                twin = spare;
                spare = swap;
            }
        }
    }

    /** Runs one command; returns the samples written. */
    private static int call(MlowDecoder decoder, int op, byte[] packet, int span, int offset, short[] pcm,
                            float[] floats) throws Exception {
        Arrays.fill(pcm, (short) 0);
        Arrays.fill(floats, 0.0f);
        switch (op) {
            case 0, 1 -> {
                if (packet.length == 0) {
                    return 0;
                }
                var n = op == 0 ? decoder.decode(packet, 0, packet.length, pcm, offset)
                        : decoder.decode(packet, 0, packet.length, floats, offset);
                if (n != MlowPackets.duration(packet, 0, packet.length, decoder.sampleRate())) {
                    throw new AssertionError("decode wrote another span than the packet's duration");
                }
                return n;
            }
            case 2, 3 -> {
                var n = op == 2 ? decoder.conceal(pcm, offset, span) : decoder.conceal(floats, offset, span);
                if (n != span) {
                    throw new AssertionError("concealment wrote another span");
                }
                return n;
            }
            case 4, 5 -> {
                if (packet.length == 0) {
                    return 0;
                }
                var n = op == 4 ? decoder.recover(packet, 0, packet.length, pcm, offset, span)
                        : decoder.recover(packet, 0, packet.length, floats, offset, span);
                if (n != span) {
                    throw new AssertionError("recovery wrote another span");
                }
                return n;
            }
            case 6 -> {
                decoder.decode(new Packet(0, packet, 0, 0, Packet.UNKNOWN_DURATION, true));
                return drain(decoder, floats, offset);
            }
            default -> {
                if (span % 2 == 0) {
                    decoder.conceal(span);
                    return drain(decoder, floats, offset);
                }
                decoder.reset();
                return 0;
            }
        }
    }

    /** Polls a decoder's pending blocks, copying their samples interleaved one block after the other. */
    private static int drain(MlowDecoder decoder, float[] out, int offset) throws Exception {
        var n = 0;
        AudioBuffer block;
        while ((block = decoder.poll()) != null) {
            var channels = block.channels();
            var copy = Math.min(block.frames(), (out.length - offset) / channels - n);
            for (var c = 0; c < channels; c++) {
                for (var i = 0; i < copy; i++) {
                    out[offset + (n + i) * channels + c] = block.plane(c)[i];
                }
            }
            n += copy;
        }
        return n;
    }

    @FuzzTest(maxDuration = "30s")
    void packets(byte[] data) throws Exception {
        if (data.length < 1) {
            return;
        }
        var toc = data[0] & 0xFF;
        MlowToc.mode(toc);
        MlowToc.codedRate(toc);
        MlowToc.frameDurationMicros(toc);
        MlowToc.channels(toc);
        MlowToc.isActive(toc);
        MlowPackets.isDtx(data, 0, data.length);
        try {
            MlowPackets.frames(data, 0, data.length);
        } catch (MediaException e) {
            return;
        }
        for (var rate : RATES) {
            try {
                var n = MlowPackets.duration(data, 0, data.length, rate);
                if (n <= 0 || n > 3 * rate / 25) {
                    throw new AssertionError("duration out of range: " + n);
                }
            } catch (MediaException e) {
                continue;
            }
        }
        try {
            MlowPackets.hasRedundancy(data, 0, data.length);
            MlowPackets.voiceActivity(data, 0, data.length);
        } catch (MediaException e) {
            return;
        }
    }
}
