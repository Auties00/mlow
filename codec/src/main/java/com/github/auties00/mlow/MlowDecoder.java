/* Implements MLow per spec/decoder/frame.md and spec/decoder/highband.md (the decoder's contracts over the Opus layer
   of the shipped module). */
package com.github.auties00.mlow;

import com.github.auties00.mlow.internal.decoder.PacketDecoder;
import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioDecoder;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Packet;

import java.util.Objects;

/**
 * Decodes MLow streams to mono or stereo samples, bit for bit as the decoder of WhatsApp Web's voip module does
 * through its Opus layer, at 16 kHz or, resampled as the module resamples, at 8, 24 or 48 kHz. A stream carries MLow
 * packets of one or two coded channels, coded at 16 kHz or at 32 kHz with a high band, and may switch to CELT packets
 * and back; the switches are smoothed as the module smooths them. The {@linkplain MlowDecoderOptions#channels()
 * output channels} are an option: mono output averages a packet's two coded channels, stereo output gives a packet of
 * one coded channel on both sides.
 *
 * <p>The array methods ({@link #decode(byte[], int, int, short[], int)}, {@link #conceal(short[], int, int)},
 * {@link #recover(byte[], int, int, short[], int, int)} and their float overloads) are the codec kernel: each takes
 * one packet, or names one lost span, and has written all its samples when it returns. Sizes are in samples per
 * channel at the output rate, and stereo samples are interleaved, left first, so an array holds {@code channels}
 * values per sample. {@code decode} writes the packet's whole duration, at most 120 ms; {@code conceal} and
 * {@code recover} write the number of samples asked, a multiple of 2.5 ms up to 120 ms. {@code recover} rebuilds a
 * lost span from the in-band redundancy of the packet that follows it: the span's last frame duration comes from
 * the redundant frames, the rest is concealed. The 16-bit methods write the module's 16-bit samples, including the
 * soft clipping it applies to CELT packets; the float methods write the same samples times {@code 2^-15}. Lost
 * spans are concealed in the calls the module's Opus layer makes, and before the first decoded packet they are
 * silence.
 *
 * <p>The decoder also implements Smalt's {@link AudioDecoder} pull contract over the same kernel: each packet yields
 * one block, an empty packet conceals the duration of the last packet, and {@link #conceal(int)} conceals a span in
 * blocks of at most 120 ms. The array methods and the pull methods may be mixed between packets; an array method
 * throws {@link IllegalStateException} while a pulled block is due.
 *
 * <p>A call that throws {@link MediaException.Malformed}, or ends with {@link InterruptedException}, leaves the
 * decoder as it was before the call. {@link #copyFrom(MlowDecoder)} checkpoints the decoder's state. Instances are
 * not thread-safe.
 */
public final class MlowDecoder implements AudioDecoder {
    private final MlowDecoderOptions options;
    private final int sampleRate;
    /** The output channels. */
    private final int channels;
    /** The most samples per channel one call writes: 120 ms. */
    private final int maxSamples;
    /** The unit of a concealed span: 2.5 ms. */
    private final int unit;
    private final PacketDecoder decoder;
    private final short[] samples;
    private final AudioBuffer buffer;
    /** Whether the output of the last pull call is not drained yet. */
    private boolean due;
    /** The packet the next poll decodes, or {@code null}. */
    private Packet submitted;
    /** The samples the next polls conceal. */
    private long concealing;
    /** The duration of the last packet decoded, for an empty packet. */
    private int lastDuration;

    /**
     * Creates a decoder with the default options.
     */
    public MlowDecoder() {
        this(MlowDecoderOptions.defaults());
    }

    /**
     * Creates a decoder.
     *
     * @param options the settings
     */
    public MlowDecoder(MlowDecoderOptions options) {
        this.options = Objects.requireNonNull(options, "options");
        sampleRate = options.sampleRate();
        channels = options.channels();
        maxSamples = 3 * sampleRate / 25;
        unit = sampleRate / 400;
        decoder = new PacketDecoder(sampleRate, channels);
        decoder.postfilterMode(options.postfilterMode());
        decoder.cutoff(options.cutoff());
        decoder.neuralBitrate(options.neuralBitrate());
        decoder.neuralMargin(options.neuralMargin());
        samples = new short[maxSamples * channels];
        buffer = new AudioBuffer(layout(), sampleRate, maxSamples);
        lastDuration = 3 * sampleRate / 50;
    }

