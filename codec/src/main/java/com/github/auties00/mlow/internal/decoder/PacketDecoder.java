/* Implements MLow per spec/decoder/frame.md and spec/decoder/celt.md (the Opus layer: packet decoding, concealment,
   recovery, the CELT frames and the switches between MLow and CELT) and spec/bitstream.md. */
package com.github.auties00.mlow.internal.decoder;

import com.github.auties00.mlow.internal.bitstream.RangeDecoder;
import com.github.auties00.mlow.internal.celt.CeltDecoder;
import com.github.auties00.mlow.internal.framing.PacketParser;
import com.github.auties00.mlow.internal.math.Libm;
import com.github.auties00.smalt.exception.MediaException;

import java.util.Arrays;

/**
 * Decodes MLow streams the way the module's Opus layer does: MLow and CELT packets, the transitions between them (a
 * concealed overlap cross-faded in, or a CELT redundancy frame at the end of an MLow frame), concealment in the
 * layer's calls, recovery from the next packet's in-band redundancy, and the conversion of the layer's float
 * samples to 16-bit samples with its soft clipping.
 *
 * <p>A call that throws leaves the decoder as it was before the call. Instances are not thread-safe.
 */
public final class PacketDecoder {
    /** The most samples one packet decodes to at 48 kHz: 120 ms. */
    public static final int MAX_PACKET_SAMPLES = 5760;

    private static final int MODE_NONE = 0;
    private static final int MODE_CELT = 1002;
    private static final int MODE_MLOW = 1003;

    private final int sampleRate;
    private final int f20;
    private final int f10;
    private final int f5;
    private final int f25;
    private final FrameDecoder mlow;
    private final FrameDecoder mlowCheckpoint;
    private final CeltDecoder celt;
    private final CeltDecoder celtCheckpoint;

    // The Opus layer's state.
    /** The mode of the last frame decoded or concealed (0 before the first). */
    private int prevMode;
    /** Whether the last frame ended in a redundant CELT frame that leads into CELT. */
    private boolean prevRedundancy;
    /** The frame duration of the last packet, in samples: the longest concealment call. */
    private int frameSize;
    /** The mode of the last packet. */
    private int mode;
    /** The bandwidth of the last packet, 1101 (narrowband) to 1105 (fullband). */
    private int bandwidth;
    /** The coded channels of the last packet. */
    private int streamChannels;
    /** The soft clipper's memory. */
    private final float[] softclipMem = new float[1];
    private int prevModeSaved;
    private boolean prevRedundancySaved;
    private int frameSizeSaved;
    private int modeSaved;
    private int bandwidthSaved;
    private int streamChannelsSaved;
    private float softclipSaved;

    private final RangeDecoder ec = new RangeDecoder();
    private final Toc toc = new Toc();
    private final ParameterDecoder.State params = new ParameterDecoder.State();
    private final int[] offsets = new int[PacketParser.MAX_FRAMES];
    private final int[] sizes = new int[PacketParser.MAX_FRAMES];
    private final float[] pcm = new float[MAX_PACKET_SAMPLES];
    private final short[] mlowPcm = new short[MAX_PACKET_SAMPLES];
    private final float[] transition;
    private final float[] redundant;

    /**
     * Creates a decoder.
     *
     * @param sampleRate the output rate: 8000, 16000, 24000 or 48000
     */
    public PacketDecoder(int sampleRate) {
        this.sampleRate = sampleRate;
        f20 = sampleRate / 50;
        f10 = f20 >> 1;
        f5 = f10 >> 1;
        f25 = f5 >> 1;
        mlow = new FrameDecoder(sampleRate);
        mlowCheckpoint = new FrameDecoder(sampleRate);
        celt = new CeltDecoder(sampleRate, 1);
        celtCheckpoint = new CeltDecoder(sampleRate, 1);
        transition = new float[f5];
        redundant = new float[f5];
        resetLayer();
    }

    private void resetLayer() {
        prevMode = MODE_NONE;
        prevRedundancy = false;
        frameSize = sampleRate / 400;
        mode = MODE_NONE;
        bandwidth = 0;
        streamChannels = 1;
        softclipMem[0] = 0.0f;
    }

    /**
     * Sets the LPC postfilter mode.
     *
     * @param mode the mode, 0 to 7
     */
    public void postfilterMode(int mode) {
        mlow.postfilterMode = mode;
    }

