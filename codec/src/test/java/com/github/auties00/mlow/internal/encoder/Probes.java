package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.fixtures.FixtureStream;
import com.github.auties00.mlow.internal.bitstream.RangeEncoder;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static com.github.auties00.smalt.testkit.Skip.unless;

/** Shared readers of the encoder probe fixtures ({@code enc-pitch-*}). */
final class Probes {
    /** The recipes that probe every frame: the frame encoder, the parameter coding and the bit-rate feedback. */
    static final String[] RECIPES = {"enc-pitch-wb16k", "enc-pitch-cx1", "enc-pitch-cx2", "enc-pitch-cx3",
            "enc-pitch-cx4", "enc-pitch-cx6", "enc-pitch-lr8k", "enc-pitch-fec", "enc-pitch-r4070", "enc-pitch-f10",
            "enc-pitch-f10-lr", "enc-pitch-f10-dtx", "enc-pitch-f20", "enc-pitch-f120", "enc-pitch-swb48k",
            "enc-pitch-dev-wb16k", "enc-pitch-dev-cx1"};
    /** The recipes that probe the pitch search's helpers; the development ones are not derived by default. */
    static final String[] HELPERS = {"enc-pitch-helpers", "enc-pitch-dev-wb16k", "enc-pitch-dev-cx1"};
    /** The development recipes (not derived by default), which alone probe the contour cost, by address. */
    static final String[] DEVELOPMENT = {"enc-pitch-dev-wb16k", "enc-pitch-dev-cx1"};

    private Probes() {
    }

    /** Loads a fixture, skipping the test when it has not been derived. */
    static FixtureStream load(String recipe) throws IOException {
        unless(Files.exists(FixtureStream.FIXTURES.resolve(recipe + ".mlfx.gz")), "opt-in:dev-fixtures",
                "development recipe " + recipe + " is not derived into the committed fixtures");
        return FixtureStream.load(recipe);
    }

    /** The frame length of a recipe at 16 kHz. */
    static int frameLength(String recipe) {
        return recipe.contains("-f10") ? 160 : 320;
    }

    static float[] floats(ByteBuffer b) {
        var out = new float[b.remaining() / 4];
        for (var i = 0; i < out.length; i++) {
            out[i] = b.getFloat(4 * i);
        }
        return out;
    }

    static int[] ints(ByteBuffer b) {
        var out = new int[b.remaining() / 4];
        for (var i = 0; i < out.length; i++) {
            out[i] = b.getInt(4 * i);
        }
        return out;
    }

    /** Loads the module's range encoder record from its word 1 on (past the buffer pointer) into an encoder. */
    static void loadEncoder(ByteBuffer b, RangeEncoder ec, byte[] buffer) {
        ec.buf = buffer;
        ec.base = 0;
        ec.storage = b.getInt(0);
        ec.endOffs = b.getInt(4);
        ec.endWindow = b.getInt(8);
        ec.nendBits = b.getInt(12);
        ec.nbitsTotal = b.getInt(16);
        ec.offs = b.getInt(20);
        ec.rng = b.getInt(24);
        ec.val = b.getInt(28);
        ec.ext = b.getInt(32);
        ec.rem = b.getInt(36);
        ec.error = b.getInt(40);
    }

    /** Asserts that an encoder equals the module's range encoder record from its word 1 on. */
    static void assertEncoder(ByteBuffer b, RangeEncoder ec, String where) {
        assertEquals(b.getInt(0), ec.storage, where + " storage");
        assertEquals(b.getInt(4), ec.endOffs, where + " end offset");
        assertEquals(b.getInt(8), ec.endWindow, where + " end window");
        assertEquals(b.getInt(12), ec.nendBits, where + " end bits");
        assertEquals(b.getInt(16), ec.nbitsTotal, where + " total bits");
        assertEquals(b.getInt(20), ec.offs, where + " offset");
        assertEquals(b.getInt(24), ec.rng, where + " range");
        assertEquals(b.getInt(28), ec.val, where + " value");
        assertEquals(b.getInt(32), ec.ext, where + " extension");
        assertEquals(b.getInt(36), ec.rem, where + " remainder");
        assertEquals(b.getInt(40), ec.error, where + " error");
    }

    /** Tells whether an encoder equals the module's range encoder record from its word 1 on. */
    static boolean sameEncoder(ByteBuffer b, RangeEncoder ec) {
        return b.getInt(0) == ec.storage && b.getInt(4) == ec.endOffs && b.getInt(8) == ec.endWindow
                && b.getInt(12) == ec.nendBits && b.getInt(16) == ec.nbitsTotal && b.getInt(20) == ec.offs
                && b.getInt(24) == ec.rng && b.getInt(28) == ec.val && b.getInt(32) == ec.ext
                && b.getInt(36) == ec.rem && b.getInt(40) == ec.error;
    }

    /** Reads the first 760 bytes of the module's 1416-byte parameter record (the fields the coder reads). */
    static void loadRecord(ByteBuffer b, ParameterRecord r) {
        r.type = b.getInt(0);
        for (var k = 0; k < 4; k++) {
            r.gainIndex[k] = b.getShort(4 + 2 * k);
            r.ltpIndex[k] = b.getShort(12 + 2 * k);
            r.gain[k] = b.getInt(104 + 4 * k);
        }
        for (var k = 0; k < 17; k++) {
            r.lsfIndex[k] = b.get(20 + k);
        }
        r.interpolation = b.getInt(40);
        r.contour = b.getInt(44);
        for (var k = 0; k < 14; k++) {
            r.lag[k] = b.getInt(48 + 4 * k);
        }
        for (var k = 0; k < ParameterRecord.MAX_SAMPLES; k++) {
            r.pulse[k] = b.getShort(120 + 2 * k);
        }
    }
}