    /**
     * Returns the decoder's settings.
     *
     * @return the options
     */
    public MlowDecoderOptions options() {
        return options;
    }

    @Override
    public int sampleRate() {
        return sampleRate;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@link ChannelLayout#MONO}, or {@link ChannelLayout#STEREO} with two
     * {@linkplain MlowDecoderOptions#channels() output channels}
     */
    @Override
    public ChannelLayout layout() {
        return channels == 2 ? ChannelLayout.STEREO : ChannelLayout.MONO;
    }

    /**
     * Decodes one packet into 16-bit samples.
     *
     * @param packet the array holding the packet
     * @param offset the index of its first byte
     * @param length its length, positive
     * @param pcm receives the samples, interleaved
     * @param pcmOffset the index of the first sample
     * @return the number of samples written per channel, the packet's duration
     * @throws IllegalArgumentException if {@code length} is zero
     * @throws IllegalStateException if a pulled block is still due
     * @throws IndexOutOfBoundsException if the packet lies outside its array, or 120 ms of samples do not fit
     * in {@code pcm} from {@code pcmOffset}
     * @throws MediaException.Malformed if the packet is invalid or corrupt
     * @throws MediaException if the packet cannot be decoded for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public int decode(byte[] packet, int offset, int length, short[] pcm, int pcmOffset)
            throws MediaException, InterruptedException {
        checkPacket(packet, offset, length);
        Objects.checkFromIndexSize(pcmOffset, maxSamples * channels, pcm.length);
        start();
        var n = decoder.decode(packet, offset, length, pcm, pcmOffset);
        lastDuration = n;
        return n;
    }

    /**
     * Decodes one packet into float samples, the 16-bit samples times {@code 2^-15}.
     *
     * @param packet the array holding the packet
     * @param offset the index of its first byte
     * @param length its length, positive
     * @param pcm receives the samples, interleaved
     * @param pcmOffset the index of the first sample
     * @return the number of samples written per channel, the packet's duration
     * @throws IllegalArgumentException if {@code length} is zero
     * @throws IllegalStateException if a pulled block is still due
     * @throws IndexOutOfBoundsException if the packet lies outside its array, or 120 ms of samples do not fit
     * in {@code pcm} from {@code pcmOffset}
     * @throws MediaException.Malformed if the packet is invalid or corrupt
     * @throws MediaException if the packet cannot be decoded for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public int decode(byte[] packet, int offset, int length, float[] pcm, int pcmOffset)
            throws MediaException, InterruptedException {
        checkPacket(packet, offset, length);
        Objects.checkFromIndexSize(pcmOffset, maxSamples * channels, pcm.length);
        start();
        var n = decoder.decode(packet, offset, length, samples, 0);
        lastDuration = n;
        toFloats(samples, pcm, pcmOffset, n * channels);
        return n;
    }

    /**
     * Conceals a lost span into 16-bit samples.
     *
     * @param pcm receives the samples, interleaved
     * @param pcmOffset the index of the first sample
     * @param samples the span in samples per channel, a positive multiple of 2.5 ms up to 120 ms
     * @return {@code samples}
     * @throws IllegalArgumentException if {@code samples} is not a positive multiple of 2.5 ms up to 120 ms
     * @throws IllegalStateException if a pulled block is still due
     * @throws IndexOutOfBoundsException if the span does not fit in {@code pcm} from {@code pcmOffset}
     * @throws InterruptedException if the thread is interrupted
     */
    public int conceal(short[] pcm, int pcmOffset, int samples) throws InterruptedException {
        checkSpan(samples);
        Objects.checkFromIndexSize(pcmOffset, samples * channels, pcm.length);
        start();
        return decoder.conceal(pcm, pcmOffset, samples);
    }

    /**
     * Conceals a lost span into float samples.
     *
     * @param pcm receives the samples, interleaved
     * @param pcmOffset the index of the first sample
     * @param samples the span in samples per channel, a positive multiple of 2.5 ms up to 120 ms
     * @return {@code samples}
     * @throws IllegalArgumentException if {@code samples} is not a positive multiple of 2.5 ms up to 120 ms
     * @throws IllegalStateException if a pulled block is still due
     * @throws IndexOutOfBoundsException if the span does not fit in {@code pcm} from {@code pcmOffset}
     * @throws InterruptedException if the thread is interrupted
     */
    public int conceal(float[] pcm, int pcmOffset, int samples) throws InterruptedException {
        checkSpan(samples);
        Objects.checkFromIndexSize(pcmOffset, samples * channels, pcm.length);
        start();
        decoder.conceal(this.samples, 0, samples);
        toFloats(this.samples, pcm, pcmOffset, samples * channels);
        return samples;
    }

    /**
     * Rebuilds a lost span into 16-bit samples from the in-band redundancy of the packet that follows it.
     *
     * <p>A span shorter than the following packet's frames, a following CELT packet, a packet without redundancy, or
     * a span after a CELT packet, is concealed instead.
     *
     * @param packet the array holding the packet that follows the lost span
     * @param offset the index of its first byte
     * @param length its length, positive
     * @param pcm receives the samples, interleaved
     * @param pcmOffset the index of the first sample
     * @param samples the span in samples per channel, a positive multiple of 2.5 ms up to 120 ms: normally the lost
     *                packet's duration
     * @return {@code samples}
     * @throws IllegalArgumentException if {@code length} is zero, or {@code samples} is not a positive multiple of
     * 2.5 ms up to 120 ms
     * @throws IllegalStateException if a pulled block is still due
     * @throws IndexOutOfBoundsException if the packet lies outside its array, or the span does not fit in {@code pcm}
     * from {@code pcmOffset}
     * @throws MediaException.Malformed if the packet is invalid or its redundancy corrupt
     * @throws MediaException if the packet cannot be decoded for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public int recover(byte[] packet, int offset, int length, short[] pcm, int pcmOffset, int samples)
            throws MediaException, InterruptedException {
        checkPacket(packet, offset, length);
        checkSpan(samples);
        Objects.checkFromIndexSize(pcmOffset, samples * channels, pcm.length);
        start();
        return decoder.recover(packet, offset, length, pcm, pcmOffset, samples);
    }

    /**
     * Rebuilds a lost span into float samples from the in-band redundancy of the packet that follows it.
     *
     * <p>A span shorter than the following packet's frames, a following CELT packet, a packet without redundancy, or
     * a span after a CELT packet, is concealed instead.
     *
     * @param packet the array holding the packet that follows the lost span
     * @param offset the index of its first byte
     * @param length its length, positive
     * @param pcm receives the samples, interleaved
     * @param pcmOffset the index of the first sample
     * @param samples the span in samples per channel, a positive multiple of 2.5 ms up to 120 ms: normally the lost
     *                packet's duration
     * @return {@code samples}
     * @throws IllegalArgumentException if {@code length} is zero, or {@code samples} is not a positive multiple of
     * 2.5 ms up to 120 ms
     * @throws IllegalStateException if a pulled block is still due
     * @throws IndexOutOfBoundsException if the packet lies outside its array, or the span does not fit in {@code pcm}
     * from {@code pcmOffset}
     * @throws MediaException.Malformed if the packet is invalid or its redundancy corrupt
     * @throws MediaException if the packet cannot be decoded for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public int recover(byte[] packet, int offset, int length, float[] pcm, int pcmOffset, int samples)
            throws MediaException, InterruptedException {
        checkPacket(packet, offset, length);
        checkSpan(samples);
        Objects.checkFromIndexSize(pcmOffset, samples * channels, pcm.length);
        start();
        decoder.recover(packet, offset, length, this.samples, 0, samples);
        toFloats(this.samples, pcm, pcmOffset, samples * channels);
        return samples;
    }

    /**
     * Returns the decoder to the state of a new one, keeping its options.
     *
     * @throws IllegalStateException if a pulled block is still due
     */
    public void reset() {
        if (due) {
            throw new IllegalStateException("the output of the previous call is not drained");
        }
        decoder.reset();
        lastDuration = 3 * sampleRate / 50;
    }

    /**
     * Makes this decoder's state a copy of another's, which must have the same options: the next calls on both
     * produce the same samples.
     *
     * @param other the decoder to copy
     * @throws IllegalArgumentException if {@code other} has other options
     * @throws IllegalStateException if a pulled block of either decoder is still due
     */
    public void copyFrom(MlowDecoder other) {
        if (!options.equals(other.options)) {
            throw new IllegalArgumentException("decoders with different options");
        }
        if (due || other.due) {
            throw new IllegalStateException("the output of the previous call is not drained");
        }
        decoder.copyFrom(other.decoder);
        lastDuration = other.lastDuration;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Each packet yields one block; an empty packet conceals the duration of the last packet decoded (60 ms
     * before the first), whatever its {@link Packet#duration()}. Packets may follow {@link #finish()}.
     *
     * @throws IllegalStateException if the output of the previous call is not drained
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void decode(Packet packet) throws InterruptedException {
        Objects.requireNonNull(packet, "packet");
        start();
        submitted = packet;
        due = true;
    }

    /**
     * {@inheritDoc}
     *
     * @throws MediaException.Malformed if the packet is invalid or corrupt
     * @throws MediaException if the packet cannot be decoded for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public AudioBuffer poll() throws MediaException, InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        if (!due) {
            return null;
        }
        if (submitted != null) {
            var packet = submitted;
            var data = packet.data();
            int n;
            try {
                if (data.length == 0) {
                    n = decoder.conceal(samples, 0, lastDuration);
                } else {
                    n = decoder.decode(data, 0, data.length, samples, 0);
                    lastDuration = n;
                }
            } catch (MediaException e) {
                submitted = null;
                due = false;
                throw e;
            }
            submitted = null;
            return block(n);
        }
        if (concealing > 0) {
            var span = (int) Math.min(concealing, maxSamples);
            concealing -= span;
            return block(decoder.conceal(samples, 0, span));
        }
        due = false;
        return null;
    }

    /**
     * {@inheritDoc}
     *
     * <p>No block is ever held back, so this makes none due.
     *
     * @throws IllegalStateException if the output of the previous call is not drained
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void finish() throws InterruptedException {
        start();
        due = true;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true}
     */
    @Override
    public boolean supportsConcealment() {
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The concealment unit is 2.5 ms; a span longer than 120 ms is concealed in several blocks of at most
     * 120 ms. The samples equal those of {@link #conceal(short[], int, int)} times {@code 2^-15}.
     *
     * @throws IllegalArgumentException if {@code samples} is not positive
     * @throws IllegalStateException if the output of the previous call is not drained
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public int conceal(int samples) throws InterruptedException {
        if (samples <= 0) {
            throw new IllegalArgumentException("samples must be positive: " + samples);
        }
        start();
        var units = Math.max(1L, ((long) samples + unit / 2) / unit);
        concealing = units * unit;
        due = true;
        return (int) concealing;
    }

    private AudioBuffer block(int n) {
        if (channels == 1) {
            toFloats(samples, buffer.plane(0), 0, n);
        } else {
            var left = buffer.plane(0);
            var right = buffer.plane(1);
            for (var i = 0; i < n; i++) {
                left[i] = samples[2 * i] * 0x1p-15f;
                right[i] = samples[2 * i + 1] * 0x1p-15f;
            }
        }
        buffer.setFrames(n);
        return buffer;
    }

    /** Checks the interrupt status and that no pulled block is due, at the start of a call. */
    private void start() throws InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        if (due) {
            throw new IllegalStateException("the output of the previous call is not drained");
        }
    }

    private static void checkPacket(byte[] packet, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, packet.length);
        if (length == 0) {
            throw new IllegalArgumentException("empty packet: conceal the span instead");
        }
    }

    private void checkSpan(int samples) {
        if (samples <= 0 || samples % unit != 0 || samples > maxSamples) {
            throw new IllegalArgumentException("span not a positive multiple of 2.5 ms up to 120 ms: " + samples);
        }
    }

    private static void toFloats(short[] in, float[] out, int offset, int n) {
        for (var i = 0; i < n; i++) {
            out[offset + i] = in[i] * 0x1p-15f;
        }
    }
}
