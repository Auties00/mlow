# The MLow codec

This directory specifies MLow, the speech codec of WhatsApp calls, as WhatsApp's shipped codec implements it: the
bitstream, the decoder and the encoder, in enough detail to write a bit-exact implementation. The Java code under
`codec/src/main/java/com/github/auties00/mlow/` implements this specification and is bit-exact against the shipped
codec; where the text and the code disagree, the code is the reference.

Throughout, *the reference codec* is WhatsApp's shipped codec, whose behaviour the documents specify, and *the
reference implementation* is the Java code. Where the reference implementation leaves out a feature the reference
codec has (two coded MLow channels, constant bitrate, the RED secondary encoder), the documents describe the feature
and say so.

The description comes from the behaviour of WhatsApp's shipped codec and from the permissively licensed pieces it is
built on: the range coder and the packet layer of RFC 6716 and libopus, SILK's fixed-point helpers (NLSF conversion,
A2NLSF, resampler, voice detector), libopus's CELT decoder and tonality analysis, musl's libm and PFFFT. Those pieces
are cited, not restated, where the codec uses them unchanged; every difference from them is stated.

## Overview

MLow is a linear-prediction speech codec. Every frame is coded as:

- a spectral envelope: an order-16 LPC filter, sent as line spectral frequencies (LSFs) quantized by a two-stage
  vector quantizer whose first stage may be predicted from the previous frame, and interpolated per subframe;
- an excitation made of three parts: a sparse set of signed unit pulses with a gain per subframe, a two-tap long-term
  (pitch) predictor driven by a coded pitch contour in voiced frames, and a noise component whose level and spectral
  shape the decoder derives from the coded parameters;
- a signal type (voiced or unvoiced) that selects the tables and the coding of the gains.

The parameters are range coded with RFC 6716's range coder and MLow's own cumulative frequency tables. The decoder
adds post-processing that the bitstream does not control: an optional LPC postfilter, a harmonic (pitch) postfilter,
an adaptive output high-pass and, in the 32 kHz layouts, the synthesis of the 8 to 16 kHz band.

MLow travels inside an Opus-shaped packet layer. The first byte of a packet reinterprets the Opus table of contents
(TOC): bytes below `0xC0` describe MLow frames, bytes from `0xC0` describe CELT frames. The packet layer is libopus's
with MLow in SILK's place; it keeps libopus's CELT codec and switches between the two with libopus's transition
rules. There is no hybrid mode.

### Layouts

The internal sampling rate is 16 kHz or 32 kHz (TOC bit 5), and each rate has a normal and a low-bitrate layout (TOC
bit 2):

| Layout | Internal rate | Subframe | Coded band | Chosen by the encoder when |
|---|---|---|---|---|
| Wideband | 16 kHz | 80 samples (5 ms) | 0 to 8 kHz | the primary bitrate is above the low-bitrate threshold |
| Low bitrate | 16 kHz | 160 samples (10 ms) | 0 to 8 kHz | the primary bitrate is at most 12000, 10200, 8700, 8700 bit/s for 10, 20, 60, 120 ms packets |
| Super-wideband | 32 kHz | as the low band's | 0 to 16 kHz | the input rate is above 16 kHz |
| Super-wideband, low bitrate | 32 kHz | as the low band's | 0 to 16 kHz | the input rate is above 16 kHz and the primary bitrate is at most 12500, 10700, 9200, 9200 bit/s |

A 32 kHz layout codes a 16 kHz low band exactly as the 16 kHz layout with the same low-bitrate bit, plus two
indices per frame for the high band (8 to 16 kHz): an order-4 spectral envelope and a set of block levels. The
decoder synthesizes the high band from shaped noise and merges the two bands with a two-band allpass (QMF) filter
bank.

### Durations

A packet lasts 10, 20, 60 or 120 ms (TOC bits 4-3) and holds `F` frames:

| Packet | Frames `F` | Frame length `N` (16 kHz samples) | Subframes per frame, wideband | Subframes per frame, low bitrate |
|---|---|---|---|---|
| 10 ms | 1 | 160 | 2 | 1 |
| 20 ms | 1 | 320 | 4 | 2 |
| 60 ms | 3 | 320 | 4 | 2 |
| 120 ms | 6 | 320 | 4 | 2 |

`F = (D + 10) / 20` for a duration `D` in milliseconds (integer division). Pitch is described in blocks of 40 samples
(2.5 ms). The packet layer also carries several MLow frames in one packet (a frame count byte, as in an Opus code 3
packet), up to 120 ms in all.

### Rates

- **Decoder output**: 8, 16, 24 or 48 kHz. A 16 kHz frame is resampled to 8, 24 and 48 kHz by SILK's resampler. A
  32 kHz frame goes to 48 kHz through MLow's own 2:3 upsampler (with the default cutoff) or SILK's resampler (other
  cutoffs), and to 8, 16 or 24 kHz through SILK's resampler.
- **Encoder input**: 8, 12, 16, 24 or 48 kHz through the packet layer. Input at 16 kHz or below is coded at 16 kHz;
  input above 16 kHz is resampled to 32 kHz and coded in a 32 kHz layout unless the maximum internal rate is limited
  to 16 kHz. The voice detector works at the input rate, or at 16 kHz for input above 16 kHz.
