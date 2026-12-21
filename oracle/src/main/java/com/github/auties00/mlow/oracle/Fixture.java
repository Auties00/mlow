/* Implements the oracle's fixture format, specified in this class's documentation. */
package com.github.auties00.mlow.oracle;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * The fixture format: the records of one derivation, independent of the runtime that produced them.
 *
 * <p>A derivation's payload is stored in two parts ({@link #split}): the stream part in the repository
 * ({@code <recipe>.mlfx.gz}), and the probe part, when the recipe probes, in the hosted test data
 * ({@code <recipe>.probes.mlfx.gz}; see {@code tools/testdata/README.md}). Both have the format below.
 *
 * <p>A fixture file ({@code <recipe>.mlfx.gz}) is a gzip stream of the payload. The payload is the magic
 * {@code MLFX}, a u16 version (1), then records, each a u8 type, a u32 length and that many bytes; integers are
 * little-endian. The manifest records the SHA-256 of the payload, not of the gzip bytes, so a fixture checks the
 * same whatever deflater wrote it. Record types and payloads:
 * <ul>
 *   <li>{@link #META}: UTF-8 {@code key=value} lines (recipe, build, signal, settings);</li>
 *   <li>{@link #SECTION}: UTF-8 name of what follows ({@code encode}, {@code decode <rate> <pass>});</li>
 *   <li>{@link #INPUT}: the encoder's input, s16 samples;</li>
 *   <li>{@link #PACKET}: u32 packet index, the packet bytes;</li>
 *   <li>{@link #ENC_RANGE}: u32 packet index, u32 final range of the encoder (request 4031);</li>
 *   <li>{@link #DEC_PCM}: u32 packet index, i32 the decoder's return value, u8 flags (1 lost, 2 recovered by FEC),
 *       then the s16 samples;</li>
 *   <li>{@link #DEC_RANGE}: u32 packet index, u32 final range of the decoder (request 4031);</li>
 *   <li>{@link #PROBE_DEF}: u16 probe id, then the probe as written in the recipe (UTF-8);</li>
 *   <li>{@link #PROBE}: u16 probe id, u8 phase (0 entry, 1 exit), u32 packet index, u32 call number within the
 *       section, then each capture as a u32 length and its bytes;</li>
 *   <li>{@link #TABLE}: u16 table index, the table bytes with pointers cleared (heap tables);</li>
 *   <li>{@link #POSITIONS}: in a probe part only, its last record: for each {@link #PROBE_DEF} and {@link #PROBE}
 *       record of the part, in order, a u32, its index among the records of the whole payload ({@link #merge}).</li>
 * </ul>
 *
 * <p>This class is thread-safe; its writers and readers are not.
 */
public final class Fixture {
    /** The magic at the start of the payload. */
    public static final byte[] MAGIC = {'M', 'L', 'F', 'X'};
    /** The payload version. */
    public static final int VERSION = 1;
    /** Record type: metadata. */
    public static final int META = 1;
    /** Record type: section start. */
    public static final int SECTION = 2;
    /** Record type: encoder input. */
    public static final int INPUT = 3;
    /** Record type: encoded packet. */
    public static final int PACKET = 4;
    /** Record type: encoder final range. */
    public static final int ENC_RANGE = 5;
    /** Record type: decoded PCM of one packet. */
    public static final int DEC_PCM = 6;
    /** Record type: decoder final range. */
    public static final int DEC_RANGE = 7;
    /** Record type: probe definition. */
    public static final int PROBE_DEF = 8;
    /** Record type: probe record. */
    public static final int PROBE = 9;
    /** Record type: heap table. */
    public static final int TABLE = 10;
    /** Record type: the positions of a probe part's probe records in the whole payload. */
    public static final int POSITIONS = 11;

    private Fixture() {
    }

    /**
     * One record.
     *
     * @param type the record type
     * @param payload the record payload
     */
    public record Record(int type, byte[] payload) {
        /**
         * {@return the payload as a little-endian buffer}
         */
        public ByteBuffer buffer() {
            return ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    /**
     * Accumulates the records of a derivation in memory.
     */
    public static final class Writer {
        private final ByteArrayOutputStream payload = new ByteArrayOutputStream(1 << 20);
        private final int[] counts = new int[16];

        /**
         * Creates a writer and writes the magic and the version.
         */
        public Writer() {
            payload.writeBytes(MAGIC);
            payload.write(VERSION & 0xFF);
            payload.write(VERSION >>> 8);
        }

        /**
         * Writes a record.
         *
         * @param type the record type
         * @param body the record payload
         */
        public void record(int type, byte[] body) {
            payload.write(type);
            ByteBuffer len = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(body.length);
            payload.writeBytes(len.array());
            payload.writeBytes(body);
            counts[type]++;
        }

        /**
         * Writes a UTF-8 text record.
         *
         * @param type the record type
         * @param text the text
         */
        public void text(int type, String text) {
            record(type, text.getBytes(StandardCharsets.UTF_8));
        }

        /**
         * {@return the payload written so far}
         */
        public byte[] payload() {
            return payload.toByteArray();
        }

        /**
         * Returns the number of records of a type written so far.
         *
         * @param type the record type
         * @return the count
         */
        public int count(int type) {
            return counts[type];
        }
    }

    /**
     * Builds a record payload from little-endian fields.
     */
    public static final class Body {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        /**
         * Appends a u8.
         *
         * @param v the value
         * @return this body
         */
        public Body u8(int v) {
            out.write(v);
            return this;
        }

        /**
         * Appends a u16.
         *
         * @param v the value
         * @return this body
         */
        public Body u16(int v) {
            out.write(v);
            out.write(v >>> 8);
            return this;
        }

        /**
         * Appends a 32-bit integer.
         *
         * @param v the value
         * @return this body
         */
        public Body i32(int v) {
            out.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array());
            return this;
        }

        /**
         * Appends bytes.
         *
         * @param b the bytes
         * @return this body
         */
        public Body bytes(byte[] b) {
            out.writeBytes(b);
            return this;
        }

        /**
         * Appends s16 samples.
         *
         * @param samples the samples
         * @param length how many
         * @return this body
         */
        public Body s16(short[] samples, int length) {
            ByteBuffer b = ByteBuffer.allocate(2 * length).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < length; i++) {
                b.putShort(samples[i]);
            }
            out.writeBytes(b.array());
            return this;
        }

        /**
         * {@return the payload}
         */
        public byte[] build() {
            return out.toByteArray();
        }
    }

    /**
     * Writes a payload as a fixture file.
     *
     * @param payload the payload
     * @param out where to write the gzip stream
     * @throws IOException if writing fails
     */
    public static void write(byte[] payload, OutputStream out) throws IOException {
        try (GZIPOutputStream gz = new GZIPOutputStream(out, 1 << 16)) {
            gz.write(payload);
        }
    }

    /**
     * Reads a fixture file's payload.
     *
     * @param in the gzip stream
     * @return the payload
     * @throws IOException if reading fails
     */
    public static byte[] read(InputStream in) throws IOException {
        try (GZIPInputStream gz = new GZIPInputStream(in, 1 << 16)) {
            return gz.readAllBytes();
        }
    }

    /**
     * Splits a payload into records.
     *
     * @param payload the payload
     * @return the records, in order
     * @throws IOException if the payload is malformed
     */
    public static List<Record> records(byte[] payload) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        if (payload.length < 6 || payload[0] != 'M' || payload[1] != 'L' || payload[2] != 'F' || payload[3] != 'X') {
            throw new IOException("not a fixture payload");
        }
        b.position(4);
        int version = b.getShort() & 0xFFFF;
        if (version != VERSION) {
            throw new IOException("fixture version " + version);
        }
        List<Record> out = new ArrayList<>();
        while (b.hasRemaining()) {
            if (b.remaining() < 5) {
                throw new IOException("truncated record header");
            }
            int type = b.get() & 0xFF;
            int length = b.getInt();
            if (length < 0 || length > b.remaining()) {
                throw new IOException("record length " + length + " past the end");
            }
            byte[] body = new byte[length];
            b.get(body);
            out.add(new Record(type, body));
        }
        return out;
    }

    /**
     * The two parts of a derivation's payload: the stream part, committed with the repository, and the probe part,
     * kept in the hosted test data.
     *
     * @param stream the payload of every record but {@link #PROBE_DEF} and {@link #PROBE}, in order
     * @param probes the payload of the {@link #META}, {@link #SECTION}, {@link #PROBE_DEF} and {@link #PROBE}
     *        records, in order, then a {@link #POSITIONS} record, or {@code null} when the derivation has no probe
     *        definition or record
     */
    public record Split(byte[] stream, byte[] probes) {
    }

    /**
     * Splits a derivation's payload into its stream part and its probe part.
     *
     * <p>Every record goes to the stream part except the probe definitions and records, which go to the probe part
     * with a copy of the metadata and of every section record, so that each probe record still follows the section it
     * was recorded in, and a last {@link #POSITIONS} record that places the probe definitions and records in the whole
     * payload, so that {@link #merge} gives it back. The records of each part keep their order; a payload without
     * probe definitions or records gives itself, unchanged, as the stream part.
     *
     * @param payload the payload
     * @return the parts
     * @throws IOException if the payload is malformed
     */
    public static Split split(byte[] payload) throws IOException {
        List<Record> records = records(payload);
        if (records.stream().noneMatch(r -> r.type() == PROBE_DEF || r.type() == PROBE)) {
            return new Split(payload, null);
        }
        Writer stream = new Writer();
        Writer probes = new Writer();
        Body positions = new Body();
        for (int i = 0; i < records.size(); i++) {
            Record r = records.get(i);
            switch (r.type()) {
                case PROBE_DEF, PROBE -> {
                    probes.record(r.type(), r.payload());
                    positions.i32(i);
                }
                case META, SECTION -> {
                    stream.record(r.type(), r.payload());
                    probes.record(r.type(), r.payload());
                }
                case POSITIONS -> throw new IOException("a whole payload holds no positions record");
                default -> stream.record(r.type(), r.payload());
            }
        }
        probes.record(POSITIONS, positions.build());
        Split split = new Split(stream.payload(), probes.payload());
        if (!Arrays.equals(merge(split.stream(), split.probes()), payload)) {
            throw new AssertionError("the split does not merge back to the payload");
        }
        return split;
    }

    /**
     * Merges a stream part and its probe part back into the derivation's whole payload: the probe definitions and
     * records go to the positions the probe part's {@link #POSITIONS} record names, the stream part's records fill
     * the others in order, and the probe part's copies of the metadata and sections are dropped.
     *
     * @param stream the stream part's payload
     * @param probes the probe part's payload
     * @return the whole payload
     * @throws IOException if a part is malformed or the parts do not fit together
     */
    public static byte[] merge(byte[] stream, byte[] probes) throws IOException {
        List<Record> kept = records(stream);
        List<Record> probed = new ArrayList<>();
        ByteBuffer positions = null;
        List<Record> part = records(probes);
        for (int i = 0; i < part.size(); i++) {
            Record r = part.get(i);
            switch (r.type()) {
                case PROBE_DEF, PROBE -> probed.add(r);
                case META, SECTION -> {
                }
                case POSITIONS -> {
                    if (i != part.size() - 1) {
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
        Record[] whole = new Record[kept.size() + probed.size()];
        int previous = -1;
        for (Record r : probed) {
            int at = positions.getInt();
            if (at <= previous || at >= whole.length) {
                throw new IOException("position " + at + " out of order or past the end");
            }
            whole[at] = r;
            previous = at;
        }
        Writer out = new Writer();
        int next = 0;
        for (Record r : whole) {
            Record record = r != null ? r : kept.get(next++);
            out.record(record.type(), record.payload());
        }
        return out.payload();
    }

    /**
     * Returns the SHA-256 of a payload, as the manifest records it.
     *
     * @param payload the payload
     * @return the digest, in lowercase hex
     */
    public static String sha256(byte[] payload) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
