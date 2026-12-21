# The frame decoder and the packet layer

This document ties the decoder's stages together: the packet layer that splits a packet into frames and decides
when to decode, conceal or recover, and the MLow decoder that turns one MLow payload (or one concealment request)
into 16-bit samples. The stages themselves are in the other decoder documents; `celt.md` covers CELT frames and the
transitions.

## Decoder calls

A decoder is created for one output rate `fo` (8, 16, 24 or 48 kHz) and one or two output channels `c` with two
settings, the postfilter mode (request 4058, `postfilter.md`) and the cutoff (request 4074, `highband.md`). It answers
three calls, those of libopus's `opus_decode` with MLow in SILK's place:

- **decode(packet)**: decodes the packet's frames; returns the packet's duration at `fo`.
- **conceal(n)**: produces `n` samples for a lost span (libopus's `opus_decode` with no data).
- **recover(next packet, n)**: produces `n` samples for a lost span from the next packet's in-band redundancy
  (libopus's `decode_fec`).

The decoder's output is 16-bit PCM of `c` channels, interleaved (or those samples times `2^-15` as floats); sizes are
in samples per channel.

## The packet layer

### Decoding a packet

1. **Framing** (`../bitstream.md`): the TOC, the frame count and the frame boundaries; a malformed packet is refused
   before anything is decoded.
2. **Duration**: the frame count times the duration the first byte gives must not exceed 120 ms.
3. **Checks of an MLow packet**, before any frame is decoded: no frame's TOC may announce several frames (bits 7 and
   1 both set); and for each frame of more than one payload byte, its TOC must be an MLow byte (below `0xC0`) and its
   frame duration must not exceed the first byte's. A frame of at most one payload byte is concealed, and nothing
   else of its TOC is read.
4. **Frames.** Each frame takes one slot of the first byte's duration in the output; a shorter frame is padded
   with silence. An MLow frame of more than one payload byte is decoded (below); one of at most one byte is
   concealed for the slot.
5. **Conversion** (`output.md`): soft clip after a CELT packet (cleared after an MLow packet), then 16 bits.

A packet that fails at any step leaves the decoder as it was before the call.

### Concealing a span

A lost span of `n` samples is filled by successive concealment calls, each of at most `min(n_left, 120 ms, the last
packet's frame duration)`, in the previous frame's mode (CELT after a redundancy frame that led into CELT,
`celt.md`):

