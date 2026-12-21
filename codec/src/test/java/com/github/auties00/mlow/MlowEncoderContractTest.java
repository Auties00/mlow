package com.github.auties00.mlow;

import com.github.auties00.mlow.fixtures.FixtureStream;
import com.github.auties00.mlow.testkit.CopiedState;
import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.testkit.io.TimedInterrupts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Holds {@link MlowEncoder} to the codec contracts that do not depend on the module's output: a {@code copyFrom}
 * checkpoint copies every field of the state and makes any encoder, whatever it coded before and whatever its
 * settings, continue exactly as the original; {@link MlowEncoder#reset()} makes any encoder code as a new one with the
 * same live settings; a call interrupted from another thread at any moment has no effect, and its retry gives the same
 * packet. The encoders code the committed streams' input with their settings changing between packets.
 */
@DisplayName("MlowEncoder contracts")
class MlowEncoderContractTest {
    /** A coding run: options, input, and settings changed before some packets. */
    record Run(String name, MlowEncoderOptions options, short[] input, int packets) {
        @Override
        public String toString() {
            return name;
        }

        /** Changes live settings before some packets, as an application does. */
        void schedule(MlowEncoder encoder, int packet) {
            switch (packet % 17) {
                case 4 -> encoder.setBitrate(9000 + 1000 * (packet % 7));
                case 8 -> encoder.setComplexity(packet % 11);
                case 11 -> {
                    encoder.setInbandFec(packet % 2 == 0);
                    encoder.setPacketLossPercent(packet % 25);
                }
                case 14 -> encoder.setDtx(packet % 3 != 0);
                case 16 -> encoder.setAutomaticBitrate();
                default -> {
                }
            }
        }
    }

    static Stream<Run> runs() throws Exception {
        return Stream.of(
                run("wa-default-speech", MlowEncoderOptions.defaults()),
                run("fec-speech", MlowEncoderOptions.builder().complexity(9).inbandFec(true).packetLossPercent(10)
                        .bitrate(16000).build()),
                run("wb16k-speech-dtx", MlowEncoderOptions.builder().frameDurationMillis(20).complexity(10).dtx(true)
                        .build()),
                run("wb16k-speech-cx1", MlowEncoderOptions.builder().frameDurationMillis(120).complexity(4).build()),
                run("f10-wb-speech", MlowEncoderOptions.builder().frameDurationMillis(10).complexity(7).build()),
                run("swb48k-speech-dtx", MlowEncoderOptions.builder().sampleRate(48000).complexity(9).dtx(true)
                        .bitrate(16000).build()),
                run("stereo-wb16k", MlowEncoderOptions.builder().channels(2).frameDurationMillis(20).complexity(9)
                        .dtx(true).inbandFec(true).packetLossPercent(10).bitrate(32000).build()));
    }

    private static Run run(String recipe, MlowEncoderOptions options) throws Exception {
        var input = FixtureStream.load(recipe).input();
        var frame = options.sampleRate() / 1000 * options.frameDurationMillis() * options.channels();
        return new Run(recipe + " " + options.frameDurationMillis() + " ms", options, input, input.length / frame);
    }

    /** One coded packet: bytes, kind, activity and final range. */
    private static String packet(MlowEncoder encoder, MlowEncodeResult result, byte[] out) {
        return Arrays.toString(Arrays.copyOf(out, result.bytes())) + " " + result.kind() + " "
                + result.voiceActivity() + " " + encoder.finalRange();
    }

    /** Codes packets {@code from} to {@code to} (excluded) with the run's schedule. */
    private static List<String> code(MlowEncoder encoder, Run run, int from, int to) throws Exception {
        var out = new byte[MlowEncoder.maxPacketBytes()];
        var frame = encoder.frameSize() * encoder.options().channels();
        var packets = new ArrayList<String>();
        for (var p = from; p < to; p++) {
            run.schedule(encoder, p);
            var result = encoder.encode(run.input(), p * frame, out, 0, out.length);
            packets.add(packet(encoder, result, out));
        }
        return packets;
    }

    /** The options of {@link #dirty}: the run's frame duration, other settings. */
    private static MlowEncoderOptions dirtyOptions(Run run) {
        return run.options().toBuilder().complexity(2).dtx(!run.options().dtx()).inbandFec(!run.options().inbandFec())
                .packetLossPercent(40).bitrate(7000).build();
    }

    /** The live settings {@link #dirty} leaves after its options. */
    private static void dirtySettings(MlowEncoder encoder) {
        encoder.setVadThreshold(18);
        encoder.setSubframeImportance(250);
        encoder.setDtxHangoverMillis(150);
    }

    /** An encoder of the run's frame duration that coded other input with other settings. */
    private static MlowEncoder dirty(Run run) throws Exception {
        var encoder = new MlowEncoder(dirtyOptions(run));
        var frame = encoder.frameSize() * encoder.options().channels();
        var noise = new short[frame * 7];
        var seed = 12345L;
        for (var i = 0; i < noise.length; i++) {
            seed = seed * 6364136223846793005L + 1442695040888963407L;
            noise[i] = (short) (seed >>> 52);
        }
        var out = new byte[MlowEncoder.maxPacketBytes()];
        for (var p = 0; p < 7; p++) {
            encoder.setVadThreshold(p * 3);
            encoder.encode(noise, p * frame, out, 0, out.length);
        }
        dirtySettings(encoder);
        return encoder;
    }

    @Nested
    @DisplayName("checkpoints")
    class Checkpoints {
        /**
         * The pull path's buffer, which copyFrom copies as its content from its first sample ({@code fifo},
         * {@code head} and {@code tail}); the buffered test checks it through buffered samples.
         */
        static final Set<String> PULL = Set.of("MlowEncoder.fifo", "MlowEncoder.head", "MlowEncoder.tail");

        /**
         * Values inside the scratch objects that every instance holds unchanged: the FFT's twiddles and factors, which
         * the constructor computes, and the subframe encoder's impulse response, whose first 16 samples are a synthesis
         * memory that stays zero (the rest is written before it is read). The scratch test leaves them alone.
         */
        static final Set<String> CONSTANTS = Set.of("Pffft.twiddle", "Pffft.ifac", "SubframeEncoder.impulse");

        /**
         * The fields copyFrom leaves alone as scratch memory. The scratch test shows that the encoder does not read
         * them before writing them.
         */
        static final Set<String> SCRATCH = Set.of(
                "ChannelEncoder.mixed", "ChannelEncoder.vadInput",
                "Excitation.correlation", "Excitation.magnitude", "Excitation.noise", "Excitation.noise2",
                "Excitation.projection", "Excitation.scratch", "Excitation.shaped", "Excitation.taps",
                "Excitation.transformed", "Excitation.weights",
                "ExcitationStage.encoder", "ExcitationStage.in",
                "FrameEncoder.analysisOrder", "FrameEncoder.autocorrelation", "FrameEncoder.bits",
                "FrameEncoder.bitsScratch", "FrameEncoder.complexityBlock", "FrameEncoder.contourScratch",
                "FrameEncoder.frameLength", "FrameEncoder.frameMs", "FrameEncoder.frameStart", "FrameEncoder.frames",
                "FrameEncoder.highband", "FrameEncoder.input", "FrameEncoder.kernel", "FrameEncoder.lookaheadMemory",
                "FrameEncoder.lowBitrate", "FrameEncoder.lpcAnalysis", "FrameEncoder.lsfQuantizer",
                "FrameEncoder.lsfResult", "FrameEncoder.lsfWeights", "FrameEncoder.packetMs",
                "FrameEncoder.prediction", "FrameEncoder.quantizedLsf", "FrameEncoder.record",
                "FrameEncoder.resampled", "FrameEncoder.residualStart", "FrameEncoder.reversed",
                "FrameEncoder.segmentsPerSubframe", "FrameEncoder.spectrum", "FrameEncoder.splitHigh",
                "FrameEncoder.splitMemory", "FrameEncoder.subframeCount", "FrameEncoder.subframeLength",
                "FrameEncoder.subframeLpc", "FrameEncoder.taps", "FrameEncoder.units", "FrameEncoder.windowed",
                "HighbandAnalysis.autocorrelation", "HighbandAnalysis.even", "HighbandAnalysis.filtered",
                "HighbandAnalysis.highEnergy", "HighbandAnalysis.lags", "HighbandAnalysis.levels",
                "HighbandAnalysis.lowEnergy", "HighbandAnalysis.lpc", "HighbandAnalysis.odd",
                "HighbandAnalysis.power", "HighbandAnalysis.windowed",
                "MlowEncoder.packetBuffer",
                "PacketEncoder.ec", "PacketEncoder.floatInput", "PacketEncoder.frameFloat",
                "PacketEncoder.frameShort", "PacketEncoder.info",
                "ParameterEncoder.counts", "ParameterEncoder.positions",
                "PitchAnalysis.bandMask", "PitchAnalysis.bandMax", "PitchAnalysis.bestBand",
                "PitchAnalysis.contourCandidates", "PitchAnalysis.energyScratch", "PitchAnalysis.filterMemory",
                "PitchAnalysis.harmonicScratch", "PitchAnalysis.harmonics", "PitchAnalysis.lagCandidates",
                "PitchAnalysis.lagSum", "PitchAnalysis.modelScore", "PitchAnalysis.models", "PitchAnalysis.scratch",
                "PitchAnalysis.share", "PitchAnalysis.tournament", "PitchAnalysis.weighted", "PitchAnalysis.work",
                "ResamplerState.scratchDownFir", "ResamplerState.scratchIirFir",
                "TonalityAnalysis.bandLog2", "TonalityAnalysis.bandLogE", "TonalityAnalysis.bandTonality",
                "TonalityAnalysis.bfcc", "TonalityAnalysis.downmixed", "TonalityAnalysis.features",
                "TonalityAnalysis.fftIn", "TonalityAnalysis.fftOut", "TonalityAnalysis.fftScratch",
                "TonalityAnalysis.gateH", "TonalityAnalysis.gateR", "TonalityAnalysis.gateZ",
                "TonalityAnalysis.layerOut", "TonalityAnalysis.leakFrom", "TonalityAnalysis.leakTo",
                "TonalityAnalysis.masked", "TonalityAnalysis.midE", "TonalityAnalysis.noisiness",
                "TonalityAnalysis.probs", "TonalityAnalysis.repeated", "TonalityAnalysis.resetState",
                "TonalityAnalysis.tonality", "TonalityAnalysis.tonality2",
                "Vad.bands", "Vad.energy");

        static Set<String> skipped() {
            // the constants lie inside skipped scratch objects
            var all = new HashSet<String>(PULL);
            all.addAll(SCRATCH);
            return all;
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.MlowEncoderContractTest#runs")
        @DisplayName("copyFrom copies every field of the state")
        void everyField(Run run) throws Exception {
            var live = new MlowEncoder(run.options());
            code(live, run, 0, run.packets() / 2);
            var kept = new MlowEncoder(run.options());
            var fields = CopiedState.assertCopiesEveryField(live, kept, (a, b) -> a.copyFrom(b), skipped(), Map.of());
            assertTrue(fields.size() > 100, fields.size() + " fields checked");
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.MlowEncoderContractTest#runs")
        @DisplayName("the fields copyFrom skips are scratch: a copy with its scratch scrambled continues as the "
                + "original")
        void scratch(Run run) throws Exception {
            var size = run.packets();
            for (var at : new int[] {1, size / 3, 2 * size / 3, size - 1}) {
                var original = new MlowEncoder(run.options());
                code(original, run, 0, at);
                var copy = new MlowEncoder(run.options());
                copy.copyFrom(original);
                var changed = CopiedState.scramble(copy, new MlowEncoder(run.options()), SCRATCH, CONSTANTS);
                assertTrue(changed > 10000, changed + " values scrambled");
                assertEquals(code(original, run, at, size), code(copy, run, at, size), run + " scrambled at " + at);
            }
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.MlowEncoderContractTest#runs")
        @DisplayName("an encoder with another history and other settings continues from a copy exactly as the original")
        void dirtyTarget(Run run) throws Exception {
            var size = run.packets();
            for (var at : new int[] {1, size / 3, 2 * size / 3, size - 1}) {
                var original = new MlowEncoder(run.options());
                code(original, run, 0, at);
                var copy = dirty(run);
                copy.copyFrom(original);
                assertEquals(code(original, run, at, size), code(copy, run, at, size), run + " copied at " + at);
            }
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.MlowEncoderContractTest#runs")
        @DisplayName("buffered samples travel with a copy into an encoder that holds others")
        void buffered(Run run) throws Exception {
            var frame = run.options().sampleRate() / 1000 * run.options().frameDurationMillis();
            var channels = run.options().channels();
            var layout = channels == 2 ? ChannelLayout.STEREO : ChannelLayout.MONO;
            var original = new MlowEncoder(run.options());
            code(original, run, 0, 3);
            // a frame and a half of the next input, through the pull path
            var block = new AudioBuffer(layout, run.options().sampleRate(), 3 * frame / 2);
            for (var c = 0; c < channels; c++) {
                for (var i = 0; i < 3 * frame / 2; i++) {
                    block.plane(c)[i] = run.input()[(3 * frame + i) * channels + c] * 0x1p-15f;
                }
            }
            block.setFrames(3 * frame / 2);
            original.encode(block);
            var copy = dirty(run);
            var held = new AudioBuffer(layout, run.options().sampleRate(), frame / 3);
            held.setFrames(frame / 3);
            copy.encode(held);
            copy.copyFrom(original);
            var expected = original.poll();
            var actual = copy.poll();
            assertEquals(Arrays.toString(expected.data()), Arrays.toString(actual.data()), run.toString());
            assertEquals(expected.pts(), actual.pts());
            assertEquals(original.finalRange(), copy.finalRange());
            assertEquals(original.poll(), copy.poll());
            original.finish();
            copy.finish();
            for (var p = original.poll(); p != null; p = original.poll()) {
                var q = copy.poll();
                assertEquals(Arrays.toString(p.data()) + " " + p.pts(), Arrays.toString(q.data()) + " " + q.pts());
            }
            assertEquals(null, copy.poll());
        }

        @Test
        @DisplayName("copyFrom refuses another frame duration or input rate and changes nothing then")
        void refusals() throws Exception {
            var run = runs().findFirst().orElseThrow();
            var a = new MlowEncoder(run.options());
            code(a, run, 0, 5);
            var other = new MlowEncoder(MlowEncoderOptions.builder().frameDurationMillis(20).build());
            assertThrows(IllegalArgumentException.class, () -> other.copyFrom(a));
            assertThrows(IllegalArgumentException.class, () -> a.copyFrom(other));
            // 20 ms at 48 kHz: as many samples per frame as the run's 60 ms at 16 kHz
            var rate = new MlowEncoder(MlowEncoderOptions.builder().sampleRate(48000).frameDurationMillis(20).build());
            assertEquals(a.frameSize(), rate.frameSize());
            assertThrows(IllegalArgumentException.class, () -> rate.copyFrom(a));
            assertThrows(IllegalArgumentException.class, () -> a.copyFrom(rate));
            var reference = new MlowEncoder(run.options());
            code(reference, run, 0, 5);
            assertEquals(code(reference, run, 5, run.packets()), code(a, run, 5, run.packets()));
        }
    }

    @Nested
    @DisplayName("reset")
    class Reset {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.MlowEncoderContractTest#runs")
        @DisplayName("a reset encoder codes as a new one with the same live settings, whatever it coded before")
        void asNew(Run run) throws Exception {
            for (var history : List.of(0, 1)) {
                MlowEncoder encoder;
                MlowEncoder fresh;
                if (history == 0) {
                    encoder = new MlowEncoder(run.options());
                    code(encoder, run, 0, run.packets() / 2);
                    // a new encoder given the same live settings, without coding anything
                    fresh = new MlowEncoder(run.options());
                    for (var p = 0; p < run.packets() / 2; p++) {
                        run.schedule(fresh, p);
                    }
                } else {
                    encoder = dirty(run);
                    fresh = new MlowEncoder(dirtyOptions(run));
                    dirtySettings(fresh);
                }
                encoder.reset();
                assertEquals(0, encoder.finalRange());
                assertEquals(code(fresh, run, 0, run.packets()), code(encoder, run, 0, run.packets()),
                        run + " reset after history " + history);
            }
        }

        @Test
        @DisplayName("reset after the settings changed codes as a new encoder given them as options")
        void settings() throws Exception {
            var run = runs().toList().get(1);
            var encoder = new MlowEncoder(run.options());
            code(encoder, run, 0, 10);
            encoder.setComplexity(3);
            encoder.setDtx(true);
            encoder.setBitrate(11000);
            encoder.setInbandFec(false);
            encoder.reset();
            var fresh = new MlowEncoder(run.options().toBuilder().complexity(3).dtx(true).bitrate(11000)
                    .inbandFec(false).build());
            var out = new byte[MlowEncoder.maxPacketBytes()];
            var x = new byte[MlowEncoder.maxPacketBytes()];
            var frame = encoder.frameSize() * encoder.options().channels();
            for (var p = 0; p < run.packets(); p++) {
                var r = encoder.encode(run.input(), p * frame, out, 0, out.length);
                var s = fresh.encode(run.input(), p * frame, x, 0, x.length);
                assertEquals(packet(fresh, s, x), packet(encoder, r, out), "packet " + p);
            }
        }

        @Test
        @DisplayName("reset after finish fails")
        void finished() throws Exception {
            var encoder = new MlowEncoder();
            encoder.finish();
            assertThrows(IllegalStateException.class, encoder::reset);
        }
    }

    @Nested
    @DisplayName("interrupts")
    class Interrupts {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.MlowEncoderContractTest#runs")
        @DisplayName("interrupts from another thread at any moment leave the packets as without them")
        void timed(Run run) throws Exception {
            var expected = code(new MlowEncoder(run.options()), run, 0, run.packets());
            var calls = new TimedInterrupts(run.name(), run.name().hashCode(), 40, false);
            assertEquals(expected, timed(run, calls.measure()), run + " measured");
            for (var round = 0; round < 3; round++) {
                assertEquals(expected, timed(run, calls.interrupt()), run + " interrupted, round " + round);
            }
            assertFalse(Thread.currentThread().isInterrupted());
            // a call checks at its start, then runs one unit of work: an interrupt is answered there or kept
            assertTrue(calls.answered() + calls.kept() > 0, run + ": no interrupt reached a call (" + calls + ")");
        }

        private static List<String> timed(Run run, TimedInterrupts calls) throws Exception {
            var encoder = new MlowEncoder(run.options());
            var out = new byte[MlowEncoder.maxPacketBytes()];
            var frame = encoder.frameSize() * encoder.options().channels();
            var packets = new ArrayList<String>();
            for (var p = 0; p < run.packets(); p++) {
                run.schedule(encoder, p);
                var at = p;
                var result = calls.call(() -> encoder.encode(run.input(), at * frame, out, 0, out.length));
                packets.add(packet(encoder, result, out));
            }
            return packets;
        }
    }
}
