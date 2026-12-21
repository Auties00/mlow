package com.github.auties00.mlow.fixtures;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Reads the fixtures manifest ({@code manifest.json} of the fixtures directory), which the oracle's derivation
 * runner writes: one entry per recipe, with the hashes of the derivation's payload and of its parts.
 */
public final class FixtureManifest {
    private static final Pattern FILE = Pattern.compile("\"file\": \"([^\"]+)\"");
    private static final Pattern FILE_SHA = Pattern.compile("\"file_sha256\": \"([0-9a-f]{64})\"");
    private static final Pattern PAYLOAD_SHA = Pattern.compile("\"payload_sha256\": \"([0-9a-f]{64})\"");
    private static final Pattern PACKETS = Pattern.compile("\"packets\": (\\d+)");
    private static final Pattern PROBE_RECORDS = Pattern.compile("\"probe_records\": (\\d+)");
    private static final Pattern PROBES_FILE = Pattern.compile("\"probes_file\": \"([^\"]+)\"");
    private static final Pattern PROBES_SHA = Pattern.compile("\"probes_sha256\": \"([0-9a-f]{64})\"");

    private static Map<String, Entry> committed;

    /**
     * One manifest entry.
     *
     * @param recipe the recipe name
     * @param file the stream part's file, in the fixtures directory
     * @param fileSha the SHA-256 of the stream part's payload
     * @param payloadSha the SHA-256 of the derivation's whole payload, on which the builds agreed
     * @param packets the number of packets
     * @param probeRecords the number of probe records
     * @param probesFile the probe part's file, in the hosted test data, or {@code null} when the recipe has no probe
     *        record
     * @param probesSha the SHA-256 of the probe part's payload, or {@code null}
     */
    public record Entry(String recipe, String file, String fileSha, String payloadSha, int packets, int probeRecords,
                        String probesFile, String probesSha) {
    }

    private FixtureManifest() {
        throw new AssertionError();
    }

    /**
     * Reads a manifest.
     *
     * @param file the manifest
     * @return the entries by recipe, in the manifest's order
     * @throws IOException if the manifest cannot be read or lacks a field
     */
    public static Map<String, Entry> read(Path file) throws IOException {
        var json = Files.readString(file);
        var fixtures = json.indexOf("\"fixtures\"");
        if (fixtures < 0) {
            throw new IOException(file + ": no fixtures");
        }
        // One entry per "recipe" key; each field is looked up inside its own entry.
        var parts = json.substring(fixtures).split("\"recipe\": \"");
        var out = new LinkedHashMap<String, Entry>();
        for (var i = 1; i < parts.length; i++) {
            var entry = parts[i];
            var recipe = entry.substring(0, entry.indexOf('"'));
            var payloadSha = field(file, entry, PAYLOAD_SHA);
            // a manifest written before the split records whole payloads only
            var fileSha = optional(entry, FILE_SHA);
            out.put(recipe, new Entry(recipe, field(file, entry, FILE), fileSha == null ? payloadSha : fileSha,
                    payloadSha, Integer.parseInt(field(file, entry, PACKETS)),
                    Integer.parseInt(field(file, entry, PROBE_RECORDS)), optional(entry, PROBES_FILE),
                    optional(entry, PROBES_SHA)));
        }
        return out;
    }

    /**
     * {@return the entries of the committed manifest, by recipe}
     *
     * @throws IOException if the manifest cannot be read
     */
    public static synchronized Map<String, Entry> committed() throws IOException {
        if (committed == null) {
            committed = read(FixtureStream.FIXTURES.resolve("manifest.json"));
        }
        return committed;
    }

    /**
     * {@return the committed entries, in order}
     *
     * @throws IOException if the manifest cannot be read
     */
    public static List<Entry> entries() throws IOException {
        return new ArrayList<>(committed().values());
    }

    private static String field(Path file, String entry, Pattern pattern) throws IOException {
        var value = optional(entry, pattern);
        if (value == null) {
            throw new IOException(file + ": an entry without " + pattern.pattern());
        }
        return value;
    }

    private static String optional(String entry, Pattern pattern) {
        var m = pattern.matcher(entry);
        return m.find() ? m.group(1) : null;
    }
}
