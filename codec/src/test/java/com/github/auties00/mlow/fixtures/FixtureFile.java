package com.github.auties00.mlow.fixtures;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * Reads a derived oracle fixture ({@code <recipe>.mlfx.gz}): a gzip stream of the payload {@code MLFX}, a u16
 * version, then records of a u8 type, a u32 length and the bytes, little-endian. The oracle's {@code Fixture} class
 * writes the format and documents every record type; this reader needs nothing from the oracle or the module.
 */
public final class FixtureFile {
    /** Record type: metadata, UTF-8 {@code key=value} lines. */
    public static final int META = 1;
    /** Record type: section start, UTF-8 name. */
    public static final int SECTION = 2;
    /** Record type: the encoder's input, s16 samples. */
    public static final int INPUT = 3;
    /** Record type: u32 packet index, packet bytes. */
    public static final int PACKET = 4;
    /** Record type: u32 packet index, u32 encoder final range. */
    public static final int ENC_RANGE = 5;
    /** Record type: u32 packet index, i32 return value, u8 flags (1 lost, 2 FEC), s16 samples. */
    public static final int DEC_PCM = 6;
    /** Record type: u32 packet index, u32 decoder final range. */
    public static final int DEC_RANGE = 7;
    /** Record type: u16 probe id, the probe's text. */
    public static final int PROBE_DEF = 8;
    /** Record type: u16 probe id, u8 phase, u32 packet, u32 call, then captures as u32 length and bytes. */
    public static final int PROBE = 9;
    /** Record type: u16 table index, table bytes. */
    public static final int TABLE = 10;
    /** Record type: in a probe part only, the u32 position of each probe definition and record in the whole payload. */
    public static final int POSITIONS = 11;

    private final byte[] payload;
    private final List<Record> records;

    /**
     * One record.
     *
     * @param type the record type
     * @param payload the record bytes
     */
    public record Record(int type, byte[] payload) {
        /**
         * {@return the record bytes as a little-endian buffer}
         */
        public ByteBuffer buffer() {
            return ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        }

        /**
         * {@return the record bytes as UTF-8 text}
         */
        public String text() {
            return new String(payload, StandardCharsets.UTF_8);
        }
    }

    private FixtureFile(byte[] payload, List<Record> records) {
        this.payload = payload;
        this.records = records;
    }

    /**
     * Reads a fixture file.
     *
     * @param file the file
     * @return the fixture
     * @throws IOException if the file cannot be read or is malformed
     */
    public static FixtureFile read(Path file) throws IOException {
        byte[] payload;
        try (InputStream in = new GZIPInputStream(Files.newInputStream(file), 1 << 16)) {
            payload = in.readAllBytes();
        }
        ByteBuffer b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        if (payload.length < 6 || payload[0] != 'M' || payload[1] != 'L' || payload[2] != 'F' || payload[3] != 'X') {
            throw new IOException(file + ": not a fixture");
        }
        b.position(4);
        int version = b.getShort() & 0xFFFF;
        if (version != 1) {
            throw new IOException(file + ": fixture version " + version);
        }
        List<Record> records = new ArrayList<>();
        while (b.hasRemaining()) {
            if (b.remaining() < 5) {
                throw new IOException(file + ": truncated record");
            }
            int type = b.get() & 0xFF;
            int length = b.getInt();
            if (length < 0 || length > b.remaining()) {
                throw new IOException(file + ": record past the end");
            }
            byte[] body = new byte[length];
            b.get(body);
            records.add(new Record(type, body));
        }
        return new FixtureFile(payload, records);
    }

    /**
     * Merges a stream part and its probe part back into the derivation's whole payload, as the oracle's
     * {@code Fixture.merge} does, and returns the payload's SHA-256, which the manifest records as
     * {@code payload_sha256}.
     *
     * @param stream the stream part
     * @param probes the probe part
     * @return the SHA-256 of the whole payload
     * @throws IOException if the parts do not fit together
     */
    public static String mergedSha256(FixtureFile stream, FixtureFile probes) throws IOException {
        var probed = new ArrayList<Record>();
        ByteBuffer positions = null;
        for (var i = 0; i < probes.records.size(); i++) {
            var r = probes.records.get(i);
            switch (r.type()) {
                case PROBE_DEF, PROBE -> probed.add(r);
                case META, SECTION -> {
                }
                case POSITIONS -> {
                    if (i != probes.records.size() - 1) {
                        throw new IOException("the positions record is not the probe part's last");
                    }
                    positions = r.buffer();
                }
                default -> throw new IOException("record type " + r.type() + " in a probe part");
            }
        }
        if (positions == null || positions.remaining() != 4 * probed.size()) {
            throw new IOException("the positions do not match the probe records");
        }
        var whole = new Record[stream.records.size() + probed.size()];
        var previous = -1;
        for (var r : probed) {
            var at = positions.getInt();
            if (at <= previous || at >= whole.length) {
                throw new IOException("position " + at + " out of order or past the end");
            }
            whole[at] = r;
            previous = at;
        }
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(new byte[] {'M', 'L', 'F', 'X', 1, 0});
            var next = 0;
            for (var r : whole) {
                var record = r != null ? r : stream.records.get(next++);
                digest.update((byte) record.type());
                digest.update(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(record.payload().length)
                        .array());
                digest.update(record.payload());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * {@return the records, in order}
     */
    public List<Record> records() {
        return records;
    }

    /**
     * Returns the records of one type.
     *
     * @param type the record type
     * @return the records, in order
     */
    public List<Record> records(int type) {
        return records.stream().filter(r -> r.type() == type).toList();
    }

    /**
     * {@return the SHA-256 of the payload, as the manifest records it}
     */
    public String payloadSha256() {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
