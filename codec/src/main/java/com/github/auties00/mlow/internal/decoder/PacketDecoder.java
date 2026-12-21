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
 * samples to 16-bit samples with its soft clipping; into one or two output channels, interleaved, from packets of one
 * or two coded channels ({@code mlow_decode}'s channel handling for MLow).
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
    /** The output channels, 1 or 2. */
    private final int channels;
    private final int f20;
    private final int f10;
    private final int f5;
    private final int f25;
    /** The MLow decoder of the first coded channel. */
    private final FrameDecoder mlow;
    private final FrameDecoder mlowCheckpoint;
    /** The MLow decoder of the second coded channel. */
    private final FrameDecoder second;
    private final FrameDecoder secondCheckpoint;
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
    /** The soft clipper's memory, per output channel. */
    private final float[] softclipMem;
    private int prevModeSaved;
    private boolean prevRedundancySaved;
    private int frameSizeSaved;
    private int modeSaved;
    private int bandwidthSaved;
    private int streamChannelsSaved;
    private final float[] softclipSaved;

    private final RangeDecoder ec = new RangeDecoder();
    private final Toc toc = new Toc();
    private final ParameterDecoder.State params = new ParameterDecoder.State();
    private final ParameterDecoder.State secondParams = new ParameterDecoder.State();
    private final int[] offsets = new int[PacketParser.MAX_FRAMES];
    private final int[] sizes = new int[PacketParser.MAX_FRAMES];
    private final float[] pcm;
    /** The MLow samples of a frame, in the output channels, interleaved. */
    private final short[] mlowPcm;
    /** The MLow samples of a frame's first coded channel, then of its second. */
    private final short[] firstPcm = new short[MAX_PACKET_SAMPLES];
    private final short[] secondPcm = new short[MAX_PACKET_SAMPLES];
    private final float[] transition;
    private final float[] redundant;

    /**
     * Creates a decoder of mono output.
     *
     * @param sampleRate the output rate: 8000, 16000, 24000 or 48000
     */
    public PacketDecoder(int sampleRate) {
        this(sampleRate, 1);
    }

    /**
     * Creates a decoder.
     *
     * @param sampleRate the output rate: 8000, 16000, 24000 or 48000
     * @param channels the output channels, 1 or 2
     */
    public PacketDecoder(int sampleRate, int channels) {
        this.sampleRate = sampleRate;
        this.channels = channels;
        f20 = sampleRate / 50;
        f10 = f20 >> 1;
        f5 = f10 >> 1;
        f25 = f5 >> 1;
        mlow = new FrameDecoder(sampleRate);
        mlowCheckpoint = new FrameDecoder(sampleRate);
        second = new FrameDecoder(sampleRate);
        secondCheckpoint = new FrameDecoder(sampleRate);
        celt = new CeltDecoder(sampleRate, channels);
        celtCheckpoint = new CeltDecoder(sampleRate, channels);
        pcm = new float[MAX_PACKET_SAMPLES * channels];
        mlowPcm = new short[MAX_PACKET_SAMPLES * channels];
        transition = new float[f5 * channels];
        redundant = new float[f5 * channels];
        softclipMem = new float[channels];
        softclipSaved = new float[channels];
        resetLayer();
    }

    private void resetLayer() {
        prevMode = MODE_NONE;
        prevRedundancy = false;
        frameSize = sampleRate / 400;
        mode = MODE_NONE;
        bandwidth = 0;
        streamChannels = 1;
        Arrays.fill(softclipMem, 0.0f);
    }

    /**
     * Sets the LPC postfilter mode.
     *
     * @param mode the mode, 0 to 7
     */
    public void postfilterMode(int mode) {
        mlow.postfilterMode = mode;
        second.postfilterMode = mode;
    }

    /**
     * Sets the low-pass cutoff of the 32 kHz layout.
     *
     * @param cutoff the cutoff in hertz: 8000, 12000, 16000 or 24000
     */
    public void cutoff(int cutoff) {
        mlow.cutoff = cutoff;
        second.cutoff = cutoff;
    }

    /**
     * Sets mode 7's activating bitrate (request 4096).
     *
     * @param bitrate the bitrate in bits per second, non-negative
     */
    public void neuralBitrate(int bitrate) {
        mlow.neuralBitrate = bitrate;
        second.neuralBitrate = bitrate;
    }

    /**
     * Sets mode 7's hysteresis margin (request 4098).
     *
     * @param margin the margin in bits per second, non-negative
     */
    public void neuralMargin(int margin) {
        mlow.neuralMargin = margin;
        second.neuralMargin = margin;
    }

    /**
     * Returns the decoder to the state of a new one, keeping its postfilter mode, cutoff and mode 7's thresholds.
     */
    public void reset() {
        resetMlow();
        celt.resetState();
        resetLayer();
    }

    /** Resets the MLow decoder of both coded channels, keeping the settings. */
    private void resetMlow() {
        resetMlow(mlow);
        resetMlow(second);
    }

    private static void resetMlow(FrameDecoder decoder) {
        var postfilterMode = decoder.postfilterMode;
        var cutoff = decoder.cutoff;
        var neuralBitrate = decoder.neuralBitrate;
        var neuralMargin = decoder.neuralMargin;
        decoder.reset();
        decoder.postfilterMode = postfilterMode;
        decoder.cutoff = cutoff;
        decoder.neuralBitrate = neuralBitrate;
        decoder.neuralMargin = neuralMargin;
    }

    /**
     * Copies the state of another decoder of the same rate and channels.
     *
     * @param other the decoder to copy
     */
    public void copyFrom(PacketDecoder other) {
        mlow.copyFrom(other.mlow);
        second.copyFrom(other.second);
        celt.copyFrom(other.celt);
        prevMode = other.prevMode;
        prevRedundancy = other.prevRedundancy;
        frameSize = other.frameSize;
        mode = other.mode;
        bandwidth = other.bandwidth;
        streamChannels = other.streamChannels;
        System.arraycopy(other.softclipMem, 0, softclipMem, 0, channels);
    }

    private void checkpoint() {
        mlowCheckpoint.copyFrom(mlow);
        secondCheckpoint.copyFrom(second);
        celtCheckpoint.copyFrom(celt);
        prevModeSaved = prevMode;
        prevRedundancySaved = prevRedundancy;
        frameSizeSaved = frameSize;
        modeSaved = mode;
        bandwidthSaved = bandwidth;
        streamChannelsSaved = streamChannels;
        System.arraycopy(softclipMem, 0, softclipSaved, 0, channels);
    }

    private void restore() {
        mlow.copyFrom(mlowCheckpoint);
        second.copyFrom(secondCheckpoint);
        celt.copyFrom(celtCheckpoint);
        prevMode = prevModeSaved;
        prevRedundancy = prevRedundancySaved;
        frameSize = frameSizeSaved;
        mode = modeSaved;
        bandwidth = bandwidthSaved;
        streamChannels = streamChannelsSaved;
        System.arraycopy(softclipSaved, 0, softclipMem, 0, channels);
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
     * @param out receives the samples, interleaved
     * @param outOffset the index of the first sample; {@link #MAX_PACKET_SAMPLES} samples per channel must fit
     * @return the number of samples written per channel
     * @throws MediaException.Malformed if the packet is invalid or corrupt
     */
    public int decode(byte[] packet, int offset, int length, short[] out, int outOffset) throws MediaException {
        var count = validate(packet, offset, length);
        var frame = packetFrameSize(packet[offset] & 0xFF);
        // The Opus layer's single conversion call takes the packet's duration.
        var n = count * frame;
        Arrays.fill(pcm, 0, n * channels, 0.0f);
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
     * which conceals 5 ms as 10 ms of which the first half is kept for mono output, 10 ms as 20 ms for stereo
     * output, and gives silence for other pieces below 10 ms); before the first decoded frame, silence.
     *
     * @param out receives the samples, interleaved
     * @param outOffset the index of the first sample
     * @param samples the span per channel, a positive multiple of 2.5 ms
     * @return {@code samples}
     */
    public int conceal(short[] out, int outOffset, int samples) {
        Arrays.fill(pcm, 0, samples * channels, 0.0f);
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
     * @param out receives the samples, interleaved
     * @param outOffset the index of the first sample
     * @param samples the span per channel, a positive multiple of 2.5 ms
     * @return {@code samples}
     * @throws MediaException.Malformed if the packet is invalid or its redundancy corrupt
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
        Arrays.fill(pcm, 0, samples * channels, 0.0f);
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
        // n: the packet's samples per channel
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
            Arrays.fill(softclipMem, 0.0f);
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
     * @param out receives the samples, interleaved
     * @param at the first sample's index per channel in {@code out}
     * @param size the samples available per channel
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
                Arrays.fill(out, at * channels, (at + audiosize) * channels, 0.0f);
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
            Arrays.fill(redundant, 0, f5 * channels, 0.0f);
            celt.decode(data, dataOffset + len, redundancyBytes, redundant, 0, f5, null);
        }
        celt.setStartBand(startBand);
        var c = channels;
        if (frameMode == MODE_MLOW) {
            Arrays.fill(out, at * c, (at + frame) * c, 0.0f);
        } else {
            if (frameMode != prevMode && prevMode > 0 && !prevRedundancy) {
                celt.resetState();
            }
            var ret = celt.decode(fec ? null : data, dataOffset, len, out, at * c, Math.min(f20, frame),
                    data != null ? ec : null);
            if (ret < 0) {
                throw new MediaException.Malformed("CELT frame using more bits than it holds");
            }
        }
        if (frameMode != MODE_CELT) {
            for (var i = 0; i < frame * c; i++) {
                out[at * c + i] = ((float) mlowPcm[i] * 0x1p-15f) + out[at * c + i];
            }
        }
        var window = celt.window();
        if (redundancy && !celtToMlow) {
            celt.resetState();
            celt.setStartBand(0);
            // The module clears the buffer first: a redundancy frame the CELT decoder refuses (over 1275 bytes)
            // leaves zeros.
            Arrays.fill(redundant, 0, f5 * c, 0.0f);
            celt.decode(data, dataOffset + len, redundancyBytes, redundant, 0, f5, null);
            smoothFade(out, (at + frame - f25) * c, redundant, f25 * c, out, (at + frame - f25) * c, window);
        }
        if (redundancy && celtToMlow && (prevMode != MODE_MLOW || prevRedundancy)) {
            System.arraycopy(redundant, 0, out, at * c, f25 * c);
            smoothFade(redundant, f25 * c, out, (at + f25) * c, out, (at + f25) * c, window);
        }
        if (transitionOn) {
            if (audiosize >= f5) {
                System.arraycopy(transition, 0, out, at * c, f25 * c);
                smoothFade(transition, f25 * c, out, (at + f25) * c, out, (at + f25) * c, window);
            } else {
                smoothFade(transition, 0, out, at * c, out, at * c, window);
            }
        }
        prevMode = frameMode;
        prevRedundancy = redundancy && !celtToMlow;
        return audiosize;
    }

    /**
     * The MLow decoder's call for one frame ({@code mlow_decode}): reset after CELT, then the frame decoded from
     * {@link #ec}, recovered from its redundancy, or concealed, into {@link #mlowPcm} in the output channels.
     *
     * <p>A frame of two coded channels is decoded channel by channel from the same range decoder, the second
     * channel's decoder taking a copy of the first's state when the previous frame had one coded channel; only the
     * second channel's payload must be consumed exactly. A lost frame keeps the coded channels of the last frame. Mono
     * output averages the two channels' samples, {@code (a + b + 1) / 2} truncated toward zero; stereo output takes
     * them to their sides, or a single coded channel to both.
     */
    private void mlowFrame(boolean coded, int frameToc, int frame, boolean fec) throws MediaException {
        if (prevMode == MODE_CELT) {
            resetMlow();
        }
        if (mlow.postfilterMode == 7) {
            // The call's first evaluation of mode 7's hysteresis reads the first channel's meter; a change it makes
            // is written to both channels.
            var on = mlow.neuralOn;
            if (mlow.hysteresis() != on) {
                second.neuralOn = mlow.neuralOn;
            }
        }
        var mode = FrameDecoder.LOST;
        if (coded) {
            toc.read(frameToc);
            // The module turns a recovery without redundancy into a concealment, which runs whatever the previous
            // mode, and counts as a decoded frame for the next losses.
            mode = !fec ? FrameDecoder.NORMAL : toc.redundancy ? FrameDecoder.RECOVER : FrameDecoder.LOST;
        }
        var stereo = mode == FrameDecoder.LOST ? mlow.plc.lastToc.stereo : toc.stereo;
        if (stereo && !mlow.plc.lastToc.stereo) {
            second.copyFrom(mlow);
        }
        if (mode != FrameDecoder.LOST) {
            params.copyFrom(mlow.params);
            secondParams.copyFrom(second.params);
            try {
                mlow.parse(toc, ec, mode, !stereo);
                if (stereo) {
                    second.parse(toc, ec, mode, true);
                }
            } catch (MediaException e) {
                mlow.params.copyFrom(params);
                second.params.copyFrom(secondParams);
                throw e;
            }
        }
        // The Opus layer asks for twice a lost span of 5 ms times the output channels, and keeps the span's first part;
        // a recovery that turns into a concealment asks for the span itself.
        var span = !coded && frame == channels * f5 ? 2 * frame : frame;
        synthesize(mlow, mode, frame, span, firstPcm);
        if (stereo) {
            synthesize(second, mode, frame, span, secondPcm);
        }
        var out = mlowPcm;
        if (channels == 1) {
            if (stereo) {
                for (var i = 0; i < frame; i++) {
                    out[i] = (short) ((firstPcm[i] + secondPcm[i] + 1) / 2);
                }
            } else {
                System.arraycopy(firstPcm, 0, out, 0, frame);
            }
        } else {
            var right = stereo ? secondPcm : firstPcm;
            for (var i = 0; i < frame; i++) {
                out[2 * i] = firstPcm[i];
                out[2 * i + 1] = right[i];
            }
        }
    }

    /**
     * Synthesizes one coded channel's frame into {@code out}: a decoded or recovered frame, padded with silence to the
     * frame's slot, or a concealed span of {@code span} samples, of which the frame keeps the first part. For a lost
     * span the Opus layer asks for twice 5 ms times the output channels: mono output conceals 5 ms as 10 ms, stereo
     * output 10 ms as 20 ms, and a 5 ms span of stereo output, asked as 5 ms, is silence.
     */
    private void synthesize(FrameDecoder decoder, int mode, int frame, int span, short[] out) {
        if (mode == FrameDecoder.LOST) {
            decoder.synthesizeFrames(toc, FrameDecoder.LOST, span, out, 0);
            return;
        }
        var m = decoder.synthesizeFrames(toc, mode, 0, out, 0);
        Arrays.fill(out, m, frame, (short) 0);
    }

    /**
     * The layer's cross-fade of every output channel: {@code w^2 in2 + (1 - w^2) in1} over 2.5 ms, {@code w} the CELT
     * window at 48 kHz.
     */
    private void smoothFade(float[] in1, int in1Offset, float[] in2, int in2Offset, float[] out, int outOffset,
                            float[] window) {
        var inc = 48000 / sampleRate;
        var c = channels;
        for (var i = 0; i < f25; i++) {
            var w = window[i * inc] * window[i * inc];
            for (var k = 0; k < c; k++) {
                var j = i * c + k;
                out[outOffset + j] = (w * in2[in2Offset + j]) + ((1.0f - w) * in1[in1Offset + j]);
            }
        }
    }

    /** {@code opus_pcm_soft_clip} on the first {@code n} samples per channel of {@link #pcm}. */
    private void softClip(int n) {
        var x = pcm;
        if (n < 1) {
            return;
        }
        var c = channels;
        for (var i = 0; i < n * c; i++) {
            var v = x[i];
            v = v > 2.0f ? 2.0f : v;
            x[i] = v < -2.0f ? -2.0f : v;
        }
        for (var ch = 0; ch < c; ch++) {
            var a = softclipMem[ch];
            for (var i = 0; i < n; i++) {
                var k = i * c + ch;
                var ax = a * x[k];
                if (ax >= 0) {
                    break;
                }
                x[k] = (ax * x[k]) + x[k];
            }
            var curr = 0;
            var x0 = x[ch];
            while (true) {
                int i;
                for (i = curr; i < n; i++) {
                    var v = x[i * c + ch];
                    if (v > 1.0f || v < -1.0f) {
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
                var xi = x[i * c + ch];
                var maxval = Math.abs(xi);
                while (start > 0 && xi * x[(start - 1) * c + ch] >= 0) {
                    start--;
                }
                while (end < n && xi * x[end * c + ch] >= 0) {
                    if (Math.abs(x[end * c + ch]) > maxval) {
                        maxval = Math.abs(x[end * c + ch]);
                        peakPos = end;
                    }
                    end++;
                }
                var special = start == 0 && xi * x[ch] >= 0;
                a = (maxval - 1) / (maxval * maxval);
                a = (a * 0x1.01b2b2p-22f) + a;
                if (xi > 0) {
                    a = -a;
                }
                for (i = start; i < end; i++) {
                    var k = i * c + ch;
                    x[k] = ((a * x[k]) * x[k]) + x[k];
                }
                if (special && peakPos >= 2 && peakPos > curr) {
                    var offset = x0 - x[ch];
                    var delta = offset / (float) peakPos;
                    for (i = curr; i < peakPos; i++) {
                        offset = offset - delta;
                        var k = i * c + ch;
                        var v = offset + x[k];
                        v = v > 1.0f ? 1.0f : v;
                        x[k] = v < -1.0f ? -1.0f : v;
                    }
                }
                curr = end;
                if (curr == n) {
                    break;
                }
            }
            softclipMem[ch] = a;
        }
    }

    /** {@code opus_decode}'s conversion of {@code n} samples per channel: {@code lrintf} of the clamped 32768 x. */
    private void toShorts(int n, short[] out, int outOffset) {
        for (var i = 0; i < n * channels; i++) {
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
     * would read it as MLow comfort noise), and a frame longer than its slot fails the module's call.
     */
    private static void checkCodedFrame(int frame, int slotMs) throws MediaException {
        if (frame >= 0xC0) {
            throw new MediaException.Malformed("CELT table of contents inside an MLow packet");
        }
        if (Toc.durationMs(frame) > slotMs) {
            throw new MediaException.Malformed("MLow frame longer than the packet's frame duration");
        }
    }
}
