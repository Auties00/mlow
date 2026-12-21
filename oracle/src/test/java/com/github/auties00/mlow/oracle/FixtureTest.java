package com.github.auties00.mlow.oracle;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("Fixture")
class FixtureTest {
    @Test
    @DisplayName("round-trips records through the gzip file")
    void roundTrip() throws IOException {
        Fixture.Writer w = new Fixture.Writer();
        w.text(Fixture.META, "recipe=x\n");
        w.record(Fixture.PACKET, new Fixture.Body().i32(7).bytes(new byte[]{1, 2, 3}).build());
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        Fixture.write(w.payload(), file);
        byte[] payload = Fixture.read(new ByteArrayInputStream(file.toByteArray()));
        assertArrayEquals(w.payload(), payload);
        List<Fixture.Record> records = Fixture.records(payload);
        assertEquals(2, records.size());
        assertEquals(Fixture.PACKET, records.get(1).type());
        assertEquals(7, records.get(1).buffer().getInt());
        assertEquals(1, w.count(Fixture.PACKET));
    }

    @Test
    @DisplayName("refuses a truncated payload")
    void truncated() {
        Fixture.Writer w = new Fixture.Writer();
        w.record(Fixture.PACKET, new byte[10]);
        byte[] p = w.payload();
        assertThrows(IOException.class, () -> Fixture.records(java.util.Arrays.copyOf(p, p.length - 1)));
    }

    @Test
    @DisplayName("splits a payload into its stream and probe parts, in order, and merges them back")
    void split() throws IOException {
        Fixture.Writer w = new Fixture.Writer();
        w.text(Fixture.META, "recipe=x\n");
        w.text(Fixture.SECTION, "encode");
        w.record(Fixture.INPUT, new byte[4]);
        w.record(Fixture.PROBE_DEF, new Fixture.Body().u16(0).bytes("f enter arg0".getBytes()).build());
        w.record(Fixture.PROBE, new Fixture.Body().u16(0).u8(0).i32(0).i32(0).build());
        w.record(Fixture.PACKET, new Fixture.Body().i32(0).bytes(new byte[]{9}).build());
        w.record(Fixture.PROBE, new Fixture.Body().u16(0).u8(0).i32(1).i32(0).build());
        w.record(Fixture.PACKET, new Fixture.Body().i32(1).bytes(new byte[]{8}).build());
        w.text(Fixture.SECTION, "decode 16000 plain");
        w.record(Fixture.PROBE, new Fixture.Body().u16(0).u8(1).i32(0).i32(0).build());
        w.record(Fixture.DEC_PCM, new byte[11]);
        byte[] payload = w.payload();
        Fixture.Split parts = Fixture.split(payload);
        assertEquals(List.of(Fixture.META, Fixture.SECTION, Fixture.INPUT, Fixture.PACKET, Fixture.PACKET,
                Fixture.SECTION, Fixture.DEC_PCM), types(parts.stream()));
        assertEquals(List.of(Fixture.META, Fixture.SECTION, Fixture.PROBE_DEF, Fixture.PROBE, Fixture.PROBE,
                Fixture.SECTION, Fixture.PROBE, Fixture.POSITIONS), types(parts.probes()));
        assertArrayEquals(payload, Fixture.merge(parts.stream(), parts.probes()));
        // without the stream's last record (the decoded PCM, 16 bytes) the merge is another payload
        byte[] shorter = java.util.Arrays.copyOf(parts.stream(), parts.stream().length - 16);
        assertEquals(false, java.util.Arrays.equals(payload, Fixture.merge(shorter, parts.probes())));
        // without its first records, the probe positions run past the end
        Fixture.Writer few = new Fixture.Writer();
        few.text(Fixture.META, "recipe=x\n");
        assertThrows(IOException.class, () -> Fixture.merge(few.payload(), parts.probes()));
    }

    @Test
    @DisplayName("a payload without probes is its own stream part")
    void splitWithoutProbes() throws IOException {
        Fixture.Writer w = new Fixture.Writer();
        w.text(Fixture.META, "recipe=x\n");
        w.record(Fixture.PACKET, new Fixture.Body().i32(0).bytes(new byte[]{9}).build());
        byte[] payload = w.payload();
        Fixture.Split parts = Fixture.split(payload);
        assertArrayEquals(payload, parts.stream());
        assertEquals(null, parts.probes());
    }

    private static List<Integer> types(byte[] payload) throws IOException {
        return Fixture.records(payload).stream().map(Fixture.Record::type).toList();
    }
}
