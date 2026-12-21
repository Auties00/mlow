package com.github.auties00.mlow.fixtures;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Derived fixtures and tables")
class FixturesTest {
    private static final Path FIXTURES = FixtureStream.FIXTURES;
    private static final Path TABLES = Path.of("src/main/resources/com/github/auties00/mlow/internal/tables");

    @Nested
    @DisplayName("fixtures")
    class Fixtures {
        @Test
        @DisplayName("every manifest entry has its file, with the recorded hash of the stream part")
        void hashes() throws Exception {
            var entries = FixtureManifest.entries();
            assertFalse(entries.isEmpty());
            for (var e : entries) {
                var f = FixtureFile.read(FIXTURES.resolve(e.file()));
                assertEquals(e.fileSha(), f.payloadSha256(), e.file());
                assertEquals(e.recipe() + ".mlfx.gz", e.file());
            }
        }

        @Test
        @DisplayName("an entry with probe records has a probe part, and an entry without a probe part has the whole "
                + "payload as its stream part")
        void parts() throws Exception {
            for (var e : FixtureManifest.entries()) {
                // a derivation with probe records has a probe part (one with definitions alone would have one too)
                assertTrue(e.probeRecords() == 0 || e.probesFile() != null, e.recipe());
                assertEquals(e.probesFile() != null, e.probesSha() != null, e.recipe());
                if (e.probesFile() == null) {
                    assertEquals(e.payloadSha(), e.fileSha(), e.recipe());
                } else {
                    assertEquals(e.recipe() + ".probes.mlfx.gz", e.probesFile());
                    assertNotEquals(e.payloadSha(), e.fileSha(), e.recipe());
                }
            }
        }

        @Test
        @DisplayName("every stream has one packet and one final range per encode call, its input, and no probe record")
        void structure() throws Exception {
            for (var e : FixtureManifest.entries()) {
                var f = FixtureFile.read(FIXTURES.resolve(e.file()));
                assertEquals(e.packets(), f.records(FixtureFile.PACKET).size(), e.file());
                assertEquals(e.packets(), f.records(FixtureFile.ENC_RANGE).size(), e.file());
                assertEquals(1, f.records(FixtureFile.INPUT).size(), e.file());
                assertEquals(0, f.records(FixtureFile.DEC_PCM).size() % e.packets(), e.file());
                assertEquals(0, f.records(FixtureFile.PROBE).size(), e.file());
                assertEquals(0, f.records(FixtureFile.PROBE_DEF).size(), e.file());
            }
        }

        @Test
        @DisplayName("every fixture file is in the manifest, and no probe part is in the repository")
        void complete() throws Exception {
            var listed = FixtureManifest.entries().stream().map(FixtureManifest.Entry::file).toList();
            try (var files = Files.list(FIXTURES)) {
                for (var p : files.filter(p -> p.toString().endsWith(".mlfx.gz")).toList()) {
                    assertFalse(p.toString().endsWith(".probes.mlfx.gz"), p.toString());
                    assertTrue(listed.contains(p.getFileName().toString()), p.toString());
                }
            }
        }
    }

    @Nested
    @DisplayName("probe parts (hosted test data)")
    class ProbeParts {
        static Stream<String> probed() throws Exception {
            return FixtureManifest.entries().stream().filter(e -> e.probesFile() != null)
                    .map(FixtureManifest.Entry::recipe);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("probed")
        @DisplayName("the probe part has the recorded hash, probe records, metadata and sections, and merges with the "
                + "stream part into the whole payload")
        void part(String recipe) throws Exception {
            var e = FixtureManifest.committed().get(recipe);
            var probes = FixtureFile.read(Testdata.probes(e.probesFile()));
            assertEquals(e.probesSha(), probes.payloadSha256(), e.probesFile());
            assertEquals(e.probeRecords(), probes.records(FixtureFile.PROBE).size(), e.probesFile());
            var stream = FixtureFile.read(FIXTURES.resolve(e.file()));
            for (var type : new int[] {FixtureFile.META, FixtureFile.SECTION}) {
                assertEquals(texts(stream.records(type)), texts(probes.records(type)), e.probesFile());
            }
            // the parts merge back into the whole payload the builds agreed on
            assertEquals(e.payloadSha(), FixtureFile.mergedSha256(stream, probes), e.recipe());
        }

        private static List<String> texts(List<FixtureFile.Record> records) {
            return records.stream().map(FixtureFile.Record::text).toList();
        }
    }

    @Nested
    @DisplayName("tables")
    class Tables {
        @Test
        @DisplayName("every table matches the size and hash tables.tsv records")
        void hashes() throws Exception {
            int rows = 0;
            for (String line : Files.readAllLines(TABLES.resolve("tables.tsv"))) {
                if (line.startsWith("#") || line.startsWith("name\t") || line.isBlank()) {
                    continue;
                }
                String[] f = line.split("\t");
                byte[] bytes = Files.readAllBytes(TABLES.resolve(f[0] + ".bin"));
                assertEquals(Integer.parseInt(f[1]), bytes.length, f[0]);
                assertEquals(f[2], HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), f[0]);
                rows++;
            }
            assertTrue(rows > 0);
        }
    }
}