    /**
     * Sets the low-pass cutoff of the 32 kHz layout.
     *
     * @param cutoff the cutoff in hertz: 8000, 12000, 16000 or 24000
     */
    public void cutoff(int cutoff) {
        mlow.cutoff = cutoff;
    }

    /**
     * Sets mode 7's activating bitrate (request 4096).
     *
     * @param bitrate the bitrate in bits per second, non-negative
     */
    public void neuralBitrate(int bitrate) {
        mlow.neuralBitrate = bitrate;
    }

    /**
     * Sets mode 7's hysteresis margin (request 4098).
     *
     * @param margin the margin in bits per second, non-negative
     */
    public void neuralMargin(int margin) {
        mlow.neuralMargin = margin;
    }

    /**
     * Returns the decoder to the state of a new one, keeping its postfilter mode, cutoff and mode 7's thresholds.
     */
    public void reset() {
        resetMlow();
        celt.resetState();
        resetLayer();
    }

    private void resetMlow() {
        var postfilterMode = mlow.postfilterMode;
        var cutoff = mlow.cutoff;
        var neuralBitrate = mlow.neuralBitrate;
        var neuralMargin = mlow.neuralMargin;
        mlow.reset();
        mlow.postfilterMode = postfilterMode;
        mlow.cutoff = cutoff;
        mlow.neuralBitrate = neuralBitrate;
        mlow.neuralMargin = neuralMargin;
    }

    /**
     * Copies the state of another decoder.
     *
     * @param other the decoder to copy
     */
    public void copyFrom(PacketDecoder other) {
        mlow.copyFrom(other.mlow);
        celt.copyFrom(other.celt);
        prevMode = other.prevMode;
        prevRedundancy = other.prevRedundancy;
        frameSize = other.frameSize;
        mode = other.mode;
        bandwidth = other.bandwidth;
        streamChannels = other.streamChannels;
        softclipMem[0] = other.softclipMem[0];
    }

    private void checkpoint() {
        mlowCheckpoint.copyFrom(mlow);
        celtCheckpoint.copyFrom(celt);
        prevModeSaved = prevMode;
        prevRedundancySaved = prevRedundancy;
        frameSizeSaved = frameSize;
        modeSaved = mode;
        bandwidthSaved = bandwidth;
        streamChannelsSaved = streamChannels;
        softclipSaved = softclipMem[0];
    }

    private void restore() {
        mlow.copyFrom(mlowCheckpoint);
        celt.copyFrom(celtCheckpoint);
        prevMode = prevModeSaved;
        prevRedundancy = prevRedundancySaved;
        frameSize = frameSizeSaved;
        mode = modeSaved;
        bandwidth = bandwidthSaved;
        streamChannels = streamChannelsSaved;
        softclipMem[0] = softclipSaved;
    }

    /**
     * Decodes one packet.
     *
     * <p>Every frame takes one slot of the duration the packet's first byte gives, a shorter frame padded with
     * silence; an MLow frame of at most one byte is concealed.
     *
     * @param packet the array holding the packet
     * @param offset the index of its first byte
     * @param length its length, positive
     * @param out receives the samples
     * @param outOffset the index of the first sample; {@link #MAX_PACKET_SAMPLES} must fit
     * @return the number of samples written
     * @throws MediaException.Malformed if the packet is invalid or corrupt
     * @throws MediaException.Unsupported if the packet uses two coded MLow channels
     */
    public int decode(byte[] packet, int offset, int length, short[] out, int outOffset) throws MediaException {
        var count = validate(packet, offset, length);
        var frame = packetFrameSize(packet[offset] & 0xFF);
        // The Opus layer's single conversion call takes the packet's duration.
        var n = count * frame;
        Arrays.fill(pcm, 0, n, 0.0f);
        checkpoint();
        try {
            decodeNative(packet, offset, count, n);
        } catch (MediaException e) {
            restore();
            throw e;
        }
        toShorts(n, out, outOffset);
        return n;
    }

    /**
     * Conceals a lost span the way the module's Opus layer does: in calls of at most the last packet's frame
     * duration and 120 ms, each split into 20 ms pieces, then 10 ms, then 5 ms (CELT) or the rest whole (MLow,
     * which conceals 5 ms as 10 ms of which the first half is kept, and below 10 ms gives silence); before the
     * first decoded frame, silence.
     *
     * @param out receives the samples
     * @param outOffset the index of the first sample
     * @param samples the span, a positive multiple of 2.5 ms
     * @return {@code samples}
     */
    public int conceal(short[] out, int outOffset, int samples) {
        Arrays.fill(pcm, 0, samples, 0.0f);
        concealNative(0, samples);
        toShorts(samples, out, outOffset);
        return samples;
    }

