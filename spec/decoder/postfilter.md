# Postfilters

The decoder has two postfilters, neither controlled by the bitstream:

- the **LPC postfilter**, a per-subframe pole-zero filter built from the subframe's LPC filter, switched on by the
  postfilter mode (request 4058) and the stream's layout;
- the **harmonic postfilter**, a per-packet comb filter around the decoded pitch, which always runs.

Both are f32 in the order written; `sqrtf` is correctly rounded.

## Postfilter modes

The mode is a decoder setting, request 4058, `0..7`, default 3; WhatsApp sets it from its `decode.mlow_post_filter`
parameter (its wrapper maps values of 8 and more to 3). The LPC postfilter runs on a packet when:

| Mode | 16 kHz, wideband | 16 kHz, low bitrate | 32 kHz layouts |
|---|---|---|---|
| 0 | off | off | on |
| 1 | on | on | on |
| 2 | on | on | off |
| 3 (default) | off | off | off |
| 4 | off | on | off |
| 5, 6, 7 | off | off | off |

Modes 5 to 7 select the reference codec's neural postfilter. Its network weights are never loaded (they reach the
decoder only through requests that WhatsApp's code does not issue), so no network runs. What remains of these modes
is a gate: while the gate is on, the high band of every decoded (not concealed) low-bitrate frame in a packet longer
than 10 ms is scaled by `0x1.99999ap-1` (0.8, `highband.md`). Mode 5 turns the gate on for low-bitrate packets,
mode 6 always, and mode 7 by a hysteresis on the measured bitrate (`highband.md`, the bitrate meter). At 16 kHz modes
5 to 7 therefore decode exactly as mode 3. The reference codec also turns the gate off below a decoder complexity
(request 4010) of 7; the default complexity is 10, which keeps it open, and the complexity changes nothing else.

## The LPC postfilter

Per subframe `s`, after the whole frame is synthesized (`synthesis.md`), in place on the synthesized signal, with
`a[0..16]` the subframe's filter (`lpc.md`):

1. **Numerator and denominator.** From the row `(fN, fD) = POSTFILTER_FACTORS[low][type]`: `num` and `den` are copies
   of `a` with `num[k] = c * num[k]`, `c = fN, fN^2, ...` (`c = fN * c` after each coefficient, `k = 1..16`), and
   likewise `den` with `fD`. A factor `<= 0` clears coefficients `1..16` instead.
2. **Impulse response.** 32 samples of `num / den` from zero state: with `h[-16..-1] = 0`, `h[n] = num[n]` for
   `n <= 16` and 0 after, then for `n = 0..31`:
   `acc = h[n]; acc = acc - den[16] * h[n-16]; ...; acc = acc - den[1] * h[n-1]; h[n] = acc`.
3. **Spectrum.** PFFFT's forward real transform of `h` with ordered output (`../math.md`): `X[0]` the DC value,
   `X[1]` the Nyquist value, then the real and imaginary parts of bins 1 to 15. The peak power
   `pk = max(X[0]^2, X[1]^2)` (DC first: `X[0]^2 > X[1]^2 ? X[0]^2 : X[1]^2`), then for `k = 2, 4, ..., 30`:
   `p = X[k] * X[k] + X[k+1] * X[k+1]`, `pk = pk < p ? p : pk`.
4. **Normalization.** `g = min(1 / sqrtf(pk + 0x1.4484cp-100), 1)`; `num[k] = g * num[k]` for `k = 0..16`.
5. **Filtering.** The subframe passes the 17-tap FIR `num` (`synthesis.md`), whose memory is the previous 16
   input samples of the postfilter (the synthesized signal), then the order-16 synthesis filter `den`, whose memory
   is the previous 16 outputs of the postfilter.
6. **High-band measure.** `sum = sum + sqrtf(X[1]^2 + 0x1.4484cp-100) * g`, accumulated over the frame's subframes
   from 0. In the 32 kHz layouts the high band's gain is multiplied by `sum / S` (`highband.md`).

When the postfilter does not run on a frame, both memories take the frame's last 16 synthesized samples, so that it
can start on the next packet.

## The harmonic postfilter

Per packet, on the whole packet's 16 kHz signal (the low band in the 32 kHz layouts), after the frames, the output
high-pass included. It works in blocks of 40 samples and delays the signal by 48 samples: 40 samples of lookahead
for the future half of the comb, and 8 for the centre of its 17-tap smoothing filter. The 32 kHz layouts delay their
high band by the same 48 samples (`highband.md`).

### State

| Field | Meaning | Initial value |
|---|---|---|
| `sig` | the last 360 input samples | zeros |
| `mem[16]` | the last 16 values of the comb's correction signal | zeros |
| `coef[17]` | the smoothing filter of the last filtered block | zeros |
| `lag` | the lag of the next block | 0 |
| `filtered` | whether the last block was filtered | 0 |

### Per packet

With `x[i]` the packet's input (`x[i]` for `i < 0` from `sig`), `len` its length, and the packet's weight

```
weight = ((sum of the frames' voicing weights v) / F) * -0x1.99999ap-2 + 1
```

(`v` from `excitation.md`), each block `b` produces the output samples `40 b .. 40 b + 39` from the input samples
`m = 40 b - 40 + k`, `k = 0..39`:

1. With `L = lag` (the rounded pitch of the previous block, below): when `L > 0`, the comb sum is
   `p[k] = x[m - L] + x[m + L]`, where `x[m + L]` is replaced by `x[m]` when `m + L >= len` (past the packet).
2. When `L > 0` and `cr = sum_k x[m] p[k] > 0`:

   ```
   E    = sum_k x[m]^2;   Pp = sum_k p[k]^2
   gain = ((((float)(L - 32) / 288) * -0x1.da511ap-5) + 1) * 0x1.6d0e56p-1)
          * ((cr * 0.5) / max(Pp * 0.25, E))                   (max as: Pp * 0.25 > E ? Pp * 0.25 : E)
   p[k] = (gain * 0.5) * p[k]
   d[k] = (-gain * x[m]) + p[k]
   q    = 2500 / (max(L, 50) + 30)                             (integer division)
   coef[j] = weight * HARMONIC_FILTERS[q - 7][j]               j = 0..16
   y[40 b + k] = x[m - 8] + fir(d)[k]
   ```

   where `fir` is the symmetric 17-tap filter over the correction signal `d` (its previous values from `mem` and the
   earlier blocks):

   ```
   acc = d[k-8] * coef[8]
   acc = coef[j] * (d[k-j] + d[k-16+j]) + acc          j = 0..7
   ```

   The block is filtered.
3. Otherwise `d[k] = 0` for the block, and: if the previous block was filtered, the first 16 outputs are
   `x[m - 8] + fir(d)[k]` with the previous block's `coef` (the filter's tail), and the other 24 are `x[m - 8]`;
   if it was not, every output is `x[m - 8]`. The block is not filtered.
4. `lag = trunc32(roundf(pitch[b]))`, the rounded pitch of this block (`excitation.md`; 0 for unvoiced blocks), for
   the next block.

Sums run from 0 in index order (`acc = x * y + acc`). After the packet, `sig` keeps the last 360 input samples and
`mem` the last 16 correction values.

## Tables

| Table | Element | Size |
|---|---|---|
| `POSTFILTER_FACTORS` | f32 | 2 layouts x 2 types x 2 (numerator, denominator factor) |
| `HARMONIC_FILTERS` | f32 | 25 rows of 17, for `q = 7..31` |

Implementation: `internal.decoder.FrameDecoder` (LPC postfilter and gate), `Pffft`, `HarmonicPostfilter`.
