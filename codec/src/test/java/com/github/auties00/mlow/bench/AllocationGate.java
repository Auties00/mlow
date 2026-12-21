package com.github.auties00.mlow.bench;

import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

import java.util.Collection;

/**
 * The allocation gate of the decoder and the encoder: runs {@link MlowDecodeBenchmark} and {@link MlowEncodeBenchmark}
 * with JMH's allocation profiler and fails when a case allocates more than {@link #BUDGET} bytes per call in any
 * measured iteration ({@code gc.alloc.rate.norm}).
 *
 * <p>The decoder and the encoder allocate nothing once warm, so the budget only absorbs JMH's own allocations spread
 * over the calls (a few bytes per call at most for the slowest encoder cases), staying under the 16 bytes of the
 * smallest object a call could allocate. Escape analysis is off in the measured JVM: whether the JIT scalar-replaces
 * an allocation varies from one JVM to the next, while the allocations the code performs do not.
 *
 * <p>Run from the codec module, after {@code mvn -pl codec test-compile}:
 * {@code mvn -q -pl codec exec:exec -Dexec.executable=java
 * -Dexec.args="-cp %classpath com.github.auties00.mlow.bench.AllocationGate"}; the exit status is 0 when every case
 * passes, 1 otherwise.
 */
public final class AllocationGate {
    /** The most bytes one call may allocate, as JMH measures it. */
    static final double BUDGET = 8.0;

    private AllocationGate() {
    }

    /**
     * Runs the gate.
     *
     * @param args ignored
     * @throws Exception if JMH fails
     */
    public static void main(String[] args) throws Exception {
        var options = new OptionsBuilder()
                .include("(" + MlowDecodeBenchmark.class.getName() + "|" + MlowEncodeBenchmark.class.getName()
                        + ")\\.call$")
                .addProfiler(GCProfiler.class)
                .jvmArgsAppend("-XX:-DoEscapeAnalysis", "-Xmx512m")
                .forks(1)
                .warmupIterations(3)
                .warmupTime(TimeValue.seconds(2))
                .measurementIterations(3)
                // Encoder calls take up to about a millisecond: 5 s spreads JMH's own allocations over enough calls.
                .measurementTime(TimeValue.seconds(5))
                .build();
        Collection<RunResult> results = new Runner(options).run();
        var failed = false;
        for (var result : results) {
            var params = result.getParams();
            var benchmark = params.getBenchmark().contains("Encode") ? "encode " : "decode ";
            var stream = benchmark + (params.getParam("stream") != null ? params.getParam("stream")
                    : params.getParam("config"));
            var norm = result.getSecondaryResults().get("gc.alloc.rate.norm");
            if (norm == null) {
                System.out.println("FAIL " + stream + ": no gc.alloc.rate.norm");
                failed = true;
                continue;
            }
            var most = 0.0;
            for (var iteration : result.getBenchmarkResults()) {
                for (var r : iteration.getIterationResults()) {
                    var value = r.getSecondaryResults().get("gc.alloc.rate.norm");
                    if (value != null) {
                        most = Math.max(most, value.getScore());
                    }
                }
            }
            var verdict = most <= BUDGET ? "PASS" : "FAIL";
            failed |= most > BUDGET;
            System.out.printf("%s %s: %.3f B/op (budget %.1f)%n", verdict, stream, most, BUDGET);
        }
        System.exit(failed ? 1 : 0);
    }
}