    /**
     * Rebuilds a lost span from the in-band redundancy of the packet that follows it: the part of the span before
     * the following packet's frame duration is concealed, and the last frame duration is decoded from the
     * redundant frames, or concealed when the packet carries none. A span shorter than that duration, a following
     * CELT packet, or a CELT packet before the span, conceals the whole span.
     *
     * @param packet the array holding the following packet
     * @param offset the index of its first byte
     * @param length its length, positive
     * @param out receives the samples
     * @param outOffset the index of the first sample
     * @param samples the span, a positive multiple of 2.5 ms
     * @return {@code samples}
     * @throws MediaException.Malformed if the packet is invalid or its redundancy corrupt
     * @throws MediaException.Unsupported if the packet uses two coded MLow channels
     */
    public int recover(byte[] packet, int offset, int length, short[] out, int outOffset, int samples)
            throws MediaException {
        var toc0 = packet[offset] & 0xFF;
        var celtPacket = toc0 >= 0xC0;
        // The Opus layer parses the packet before it decides to conceal instead.
        var count = PacketParser.parse(packet, offset, length, offsets, sizes);
        if (count < 0) {
            throw new MediaException.Malformed("invalid packet framing");
        }
        var frame = celtPacket ? 0 : packetFrameSize(toc0);
        Arrays.fill(pcm, 0, samples, 0.0f);
        if (celtPacket || samples < frame || mode == MODE_CELT) {
            concealNative(0, samples);
            toShorts(samples, out, outOffset);
            return samples;
        }
        var first = packet[offsets[0]] & 0xFF;
        if ((first & 0x82) == 0x82) {
            throw new MediaException.Malformed("MLow frame announcing several frames");
        }
        if (sizes[0] - 1 > 1 && (first & 0x42) == 0x42) {
            // Without its redundancy flag the frame is not read: the module conceals one slot.
            checkCodedFrame(first, frame / (sampleRate / 1000));
        }
        checkpoint();
        try {
            if (samples != frame) {
                concealNative(0, samples - frame);
            }
            frameSize = frame;
            bandwidth = bandwidthOf(toc0);
            mode = MODE_MLOW;
            streamChannels = (toc0 & 1) != 0 ? 2 : 1;
            decodeFrame(packet, offsets[0] + 1, sizes[0] - 1, first, pcm, samples - frame, frame, true);
        } catch (MediaException e) {
            restore();
            throw e;
        }
        toShorts(samples, out, outOffset);
        return samples;
    }

    /**
     * Checks a packet before any state changes, and splits it into {@link #offsets} and {@link #sizes}.
     *
     * @return the frame count
     */
    private int validate(byte[] packet, int offset, int length) throws MediaException {
        var count = PacketParser.parse(packet, offset, length, offsets, sizes);
        if (count < 0) {
            throw new MediaException.Malformed("invalid packet framing");
        }
        var toc0 = packet[offset] & 0xFF;
        if ((long) count * packetFrameSize(toc0) > 3L * sampleRate / 25) {
            // The Opus layer refuses a packet of more than 120 ms before decoding it.
            throw new MediaException.Malformed("MLow packet longer than 120 ms");
        }
        if (toc0 >= 0xC0) {
            return count;
        }
        var slotMs = Toc.durationMs(toc0);
        for (var f = 0; f < count; f++) {
            var frame = packet[offsets[f]] & 0xFF;
            if ((frame & 0x82) == 0x82) {
                throw new MediaException.Malformed("MLow frame announcing several frames");
            }
            if (sizes[f] - 1 <= 1) {
                // A frame of at most one byte is concealed; the module reads nothing else of its table of contents.
                continue;
            }
            checkCodedFrame(frame, slotMs);
        }
        return count;
    }

    /**
     * The Opus layer's packet decode ({@code opus_decode_native}, a packet of {@code count} frames already split):
     * every frame in turn, then the soft clipper, which runs on CELT packets only.
     */
    private void decodeNative(byte[] packet, int offset, int count, int n) throws MediaException {
        var toc0 = packet[offset] & 0xFF;
        var celtPacket = toc0 >= 0xC0;
        frameSize = packetFrameSize(toc0);
        bandwidth = bandwidthOf(toc0);
        mode = celtPacket ? MODE_CELT : MODE_MLOW;
        streamChannels = celtPacket ? ((toc0 & 2) != 0 ? 2 : 1) : ((toc0 & 1) != 0 ? 2 : 1);
        var at = 0;
        for (var f = 0; f < count; f++) {
            int samples;
            if (celtPacket) {
                samples = decodeFrame(packet, offsets[f], sizes[f], toc0, pcm, at, n - at, false);
            } else {
                samples = decodeFrame(packet, offsets[f] + 1, sizes[f] - 1, packet[offsets[f]] & 0xFF, pcm, at,
                        n - at, false);
            }
            at += samples;
        }
        if (mode == MODE_CELT) {
            softClip(at);
        } else {
            softclipMem[0] = 0.0f;
        }
    }