- **Bitrate**: the encoder codes 3000 to 30000 bit/s of primary data, plus up to 30000 bit/s of in-band redundancy.
  The packet layer's automatic bitrate and its MLow/CELT decision are in `encoder/opus-layer.md`.

## Signal flow

### Decoder

```
packet ─► packet layer: TOC, framing, frame slots, concealment calls, MLow/CELT switching
          │
          ├─ CELT frame ─► CELT decoder (libopus 1.4 shape) ──────────────────────────────────┐
          │                                                                                    │
          └─ MLow frame ─► range decoder ─► parameter decode (every frame of the payload)      │
                           │                                                                   │
                           per frame:                                                          │
                             LSF reconstruction ─► interpolation ─► NLSF to LPC ─► stability   │
                             pulses, gains, pitch ─► excitation                                │
                               (pulses + long-term predictor + shaped noise)                   │
                             LPC synthesis, order 16 ─► LPC postfilter (by mode)               │
                             ─► output high-pass ─► [32 kHz: high-band synthesis]              │
                             (lost frame: concealment; comfort-noise frame: comfort noise)     │
                           per packet:                                                         │
                             consumption check ─► harmonic postfilter ─► background noise      │
                             ─► [32 kHz: cutoff, band merge to 32 kHz]                         │
                             ─► output stage: 16-bit conversion (x 32767) and resampling       │
                             ─► rate-change flush                                              │
                           │                                                                   │
                           └─► cross-fades at MLow/CELT transitions ◄──────────────────────────┘
          ─► float (x 2^-15) ─► soft clip (CELT) ─► lrintf(clamp(32768 x)) ─► 16-bit PCM
```

### Encoder

```
16-bit PCM ─► packet layer: tonality analysis (complexity 7 and up), mode decision (MLow), bitrate
           ─► MLow encoder:
                voice detector on 20 ms chunks ─► activity, hangover, DTX, comfort-noise schedule
                rate split: primary and in-band FEC bitrates ─► low-bitrate layout decision
                frame encoder, per packet:
                  input high-pass, float conversion at the internal rate
                  [32 kHz: band split into a low and a high band]
                  [in-band FEC: the previous packet's stored frames coded first]
                  per frame:
                    LPC analysis (FFT autocorrelation, Schur) ─► analysis filter ─► residual
                    pitch search (contour models, fine lags) ─► voicing decision
                    LSF quantization (rate-distortion search over surviving candidates)
                    per subframe: weighting filters, pulse budget, long-term predictor search,
                                  pulse search (greedy or beam), gain quantization
                    [32 kHz: high-band envelope and level indices, from a local decode of the low band]
                    parameter coding (range encoder) ─► bit-rate feedback
                TOC ─► packet
```

## The packet layer and CELT

The packet layer is libopus's decoder and encoder structure with MLow in SILK's place:

- MLow frames take the place of Opus's SILK-only mode and CELT frames keep the CELT-only mode; there is no hybrid
  mode.
- The decoder conceals lost spans with the previous frame's mode, in calls of at most 20 ms; MLow conceals 10 or
  20 ms at a time.
- A switch between MLow and CELT uses libopus's transition machinery: a 5 ms CELT redundancy frame at the end of an
  MLow frame's payload cross-faded over 2.5 ms, or a concealed piece of the previous mode faded into the new one.
- The encoder, configured as WhatsApp configures it (`OPUS_SIGNAL_VOICE`, bitrates up to 51000 bit/s), always picks
  MLow. CELT packets come only from encoders configured otherwise; the decoder handles them in full: every
  bandwidth, frames of 2.5 to 20 ms, packets of several frames, and stereo packets, mixed down to mono.

`decoder/celt.md` describes the decoder's side and `encoder/opus-layer.md` the encoder's.

## Documents

Read `bitstream.md` first, then the decoder in the order of its signal flow. The encoder documents follow the same
order and refer to the decoder for what they share (tables, symbol coding, filters).

