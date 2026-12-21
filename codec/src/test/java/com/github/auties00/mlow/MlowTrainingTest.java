package com.github.auties00.mlow;

import com.github.auties00.mlow.internal.aot.DecodeWorkload;
import com.github.auties00.mlow.internal.aot.EncodeWorkload;
import com.github.auties00.smalt.aot.SmaltTraining;
import com.github.auties00.smalt.aot.TrainingOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("AOT training workloads")
class MlowTrainingTest {
    @Test
    @DisplayName("a training run of the application's workloads alone runs both of the codec's to the end")
    void run() {
        var options = TrainingOptions.builder().families(Set.of()).addWorkloads(MlowTraining.workloads())
                .addTrackedPackages(MlowTraining.TRACKED_PACKAGE).maxDuration(Duration.ofSeconds(45)).build();
        var report = SmaltTraining.train(options);
        assertEquals(List.of(), report.skipped(), report.summary());
        assertEquals(Set.of(MlowTraining.ENCODING, MlowTraining.DECODING), report.rounds().keySet(), report.summary());
        for (var rounds : report.rounds().values()) {
            assertTrue(rounds > 0, report.summary());
        }
    }

    @Test
    @DisplayName("the encoding workload codes every packet kind, and the decoding workload decodes, conceals and "
            + "recovers")
    void paths() throws Exception {
        var encode = new EncodeWorkload();
        encode.round();
        encode.round();
        assertTrue(encode.packets() > 300, encode.packets() + " packets");
        assertTrue(encode.comfortNoise() > 0, "comfort noise");
        assertTrue(encode.silent() > 0, "frames without a packet");
        var decode = new DecodeWorkload();
        decode.round();
        assertTrue(decode.decoded() > 100, decode.decoded() + " packets decoded");
        assertTrue(decode.concealed() > 0, "concealment");
        assertTrue(decode.recovered() > 0, "recovery");
    }

    @Test
    @DisplayName("the workloads are named and created on demand")
    void names() {
        var workloads = MlowTraining.workloads();
        assertEquals(2, workloads.length);
        assertEquals(MlowTraining.ENCODING, workloads[0].name());
        assertEquals(MlowTraining.DECODING, workloads[1].name());
    }
}