    /** The Opus layer's concealment of a span ({@code opus_decode_native} without data). */
    private void concealNative(int at, int samples) {
        var count = 0;
        while (count < samples) {
            try {
                count += decodeFrame(null, 0, 0, 0, pcm, at + count, samples - count, false);
            } catch (MediaException e) {
                throw new AssertionError("concealment does not parse", e);
            }
        }
    }

    /**
     * The Opus layer's frame decode ({@code opus_decode_frame}).
     *
     * @param data the packet, or {@code null} to conceal
     * @param dataOffset the index of the frame's payload (after an MLow frame's table of contents)
     * @param len the payload's length; at most 1 conceals
     * @param frameToc the frame's table-of-contents byte (an MLow frame's own, a CELT packet's first)
     * @param out receives the samples
     * @param at the index of the first sample in {@code out}
     * @param size the samples available
     * @param fec whether to decode the frame's in-band redundancy
     * @return the samples produced
     */
    private int decodeFrame(byte[] data, int dataOffset, int len, int frameToc, float[] out, int at, int size,
                            boolean fec) throws MediaException {
        size = Math.min(size, 3 * sampleRate / 25);
        if (len <= 1) {
            data = null;
            size = Math.min(size, frameSize);
        }
        int audiosize;
        int frameMode;
        int frameBandwidth;
        if (data != null) {
            audiosize = frameSize;
            frameMode = mode;
            frameBandwidth = bandwidth;
            ec.init(data, dataOffset, len);
        } else {
            audiosize = size;
            frameMode = prevRedundancy ? MODE_CELT : prevMode;
            frameBandwidth = 0;
            if (frameMode == MODE_NONE) {
                Arrays.fill(out, at, at + audiosize, 0.0f);
                return audiosize;
            }
            if (audiosize > f20) {
                var left = audiosize;
                var pos = at;
                do {
                    var ret = decodeFrame(null, 0, 0, 0, out, pos, Math.min(left, f20), false);
                    pos += ret;
                    left -= ret;
                } while (left > 0);
                return size;
            } else if (audiosize < f20) {
                if (audiosize > f10) {
                    audiosize = f10;
                } else if (frameMode != MODE_MLOW && audiosize > f5 && audiosize < f10) {
                    audiosize = f5;
                }
            }
        }
        var transitionOn = data != null && prevMode > 0
                && ((frameMode == MODE_CELT && prevMode != MODE_CELT && !prevRedundancy)
                || (frameMode != MODE_CELT && prevMode == MODE_CELT));
        if (transitionOn && frameMode == MODE_CELT) {
            decodeFrame(null, 0, 0, 0, transition, 0, Math.min(f5, audiosize), false);
        }
        // audiosize never exceeds size here: the packet checks keep every frame within its slot.
        var frame = audiosize;
        if (frameMode != MODE_CELT) {
            mlowFrame(data != null, frameToc, frame, fec);
        }
        var redundancy = false;
        var celtToMlow = false;
        var redundancyBytes = 0;
        if (!fec && frameMode != MODE_CELT && data != null && ec.error == 0 && ec.tell() + 17 <= 8 * len) {
            celtToMlow = ec.decBitLogp(1) != 0;
            var rb = len - ((ec.tell() + 7) >> 3);
            if (rb >= 0 && Integer.compareUnsigned(ec.storage, rb) >= 0
                    && Integer.compareUnsigned(ec.endOffs + rb, ec.storage) <= 0) {
                ec.storage -= rb;
                len -= rb;
                redundancyBytes = rb;
                redundancy = true;
            }
        }
        var startBand = frameMode != MODE_CELT ? 17 : 0;
        if (redundancy) {
            transitionOn = false;
        }
        if (transitionOn && frameMode != MODE_CELT) {
            decodeFrame(null, 0, 0, 0, transition, 0, Math.min(f5, audiosize), false);
        }
        if (frameBandwidth != 0) {
            celt.setEndBand(switch (frameBandwidth) {
                case 1101 -> 13;
                case 1102, 1103 -> 17;
                case 1104 -> 19;
                default -> 21;
            });
        }
        celt.setChannels(streamChannels);
        if (redundancy && celtToMlow) {
            celt.setStartBand(0);
            // The module clears the buffer first: a redundancy frame the CELT decoder refuses (over 1275 bytes)
            // leaves zeros.
            Arrays.fill(redundant, 0, f5, 0.0f);
            celt.decode(data, dataOffset + len, redundancyBytes, redundant, 0, f5, null);
        }
        celt.setStartBand(startBand);
        if (frameMode == MODE_MLOW) {
            Arrays.fill(out, at, at + frame, 0.0f);
        } else {
            if (frameMode != prevMode && prevMode > 0 && !prevRedundancy) {
                celt.resetState();
            }
            var ret = celt.decode(fec ? null : data, dataOffset, len, out, at, Math.min(f20, frame),
                    data != null ? ec : null);
            if (ret < 0) {
                throw new MediaException.Malformed("CELT frame using more bits than it holds");
            }
        }
        if (frameMode != MODE_CELT) {
            for (var i = 0; i < frame; i++) {
                out[at + i] = ((float) mlowPcm[i] * 0x1p-15f) + out[at + i];
            }
        }
        var window = celt.window();
        if (redundancy && !celtToMlow) {
            celt.resetState();
            celt.setStartBand(0);
            // The module clears the buffer first: a redundancy frame the CELT decoder refuses (over 1275 bytes)
            // leaves zeros.
            Arrays.fill(redundant, 0, f5, 0.0f);
            celt.decode(data, dataOffset + len, redundancyBytes, redundant, 0, f5, null);
            smoothFade(out, at + frame - f25, redundant, f25, out, at + frame - f25, window);
        }
        if (redundancy && celtToMlow && (prevMode != MODE_MLOW || prevRedundancy)) {
            System.arraycopy(redundant, 0, out, at, f25);
            smoothFade(redundant, f25, out, at + f25, out, at + f25, window);
        }
        if (transitionOn) {
            if (audiosize >= f5) {
                System.arraycopy(transition, 0, out, at, f25);
                smoothFade(transition, f25, out, at + f25, out, at + f25, window);
            } else {
                smoothFade(transition, 0, out, at, out, at, window);
            }
        }
        prevMode = frameMode;
        prevRedundancy = redundancy && !celtToMlow;
        return audiosize;
    }

