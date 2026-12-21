package com.github.auties00.mlow.fixtures;

import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.Assertions;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Finds the hosted test data: the probe parts of the derived fixtures, which the repository does not hold.
 *
 * <p>The data lives in one directory, {@code mlow.testdata} (or {@code MLOW_TESTDATA}, default
 * {@code ~/.mlow/testdata}), read-only to the tests; {@code tools/testdata/testdata.py fetch} fills it from the
 * archives that {@code tools/testdata/archives.tsv} pins by SHA-256 (see {@code tools/testdata/README.md}). A test
 * whose data is absent skips with the stable reason {@value #REASON}; with {@code mlow.test.requireTestdata} (or
 * {@code MLOW_TEST_REQUIRE_TESTDATA}) set to {@code true}, as CI sets it once the data is pulled, it fails instead.
 * Data that is present but differs from the manifest always fails.
 */
public final class Testdata {
    /** The skip reason of a test whose hosted test data is absent. */
    public static final String REASON = "env:mlow-testdata";

    /** The directory of the probe parts, inside the test data directory. */
    public static final String PROBES = "probes";

    private Testdata() {
        throw new AssertionError();
    }

    /**
     * {@return the test data directory}
     */
    public static Path root() {
        var value = Skip.setting("mlow.testdata", "MLOW_TESTDATA");
        return value.isBlank() ? Path.of(System.getProperty("user.home"), ".mlow", "testdata") : Path.of(value);
    }

    /**
     * {@return whether absent test data fails the tests that need it instead of skipping them}
     */
    public static boolean required() {
        return Skip.requires("mlow.test.requireTestdata", "MLOW_TEST_REQUIRE_TESTDATA", "probes");
    }

    /**
     * Returns a probe part of the test data, skipping the calling test when it is absent (failing when the data is
     * required).
     *
     * @param file the file name, as the manifest records it
     * @return the file, which exists
     */
    public static Path probes(String file) {
        var path = root().resolve(PROBES).resolve(file);
        if (Files.isRegularFile(path)) {
            return path;
        }
        var detail = "the probe records " + file + " are hosted test data, not in " + root().resolve(PROBES)
                + " (python tools/testdata/testdata.py fetch; tools/testdata/README.md)";
        if (required()) {
            Assertions.fail(Skip.message(REASON, detail + "; mlow.test.requireTestdata requires it"));
        }
        throw Skip.now(REASON, detail);
    }
}
