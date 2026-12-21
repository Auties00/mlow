# The encoder's packet layer

The packet layer is the outer part of the encoder: libopus's `opus_encode` and `opus_encode_native` with MLow in
SILK's place. It converts the input, runs the tonality analysis, chooses the bitrate, hands one packet of samples to
the MLow encoder (`frame.md`) and finishes the packet. This document covers the encoder in MLow mode, the only mode
the reference codec reaches with WhatsApp's settings.

## Inputs, outputs and state

- Input: one packet of 16-bit samples of `C` channels (1 or 2, interleaved) at the input rate `Fs` (8000, 12000,
  16000, 24000 or 48000 Hz), and the most bytes the packet may take, `maxBytes`. `n` counts samples per channel.
- Output: the packet (a TOC byte and the payload), its length, and the final range (`rng` of the range encoder after
  the flush, or 0).
- State: the settings (`settings.md`), the tonality analysis state (`tonality.md`), the smoothed peak energy
  `peak` (initially 0), the previous mode (initially none), the final range (initially 0), and the MLow encoder.

`OPUS_RESET_STATE` (request 4028) returns the tonality analysis, the peak energy, the previous mode and the MLow
encoder to their initial states and keeps every setting.

## Packet durations

A packet of `n` samples is valid when `n` is `Fs/100`, `Fs/50`, `3 Fs/50` or `3 Fs/25`: 10, 20, 60 or 120 ms.
libopus also accepts 2.5 and 5 ms (which it codes with CELT) and 40, 80 and 100 ms (which the MLow encoder then
refuses with an internal error after the tonality analysis has run); the reference implementation answers every
duration but 10, 20, 60 and 120 ms with `OPUS_BAD_ARG` and leaves the state untouched.

## Input conversion

