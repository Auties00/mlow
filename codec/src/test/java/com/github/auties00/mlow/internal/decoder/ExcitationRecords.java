package com.github.auties00.mlow.internal.decoder;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Reads and checks the module's 56-byte excitation state record, for tests outside this package.
 */
public final class ExcitationRecords {
    private ExcitationRecords() {
    }

    /**
     * Loads a state from the module's record.
     *
     * @param b the bytes, little-endian
     * @param at the offset of the record
     * @param e receives the state
     */
    public static void load(ByteBuffer b, int at, Excitation e) {
        for (var i = 0; i < 11; i++) {
            e.f[i] = b.getFloat(at + 4 * i);
        }
        e.previousVoiced = b.getInt(at + 44);
        e.count = b.getInt(at + 48);
        e.seed[0] = b.getInt(at + 52);
    }

    /**
     * Asserts that a state equals the module's record, floats by raw bits.
     *
     * @param b the bytes, little-endian
     * @param at the offset of the record
     * @param e the state
     * @param where the failure message's prefix
     */
    public static void assertState(ByteBuffer b, int at, Excitation e, String where) {
        for (var i = 0; i < 11; i++) {
            assertEquals(b.getInt(at + 4 * i), Float.floatToRawIntBits(e.f[i]), where + " excitation float " + i);
        }
        assertEquals(b.getInt(at + 44), e.previousVoiced, where + " excitation voiced");
        assertEquals(b.getInt(at + 48), e.count, where + " excitation count");
        assertEquals(b.getInt(at + 52), e.seed[0], where + " excitation seed");
    }
}
