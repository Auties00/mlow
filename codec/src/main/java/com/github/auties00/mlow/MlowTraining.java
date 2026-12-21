/* Implements the AOT training workloads over Smalt's smalt-aot API. */
package com.github.auties00.mlow;

import com.github.auties00.mlow.internal.aot.DecodeWorkload;
import com.github.auties00.mlow.internal.aot.EncodeWorkload;
import com.github.auties00.smalt.aot.TrainingWorkload;

/**
 * The training workloads of the codec, for the training run of a JDK ahead-of-time cache recorded with Smalt's
 * {@code smalt-aot}.
 *
 * <p>An application that records a cache adds them to its run, with the codec's package among the tracked ones, so
 * that the run lasts until the codec's hot paths are compiled:
 * {@snippet :
 * var options = TrainingOptions.builder()
 *         .addWorkloads(MlowTraining.workloads())
 *         .addTrackedPackages(MlowTraining.TRACKED_PACKAGE)
 *         .build();
 * SmaltTraining.train(options);
 * }
 *
 * <p>The workloads run the codec on synthetic speech-like input, in the modes that take different paths:
 * {@link #encoding()} encodes 10, 20, 60 and 120 ms frames at low and high bitrates and complexities, with DTX and
 * in-band FEC, from 16-bit and float input, through the array and the pull methods; {@link #decoding()} decodes the
 * packets of such encoders with a lost packet in every seven, concealed or recovered from the next packet, at 16 and
 * 48 kHz, with and without the postfilter. Each workload creates its codecs and input when the run creates its
 * workloads. The class needs {@code smalt-aot}, which the codec's module requires only statically and not
 * transitively: a module that uses this class requires {@code com.github.auties00.smalt.aot} itself, as it does to
 * build its training options, and an application that does not train neither loads this class nor ships
 * {@code smalt-aot}.
 */
@SuppressWarnings("exports") // smalt-aot is not required transitively: a caller requires it to call addWorkloads
public final class MlowTraining {
    /** The name of the encoding workload. */
    public static final String ENCODING = "mlow-encode";

    /** The name of the decoding workload. */
    public static final String DECODING = "mlow-decode";

    /** The package of the codec, to add to the tracked packages of a training run. */
    public static final String TRACKED_PACKAGE = "com.github.auties00.mlow";

    private MlowTraining() {
    }

    /**
     * Returns the codec's workloads: encoding, then decoding.
     *
     * @return a new array of the workloads
     */
    public static TrainingWorkload[] workloads() {
        return new TrainingWorkload[] {encoding(), decoding()};
    }

    /**
     * Returns the encoding workload, named {@value #ENCODING}.
     *
     * @return a new workload, which creates its encoders and input at its setup
     */
    public static TrainingWorkload encoding() {
        return TrainingWorkload.deferred(ENCODING, () -> {
            var workload = new EncodeWorkload();
            return TrainingWorkload.of(ENCODING, workload::round);
        });
    }

    /**
     * Returns the decoding workload, named {@value #DECODING}.
     *
     * @return a new workload, which encodes its streams and creates its decoders at its setup
     */
    public static TrainingWorkload decoding() {
        return TrainingWorkload.deferred(DECODING, () -> {
            var workload = new DecodeWorkload();
            return TrainingWorkload.of(DECODING, workload::round);
        });
    }
}