The 16-bit input (all `C n` samples) is converted to float as `x * 2^-15`. In MLow mode with the VoIP application the
float frame is not filtered (libopus's DC reject and variable high-pass do not run) and is converted back to 16 bits
before the MLow encoder with

    y = x * 32768
    y = (y > -32768) ? y : -32768
    y = (y < 32767) ? y : 32767
    s = lrintf(y)

(`lrintf` rounds half to even; NaN becomes -32768). For 16-bit input this returns the input unchanged, so the MLow
encoder consumes the caller's 16-bit samples. A float input (full scale at 1) is first converted to 16 bits with the
same conversion and then encoded as 16-bit input; the reference codec has no float entry point of its own.

## Packet size

- The packet may take `max = min(maxBytes, 1276)` bytes. `max <= 0` is `OPUS_BAD_ARG`; `max == 1` with a 10 ms
  packet is `OPUS_BUFFER_TOO_SMALL`.
- The final range is set to 0 when the packet's processing starts (after the duration check), so a call that fails
  later reports 0.
- The MLow encoder receives the bit budget `(max - 1) * 8`. The range encoder writes from the byte after the TOC
  with `max - 1` bytes of storage, front to back only (nothing is written at the back of the buffer).

## Tonality analysis and the activity verdict

When the complexity (request 4010) is at least 7 and `Fs >= 16000`, the tonality analysis (`tonality.md`) runs on every
packet, digitally silent ones included, on the caller's 16-bit input, with `analysis_size = frame_size`, the downmix of
every channel (`c2 = -2`) and the effective bit depth `d = min(16, lsbDepth)` (request 4036, default 24). When it does
not run and it has run before, its state is reset (libopus's `tonality_analysis_reset`).

The analysis gives the voice detector a verdict `v` (`vad.md`):

1. The packet is digitally silent when no float sample of any channel exceeds `1 / 2^d` in magnitude:
   `1.0f / (float)(1 << d) >= max(-min_n x[n], max_n x[n])`. A silent packet gives `v = 0` when the analysis
   returned a valid result, else `v = -1`; the peak energy is not updated.
2. Otherwise, when the analysis's activity probability `p > 0x1.99999ap-4` (0.1), the peak energy is updated:
   `peak = max(peak * 0x1.ff7ceep-1, E)`, with `E` the packet's mean energy `(sum x[i]^2) / (C n)` over the
   interleaved samples (f32, ascending).
3. Without a valid result `v = -1`; with `p >= 0x1.99999ap-4`, `v = 1`; otherwise `v = 1` when
   `peak < E * 0x1.3c3ae2p+8` (316.23), else `v = 0`.

Below complexity 7, or below 16 kHz, `v = -1`.

## Bitrate

The bitrate is the requested one (request 4002; values from 1 to 500 are taken as 500), or the automatic bitrate
`C Fs + Fs * 60 / n` (integer arithmetic): 17000 for mono input at 16 kHz in 60 ms packets, 22000 at 16 kHz in 10 ms
packets, at most 54000 for mono input (48 kHz in 10 ms packets); stereo input at 48 kHz gets 96500 to 102000, which
leaves MLow, so the reference implementation takes an explicit bitrate there. WhatsApp's wrapper sends an explicit
bitrate only up to 51000; the reference implementation accepts 1 to 51000 or automatic. DRED (request 4102) is off, so
no bitrate goes to it.

## Mode decision

The packet layer runs libopus's mode decision with MLow as the SILK-only mode:

- With `OPUS_SIGNAL_VOICE` (request 4024 = 3001, which WhatsApp sets) the voice estimate is 127.
- The equivalent rate is the bitrate less `(40 C + 20) * (frameRate - 50)` when the frame rate `Fs / n` is above 50,
  times `(90 + complexity) / 100` (VBR), less its loss share `rate * loss / (12 loss + 20)` (request 4014).
- The VoIP threshold is `music + ((voice - music) * 127^2 >> 14) + 8000`, with `music = 10000` and
  `voice = trunc((1 - w) 64000 + w 44000)`, `w` libopus's stereo width of the input (0 for mono input, or with
  request 4022 = 1): 71159 for mono input, at least 51470 for stereo. It is lowered by 4000 after a CELT packet and
  raised by 4000 after a packet of another mode. Below it the mode is MLow.
- DTX (request 4016), or in-band FEC (request 4012) with a positive loss, forces MLow; packets shorter than 10 ms
  force CELT; request 4105 forces CELT at or above the given bitrate.

With bitrates up to 51000 (or the automatic bitrate, at most 51000 after the frame-rate correction, which excludes
stereo input at 48 kHz), 10 ms packets or longer and request 4105 unset, the equivalent rate stays below the
threshold (at least 51470) at every complexity, loss and stereo width, so the mode is always MLow; the reference
implementation supports only these settings. The stereo width then decides nothing, and the reference implementation
does not compute it.

## Coded channels

The packet's coded channels, `stream_channels`, are those request 4022 forces when the input has two channels, else
libopus's decision on the equivalent rate (stereo above about 19000 bit/s, with hysteresis). WhatsApp's codec sends
4022 with the call's channel count, so stereo input asks for two coded channels; the reference implementation does
the same. The MLow encoder may still code one channel (`frame.md`, "Two input channels").

## Encoder control

Before the MLow encoder runs, its control record receives the packet's values: the bit budget, the bitrate, the input
channels and the coded channels asked, the packet duration in milliseconds `D = 1000 n / Fs`, and the settings
(`settings.md`). The MLow encoder
writes back the internal rate, the primary and FEC bitrates, and whether the packet carries redundancy.

## Packet assembly

After the MLow encoder (`frame.md`) has coded the packet and built the TOC byte:

1. A packet without payload (a DTX packet without comfort-noise update) is the TOC byte alone; the final range is 0.
2. Otherwise the payload length is taken before the flush, `n_p = (nbits + clz(rng) - 25) >> 3` (libopus's
   `ec_tell` arithmetic: `nbits` the range encoder's total bits, `clz` the count of leading zeros of the 32-bit
   `rng`), the range encoder is flushed (`ec_enc_done`), and the final range is the flushed encoder's `rng`.
3. When the flushed coder overran its storage (`nbits + clz(rng) - 32 > (max - 1) * 8`), the packet is the TOC and
   one zero byte, and the final range is 0 (with `max < 2`, `OPUS_BUFFER_TOO_SMALL`). A decoder reads such a packet
   as a DTX frame.
4. Otherwise, when `n_p >= 3`, trailing zero bytes of the payload are dropped while the last byte is zero and
   `n_p > 2`. The packet is `1 + n_p` bytes.

Constant bitrate (request 4006 = 0) pads the packet in libopus; the reference implementation codes variable bitrate
only.

## Delay

The frames of a packet cover the input from 32 samples (2 ms at 16 kHz) before the packet's first sample to 32
samples before its end (`frame.md`); with the decoder's processing, decoded speech lags the input by 5 ms in either
layout: the cross-correlation of decoded speech with 16 kHz input (both pre-emphasized by `x[n] - 0.9 x[n-1]`) peaks
at 80 samples, to within 0.1 sample from 16 kbit/s up.

At the other input rates the encoder's input resampler and the decoder's output resampler add their delays: SILK's
resamplers, and at 48 kHz output the high band's 2:3 upsampler (`../decoder/highband.md`). Their phase delay is
constant across the speech band to within a few microseconds (it rises only near the band edge); fitted on a 300 Hz
sine through each:

| Resampler | Delay |
|---|---|
| encoder, 8 to 16 kHz | 0.6037 ms |
| encoder, 12 to 16 kHz | 0.6091 ms |
| encoder, 24 to 32 kHz | 0.4295 ms |
| encoder, 48 to 32 kHz | 0.4334 ms |
| decoder, 16 to 8 kHz | 0.7230 ms |
| decoder, 32 to 24 kHz | 0.4963 ms |
| decoder, 32 to 48 kHz, the high band's upsampler (cutoff 24000 Hz) | 0.1000 ms |

The delay of a stream at the input rate, decoded at that rate (at 16 kHz for 12 kHz input, a rate no decoder
outputs), is the sum, rounded to a whole sample:

| Input rate | Sum | Samples |
|---|---|---|
| 8000 | 0.6037 + 5 + 0.7230 = 6.3267 ms | 51 |
| 12000 | 0.6091 + 5 = 5.6091 ms | 67 |
| 16000 | 5 ms | 80 |
| 24000 | 0.4295 + 5 + 0.4963 = 5.9258 ms | 142 |
| 48000 | 0.4334 + 5 + 0.1000 = 5.5334 ms | 266 |

The cross-correlation of the whole chain confirms the sums at 24 and 48 kHz (peaks at 142.2 to 142.3 and 265.5 to
265.8 samples from 32 kbit/s). Below 16 kHz it does not: the peak moves with the signal's spectrum (49 to 54 samples
at 8 kHz), since the narrowband signal weights the band edge, where the resamplers' delays rise.

Implementation: `internal.encoder.PacketEncoder`, `EncoderControl`; the public API is `MlowEncoder`, which takes
every input rate (`MlowEncoderOptions.sampleRate`) and fixes it for the encoder's life.
