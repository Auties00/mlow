/* Implements the oracle's pinned builds per oracle/builds.tsv. */
package com.github.auties00.mlow.oracle;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * The pinned builds of the WhatsApp Web voip module ({@code builds.tsv}) and where to find their bytes.
 *
 * <p>A build is looked up, in order, as {@code $MLOW_ORACLE_DIR/<file>}, then as
 * {@code $MLOW_SNAPSHOT_STORE/<snapshot>/natives/<file>}; a variable that is unset or blank is not searched, so with
 * neither set no build is found. The bytes found must match the pinned size and SHA-256, or the lookup fails: the
 * oracle never runs an unpinned module.
 *
 * <p>This class is thread-safe.
 */
public final class OracleBuilds {
    private OracleBuilds() {
    }

    /**
     * A pinned build.
     *
     * @param id the short id fixtures name the build by
     * @param revision the WhatsApp Web client revision
     * @param snapshot the snapshot id in the snapshot store
     * @param file the module's file name, as served by WhatsApp's static host
     * @param size the module's size in bytes
     * @param sha256 the SHA-256 of the original module, in lowercase hex
     * @param patchedSha256 the SHA-256 of the module after {@link ModulePatcher} with the recipe exports, or
     *        {@code -} when not yet recorded
     */
    public record Build(String id, String revision, String snapshot, String file, long size, String sha256,
                        String patchedSha256) {
    }

    /**
     * Reads the pinned builds.
     *
     * @return the builds, in file order
     * @throws IOException if {@code builds.tsv} cannot be read
     */
    public static List<Build> pinned() throws IOException {
        List<Build> builds = new ArrayList<>();
        try (InputStream in = OracleBuilds.class.getResourceAsStream("builds.tsv")) {
            if (in == null) {
                throw new IOException("builds.tsv is missing from the oracle's resources");
            }
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank() || line.startsWith("#") || line.startsWith("id\t")) {
                    continue;
                }
                String[] f = line.strip().split("\t");
                builds.add(new Build(f[0], f[1], f[2], f[3], Long.parseLong(f[4]), f[5], f[6]));
            }
        }
        return builds;
    }

    /**
     * Returns a pinned build by id.
     *
     * @param id the build's id
     * @return the build
     * @throws IOException if {@code builds.tsv} cannot be read or names no such build
     */
    public static Build pinned(String id) throws IOException {
        for (Build b : pinned()) {
            if (b.id.equals(id)) {
                return b;
            }
        }
        throw new IOException("no pinned build " + id);
    }

    /**
     * Locates a build's bytes, or returns empty when neither location holds the file or neither variable is set.
     *
     * @param build the build
     * @return the path of the module file, or empty when it is not available on this machine
     */
    public static Optional<Path> locate(Build build) {
        String dir = System.getenv("MLOW_ORACLE_DIR");
        if (dir != null && !dir.isBlank()) {
            Path p = Path.of(dir, build.file);
            if (Files.isRegularFile(p)) {
                return Optional.of(p);
            }
        }
        String store = System.getenv("MLOW_SNAPSHOT_STORE");
        if (store != null && !store.isBlank()) {
            Path p = Path.of(store, build.snapshot, "natives", build.file);
            if (Files.isRegularFile(p)) {
                return Optional.of(p);
            }
        }
        return Optional.empty();
    }

    /**
     * Returns the message of a build that {@link #locate} does not find, naming the variables that locate it.
     *
     * @param build the build
     * @return the message
     */
    static String missing(Build build) {
        return "module " + build.file + " of build " + build.id + " not found: set MLOW_SNAPSHOT_STORE to the snapshot"
                + " store holding " + build.snapshot + "/natives/" + build.file + ", or MLOW_ORACLE_DIR to a directory"
                + " holding " + build.file;
    }

    /**
     * Reads a build's bytes and checks them against the pin.
     *
     * @param build the build
     * @return the original module bytes
     * @throws IOException if the module is not available, cannot be read or does not match the pin
     */
    public static byte[] read(Build build) throws IOException {
        Path p = locate(build).orElseThrow(() -> new IOException(missing(build)));
        byte[] bytes = Files.readAllBytes(p);
        String hash = sha256(bytes);
        if (bytes.length != build.size || !hash.equals(build.sha256)) {
            throw new IOException("module " + p + " does not match build " + build.id + ": size " + bytes.length
                    + ", SHA-256 " + hash);
        }
        return bytes;
    }

    /**
     * Returns the SHA-256 of some bytes.
     *
     * @param bytes the bytes
     * @return the digest, in lowercase hex
     */
    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