| Document | Content |
|---|---|
| `bitstream.md` | packets, the TOC byte, multiframe packets, in-band FEC, DTX and comfort-noise packets, the range coder, the order of the symbols of a frame |
| `tables.md` | the constant tables: names, element types, sizes and where their data lives |
| `math.md` | conversions and rounding, the musl libm functions, PFFFT, the fixed-point pieces taken from SILK |
| `decoder/parameters.md` | parameter decode: symbol coding, the frame loop, the parameters of a frame, prediction state |
| `decoder/lpc.md` | LSF reconstruction and stabilization, interpolation, NLSF to LPC, LPC stability |
| `decoder/excitation.md` | pulses, gains, long-term predictor, adaptive codebook, noise excitation |
| `decoder/synthesis.md` | LPC synthesis and the small filter kernels |
| `decoder/postfilter.md` | the LPC postfilter, modes 0-7 and their gating, the harmonic postfilter |
| `decoder/frame.md` | the frame and packet decoders: state, order of the stages, the consumption check |
| `decoder/output.md` | the output high-pass, the 16-bit conversion, resampling and output rates, the packet layer's conversion |
| `decoder/highband.md` | the 32 kHz layouts: high-band synthesis, cutoff, band merge, 32-to-48 kHz upsampler, rate changes, neural modes and the bitrate meter |
| `decoder/concealment.md` | packet loss concealment, comfort noise, background noise, FEC recovery |
| `decoder/celt.md` | CELT frames, the MLow/CELT transitions, the packet layer's decode loop |
| `encoder/opus-layer.md` | the packet layer in MLow mode: input conversion, mode decision, bitrate, packet assembly |
| `encoder/frame.md` | the MLow encoder and its frame encoder: buffering, band split, per-frame flow, in-band FEC, comfort-noise store |
| `encoder/vad.md` | the voice detector, hangover and DTX |
| `encoder/tonality.md` | the packet layer's tonality analysis and its verdict for the voice detector |
| `encoder/lpc.md` | LPC analysis: windows, autocorrelation, Schur recursion, analysis filters |
| `encoder/pitch.md` | the pitch search and the voicing decision |
| `encoder/lsf.md` | LSF quantization |
| `encoder/excitation.md` | the subframe encoder: weighting, pulse budgets, long-term predictor, pulse search, gains |
| `encoder/parameters.md` | parameter coding with the range encoder |
| `encoder/highband.md` | the 32 kHz layouts: band split, envelope and level indices |
| `encoder/rate.md` | rate split, low-bitrate decision, bit-rate feedback |
| `encoder/tournament.md` | the argmax and top-k tournament searches |
| `encoder/settings.md` | every setting: request numbers, ranges, defaults, WhatsApp wire names, complexity levels |

## Conventions

### Symbols

| Symbol | Meaning |
|---|---|
| `D` | packet duration in milliseconds |
| `F` | frames per payload, `(D + 10) / 20` |
| `N` | frame length in 16 kHz samples: 160 in 10 ms packets, else 320 |
| `L` | subframe length: 80 (wideband) or 160 (low bitrate) |
| `S` | subframes per frame, `N / L` |
| `B` | 40-sample pitch blocks per frame, `N / 40` |
| `a[k]` | LPC coefficients, `a[0] = 1`; the synthesis filter is `1 / A(z)` with `A(z) = sum_k a[k] z^-k` |
| `lsf[k]` | line spectral frequencies in radians, `k = 0..15`, normally `0 < lsf[k] < pi` |
| `x[n]`, `y[n]` | a stage's input and output; a negative index reads the stage's memory (the end of the previous call) |
| `e[n]` | excitation |
| `voiced` | the frame's signal type: 1 voiced, 0 unvoiced |
| `low` | 1 in a low-bitrate layout, else 0 |

Indices count from 0. Rates are in hertz and durations in milliseconds unless a unit is given. Samples in the codec's
float domain are in units of full scale: a 16-bit sample times `2^-15`.

### Arithmetic

- **f32** is IEEE 754 single precision and **f64** double precision, rounding to nearest even, with subnormals (no
  flush to zero). Every stage computes in f32 unless its document says otherwise.
- Every operation rounds: there is no fused multiply-add, and the association written is the one computed. `a * b +
  c` is a product rounded to f32, then a sum rounded to f32. Sums run from index 0 upward from an accumulator of 0
  unless stated. Where the order is not the obvious one (unrolled filters, symmetric FIRs, products of three factors)
  the documents spell it out, and an implementation must follow it to be bit-exact.
- Float literals are written in C99 hexadecimal notation (`0x1.921fb6p+1` is the f32 nearest to pi) when the exact
  value matters; a decimal literal names the nearest f32 (or f64, in an f64 expression).
- `trunc32(x)` is the checked conversion to a 32-bit integer: `x` truncated toward zero when `|x| < 2^31`, else
  `INT_MIN` (`-2^31`; NaN included). Every float-to-integer conversion is this one unless stated.
- `roundf`, `lrintf` and the transcendental functions are defined in `math.md`. `sqrtf` is the correctly rounded
  square root. `roundf` is the codec's own: half away from zero, computed by adding `0x1.fffffep-2` with the sign of
  `x` and truncating.
- `bits(x)` is the 32-bit pattern of an f32 and `float(i)` the f32 whose pattern is `i`.
- Integer arithmetic is 32-bit two's complement and wraps. `>>` is an arithmetic shift, `>>>` a logical one. `Qn`
  names a fixed-point value scaled by `2^n`.
- `sigma(x)`, the logistic, is `1 / (expf(-x) + 1)`; where the codec saturates it (1 above 80, 0 below -80) the
  document says so.

### Tables

Tables are named in capitals (`LTP_TAPS`, `PULSE_GAIN`); `tables.md` gives each one's element type, size, layout and
where its data lives. `NAME[i]` is element `i` of a table, counted in its element type.

### Settings

Settings are named by their request number, as `opus_encoder_ctl` and `opus_decoder_ctl` take them: request 4058 is
the decoder's postfilter mode, request 4010 the encoder's complexity. `encoder/settings.md` lists them all with their
WhatsApp wire names.
