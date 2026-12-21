# Output: high-pass, 16-bit conversion, output rates

This document covers what happens to the synthesized signal on its way out: the adaptive output high-pass of each
frame, the conversion to 16-bit samples, the resampling to the output rate, and the packet layer's final conversion.
The 32 kHz layouts' band merge and 2:3 upsampler are in `highband.md`.

## Output high-pass

Per frame, in place on the frame's `N` samples at 16 kHz (the low band in the 32 kHz layouts), after the LPC
postfilter. It removes low-frequency energy below the voice's pitch: a biquad high-pass whose corner follows the
frame's pitch, cross-faded when the pitch moves.

### State

| Field | Meaning | Initial value |
|---|---|---|
| `fixedIir`, `fixedFir` | memories of the fixed first-order sections | 0 |
| `firMem[2]`, `iirMem[2]` | memories of the biquad | 0 |
| `design` | the pitch measure the biquad was designed for | -1 (none) |
| `b[0..2]`, `a[1..2]` | the biquad's coefficients | 0 |
| `prevIn[N]` | the previous frame's input to the biquad | zeros |

### Algorithm

With `(h0, h1) = HIGHPASS` (`h0 = 1`, `h1 = -0x1.fd70a4p-1`):

1. The first-order IIR with `c1 = h1` and memory `fixedIir`, in place (a pole at 0.995).
2. **Pitch measure.** With `pitch[0..B-1]` the frame's block pitches (`excitation.md`; in a concealed frame the
   concealment's, `concealment.md`): if `pitch[0] > 0` is false, `mu = 0`; otherwise `mu = sq / sm` with
   `sm = sm + pitch[i]` and `sq = pitch[i] * pitch[i] + sq` over the blocks (a power-weighted mean period, in
   samples).
3. **Design.** If `design >= 0` and (`mu * 1.25 < design` or `mu > design * 1.25`), the pitch moved too far for a
   plain redesign, and the frame is cross-faded:
   - `old` = the frame through the current biquad (advancing its memories);
   - the biquad is redesigned for `mu` (below) and `design = mu`;
   - the new biquad runs over `prevIn` (a warm-up from the memories the old run left, output discarded), then
     `prevIn` takes the frame, then `new` = the frame through it;
   - `y[i] = (old[i] - new[i]) * W[i] + new[i]`, with `W = HIGHPASS_FADES_320` for `N = 320`, `HIGHPASS_FADES_160`
     for `N = 160`.

   Otherwise, when `design < 0` or `mu != design`, the biquad is redesigned for `mu` and `design = mu`; then `prevIn`
   takes the frame and `y` = the frame through the biquad.
4. The first-order FIR `(h0, h1)` with memory `fixedFir` on `y`, back in place (a zero at 0.995, cancelling step 1's
   pole).

The biquad is the three-tap FIR `(b0, b1, b2)` with memory `firMem`, then the second-order IIR `(a1, a2)` with memory
`iirMem` (`synthesis.md`).

**Biquad design.** For a voiced measure (`mu > 0`): `x = 1 / mu` and the constants
`(c0, c1, d0, d1) = (0x1.37534cp-1, 0x1.229172p-4, -0x1.17fc16p+1, 0x1.25407ep+1)`. Otherwise `x = 0x1.99999ap-9`
(50 Hz at 16 kHz) and `(c0, c1, d0, d1) = (0x1.74ff08p-1, 0x1.e776fep-2, -0x1.17489p+2, 0x1.0e23acp+3)`. Then

```
w  = x * 0x1.41b2f8p-1
b0 = 1;  b2 = 1;  b1 = (((w * -0.5) * w) + 1) * -2
r  = (d0 * x) + ((d1 * x) * x)
a2 = ((r + r) + (r * r)) + 1
c  = ((c0 * x) + ((c1 * x) * x)) * 0x1.921fb6p+2
a1 = (r + 1) * ((((c * -0.5) * c) + 1) * -2)
k  = (a2 + (1 - a1)) / ((1 - b1) + b2)
b0, b1, b2 = k * b0, k * b1, k * b2
```

(`1 - x^2/2` stands in for a cosine: the zeros sit near `w`, the poles' radius and angle follow `r` and `c`, and `k`
normalizes the gain at the Nyquist frequency to 1.) A NaN measure always redesigns.