    /**
     * The MLow decoder's call for one frame ({@code mlow_decode}): reset after CELT, then the frame decoded from
     * {@link #ec}, recovered from its redundancy, or concealed, into {@link #mlowPcm}.
     */
    private void mlowFrame(boolean coded, int frameToc, int frame, boolean fec) throws MediaException {
        if (prevMode == MODE_CELT) {
            resetMlow();
        }
        if (!coded) {
            if (frame == f5) {
                // The MLow decoder conceals at least 10 ms: 5 ms are concealed as 10 ms of which the first half is
                // kept.
                mlow.synthesize(toc, FrameDecoder.LOST, f10, mlowPcm, 0);
            } else {
                mlow.synthesize(toc, FrameDecoder.LOST, frame, mlowPcm, 0);
            }
            return;
        }
        toc.read(frameToc);
        if (fec && !toc.redundancy) {
            // The module turns a recovery without redundancy into a concealment, which runs whatever the previous
            // mode, and counts as a decoded frame for the next losses.
            mlow.synthesize(toc, FrameDecoder.LOST, frame, mlowPcm, 0);
            return;
        }
        params.copyFrom(mlow.params);
        try {
            mlow.parse(toc, ec, fec ? FrameDecoder.RECOVER : FrameDecoder.NORMAL, true);
        } catch (MediaException e) {
            mlow.params.copyFrom(params);
            throw e;
        }
        var m = mlow.synthesize(toc, fec ? FrameDecoder.RECOVER : FrameDecoder.NORMAL, 0, mlowPcm, 0);
        Arrays.fill(mlowPcm, m, frame, (short) 0);
    }

    /** The layer's cross-fade: {@code w^2 in2 + (1 - w^2) in1} over 2.5 ms, {@code w} the CELT window at 48 kHz. */
    private void smoothFade(float[] in1, int in1Offset, float[] in2, int in2Offset, float[] out, int outOffset,
                            float[] window) {
        var inc = 48000 / sampleRate;
        for (var i = 0; i < f25; i++) {
            var w = window[i * inc] * window[i * inc];
            out[outOffset + i] = (w * in2[in2Offset + i]) + ((1.0f - w) * in1[in1Offset + i]);
        }
    }