- before any frame was decoded, the call writes silence and changes nothing;
- above 20 ms, the call is split into 20 ms calls;
- between 10 and 20 ms, 10 ms is concealed (the call returns 10 ms);
- MLow at most 10 ms: the request is passed whole to the MLow decoder, which gives silence below 10 ms, except that
  a request of exactly `c` times 5 ms (5 ms for mono output, 10 ms for stereo) is passed as twice that, of which the
  first half is kept: mono output conceals 5 ms as 10 ms, stereo output 10 ms as 20 ms, and a 5 ms span of stereo
  output is silence. (A recovery that turns into a concealment, below, asks for the frame's duration itself.)

### Recovering a span

`recover(next, n)`:

1. The next packet's framing is parsed; a malformed packet fails.
2. When the next packet is CELT, when `n` is shorter than its frame duration, or when the last decoded packet was
   CELT, the whole span is concealed.
3. Its first frame must not announce several frames; if its payload is more than one byte and it carries the
   redundancy flag, its TOC must be an MLow byte with a frame duration not above the packet's.
4. The first `n - d` samples (`d` the packet's frame duration) are concealed, then the last `d` are decoded from the
   first frame in recovery mode: from its redundant frames when it has the redundancy flag
   (`concealment.md`), otherwise as a concealment of `d`.

### MLow frames in the packet layer

- An MLow frame after a CELT frame starts from a reset MLow decoder (every field to its initial value; the two
  settings are kept).
- After an MLow frame decoded normally, the rest of its payload may hold a CELT redundancy frame (`celt.md`).
- The MLow frame's 16-bit samples, in the output channels (below), are added to the packet's float buffer as
  `s * 2^-15`.

## The MLow decoder

One call decodes a payload, normally or in recovery, or conceals a duration. Its state is the union of the stages'
states:

| Stage | State | Document |
|---|---|---|
| parameter decode | the prediction state | `parameters.md` |
| LSFs | `prev`, `start` | `lpc.md` |
| excitation | the history, the noise excitation's state, the emphasis and tilt memories | `excitation.md` |
| synthesis | the last 16 synthesized samples | `synthesis.md` |
| LPC postfilter | the last 16 inputs and the last 16 outputs | `postfilter.md` |
| output high-pass | its design and memories | `output.md` |
| harmonic postfilter | its history, memory, filter and lag | `postfilter.md` |
| concealment | the record, the slots, the background noise | `concealment.md` |
| high band | its memories, tail, seed and last levels | `highband.md` |
| output | the resampler's state and rate pair, the upsampler's memories, the previous internal rate | `output.md`, `highband.md` |
| bitrate meter | `R`, `P`, `Q`, started flag, counter, the neural gate | `highband.md` |

Every field starts at zero except: the high-pass design `-1`; the saved TOC (16 kHz, 20 ms); the last gain
`-1474560`; the first background-noise slot (`concealment.md`); the meter's variances `1e9` and `4e7`.

### A call

**Start.**

- A payload (normal or recovery): the payload's parameters are decoded (`parameters.md`); `concealed = 0`; the TOC is
  saved as `lastToc`; the high band's `decay = 1`.
- A concealment of `n` samples at `fo`: with `Dn = n * 1000 / fo` (integer division), when `Dn <= 9` the call outputs
  `n` zeros and changes nothing; otherwise the TOC is `lastToc` with the duration `Dn` (10 or 20 ms).

Then from the TOC: the LPC postfilter gate (`postfilter.md`), the neural gate (`highband.md`), `F`, `N`, `S`, `L`,
`B`; the parameter record is cleared; in the 32 kHz layouts the high band starts with its tail.

**Per frame** `f = 0 .. F-1`:

1. The long-term taps are cleared.
2. The frame's parameters:
   - a decoded frame (not a concealment, and not a comfort-noise frame after the first): the parsed record;
   - a comfort-noise frame after the first, or a concealed frame when `lastToc` is a comfort-noise packet: comfort
     noise (`concealment.md`);
   - otherwise: a concealed frame (`concealment.md`), with its pitch extension.
3. Decoded frames only: the LSF reconstruction (`lpc.md`); the block pitches and long-term taps (`excitation.md`);
   for the first frame after lost time (`lostMs > 0`), the interpolation start `start` is replaced by the quietest
   slot's frequencies when `noiseRatio > 100`, else by `lastLsf` (`concealment.md`); the interpolation (weights
   `INTERPOLATION_*` by `interp`, or `COMFORT_INTERPOLATION_*` in a comfort-noise packet) with conversion and
   stability; the fade-back after a loss; the concealment record and histories (`concealment.md`).
4. The excitation (`excitation.md`), which also gives the frame's voicing weight.
5. The order-16 synthesis of each subframe (`synthesis.md`); the synthesis memory takes the frame's last 16
   samples.
6. The LPC postfilter when gated on, which also gives the high band's gain factor; otherwise its memories take the
   frame's last 16 samples (`postfilter.md`).
7. The output high-pass (`output.md`).
8. The high band's frame values are cleared; in the 32 kHz layouts the high band's frame (`highband.md`).
9. The background-noise slots: a concealed frame not after comfort noise only keeps its last output sample;
   otherwise the frame is a candidate (`concealment.md`).

**After the frames.**

1. The high band's tail is saved (32 kHz layouts).
2. The bitrate meter, for a normal decode of an active packet (`highband.md`).
3. **Consumption check**: a payload that was not consumed (`parameters.md`) outputs `F N fo / 16000` zeros and the
   call ends here: the packet-level state below (harmonic postfilter, background noise, lost time, output state,
   internal rate) is left as it was, while the frames' state changes stay.
4. The harmonic postfilter (`postfilter.md`).
5. The background noise, then the high band's unless the cutoff is 8000 (`concealment.md`, `highband.md`).
6. The lost time: `lostMs = lostMs + D` for a concealment not after a comfort-noise packet, else 0.
7. The rate-change flush is computed (`highband.md`).
8. The output stage (`output.md`): in the 32 kHz layouts after the cutoff and the band merge; then the flush is
   added at the start with saturation, and the internal rate is remembered.

The call returns `F N fo / 16000` samples.

### Two coded channels

TOC bit 0 announces a second coded channel. The MLow decoder holds two channel decoders, each with the whole state
above; the second one runs only for frames of two coded channels. One call (`mlow_decode`) of a frame whose coded
channels are `k` (the TOC's for a payload; for a concealment, and for a recovery without the redundancy flag,
`lastToc`'s, the last decoded frame's):

1. With postfilter mode 7, the first channel's neural gate is evaluated (`highband.md`); when that changes the
   gate, the new value is written to the second channel's gate too.
2. When `k = 2` and the first channel's `lastToc` has one coded channel (the frame before had one, or none was
   decoded), the second channel decoder becomes a copy of the first's whole state. When `k = 1` after a frame of two,
   the second channel decoder keeps its state (only its neural concealment's state, which no WhatsApp setting
   reaches, is cleared).
3. The first channel's frame is decoded (the call above, without step 1's evaluation, which it makes again inside),
   then with `k = 2` the second channel's from the same range decoder, which continues where the first left off.
   Only the second channel's payload is checked for consumption; the first's always passes. A payload parses
   before any synthesis, so the order of the two parses and the two syntheses is free.
4. The output channels:
   - mono output of `k = 2`: `(a + b + 1) / 2` of the two channels' 16-bit samples `a` and `b`, the quotient
     truncated toward zero (C's integer division, not a shift);
   - stereo output: `k = 2` gives the first channel on the left and the second on the right; `k = 1` gives the one
     channel on both sides.

The two frames' redundancy (in-band FEC) is each channel's own: in a recovery each channel decodes its own redundant
frames.

## Edge cases

- A frame whose parameter decode leaves the range decoder in error would be concealed by the reference codec, but no
  MLow symbol sets that error (only the range decoder's initialization can); every parsed frame decodes.
- A payload followed by a CELT redundancy frame leaves at least 17 bits unread, so it is never consumed exactly:
  such an MLow frame decodes to silence (`celt.md`).
- The 16-bit length of a single-frame packet wraps (`../bitstream.md`): a packet of 32768 bytes or more is read as
  a lost frame or a short one.

Implementation: `internal.decoder.PacketDecoder` (the packet layer), `FrameDecoder` (the MLow decoder),
`internal.framing.PacketParser`, `MlowDecoder`.