## Conversion to 16 bits

The codec's float samples become 16-bit integers by

```
v = x * 0x1.fffcp+14                       (32767)
v = v < 0x1.fffcp+14 ? v : 0x1.fffcp+14
v = v > -0x1.fffcp+14 ? v : -0x1.fffcp+14
s = (short) trunc32(v)
```

(truncation toward zero, symmetric clamp to +-32767; NaN gives 32767).

## The output stage

Per packet, after the harmonic postfilter and the background noise (`postfilter.md`, `concealment.md`) and, in the
32 kHz layouts, the cutoff and the band merge (`highband.md`), the packet's signal at its internal rate `fi` (16000
or 32000) goes to the output rate `fo`:

- `fi == fo`: the 16-bit conversion.
- `fi = 32000`, `fo = 48000` and the cutoff option is 24000: MLow's 2:3 upsampler (`highband.md`), which converts
  to 16 bits at its end.
- Otherwise SILK's resampler: per block of 160 input samples, the 16-bit conversion, then `silk_resampler` on the
  160 samples, its output placed at `k * (outLength / blocks)` for block `k`.

**SILK's resampler** is libopus's (`silk/resampler.c` and its private stages, as in RFC 6716's reference code),
integer and unchanged, initialized with `silk_resampler_init(fi, fo)` for decoding. Two points go beyond RFC 6716's
use: the input rate 32000 is accepted, and its delay is taken from the 16 kHz row of the decoder's delay table (the
rate index computation maps 32000 to the 16 kHz index); and the resampler is initialized only when the pair
`(fi, fo)` differs from the pair of its last initialization. A stream that alternates internal rates therefore
keeps the resampler's state across a stretch at a rate that does not use it.

Output rates are 8, 16, 24 and 48 kHz. 12 and 44.1 kHz are refused by the reference codec; 32 kHz is not
an output rate.

The rate-change flush, added at the start of the output when the internal rate changes, is in `highband.md`.

## The packet layer's conversion

The packet layer (`frame.md`, `celt.md`) works on floats:

1. The packet's float buffer is cleared; MLow frames add their 16-bit samples as `y = (float) s * 2^-15 + y`; CELT
   frames write their floats; transitions cross-fade (`celt.md`).
2. After a packet whose mode is CELT, libopus's `opus_pcm_soft_clip` runs on the packet's samples: every sample is
   clamped to `[-2, 2]`, then each output channel's samples (every `c`-th float, interleaved) run with that
   channel's one-value memory: continue the previous packet's curve `x = (a * x) * x + x` while `a * x < 0`;
   then for each excursion beyond `+-1`, `a = (maxval - 1) / (maxval * maxval)`, `a = (a * 0x1.01b2b2p-22) + a`
   (libopus's `a += a * 2.4e-7`), negated for a positive peak, applied as `x = ((a * x) * x) + x` over the
   zero-crossing-bounded run, with libopus's correction of a run that starts at the packet's start; the memory keeps
   the last `a` (0 when no sample exceeded `+-1`). After an MLow packet every channel's memory is cleared and nothing
   is clipped.
   Concealment and recovery calls neither clip nor clear it.
3. Each sample: `v = x * 32768; v = v > -32768 ? v : -32768; v = v < 32767 ? v : 32767; s = lrintf(v)` (round half
   to even; NaN gives -32768).

For an MLow packet steps 1 and 3 give back exactly the 16-bit samples of the output stage. A float output is the
16-bit output times `2^-15`.

The reference codec's decode gain (request 4034, default 0) would scale the floats before step 2 with `celt_exp2`.
WhatsApp's codec wrapper sets it when the decoder is created, from a nonzero `decoder_gain` entry of the codec's
configuration (`../encoder/settings.md`). Its builds disagree on its effect, so this specification decodes at gain 0,
where the MLow samples pass unchanged.

## Tables

| Table | Element | Size |
|---|---|---|
| `HIGHPASS` | f32 | 2 |
| `HIGHPASS_FADES_320`, `HIGHPASS_FADES_160` | f32 | 320, 160 |

Implementation: `internal.decoder.Highpass`, `Filters.toShorts`, `FrameDecoder.output`, `PacketDecoder` (the float
conversion and soft clip), `internal.resampler`.
