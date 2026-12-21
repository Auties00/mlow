package com.github.auties00.mlow.internal.encoder;

import com.github.auties00.mlow.fixtures.FixtureStream;

import java.nio.ByteBuffer;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** Reading and comparing the probe captures of the encoder's stage fixtures. */
final class Captures {
    private Captures() {
    }

    /** The entry and exit records of one probed function, paired call by call. */
    record Calls(List<FixtureStream.Probe> enter, List<FixtureStream.Probe> exit) {
        int size() {
            return enter.size();
        }

        List<ByteBuffer> in(int call) {
            return enter.get(call).captures();
        }

        List<ByteBuffer> out(int call) {
            return exit.get(call).captures();
        }
    }

    static Calls calls(String recipe, String enter, String exit) throws Exception {
        var stream = FixtureStream.load(recipe);
        var in = stream.probes(enter);
        var out = stream.probes(exit);
        assertFalse(in.isEmpty(), recipe + ": no records of " + enter);
        assertEquals(in.size(), out.size(), recipe + ": entry and exit records of " + enter);
        return new Calls(in, out);
    }

    static float[] floats(ByteBuffer b) {
        var out = new float[b.remaining() / 4];
        b.duplicate().order(b.order()).asFloatBuffer().get(out);
        return out;
    }

    static int[] ints(ByteBuffer b) {
        var out = new int[b.remaining() / 4];
        b.duplicate().order(b.order()).asIntBuffer().get(out);
        return out;
    }

    static void assertFloats(ByteBuffer expected, int expectedOffset, float[] actual, int offset, int count,
                             String where) {
        for (var i = 0; i < count; i++) {
            var want = expected.getFloat(4 * (expectedOffset + i));
            assertEquals(Float.floatToRawIntBits(want), Float.floatToRawIntBits(actual[offset + i]),
                    where + " [" + i + "]: " + want + " vs " + actual[offset + i]);
        }
    }

    static void assertFloats(ByteBuffer expected, float[] actual, int offset, int count, String where) {
        assertFloats(expected, 0, actual, offset, count, where);
    }
}
