package com.github.auties00.mlow.oracle;

import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("OracleBuilds")
class OracleBuildsTest {
    /** The skip reason of a test that needs a pinned build of the module and finds none. */
    static final String REASON = "oracle:whatsapp-module";

    @Test
    @DisplayName("pins two builds, and names the variables that locate a build it does not find")
    void pins() throws IOException {
        var builds = OracleBuilds.pinned();
        assertEquals(2, builds.size());
        for (var build : builds) {
            var message = OracleBuilds.missing(build);
            assertTrue(message.contains("MLOW_SNAPSHOT_STORE") && message.contains("MLOW_ORACLE_DIR"), message);
        }
    }

    @Test
    @DisplayName("reads every pinned build as its pin records it")
    void read() throws IOException {
        for (var build : OracleBuilds.pinned()) {
            Skip.unless(OracleBuilds.locate(build).isPresent(), REASON, OracleBuilds.missing(build));
            assertEquals(build.size(), OracleBuilds.read(build).length, build.id());
        }
    }
}
