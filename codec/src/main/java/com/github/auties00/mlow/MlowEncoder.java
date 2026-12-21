/* Implements MLow per spec/encoder/opus-layer.md, spec/encoder/settings.md and spec/encoder/vad.md (the encoder's
   contracts over the Opus layer of the shipped module). */
package com.github.auties00.mlow;

import com.github.auties00.mlow.internal.encoder.PacketEncoder;
import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioEncoder;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * Encodes mono or stereo speech at 8, 12, 16, 24 or 48 kHz into MLow packets, byte for byte as the encoder of
 * WhatsApp Web's voip module does through its Opus layer with the voice signal type and the VoIP application, given
 * the call's channel count as WhatsApp's codec gives it.
 *
 * <p>The array methods ({@link #encode(short[], int, byte[], int, int)} and its float overload) are the codec kernel:
 * each codes one frame of {@link #frameSize()} samples per channel, the
 * {@linkplain MlowEncoderOptions#frameDurationMillis() duration of the options}, stereo samples interleaved, left
 * first, into one packet in a caller's array, and returns a shared {@link MlowEncodeResult}: the
 * packet's length, its kind (a coded frame, a comfort-noise update or a one-byte frame of discontinuous transmission)
 * and the voice activity decision. With the same input and the same sequence of settings, the packets and the
 * {@linkplain #finalRange() final ranges} equal the module's. Float input is rounded to 16 bits first, as the module's
 * Opus layer rounds its float frame: {@code x * 32768} clamped to {@code [-32768, 32767]} (NaN to -32768), then
 * rounded to nearest, ties to even; its packets equal those of the rounded 16-bit input. The array methods allocate
 * nothing.
 *
 * <p>Every packet is a single MLow frame whose table of contents, its first byte, carries what a receiver is told
 * about the stream; {@link MlowToc} reads it:
 * <ul>
 * <li>{@link MlowToc#frameDurationMicros(int)} is the duration of the options, and {@link MlowToc#codedRate(int)}
 * is 16000 for input at 8, 12 or 16 kHz, coded in the 16 kHz layout, and 32000 for input at 24 or 48 kHz, coded in
 * the 32 kHz layout; every packet is MLow ({@link MlowToc#mode(int)}), never several frames, of one coded channel
 * for mono input and of one or two for stereo input ({@link MlowToc#channels(int)},
 * {@link MlowEncoderOptions#channels()});</li>
 * <li>{@link MlowToc#isLowBitrate(int)} reports the layout the encoder picks when the bitrate of each coded channel
 * (half the bitrate in a packet of two) left after the in-band FEC share is at most 12000, 10200, 8700 or 8700 bits
 * per second in frames of 10, 20, 60 or 120 ms in the 16 kHz layout, and at most 12500, 10700, 9200 or 9200 in the
 * 32 kHz layout;</li>
 * <li>{@link MlowToc#isComfortNoise(int)} matches {@link MlowEncodeResult.Kind#COMFORT_NOISE},
 * {@link MlowToc#voiceActivity(int)} the result's voice activity, {@link MlowToc#isActive(int)} a frame of speech or
 * its hangover, and {@link MlowToc#hasRedundancy(int)} a packet carrying in-band FEC. A one-byte packet
 * ({@link MlowEncodeResult.Kind#NONE}) has none of these flags.</li>
 * </ul>
 *
 * <p>The setters change the settings WhatsApp's call codec changes while a call runs; each takes effect from the
 * next packet coded and does not change {@link #options()}, which keeps the settings the encoder was created with.
 * The frame duration is fixed by the options. The bitrate is at most 51000 bits per second, the highest WhatsApp's
 * codec sets explicitly: up to it the module's Opus layer codes every frame as MLow, at every complexity, loss and
 * frame duration, while above it the layer may switch to CELT. The settings WhatsApp never changes keep the
 * module's defaults (an input high-pass at 35 Hz, the voice detector's noise adaptation at 0, the rate feedback's
 * default rule), and an active packet keeps the previous packet's maximum coded rate, as WhatsApp's codec sets it.
 *
 * <p>The encoder also implements Smalt's {@link AudioEncoder} over the same state: {@link #encode(AudioBuffer)}
 * buffers samples of any length, clipped to {@code [-1, 1]} with NaN taken as 0, and {@link #poll()} codes the next
 * complete frame into a packet with {@code keyframe} set, its timestamp in samples from the first input sample and
 * its duration of {@link #frameSize()} samples. A frame is coded when {@code poll} returns it, so a setter applies to
 * every packet polled after it; the encoder holds the samples of the frames not polled yet. {@link #finish()} pads the
 * input with silence until every input sample lies before the end of the coded stream minus {@link #delay()}. The
 * array methods fail while buffered samples wait to be polled; a frame they code counts as input, so packets polled
 * afterwards are timestamped after it.
 *
 * <p>Every encoding call checks the interrupt status before it changes anything and then codes at most one frame
 * without interruption: a call that ends with {@link InterruptedException} has no effect, and the same call made
 * again gives the same packet. {@link #copyFrom(MlowEncoder)} checkpoints the encoder's state. Instances are not
 * thread-safe.
 */
public final class MlowEncoder implements AudioEncoder {
    private final MlowEncoderOptions options;
    /** The input rate. */
    private final int sampleRate;
    /** The input channels. */
    private final int channels;
    /** The samples by which the decoded output lags the input, at the input rate ({@link #delay(int)}). */
    private final int delay;
    private final int frameSize;
    private final PacketEncoder encoder;
    /** The packet the pull path codes into. */
    private final byte[] packetBuffer = new byte[MlowEncodeResult.MAX_BYTES];

    // The live settings, applied to the coding state again after reset.
    private int bitrate;
    private int complexity;
    private boolean inbandFec;
    private int packetLossPercent;
    private int fecBitrate;
    private boolean dtx;
    private int dtxHangoverMillis;
    private int vadThreshold;
    private int vadNonBinary;
    private int vadHighpassSharpness;
    private boolean speechActivityFlatness;
    private int subframeImportance;

    /** The buffered samples of the pull path, interleaved, from {@link #head} to {@link #tail}. */
    private float[] fifo;
    private int head;
    private int tail;
    /** The samples per channel received, by both paths, padding excluded. */
    private long inputSamples;
    /** The samples per channel coded into packets, by both paths. */
    private long codedSamples;
    /** Whether {@link #finish()} ran. */
    private boolean finished;

    /**
     * Constructs an encoder with {@link MlowEncoderOptions#defaults()}.
     */
    public MlowEncoder() {
        this(MlowEncoderOptions.defaults());
    }

    /**
     * Constructs an encoder.
     *
     * @param options the settings
     */
    public MlowEncoder(MlowEncoderOptions options) {
        this.options = Objects.requireNonNull(options, "options");
        this.sampleRate = options.sampleRate();
        this.channels = options.channels();
        this.delay = delay(sampleRate);
        this.frameSize = sampleRate / 1000 * options.frameDurationMillis();
        this.encoder = new PacketEncoder(sampleRate, channels);
        this.fifo = new float[2 * frameSize * channels];
        bitrate = options.bitrate().orElse(0);
        complexity = options.complexity();
        inbandFec = options.inbandFec();
        packetLossPercent = options.packetLossPercent();
        fecBitrate = options.fecBitrate();
        dtx = options.dtx();
        dtxHangoverMillis = options.dtxHangoverMillis();
        vadThreshold = options.vadThreshold();
        vadNonBinary = options.vadNonBinary();
        vadHighpassSharpness = options.vadHighpassSharpness();
        speechActivityFlatness = options.speechActivityFlatness();
        subframeImportance = options.subframeImportance();
        applySettings();
    }

    /**
     * {@return the largest packet one frame yields: 1276 bytes, 1275 bytes of payload after the table of contents}
     */
    public static int maxPacketBytes() {
        return MlowEncodeResult.MAX_BYTES;
    }

    /**
     * {@return the options the encoder was created with}
     *
     * <p>The setters change the live settings, not these options.
     */
    public MlowEncoderOptions options() {
        return options;
    }

    /**
     * Returns {@link Codec#UNKNOWN_AUDIO}, the constant of an audio codec Smalt does not name.
     *
     * @apiNote Smalt's {@link Codec} has no MLow constant, and {@link Codec#OPUS} would misdescribe the stream: MLow
     * packets reuse the Opus table of contents with other meanings, so an Opus decoder or an Opus container mapping
     * would misread them.
     * @return {@link Codec#UNKNOWN_AUDIO}
     */
    @Override
    public Codec codec() {
        return Codec.UNKNOWN_AUDIO;
    }

    /**
     * {@inheritDoc}
     *
     * @return the {@linkplain MlowEncoderOptions#sampleRate() input rate of the options}
     */
    @Override
    public int sampleRate() {
        return sampleRate;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@link ChannelLayout#MONO}, or {@link ChannelLayout#STEREO} for two
     * {@linkplain MlowEncoderOptions#channels() input channels}
     */
    @Override
    public ChannelLayout layout() {
        return channels == 2 ? ChannelLayout.STEREO : ChannelLayout.MONO;
    }

    /**
     * {@inheritDoc}
     *
     * @return the number of samples per channel in one frame of the
     * {@linkplain MlowEncoderOptions#frameDurationMillis() configured duration} at the input rate: 160, 320, 960 or
     * 1920 at 16 kHz, from 80 at 8 kHz to 5760 at 48 kHz
     */
    @Override
    public int frameSize() {
        return frameSize;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The decoded output lags the input by the delay of the MLow encoder and decoder, 5 ms, plus the phase delays
     * of the resamplers between the input rate and the coded layout's rate, for a decoder at the input rate, or at
     * 16 kHz for 12 kHz input, which no decoder takes.
     *
     * @return 80 at 16 kHz (5 ms), 51 at 8 kHz, 67 at 12 kHz, 142 at 24 kHz and 266 at 48 kHz (5.5 to 6.4 ms)
     */
    @Override
    public int delay() {
        return delay;
    }

    /**
     * {@inheritDoc}
     *
     * @return empty: MLow needs no configuration
     */
    @Override
    public Optional<byte[]> codecConfig() {
        return Optional.empty();
    }

    /**
     * Encodes one frame of 16-bit samples into one packet.
     *
     * @param pcm the samples, interleaved
     * @param offset the index of the first of the frame's {@link #frameSize()} samples per channel
     * @param packet receives the packet
     * @param packetOffset the index the packet is written at
     * @param maxPacketBytes the space available at {@code packetOffset}, at least 2, which the packet never exceeds;
     * {@link #maxPacketBytes()} always suffices, and in a smaller space a frame that does not fit yields, as in the
     * module, a packet of two bytes, the table of contents and a zero byte, which a decoder conceals
     * @return the outcome: the packet's length, at least 1, its kind and the voice activity decision
     * @throws IllegalArgumentException if {@code maxPacketBytes} is less than 2
     * @throws IllegalStateException if buffered samples wait to be polled, or the encoder was finished
     * @throws IndexOutOfBoundsException if the frame or the packet space lies outside its array
     * @throws InterruptedException if the thread is interrupted
     */
    public MlowEncodeResult encode(short[] pcm, int offset, byte[] packet, int packetOffset, int maxPacketBytes)
            throws InterruptedException {
        checkFrame(pcm.length, offset, packet, packetOffset, maxPacketBytes);
        start();
        var result = coded(encoder.encode(pcm, offset, frameSize, packet, packetOffset, maxPacketBytes));
        inputSamples += frameSize;
        return result;
    }

    /**
     * Encodes one frame of float samples, nominally in {@code [-1, 1]}, rounded to 16 bits, into one packet.
     *
     * @param pcm the samples, interleaved
     * @param offset the index of the first of the frame's {@link #frameSize()} samples per channel
     * @param packet receives the packet
     * @param packetOffset the index the packet is written at
     * @param maxPacketBytes the space available at {@code packetOffset}, at least 2, which the packet never exceeds;
     * {@link #maxPacketBytes()} always suffices, and in a smaller space a frame that does not fit yields, as in the
     * module, a packet of two bytes, the table of contents and a zero byte, which a decoder conceals
     * @return the outcome: the packet's length, at least 1, its kind and the voice activity decision
     * @throws IllegalArgumentException if {@code maxPacketBytes} is less than 2
     * @throws IllegalStateException if buffered samples wait to be polled, or the encoder was finished
     * @throws IndexOutOfBoundsException if the frame or the packet space lies outside its array
     * @throws InterruptedException if the thread is interrupted
     */
    public MlowEncodeResult encode(float[] pcm, int offset, byte[] packet, int packetOffset, int maxPacketBytes)
            throws InterruptedException {
        checkFrame(pcm.length, offset, packet, packetOffset, maxPacketBytes);
        start();
        var result = coded(encoder.encode(pcm, offset, frameSize, packet, packetOffset, maxPacketBytes));
        inputSamples += frameSize;
        return result;
    }

    /**
     * Buffers samples of any length for {@link #poll()}, which codes them one frame per call.
     *
     * <p>Samples are clipped to {@code [-1, 1]}, NaN taken as 0, and rounded to 16 bits when their frame is coded. The
     * call codes nothing itself, so settings changed after it still apply to the frames of these samples.
     *
     * @param input the samples, in the encoder's {@linkplain #layout() layout} at the {@linkplain #sampleRate() input
     * rate}, of any length; not retained
     * @throws IllegalArgumentException if the input is not in the encoder's layout and at its input rate
     * @throws IllegalStateException if the encoder was finished
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void encode(AudioBuffer input) throws InterruptedException {
        Objects.requireNonNull(input, "input");
        if (finished) {
            throw new IllegalStateException("the encoder was finished");
        }
        if (input.sampleRate() != sampleRate || !input.layout().equals(layout())) {
            throw new IllegalArgumentException("input is " + input.sampleRate() + " Hz " + input.layout()
                    + ", the encoder takes " + sampleRate + " Hz " + layout());
        }
        start();
        var frames = input.frames();
        reserve(frames * channels);
        for (var c = 0; c < channels; c++) {
            var plane = input.plane(c);
            for (var i = 0; i < frames; i++) {
                var x = plane[i];
                fifo[tail + i * channels + c] = x > 1.0f ? 1.0f : x < -1.0f ? -1.0f : x == x ? x : 0.0f;
            }
        }
        tail += frames * channels;
        inputSamples += frames;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Codes the next complete frame of the buffered samples.
     *
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public Packet poll() throws InterruptedException {
        start();
        if (tail - head < frameSize * channels) {
            return null;
        }
        var result = coded(encoder.encode(fifo, head, frameSize, packetBuffer, 0, packetBuffer.length));
        head += frameSize * channels;
        if (head == tail) {
            head = 0;
            tail = 0;
        }
        var pts = codedSamples - frameSize;
        return new Packet(0, Arrays.copyOf(packetBuffer, result.bytes()), pts, pts, frameSize, true);
    }

    /**
     * Ends the stream: pads the buffered samples with silence until every input sample lies before the end of the
     * coded stream minus {@link #delay()}, in whole frames, which the following calls of {@link #poll()} code.
     *
     * <p>An encoder that received no input codes no packet. Later calls do nothing. Afterwards {@code encode} and
     * {@link #reset()} throw {@link IllegalStateException}; {@code poll} returns the remaining packets.
     *
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void finish() throws InterruptedException {
        start();
        if (finished) {
            return;
        }
        finished = true;
        if (inputSamples == 0) {
            return;
        }
        var pending = (tail - head) / channels;
        var needed = Math.max(inputSamples + delay - codedSamples, pending);
        var padded = (int) ((needed + frameSize - 1) / frameSize * frameSize);
        reserve((padded - pending) * channels);
        Arrays.fill(fifo, tail, head + padded * channels, 0.0f);
        tail = head + padded * channels;
    }

    /**
     * Sets an explicit target bitrate (request 4002), which WhatsApp sends as {@code encode.bitrate}.
     *
     * @param bitsPerSecond the bitrate in bits per second, from 1 to 51000; values below 500 are coded as 500
     * @throws IllegalArgumentException if {@code bitsPerSecond} is outside 1 to 51000
     * @see MlowEncoderOptions#bitrate()
     */
    public void setBitrate(int bitsPerSecond) {
        bitrate = MlowEncoderOptions.checkBitrate(bitsPerSecond);
        encoder.bitrate(bitrate);
    }

    /**
     * Selects the automatic bitrate, {@code c r + 60000 / d} bits per second for {@code c} channels at {@code r} hertz
     * in frames of {@code d} milliseconds: for mono input at 16 kHz from 16500 at 120 ms to 22000 at 10 ms.
     *
     * @throws IllegalStateException if the input is stereo at 48 kHz, which takes an explicit bitrate
     * @see MlowEncoderOptions#bitrate()
     */
    public void setAutomaticBitrate() {
        if (MlowEncoderOptions.automaticBitrateLeavesMlow(sampleRate, channels)) {
            throw new IllegalStateException("stereo input at 48 kHz takes an explicit bitrate");
        }
        bitrate = 0;
        encoder.bitrate(PacketEncoder.AUTO);
    }

    /**
     * {@inheritDoc}
     *
     * <p>This is {@link #setBitrate(int)}: values below 500 are coded as 500.
     *
     * @throws IllegalArgumentException if {@code bitsPerSecond} is outside 1 to 51000
     */
    @Override
    public void setTargetBitrate(long bitsPerSecond) {
        setBitrate(MlowEncoderOptions.checkBitrate(bitsPerSecond));
    }

    /**
     * Sets the complexity (request 4010), which WhatsApp sends as {@code encode.complexity}.
     *
     * @param complexity the complexity, from 0 to 10
     * @throws IllegalArgumentException if {@code complexity} is outside 0 to 10
     * @see MlowEncoderOptions#complexity()
     */
    public void setComplexity(int complexity) {
        this.complexity = MlowEncoderOptions.checkRange("complexity", complexity, 0, 10);
        encoder.complexity(complexity);
    }

    /**
     * Sets whether active packets carry in-band forward error correction (request 4012), which WhatsApp sends as
     * {@code encode.fec}.
     *
     * <p>A frame's redundancy travels in the next packet, so the first packet after the copies are turned off may still
     * carry one, with the redundancy flag of its table of contents. While the expected loss
     * ({@link #setPacketLossPercent(int)}) is 0, no copy is coded.
     *
     * @param enabled {@code true} to code the copies
     * @see MlowEncoderOptions#inbandFec()
     */
    public void setInbandFec(boolean enabled) {
        inbandFec = enabled;
        encoder.inbandFec(enabled);
    }

    /**
     * Sets the packet loss the encoder expects (request 4014), which WhatsApp's call codec updates while the call runs
     * from its own loss estimate rather than from a server setting.
     *
     * <p>In-band FEC codes no copy while the loss is 0, so {@link #setInbandFec(boolean)} needs a positive loss.
     *
     * @param percent the loss in percent, from 0 to 100
     * @throws IllegalArgumentException if {@code percent} is outside 0 to 100
     * @see MlowEncoderOptions#packetLossPercent()
     */
    public void setPacketLossPercent(int percent) {
        packetLossPercent = MlowEncoderOptions.checkRange("packet loss", percent, 0, 100);
        encoder.packetLoss(percent);
    }

    /**
     * Sets the fixed bitrate of the in-band FEC copy (request 4082), which WhatsApp sends as
     * {@code rc.mlow_inband_fec_fixed_bitrate}.
     *
     * @param bitsPerSecond the bitrate in bits per second, from 4500 to 30000, or 0 for the loss-dependent share
     * @throws IllegalArgumentException if {@code bitsPerSecond} is neither 0 nor in 4500 to 30000
     * @see MlowEncoderOptions#fecBitrate()
     */
    public void setFecBitrate(int bitsPerSecond) {
        fecBitrate = MlowEncoderOptions.checkFecBitrate(bitsPerSecond);
        encoder.fecBitrate(bitsPerSecond);
    }

    /**
     * Sets discontinuous transmission (request 4016), which WhatsApp sends as {@code rc.dtx}.
     *
     * @param enabled {@code true} to turn it on
     * @see MlowEncoderOptions#dtx()
     */
    public void setDtx(boolean enabled) {
        dtx = enabled;
        encoder.dtx(enabled);
    }

    /**
     * Sets how long frames stay coded as speech after the last active part (request 4080), which WhatsApp sends as
     * {@code encode.mlow_dtx_hangover_ms}.
     *
     * @param millis the hangover in milliseconds, from 1 to 200
     * @throws IllegalArgumentException if {@code millis} is outside 1 to 200
     * @see MlowEncoderOptions#dtxHangoverMillis()
     */
    public void setDtxHangoverMillis(int millis) {
        dtxHangoverMillis = MlowEncoderOptions.checkRange("DTX hangover", millis, 1, 200);
        encoder.dtxHangover(millis);
    }

    /**
     * Sets the activity level above which a 20 ms part of a frame is active speech (request 4090), which WhatsApp
     * sends as {@code rc.opus_vad_threshold}.
     *
     * @param percent the threshold in percent, from 0 to 100
     * @throws IllegalArgumentException if {@code percent} is outside 0 to 100
     * @see MlowEncoderOptions#vadThreshold()
     */
    public void setVadThreshold(int percent) {
        vadThreshold = MlowEncoderOptions.checkRange("VAD threshold", percent, 0, 100);
        encoder.vadThreshold(percent);
    }

    /**
     * Sets how gradually the activity level follows the signal-to-noise ratio (request 4066), which WhatsApp sends as
     * {@code encode.mlow_vad_non_binary}.
     *
     * @param value the setting, from 0 to 100
     * @throws IllegalArgumentException if {@code value} is outside 0 to 100
     * @see MlowEncoderOptions#vadNonBinary()
     */
    public void setVadNonBinary(int value) {
        vadNonBinary = MlowEncoderOptions.checkRange("VAD non-binariness", value, 0, 100);
        encoder.vadSlope(value);
    }

    /**
     * Sets the sharpness of the high-pass on the voice activity detector's lowest band (request 4068), which
     * WhatsApp sends as {@code encode.mlow_vad_hp_sharpness}.
     *
     * @param value the setting, from 0 to 100
     * @throws IllegalArgumentException if {@code value} is outside 0 to 100
     * @see MlowEncoderOptions#vadHighpassSharpness()
     */
    public void setVadHighpassSharpness(int value) {
        vadHighpassSharpness = MlowEncoderOptions.checkRange("VAD high-pass sharpness", value, 0, 100);
        encoder.vadLowCut(value);
    }

    /**
     * Sets whether the rate allocation uses the flat speech activity measure (request 4062), which WhatsApp sends as
     * {@code rc.mlow_use_sp_act_flat}.
     *
     * @param flat {@code true} to use the flat measure
     * @see MlowEncoderOptions#speechActivityFlatness()
     */
    public void setSpeechActivityFlatness(boolean flat) {
        speechActivityFlatness = flat;
        encoder.flatness(flat);
    }

    /**
     * Sets the subframe importance factor of the rate allocation (request 4060), which WhatsApp sends as
     * {@code rc.mlow_sf_imp_factor}.
     *
     * @param hundredths the factor in hundredths, from 0 to 300
     * @throws IllegalArgumentException if {@code hundredths} is outside 0 to 300
     * @see MlowEncoderOptions#subframeImportance()
     */
    public void setSubframeImportance(int hundredths) {
        subframeImportance = MlowEncoderOptions.checkRange("subframe importance", hundredths, 0, 300);
        encoder.importance(hundredths);
    }

    /**
     * Returns the final state of the range coder after the packet coded last, by an array method or {@link #poll()},
     * which a conformant decoder reproduces.
     *
     * @return the unsigned 32-bit final range; 0 before the first packet, after a packet without payload and after
     * the two-byte packet of a frame that did not fit its space
     */
    public int finalRange() {
        return encoder.finalRange();
    }

    /**
     * Resets the coding state to that of a new encoder, keeping every setting, the live ones included.
     *
     * <p>The next packet is coded without reference to earlier input. Buffered samples that have not been polled are
     * discarded; packet timestamps continue from the last packet coded.
     *
     * @throws IllegalStateException if the encoder was finished
     */
    public void reset() {
        if (finished) {
            throw new IllegalStateException("the encoder was finished");
        }
        encoder.reset();
        head = 0;
        tail = 0;
        inputSamples = codedSamples;
    }

    /**
     * Makes this encoder's state a copy of another's, which must take input at the same rate and in the same channels
     * and code frames of the same duration: the live settings, the coding state, the buffered samples and the
     * timestamps. The next calls on both produce the same packets. The {@link #options()} are not copied.
     *
     * @param other the encoder to copy
     * @throws IllegalArgumentException if {@code other} takes input at another rate or in other channels, or codes
     * frames of another duration
     */
    public void copyFrom(MlowEncoder other) {
        if (other.sampleRate != sampleRate || other.channels != channels || other.frameSize != frameSize) {
            throw new IllegalArgumentException("encoders of different input rates, channels or frame durations");
        }
        if (other == this) {
            return;
        }
        encoder.copyFrom(other.encoder);
        bitrate = other.bitrate;
        complexity = other.complexity;
        inbandFec = other.inbandFec;
        packetLossPercent = other.packetLossPercent;
        fecBitrate = other.fecBitrate;
        dtx = other.dtx;
        dtxHangoverMillis = other.dtxHangoverMillis;
        vadThreshold = other.vadThreshold;
        vadNonBinary = other.vadNonBinary;
        vadHighpassSharpness = other.vadHighpassSharpness;
        speechActivityFlatness = other.speechActivityFlatness;
        subframeImportance = other.subframeImportance;
        var pending = other.tail - other.head;
        if (fifo.length < pending) {
            fifo = new float[other.fifo.length];
        }
        System.arraycopy(other.fifo, other.head, fifo, 0, pending);
        head = 0;
        tail = pending;
        inputSamples = other.inputSamples;
        codedSamples = other.codedSamples;
        finished = other.finished;
    }

    /**
     * Returns the samples by which the decoded output lags the input, at the input rate, rounded to the nearest: the
     * MLow encoder and decoder lag 5 ms in either layout, to which the input resampler of the encoder and the output
     * resampler of a decoder at the input rate (at 16 kHz for 12 kHz input) add their phase delays in the speech band
     * (spec/encoder/opus-layer.md, Delay).
     */
    private static int delay(int rate) {
        return switch (rate) {
            case 8000 -> 51;
            case 12000 -> 67;
            case 24000 -> 142;
            case 48000 -> 266;
            default -> 80;
        };
    }

    /** Applies the settings of the options to the coding state, with the fixed ones. */
    private void applySettings() {
        encoder.bitrate(bitrate == 0 ? PacketEncoder.AUTO : bitrate);
        encoder.complexity(complexity);
        encoder.inbandFec(inbandFec);
        encoder.packetLoss(packetLossPercent);
        encoder.fecBitrate(fecBitrate);
        encoder.dtx(dtx);
        encoder.dtxHangover(dtxHangoverMillis);
        encoder.vadThreshold(vadThreshold);
        encoder.vadSlope(vadNonBinary);
        encoder.vadLowCut(vadHighpassSharpness);
        encoder.flatness(speechActivityFlatness);
        encoder.importance(subframeImportance);
        // Request 4076, as WhatsApp's codec sets it; it matters only to input above 16 kHz.
        encoder.holdRate(true);
    }

    /** Checks the interrupt status at the start of an encoding call. */
    private static void start() throws InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
    }

    /**
     * Checks the state and the bounds of an array call before the encoder reads or writes anything.
     */
    private void checkFrame(int pcmLength, int offset, byte[] packet, int packetOffset, int maxPacketBytes) {
        Objects.requireNonNull(packet, "packet");
        if (maxPacketBytes < 2) {
            throw new IllegalArgumentException("packet space of " + maxPacketBytes + " bytes is less than 2");
        }
        if (finished) {
            throw new IllegalStateException("the encoder was finished");
        }
        if (tail != head) {
            throw new IllegalStateException((tail - head) / channels + " buffered samples wait to be polled");
        }
        Objects.checkFromIndexSize(offset, frameSize * channels, pcmLength);
        Objects.checkFromIndexSize(packetOffset, maxPacketBytes, packet.length);
    }

    /** Turns a packet length into the shared result of the frame coded last, and counts the frame as coded. */
    private MlowEncodeResult coded(int length) {
        if (length <= 0) {
            // The arguments are checked before coding, so the Opus layer cannot refuse the frame.
            throw new AssertionError("MLow encoding failed: " + length);
        }
        codedSamples += frameSize;
        if (length == 1) {
            return MlowEncodeResult.of(1, MlowEncodeResult.Kind.NONE, false);
        }
        if (encoder.dtxFrame()) {
            return MlowEncodeResult.of(length, MlowEncodeResult.Kind.COMFORT_NOISE, false);
        }
        return MlowEncodeResult.of(length, MlowEncodeResult.Kind.NORMAL, encoder.voiceActive());
    }

    /** Makes room for {@code count} more samples after {@link #tail}. */
    private void reserve(int count) {
        if (tail + count <= fifo.length) {
            return;
        }
        var pending = tail - head;
        if (pending + count <= fifo.length && head > 0) {
            System.arraycopy(fifo, head, fifo, 0, pending);
        } else {
            var grown = new float[Math.max(fifo.length * 2, pending + count)];
            System.arraycopy(fifo, head, grown, 0, pending);
            fifo = grown;
        }
        head = 0;
        tail = pending;
    }
}
