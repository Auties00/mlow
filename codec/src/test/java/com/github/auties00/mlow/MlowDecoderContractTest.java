package com.github.auties00.mlow;

import com.github.auties00.mlow.fixtures.FixtureStream;
import com.github.auties00.mlow.testkit.CopiedState;
import com.github.auties00.smalt.testkit.io.TimedInterrupts;
import com.github.auties00.smalt.track.Packet;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Holds {@link MlowDecoder} to the codec contracts that do not depend on the module's output: a {@code copyFrom}
 * checkpoint copies every field of the state and makes any decoder, whatever it decoded before, continue exactly as
 * the original; {@link MlowDecoder#reset()} makes any decoder decode as a new one; a call interrupted from another
 * thread at any moment has no effect, and its retry gives the same samples. The decoders run the committed streams
 * (MLow at 16 and 32 kHz, CELT and the switches, in-band redundancy) with their losses, concealed or recovered.
 */
@DisplayName("MlowDecoder contracts")
class MlowDecoderContractTest {
    /** One call of a scripted run: decode a packet, conceal a span, or recover a span from the next packet. */
    private record Step(int kind, byte[] packet, int span) {
        static final int DECODE = 0;
        static final int CONCEAL = 1;
        static final int RECOVER = 2;
    }

    /** A stream played through a decoder of the given options, with the losses of one of its decode passes. */
    private record Run(String name, MlowDecoderOptions options, List<Step> steps) {
        @Override
        public String toString() {
            return name;
        }
    }

    /** The streams: 16 kHz MLow with FEC, the 32 kHz layout, CELT with the switches and redundancy frames. */
    static Stream<Run> runs() throws Exception {
        return Stream.of(
                run("fec-speech", 16000, "fec 7 3", 0),
                run("wb16k-speech-dtx", 16000, "every 7 3", 1),
                run("fec-swb48k", 48000, "fec 7 3", 1),
                run("switch-celt-spike", 16000, "every 7 3", 1),
                run("redundancy-celt-spike", 48000, "every 7 3", 0),
                run("switch-swb48k", 48000, "every 7 3", 1),
                run("stereo-wb16k", 16000, "fec 7 3", 3),
                run("stereo-pf-m7", 48000, "every 6 2", 7, 1),
                run("stereo-switch-celt", 48000, "every 7 3", 3),
                run("stereo-pf-m7", 48000, "every 6 2", 7));
    }

    private static Run run(String recipe, int rate, String pass, int postfilter) throws Exception {
        return run(recipe, rate, pass, postfilter, FixtureStream.load(recipe).decoderChannels());
    }

    /** A run with the given output channels: the losses of the pass, the samples of the decoder's own output. */
    private static Run run(String recipe, int rate, String pass, int postfilter, int outputChannels)
            throws Exception {
        var stream = FixtureStream.load(recipe);
        var outputs = stream.passes().get(rate + " " + pass);
        assertNotNull(outputs, recipe + ": no pass " + rate + " " + pass);
        var channels = stream.decoderChannels();
        var steps = new ArrayList<Step>();
        for (var p = 0; p < stream.packets().size(); p++) {
            var output = outputs.outputs().get(p);
            if (!output.lost()) {
                steps.add(new Step(Step.DECODE, stream.packets().get(p), 0));
            } else if (output.recovered()) {
                steps.add(new Step(Step.RECOVER, stream.packets().get(p + 1), output.pcm().length / channels));
            } else {
                steps.add(new Step(Step.CONCEAL, null, output.pcm().length / channels));
            }
        }
        var options = MlowDecoderOptions.builder().sampleRate(rate).channels(outputChannels).postfilterMode(postfilter)
                .neuralBitrate(postfilter == 7 ? 13250 : 15000).neuralMargin(postfilter == 7 ? 1000 : 2000).build();
        return new Run(recipe + " " + rate + " " + pass + (outputChannels != channels ? " mono" : ""), options,
                steps);
    }

    /** Makes one call; returns its samples. */
    private static short[] call(MlowDecoder decoder, Step step, short[] pcm) throws Exception {
        var n = switch (step.kind()) {
            case Step.DECODE -> decoder.decode(step.packet(), 0, step.packet().length, pcm, 0);
            case Step.RECOVER -> decoder.recover(step.packet(), 0, step.packet().length, pcm, 0, step.span());
            default -> decoder.conceal(pcm, 0, step.span());
        };
        return Arrays.copyOf(pcm, n * decoder.options().channels());
    }

    /** Plays steps {@code from} to {@code to} (excluded); returns the samples of each call. */
    private static List<short[]> play(MlowDecoder decoder, Run run, int from, int to) throws Exception {
        var pcm = new short[2 * 5760];
        var out = new ArrayList<short[]>();
        for (var i = from; i < to; i++) {
            out.add(call(decoder, run.steps().get(i), pcm));
        }
        return out;
    }

    private static void assertCalls(List<short[]> expected, List<short[]> actual, String where) {
        assertEquals(expected.size(), actual.size(), where);
        for (var i = 0; i < expected.size(); i++) {
            assertEquals(Arrays.toString(expected.get(i)), Arrays.toString(actual.get(i)), where + " call " + i);
        }
    }

    /** The decoder of another run, with the given options, after decoding all of it. */
    private static MlowDecoder dirty(MlowDecoderOptions options, Run other) throws Exception {
        var decoder = new MlowDecoder(options);
        var steps = new ArrayList<Step>();
        for (var step : other.steps()) {
            // spans in samples at this decoder's rate
            steps.add(new Step(step.kind(), step.packet(),
                    (int) ((long) step.span() * options.sampleRate() / other.options().sampleRate())));
        }
        var history = new Run(other.name(), options, steps);
        play(decoder, history, 0, steps.size());
        return decoder;
    }

    /** A run other than the given one, so that a decoder carries a different history. */
    private static Run other(Run run) throws Exception {
        var all = runs().toList();
        return all.get((all.indexOf(all.stream().filter(r -> r.name().equals(run.name())).findFirst().orElseThrow())
                + 3) % all.size());
    }

    @Nested
    @DisplayName("checkpoints")
    class Checkpoints {
        /** The pull state: copyFrom refuses to copy while a block is due, and it is empty otherwise. */
        static final Set<String> PULL = Set.of("MlowDecoder.due", "MlowDecoder.submitted", "MlowDecoder.concealing");

        /** Tables each instance computes in its constructor and never writes again: the FFT's twiddles and factors. */
        static final Set<String> CONSTANTS = Set.of("Pffft.twiddle", "Pffft.ifac");

        /**
         * The fields copyFrom leaves alone as scratch memory: the output buffers, the per-call parse records (range
         * decoder, TOC, frame parameters, parser), the work arrays of every stage, CELT's band contexts and PVQ
         * scratch, and a call's failure checkpoint (copied in at its start, read back only when it fails).
         * The scratch test shows that the decoder does not read them before writing them.
         */
        static final Set<String> SCRATCH = Set.of(
                "Bands.bytesSave", "Bands.ctx", "Bands.ctxSave", "Bands.ctxSave2", "Bands.dual", "Bands.ecSave",
                "Bands.ecSave2", "Bands.extBytesSave", "Bands.extEcSave", "Bands.extEcSave2", "Bands.hadamardTmp",
                "Bands.iy", "Bands.lowbandScratchBuf", "Bands.norm", "Bands.normSave2", "Bands.pvqY", "Bands.sctx",
                "Bands.signx", "Bands.vqScratch", "Bands.weights", "Bands.xSave", "Bands.xSave2", "Bands.ySave",
                "Bands.ySave2",
                "CeltDecoder.ac", "CeltDecoder.allocScratch", "CeltDecoder.autocorrScratch", "CeltDecoder.balanceOut",
                "CeltDecoder.cap", "CeltDecoder.collapseMasks", "CeltDecoder.deemphScratch",
                "CeltDecoder.dualStereoOut", "CeltDecoder.etmp", "CeltDecoder.exc", "CeltDecoder.finePriority",
                "CeltDecoder.fineQuant", "CeltDecoder.firNum", "CeltDecoder.firSum", "CeltDecoder.firTmp",
                "CeltDecoder.freq", "CeltDecoder.iirDen", "CeltDecoder.iirY", "CeltDecoder.intensityOut",
                "CeltDecoder.lpPitchBuf", "CeltDecoder.lpcMem", "CeltDecoder.mdctScratch", "CeltDecoder.offsets",
                "CeltDecoder.ownDec", "CeltDecoder.pitchScratch", "CeltDecoder.pulses", "CeltDecoder.tfRes",
                "CeltDecoder.x",
                "Concealment.extension", "Concealment.highFilter", "Concealment.lsf", "Concealment.mixed",
                "Concealment.noise", "Concealment.noiseFilter",
                "Excitation.correlation", "Excitation.magnitude", "Excitation.noise", "Excitation.noise2",
                "Excitation.projection", "Excitation.scratch", "Excitation.shaped", "Excitation.taps",
                "Excitation.transformed", "Excitation.weights",
                "FrameDecoder.acb", "FrameDecoder.band", "FrameDecoder.before", "FrameDecoder.chunk",
                "FrameDecoder.denominator", "FrameDecoder.exc", "FrameDecoder.filtered", "FrameDecoder.filters",
                "FrameDecoder.flush", "FrameDecoder.flushIn", "FrameDecoder.frameLsf", "FrameDecoder.impulse",
                "FrameDecoder.lsf", "FrameDecoder.magnitudes", "FrameDecoder.noise", "FrameDecoder.noise2",
                "FrameDecoder.numerator", "FrameDecoder.out", "FrameDecoder.pitch", "FrameDecoder.pulseGain",
                "FrameDecoder.rec", "FrameDecoder.response", "FrameDecoder.saved", "FrameDecoder.spectrum",
                "FrameDecoder.subframeGain", "FrameDecoder.subframeLsf", "FrameDecoder.taps", "FrameDecoder.tmp",
                "FrameDecoder.toc", "FrameDecoder.wide", "FrameDecoder.work",
                "FrameParser.consumed", "FrameParser.count", "FrameParser.frameLength", "FrameParser.frames",
                "FrameParser.payloadBytes", "FrameParser.redundancyBytes", "FrameParser.scratch",
                "FrameParser.subframes",
                "HarmonicPostfilter.work",
                "Highband.difference", "Highband.fir", "Highband.frameLsf", "Highband.impulse", "Highband.levels",
                "Highband.lsf", "Highband.magnitudes", "Highband.measured", "Highband.noise", "Highband.response",
                "Highband.stage", "Highband.sum",
                "Highpass.newOutput", "Highpass.oldOutput",
                "MlowDecoder.buffer", "MlowDecoder.samples",
                "PacketDecoder.bandwidthSaved", "PacketDecoder.celtCheckpoint", "PacketDecoder.ec",
                "PacketDecoder.firstPcm", "PacketDecoder.frameSizeSaved", "PacketDecoder.mlowCheckpoint",
                "PacketDecoder.mlowPcm", "PacketDecoder.modeSaved", "PacketDecoder.offsets", "PacketDecoder.params",
                "PacketDecoder.pcm", "PacketDecoder.prevModeSaved", "PacketDecoder.prevRedundancySaved",
                "PacketDecoder.redundant", "PacketDecoder.secondCheckpoint", "PacketDecoder.secondParams",
                "PacketDecoder.secondPcm", "PacketDecoder.sizes", "PacketDecoder.softclipSaved",
                "PacketDecoder.streamChannelsSaved", "PacketDecoder.toc", "PacketDecoder.transition",
                "Pffft.work1", "Pffft.work2",
                "ResamplerState.scratchDownFir", "ResamplerState.scratchIirFir",
                "Upsampler.buffer", "Upsampler.output");

        static Set<String> skipped() {
            var all = new HashSet<String>(PULL);
            all.addAll(CONSTANTS);
            all.addAll(SCRATCH);
            return all;
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.MlowDecoderContractTest#runs")
        @DisplayName("copyFrom copies every field of the state")
        void everyField(Run run) throws Exception {
            var live = new MlowDecoder(run.options());
            play(live, run, 0, run.steps().size() / 2);
            var kept = new MlowDecoder(run.options());
            var fields = CopiedState.assertCopiesEveryField(live, kept, (a, b) -> a.copyFrom(b), skipped(), Map.of());
            assertTrue(fields.size() > 100, fields.size() + " fields checked");
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.MlowDecoderContractTest#runs")
        @DisplayName("the fields copyFrom skips are scratch: a copy with its scratch scrambled continues as the "
                + "original")
        void scratch(Run run) throws Exception {
            var size = run.steps().size();
            for (var at : new int[] {1, size / 3, 2 * size / 3, size - 1}) {
                var original = new MlowDecoder(run.options());
                play(original, run, 0, at);
                var copy = new MlowDecoder(run.options());
                copy.copyFrom(original);
                var changed = CopiedState.scramble(copy, new MlowDecoder(run.options()), SCRATCH, CONSTANTS);
                assertTrue(changed > 10000, changed + " values scrambled");
                var expected = play(original, run, at, size);
                assertCalls(expected, play(copy, run, at, size), run + " scrambled at call " + at);
            }
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.MlowDecoderContractTest#runs")
        @DisplayName("a decoder with another history continues from a copy exactly as the original")
        void dirtyTarget(Run run) throws Exception {
            var other = other(run);
            var size = run.steps().size();
            for (var at : new int[] {1, size / 3, 2 * size / 3, size - 1}) {
                var original = new MlowDecoder(run.options());
                play(original, run, 0, at);
                var copy = dirty(run.options(), other);
                copy.copyFrom(original);
                var expected = play(original, run, at, size);
                assertCalls(expected, play(copy, run, at, size), run + " copied at call " + at + " over " + other);
            }
        }

        @Test
        @DisplayName("copyFrom refuses other options and a due block, and changes nothing then")
        void refusals() throws Exception {
            var run = runs().findFirst().orElseThrow();
            var a = new MlowDecoder(run.options());
            play(a, run, 0, 5);
            var other = new MlowDecoder(MlowDecoderOptions.builder().sampleRate(48000).build());
            assertThrows(IllegalArgumentException.class, () -> other.copyFrom(a));
            var pulled = new MlowDecoder(run.options());
            pulled.decode(new Packet(0, run.steps().getFirst().packet(), 0, 0, Packet.UNKNOWN_DURATION, true));
            assertThrows(IllegalStateException.class, () -> pulled.copyFrom(a));
            assertThrows(IllegalStateException.class, () -> a.copyFrom(pulled));
            assertNotNull(pulled.poll());
            var reference = new MlowDecoder(run.options());
            play(reference, run, 0, 5);
            assertCalls(play(reference, run, 5, run.steps().size()), play(a, run, 5, run.steps().size()),
                    "after the refused copies");
        }
    }

    @Nested
    @DisplayName("reset")
    class Reset {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.MlowDecoderContractTest#runs")
        @DisplayName("a reset decoder decodes as a new one, whatever it decoded before")
        void asNew(Run run) throws Exception {
            var expected = play(new MlowDecoder(run.options()), run, 0, run.steps().size());
            for (var history : List.of(run, other(run))) {
                var decoder = dirty(run.options(), history);
                decoder.reset();
                assertCalls(expected, play(decoder, run, 0, run.steps().size()), run + " reset after " + history);
                var options = decoder.options();
                decoder.reset();
                assertSame(options, decoder.options());
            }
        }

        @Test
        @DisplayName("reset while a pulled block is due fails and leaves the block due")
        void due() throws Exception {
            var run = runs().findFirst().orElseThrow();
            var decoder = new MlowDecoder(run.options());
            var packet = run.steps().getFirst().packet();
            decoder.decode(new Packet(0, packet, 0, 0, Packet.UNKNOWN_DURATION, true));
            assertThrows(IllegalStateException.class, decoder::reset);
            var block = decoder.poll();
            assertNotNull(block);
            var reference = new MlowDecoder(run.options());
            var pcm = new short[2 * 5760];
            var n = reference.decode(packet, 0, packet.length, pcm, 0);
            assertEquals(n, block.frames());
            for (var i = 0; i < n; i++) {
                assertEquals(pcm[i] * 0x1p-15f, block.plane(0)[i]);
            }
            assertNull(decoder.poll());
            decoder.reset();
        }
    }

    @Nested
    @DisplayName("interrupts")
    class Interrupts {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.mlow.MlowDecoderContractTest#runs")
        @DisplayName("interrupts from another thread at any moment leave the samples as without them")
        void timed(Run run) throws Exception {
            var expected = play(new MlowDecoder(run.options()), run, 0, run.steps().size());
            var calls = new TimedInterrupts(run.name(), run.name().hashCode(), 40, false);
            assertCalls(expected, timed(run, calls.measure()), run + " measured");
            for (var round = 0; round < 3; round++) {
                assertCalls(expected, timed(run, calls.interrupt()), run + " interrupted, round " + round);
            }
            assertFalse(Thread.currentThread().isInterrupted());
            // a call checks at its start, then runs one unit of work: an interrupt is answered there or kept
            assertTrue(calls.answered() + calls.kept() > 0, run + ": no interrupt reached a call (" + calls + ")");
        }

        @Test
        @DisplayName("an interrupted pull call has no effect, and its retry gives the same block")
        void pulled() throws Exception {
            var run = runs().findFirst().orElseThrow();
            var reference = new MlowDecoder(run.options());
            var decoder = new MlowDecoder(run.options());
            var pcm = new short[2 * 5760];
            for (var step : run.steps().subList(0, 20)) {
                if (step.kind() != Step.DECODE) {
                    continue;
                }
                var packet = new Packet(0, step.packet(), 0, 0, Packet.UNKNOWN_DURATION, true);
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, () -> decoder.decode(packet));
                decoder.decode(packet);
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, decoder::poll);
                var block = decoder.poll();
                var n = reference.decode(step.packet(), 0, step.packet().length, pcm, 0);
                assertEquals(n, block.frames());
                for (var i = 0; i < n; i++) {
                    assertEquals(pcm[i] * 0x1p-15f, block.plane(0)[i]);
                }
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, decoder::poll);
                assertNull(decoder.poll());
            }
        }

        private static List<short[]> timed(Run run, TimedInterrupts calls) throws Exception {
            var decoder = new MlowDecoder(run.options());
            var pcm = new short[2 * 5760];
            var out = new ArrayList<short[]>();
            for (var step : run.steps()) {
                out.add(calls.call(() -> call(decoder, step, pcm)));
            }
            return out;
        }
    }
}
