# mlow

MLow is the low-bitrate voice codec WhatsApp uses for calls. mlow decodes and encodes it in pure Java, on top of
the [Smalt](https://github.com/Auties00/Smalt) media library. Its packets interoperate with WhatsApp's: the decoder
and the encoder match the codec shipped in WhatsApp Web bit for bit.

**Contents:** [Status](#status) | [Install](#install) | [Quick start](#quick-start) | [Options](#options) |
[Packet helpers](#packet-helpers) | [Threads, allocation and errors](#threads-allocation-and-errors) |
[AOT caches](#aot-caches) | [How correctness is checked](#how-correctness-is-checked) | [Build](#build) |
[Test data](#test-data) | [Provenance](#provenance) | [License](#license)

## Status

- **Decoder: bit-exact.** Every decoded sample, and the range decoder's final state after every MLow packet, equal
  those of WhatsApp Web's codec. It decodes MLow packets coded at 16 kHz, or at 32 kHz with a high band, of one or
  two coded channels, packets of several frames and padded packets (the form constant-bitrate encoders send), the CELT packets an MLow stream may
  switch to (every bandwidth, 2.5 to 20 ms frames, mono or stereo), and the switches between the two. It conceals
  lost packets and rebuilds them from in-band FEC. Output is 16-bit or float, mono or stereo, at 8, 16, 24 or
  48 kHz.
- **Encoder: bit-exact.** Every packet, and the range encoder's final state after it, equal those of WhatsApp Web's
  codec for the same input and the same sequence of settings. Input is mono or stereo at 8, 12, 16, 24 or 48 kHz in
  frames of 10, 20, 60 or 120 ms: input up to 16 kHz is coded at 16 kHz, input at 24 or 48 kHz at 32 kHz with a high
  band, and stereo as two MLow channels (their mix at low bitrates).
  Output is one MLow packet per frame, with DTX, comfort noise and in-band FEC.
- **What the comparison covers.** Bit-exactness is checked on the streams of the test fixtures (see
  [How correctness is checked](#how-correctness-is-checked)). Not compared with WhatsApp's codec:
  - packets the decoder refuses: malformed packets, some of which WhatsApp's codec would decode (a CELT table of
    contents inside an MLow packet, which it reads as comfort noise);
  - payload bytes no fixture holds: arbitrary packets are fuzzed for robustness, not compared;
  - the range decoder's final state after CELT packets and after payloads their frames do not use up exactly;
  - the settings below that are not supported.
- **Not supported:**
  - CBR padding: the encoder codes variable-size packets only;
  - the decode gain WhatsApp's codec can apply: its two builds apply it differently, so mlow decodes at gain 0; scale
    the output instead;
  - the decoder complexity WhatsApp's codec takes: mlow decodes at its default, 10, which only changes the output
    when the `neuralBitrate` and `neuralMargin` options sum past 2^31 - 1;
  - the neural networks (the DNN postfilter, the bandwidth extension, deep packet loss concealment): their weights are
    not in WhatsApp Web's codec, whose output is the same as with them off. Postfilter modes 5 to 7 keep their other
    effects on the high band;
  - RED: the secondary redundant encoding is not implemented. Redundancy packing, like RTP framing, is left to the
    caller.

MLow packets reuse the Opus table-of-contents byte with other meanings. An Opus decoder misreads them: decode them
with `MlowDecoder` only.

## Install

mlow needs **Java 26**. It depends on Smalt 1.0.0: `smalt-core` comes with it. `smalt-aot` is optional: add it
only to train an [AOT cache](#aot-caches).

```xml
<dependency>
    <groupId>com.github.auties00</groupId>
    <artifactId>mlow</artifactId>
    <version>1.0.0</version>
</dependency>
```

<details>
<summary><b>Gradle (Kotlin and Groovy)</b></summary>

Kotlin DSL:

```kotlin
repositories { mavenCentral() }

dependencies {
    implementation("com.github.auties00:mlow:1.0.0")
}
```

Groovy DSL:

```groovy
repositories { mavenCentral() }

dependencies {
    implementation 'com.github.auties00:mlow:1.0.0'
}
```

</details>

On the module path:

```java
module my.app {
    requires com.github.auties00.mlow;
}
```

The module needs no JVM flag, and a module that only decodes or encodes compiles and runs without `smalt-aot`. Only a
module that uses `MlowTraining` requires `com.github.auties00.smalt.aot` itself, as it does to build its training
options.

## Quick start

The API is the raw codec: one packet per call, on plain arrays. The classes are in `com.github.auties00.mlow`;
`MediaException` is Smalt's, in `com.github.auties00.smalt.exception`.

### Decode

```java
var decoder = new MlowDecoder(MlowDecoderOptions.builder()
        .sampleRate(48000)
        .build());
var pcm = new short[decoder.sampleRate() * 120 / 1000];  // room for the longest packet, 120 ms
int samples = decoder.decode(packet, 0, packet.length, pcm, 0);
play(pcm, samples);
```

`decode` returns the packet's duration in samples at the output rate. A malformed packet throws
`MediaException.Malformed`. With `.channels(2)` the decoder outputs stereo: the arrays hold the samples interleaved,
left first, so size them for both channels; sizes and return values still count samples per channel. Each method has a `float[]` overload, which writes the same samples times `2^-15`.

### Lose a packet

When a packet is lost, conceal the gap at once or, once the next packet arrives, rebuild the gap from that packet's
in-band FEC:

```java
int gap = samples;  // the lost packet's duration; here, the last packet's
if (next == null) {
    // the packet after the gap has not arrived: conceal the gap
    decoder.conceal(pcm, 0, gap);
} else {
    // it has: rebuild the gap from its in-band FEC (concealed if it carries none), then decode it
    decoder.recover(next, 0, next.length, pcm, 0, gap);
    play(pcm, gap);
    samples = decoder.decode(next, 0, next.length, pcm, 0);
}
play(pcm, samples);
```

The gap is a multiple of 2.5 ms, up to 120 ms. `MlowPackets.hasRedundancy(next, 0, next.length)` tells beforehand
whether a packet carries FEC.

### Encode

```java
var encoder = new MlowEncoder(MlowEncoderOptions.builder()
        .frameDurationMillis(20)      // 320 samples per frame
        .bitrate(16000)
        .inbandFec(true)
        .packetLossPercent(10)        // in-band FEC codes nothing at 0% loss
        .dtx(true)
        .build());
var packet = new byte[MlowEncoder.maxPacketBytes()];
for (var offset = 0; offset + encoder.frameSize() <= input.length; offset += encoder.frameSize()) {
    MlowEncodeResult result = encoder.encode(input, offset, packet, 0, packet.length);
    switch (result.kind()) {
        case NORMAL, COMFORT_NOISE -> send(packet, result.bytes());
        case NONE -> { }              // DTX: a one-byte packet you may leave unsent
    }
    boolean speech = result.voiceActivity();
}
```

`input` is at the options' `sampleRate`, 16 kHz by default, mono or, with `.channels(2)`, stereo interleaved, as
`short[]` or as `float[]` in `[-1, 1]`. Each call codes one frame of `frameSize()` samples per channel into one
packet and returns an `MlowEncodeResult`:

- `bytes()`: the packet's length, from 1 to 1276;
- `kind()`: `NORMAL` (a coded frame), `COMFORT_NOISE` (a DTX background-noise update, about every 400 ms) or `NONE`
  (a DTX frame: the table-of-contents byte alone, which the receiver conceals);
- `voiceActivity()`: whether the frame held speech.

`finalRange()` returns the range encoder's final state after the last packet, which a conformant decoder
reproduces.

The settings WhatsApp changes during a voice call have setters, which take effect from the next frame:

```java
encoder.setBitrate(12000);
encoder.setPacketLossPercent(20);
```

### Smalt's codec contracts

`MlowDecoder` and `MlowEncoder` also implement Smalt's `AudioDecoder` and `AudioEncoder`, so they work with Smalt's
`Packet` and `AudioBuffer` API. The decoder's array and pulled methods may be mixed between packets; the encoder's
array methods fail while pushed samples wait to be polled. `codec()`
returns `Codec.UNKNOWN_AUDIO`: Smalt has no MLow constant, and `Codec.OPUS` would make an Opus decoder or an Opus
container mapping misread the packets.

## Options

Options are immutable. Build them with `builder()`, take `defaults()`, or change a copy with `toBuilder()`.

### `MlowDecoderOptions`

| Option | Values | Default | Effect |
|---|---|---|---|
| `sampleRate` | 8000, 16000, 24000, 48000 | 16000 | Output rate; other rates than the coded one are resampled as WhatsApp's codec resamples them |
| `channels` | 1, 2 | 1 | Output channels: mono averages a packet's two coded channels, stereo gives one coded channel on both sides |
| `postfilterMode` | 0 to 7 | 3 | LPC postfilter mode, WhatsApp's `decode.mlow_post_filter` setting |
| `cutoff` | 8000, 12000, 16000, 24000 | 24000 | Low-pass cutoff of packets coded at 32 kHz, WhatsApp's `decode.mlow_dec_cutoff_hz` setting |
| `neuralBitrate` | 0 and up, bit/s | 15000 | Measured bitrate below which postfilter mode 7 turns on, WhatsApp's `mlow_dnn_pf_activating_bitrate` setting |
| `neuralMargin` | 0 and up, bit/s | 2000 | Margin above `neuralBitrate` at which mode 7 turns off, WhatsApp's `mlow_dnn_pf_margin` setting |

### `MlowEncoderOptions`

Every option but the input rate, the channels and the frame duration also has a setter on `MlowEncoder` (`setBitrate`,
`setComplexity`, ...) for changes during a voice call. The setters do not change `options()`, which keeps the settings the encoder was created
with.

| Option | Values | Default | WhatsApp setting |
|---|---|---|---|
| `sampleRate` | 8000, 12000, 16000, 24000, 48000 | 16000 | the call's capture rate, fixed for the encoder's life |
| `channels` | 1, 2 | 1 | the call's channel count, fixed for the encoder's life |
| `frameDurationMillis` | 10, 20, 60, 120 | 60 | fixed for the encoder's life |
| `bitrate` | 1 to 51000 bit/s, or `automaticBitrate()` | automatic: `channels * sampleRate + 60000 / ms`, 17000 for mono at 16 kHz and 60 ms | `encode.bitrate` |
| `complexity` | 0 to 10 | 1, as WhatsApp sets it | `encode.complexity` |
| `inbandFec` | on, off | off | `encode.fec` |
| `packetLossPercent` | 0 to 100 | 0 | from the call's own loss estimate |
| `fecBitrate` | 4500 to 30000 bit/s, or 0 for a share that follows the loss | 0 | `rc.mlow_inband_fec_fixed_bitrate` |
| `dtx` | on, off | off | `rc.dtx` |
| `dtxHangoverMillis` | 1 to 200 | 60 | `encode.mlow_dtx_hangover_ms` |
| `vadThreshold` | 0 to 100 % | 5 | `rc.opus_vad_threshold` |
| `vadNonBinary` | 0 to 100 | 0 | `encode.mlow_vad_non_binary` |
| `vadHighpassSharpness` | 0 to 100 | 0 | `encode.mlow_vad_hp_sharpness` |
| `speechActivityFlatness` | on, off | off | `rc.mlow_use_sp_act_flat` |
| `subframeImportance` | 0 to 300 hundredths | 20 | `rc.mlow_sf_imp_factor` |

- Input at 8 or 12 kHz is resampled to 16 kHz and coded in the 16 kHz layout; input at 24 or 48 kHz is resampled
  to 32 kHz and coded in the 32 kHz layout, with a high band above 8 kHz. `delay()` gives the decoded output's lag:
  80 samples (5 ms) at 16 kHz, 51 at 8 kHz, 67 at 12 kHz, 142 at 24 kHz and 266 at 48 kHz.
- Stereo input is coded as two MLow channels, each at half the bitrate, above 17999 bit/s; below 14001 bit/s, and
  after one frame faded toward the mix between the two, the encoder codes the mix of the channels as one, and it
  returns to two channels above 22000 bit/s. Frames of two coded channels are never DTX frames. Stereo input at
  48 kHz needs an explicit bitrate.
- An explicit bitrate below 500 bit/s is coded as 500. 51000 bit/s is the highest bitrate WhatsApp sets; up to it
  every frame is coded as MLow.
- In-band FEC needs a loss above 0 to code anything.
- From complexity 7 up, an analysis of the input also informs the voice activity decision.

## Packet helpers

`MlowToc` reads the fields of a table-of-contents byte, the first byte of every packet. `MlowPackets` inspects whole
packets without decoding them. Neither allocates.

```java
int toc = packet[0];                                      // the low eight bits are read
MlowMode mode = MlowToc.mode(toc);                        // MLOW or CELT
int frameMicros = MlowToc.frameDurationMicros(toc);
boolean fec = MlowToc.hasRedundancy(toc);
int samples = MlowPackets.duration(packet, 0, packet.length, 48000);
boolean dtx = MlowPackets.isDtx(packet, 0, packet.length);
```

`MlowToc` also reads the coded rate, the channel count, the low-bitrate layout, the voice activity and comfort-noise
flags, and whether the packet holds several frames. `MlowPackets` also counts frames and reads the first frame's
flags.

## Threads, allocation and errors

- **Threads.** Decoders and encoders are not thread-safe: use one per stream, from one thread at a time. Options and
  results are immutable and thread-safe. `MlowToc` and `MlowPackets` are stateless.
- **Allocation.** Once warm, the array methods allocate nothing: the encoder returns shared result instances.
- **Malformed input.** A malformed packet throws `MediaException.Malformed` and leaves the decoder as it was. Some packets WhatsApp's codec would misread
  rather than refuse are malformed here too.
- **Misuse.** Bad arguments throw `IllegalArgumentException` or `IndexOutOfBoundsException`; a null argument throws
  `NullPointerException`.
- **Interrupts.** Every call that decodes or encodes declares `InterruptedException`. A call that throws it has had
  no effect, and the same call made again gives the same output.
- **Checkpoints.** `copyFrom` copies another codec's state, so both produce the same output from then on. `reset`
  returns a codec to the state of a new one, keeping its options (and the encoder's live settings).

## AOT caches

A JDK ahead-of-time cache makes the codec fast from the first call. With `smalt-aot` on the class path, add the
codec's training workloads to the run that records the cache:

```java
var options = TrainingOptions.builder()
        .addWorkloads(MlowTraining.workloads())
        .addTrackedPackages(MlowTraining.TRACKED_PACKAGE)
        .build();
SmaltTraining.train(options);
```

The workloads encode and decode synthetic speech in every frame duration, at low and high bitrates and
complexities, at 16 and 48 kHz, mono and stereo, with DTX, in-band FEC, lost packets and the postfilter. An application that does not train never
loads `MlowTraining` and does not need `smalt-aot`. Smalt's
[`smalt-aot`](https://github.com/Auties00/Smalt/blob/master/aot/README.md) explains how to record and use the
cache.

## How correctness is checked

The reference is the codec WhatsApp Web ships: a WebAssembly module that the web client downloads for calls. A test
harness, the oracle (`oracle/`), runs that module in the JVM with the Chicory WebAssembly runtime, on synthetic
input. It records the module's packets, final ranges and decoded samples, and, through probes added at the entry
and exit of each stage's function, the arguments and memory of every stage. Two builds of the module, pinned by
SHA-256 in `oracle/builds.tsv`, derive every fixture, and a fixture is kept only when both give the same output.

The tests compare mlow with those records, bit for bit:

- **every stage** of the decoder and the encoder, against its probe records;
- **end to end**, every decoded sample of 167 fixtures, every packet and encoder final range of the 149 that are MLow
  streams of one encoder, and the decoder's final range after the MLow packets of 33 of the 167: both coded layouts,
  every input rate, frame duration and output rate, complexities 0 to 10, DTX and comfort noise, in-band FEC, lost
  packets, every postfilter mode and cutoff, one and two coded channels into mono and stereo output with the switches
  between them, CELT packets in every bandwidth and frame duration, mono and stereo, and the switches, packets of
  several frames and padded packets, payloads longer or shorter than their frames, settings changed mid-stream and
  small packet buffers. Packets the module's encoder does not make (padded and several-frame packets,
  changed payloads) are given to both builds as bytes.


Beyond parity:

- **fuzzing**: Jazzer targets drive the decoder, the packet helpers and the encoder with arbitrary packets,
  samples, settings and interrupts. Every build replays the seeds, and CI fuzzes each target;
- **contracts**: tests hold both codecs to the exception model, to the interrupt contract (interrupts from another
  thread at random moments change no output), and to `copyFrom` and `reset` (a copy continues bit for bit as the
  original, even after its scratch memory is scrambled);
- **allocation**: a JMH gate checks the bytes allocated per call.

The tests never need the WhatsApp module, and the repository does not contain it.

## Build

The tests use Smalt's test kit, the test jar of `smalt-core`, which Smalt does not publish. Building mlow and running
its tests need it: install it first from Smalt's repository, at the release mlow depends on:

```
git clone https://github.com/Auties00/Smalt
cd Smalt
git checkout v1.0.0
mvn install -DskipTests -pl core -am     # Java 26
```

Then, from mlow's root:

```
mvn install -DskipTests          # Java 26
mvn -pl codec verify             # the codec's tests
```

[CONTRIBUTING.md](CONTRIBUTING.md) explains how to fuzz and how to run the allocation gate.

Only deriving new fixtures needs the WhatsApp Web voip module: the oracle reads a build listed in
`oracle/builds.tsv` from the directory `MLOW_ORACLE_DIR` names, or from a snapshot store that `MLOW_SNAPSHOT_STORE`
names, and refuses one whose size or SHA-256 differs. One of the two must be set; there is no default location.

## Test data

The fixtures are stored in two parts:

- **committed**, under `codec/src/test/resources/fixtures`: input, packets, final ranges, decoded samples and tables.
  Every end-to-end, contract and fuzz test runs from a clone alone;
- **hosted**: the per-stage probe records, which the stage tests compare with, in archives pinned by SHA-256 in
  `tools/testdata/archives.tsv`.

```
python tools/testdata/testdata.py fetch
```

fetches the hosted part into `~/.mlow/testdata`, or into `MLOW_TESTDATA` when set. Without it the stage tests skip
with the reason `env:mlow-testdata`. See [tools/testdata](tools/testdata/README.md).

## Provenance

- **One reference.** WhatsApp Web's shipped module is the only reference for MLow's behavior. It is read as a binary
  and run in the oracle, and never committed. No other implementation of MLow was used.
- **Interoperability.** No permissively licensed source of MLow exists, and the trained tables a codec needs exist
  only in the module. So the module's behavior, constants and tables are implemented from the module itself, for
  interoperability with WhatsApp.
  `spec/` describes each stage as functional facts (formulas, order of operations, precision), not as transcribed
  code.
- **Copied code.** The other parts come from permissive sources and keep their notices in
  [THIRD-PARTY-NOTICES](THIRD-PARTY-NOTICES): libopus (BSD 3-Clause) through Smalt (MIT) for the range coder, the
  CELT decoder, the SILK resampler, the LSF conversions and the tonality analysis; musl's libm (MIT); and PFFFT
  (FFTPACK licence).

Every class names its sources in a header and in `provenance.tsv`. [PROVENANCE.md](PROVENANCE.md) records the rules:
what may be read, what may not, and how each class is derived.

## License

MIT: see [LICENSE](LICENSE). Contributing and releasing: [CONTRIBUTING.md](CONTRIBUTING.md).