    /** {@code opus_pcm_soft_clip} on the first {@code n} samples of {@link #pcm}. */
    private void softClip(int n) {
        var x = pcm;
        if (n < 1) {
            return;
        }
        for (var i = 0; i < n; i++) {
            var v = x[i];
            v = v > 2.0f ? 2.0f : v;
            x[i] = v < -2.0f ? -2.0f : v;
        }
        var a = softclipMem[0];
        for (var i = 0; i < n; i++) {
            var ax = a * x[i];
            if (ax >= 0) {
                break;
            }
            x[i] = (ax * x[i]) + x[i];
        }
        var curr = 0;
        var x0 = x[0];
        while (true) {
            int i;
            for (i = curr; i < n; i++) {
                if (x[i] > 1.0f || x[i] < -1.0f) {
                    break;
                }
            }
            if (i == n) {
                a = 0;
                break;
            }
            var peakPos = i;
            var start = i;
            var end = i;
            var maxval = Math.abs(x[i]);
            while (start > 0 && x[i] * x[start - 1] >= 0) {
                start--;
            }
            while (end < n && x[i] * x[end] >= 0) {
                if (Math.abs(x[end]) > maxval) {
                    maxval = Math.abs(x[end]);
                    peakPos = end;
                }
                end++;
            }
            var special = start == 0 && x[i] * x[0] >= 0;
            a = (maxval - 1) / (maxval * maxval);
            a = (a * 0x1.01b2b2p-22f) + a;
            if (x[i] > 0) {
                a = -a;
            }
            for (i = start; i < end; i++) {
                x[i] = ((a * x[i]) * x[i]) + x[i];
            }
            if (special && peakPos >= 2 && peakPos > curr) {
                var offset = x0 - x[0];
                var delta = offset / (float) peakPos;
                for (i = curr; i < peakPos; i++) {
                    offset = offset - delta;
                    var v = offset + x[i];
                    v = v > 1.0f ? 1.0f : v;
                    x[i] = v < -1.0f ? -1.0f : v;
                }
            }
            curr = end;
            if (curr == n) {
                break;
            }
        }
        softclipMem[0] = a;
    }

    /** {@code opus_decode}'s conversion: {@code lrintf} of the clamped {@code 32768 x}. */
    private void toShorts(int n, short[] out, int outOffset) {
        for (var i = 0; i < n; i++) {
            var v = pcm[i] * 32768.0f;
            v = v > -32768.0f ? v : -32768.0f;
            v = v < 32767.0f ? v : 32767.0f;
            out[outOffset + i] = (short) Libm.lrintf(v);
        }
    }

    /** The samples of one frame of a packet at the output rate, from its first byte. */
    private int packetFrameSize(int toc0) {
        if (toc0 < 0xC0) {
            return Toc.durationMs(toc0) * (sampleRate / 1000);
        }
        var micros = switch ((toc0 >>> 2) & 3) {
            case 0 -> 2500;
            case 1 -> 5000;
            case 2 -> 10000;
            default -> 20000;
        };
        return (int) ((long) sampleRate * micros / 1000000);
    }

    /** The bandwidth the module's table-of-contents parse gives a packet. */
    private static int bandwidthOf(int toc0) {
        if (toc0 < 0xC0) {
            return (toc0 & 0x20) != 0 ? 1105 : 1103;
        }
        var b = (toc0 >>> 2) & 15;
        return b < 4 ? 1101 : b < 8 ? 1103 : b < 12 ? 1104 : 1105;
    }

    /**
     * Checks the table of contents of a coded MLow frame: a CELT byte inside an MLow packet is invalid (the module
     * would read it as MLow comfort noise), a frame longer than its slot fails the module's call, and two coded
     * channels are unsupported.
     */
    private static void checkCodedFrame(int frame, int slotMs) throws MediaException {
        if (frame >= 0xC0) {
            throw new MediaException.Malformed("CELT table of contents inside an MLow packet");
        }
        if ((frame & 0x01) != 0) {
            throw new MediaException.Unsupported.Feature("MLow stereo", "two coded MLow channels");
        }
        if (Toc.durationMs(frame) > slotMs) {
            throw new MediaException.Malformed("MLow frame longer than the packet's frame duration");
        }
    }
}
