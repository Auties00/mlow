/* Implements MLow per spec/decoder/parameters.md. */
package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.internal.bitstream.RangeDecoder;
import com.github.auties00.smalt.exception.MediaException;

/**
 * Decodes the parameters of every frame an MLow frame payload holds, before any synthesis: the redundant frames of
 * the packet before it (skipped in a normal decode, taken in a recovery), the frames proper, and the check that the
 * payload was consumed exactly.
 *
 * <p>A payload of 10 or 20 ms holds one frame of 160 or 320 samples at 16 kHz; one of 60 or 120 ms holds three or six
 * frames of 320 samples. The redundant frames, present when the table of contents announces them, come first and
 * describe the packet before.
 */
final class FrameParser {
    /** The most frames a payload holds: 120 ms of 20 ms frames. */
    static final int MAX_FRAMES = 6;

    final FrameParameters[] frames = new FrameParameters[MAX_FRAMES];
    private final FrameParameters scratch = new FrameParameters();
    /** The number of frames of the last payload. */
    int count;
    /** The frame length of the last payload, in samples at 16 kHz. */
    int frameLength;
    /** The number of subframes per frame of the last payload. */
    int subframes;
    /** Whether the last payload's parameters were all decoded and consumed it exactly. */
    boolean consumed;
    /** The bytes of the last payload. */
    int payloadBytes;
    /** The bytes the last payload's redundant frames took, rounded up, in a normal decode; 0 otherwise. */
    int redundancyBytes;

    FrameParser() {
        for (var i = 0; i < MAX_FRAMES; i++) {
            frames[i] = new FrameParameters();
        }
    }

    /**
     * Decodes the parameters of a payload.
     *
     * @param state the parameter decoder's prediction state
     * @param ec the range decoder, initialized on the payload
     * @param toc the frame's table of contents
     * @param recover whether to decode the redundant frames as the output (a recovery) rather than the frames proper
     * @param checkLength whether to check that the payload was consumed exactly (single coded channel)
     * @throws MediaException.Malformed if a symbol falls in a range of no frequency
     */
    void parse(ParameterDecoder.State state, RangeDecoder ec, Toc toc, boolean recover, boolean checkLength)
            throws MediaException.Malformed {
        var duration = toc.durationMs;
        var low = toc.lowBitrate ? 1 : 0;
        var longFrames = duration > 10 ? 1 : 0;
        frameLength = longFrames != 0 ? 320 : 160;
        subframes = 1 << (longFrames - low + 1);
        count = (duration + 10) / 20;
        payloadBytes = ec.storage;
        redundancyBytes = 0;
        if (!recover && toc.redundancy) {
            var before = ec.nbitsTotal + Integer.numberOfLeadingZeros(ec.rng);
            skipRedundancy(state, ec, toc);
            redundancyBytes = ((ec.nbitsTotal + Integer.numberOfLeadingZeros(ec.rng)) - before + 7) >>> 3;
        }
        var continues = false;
        for (var i = 0; i < count; i++) {
            var frame = frames[i];
            // The module clears its parameter record once per payload: a decoded frame keeps the fields it does not
            // overwrite. (The frame loop later rewrites some fields of comfort-noise frames after the first.)
            if (i == 0) {
                frame.clear();
            } else {
                frame.copyFrom(frames[i - 1]);
            }
            if (!(toc.comfortNoise && i > 0)) {
                continues = ParameterDecoder.decode(state, ec, frameLength, subframes, toc.active, continues,
                        toc.lowBitrate, i, toc.comfortNoise, frame);
                if (toc.rate > 16000) {
                    ParameterDecoder.decodeHighband(state, ec, frameLength, frame.type, continues, toc.lowBitrate,
                            frame);
                }
            }
            continues = true;
        }
        if (recover) {
            skipRedundancy(state, ec, toc);
        }
        var used = (ec.tell() + 7) >>> 3;
        consumed = !checkLength || used >= ec.storage && used <= ec.storage + 4 && ec.error == 0;
    }

    /**
     * Decodes the redundant frames of a payload into scratch space, for their effect on the range decoder and the
     * prediction state.
     */
    private void skipRedundancy(ParameterDecoder.State state, RangeDecoder ec, Toc toc)
            throws MediaException.Malformed {
        if (toc.durationMs < 10) {
            return;
        }
        var continues = false;
        for (var i = 0; i < count; i++) {
            scratch.clear();
            continues = ParameterDecoder.decode(state, ec, frameLength, subframes, true, continues, toc.lowBitrate, i,
                    false, scratch);
            if (toc.rate >= 16001) {
                ParameterDecoder.decodeHighband(state, ec, frameLength, scratch.type, continues, toc.lowBitrate,
                        scratch);
            }
            continues = true;
        }
    }
}
