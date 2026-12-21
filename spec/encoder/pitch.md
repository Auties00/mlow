# Pitch search and voicing decision

Once per frame the encoder searches the frame's pitch on the LPC residual and decides whether the frame is voiced.
The pitch is described by a contour: one of the contours of the contour model tables, which fixes a coarse lag band
for each run of 2.5 ms segments, plus a fine lag per run. The search fits contour models to a coarse correlation at
half rate, refines the lags at full rate with half-sample resolution, and picks the contour that balances
correlation, harmonicity, smoothness and coding cost.

All arithmetic is f32 in the order given. Sums start at 0 and add each product to the running sum
(`acc = a * b + acc`). `sqrt` is `sqrtf`. `F = 0x1.12e0bep-30` and `T = 0x1.4484cp-100`. A *floored energy* is the
sum of squares, recomputed once more from 0 when it exceeds `F`, else `F`.

## Inputs, outputs and state

- Inputs: the residual `x` of `K0 = N + 339` samples: 332 before the frame, the frame (`N` = 160 or 320), 7 after
  (`frame.md`); the frame's 257-bin power spectrum `P` (`lpc.md`); whether the packet has speech (`active`); the
  contour cost (`parameters.md`).
- Coded lags: a lag `v` is in half samples from 32: the lag value is `v * 0.5 + 32` samples (32 to 319.5), with coarse
  band `v >> 6` (0 to 8) and fine part `v & 63`.
- Outputs: per segment `s < B = N / 40` the coded lag `v[s]` and the lag value; the contour index; the harmonic
  measure `h` at the lag value `lv` of the most energetic segment; `lv`; and the best correlation `rho`.
- State (initial value): the previous lag value (0), the previous best correlation (0), the previous coarse lag (-1),
  the previous coarse lag's lag `v_prev` (-1), and per packet the number of contour models kept (4, 7, 10, 16, 24, 30
  at complexity 0-1, 2, 3, 4, 5-8, 9-10), the low-bitrate flag and the fast flag (complexity below 2).

The frame encoder clears the frame's lag values before the search and resets the previous coarse lag and lag to -1
after the subframe encoder unless the frame is voiced and not the packet's last (`frame.md`). A packet's first frame
therefore never has a previous coarse lag, which the 10 ms contour tables require: their window tables give the
continuation symbol no frequency, so the cost of a continued 10 ms contour would be infinite.

## Inactive frames

When `active` is false: every lag value is 32, every lag 0, the contour 0, `lv = 32`, `h = 0`, `rho = 0`; the previous
coarse lag and lag become -1 and the previous lag value and correlation 0.

## Search

1. **Emphasis.** The `K0` samples pass the first-order FIR `(1, -1)` (`DIFFERENCE`) with zero memory, then the
   first-order IIR `y[n] = x[n] - c1 y[n-1]` with `c1 = EMPHASIS[1]` (-0.96) and zero memory, both the decoder's
   kernels (`../decoder/synthesis.md`). The first `K = K0 - 7` filtered samples are kept at full rate.
2. **Decimation.** Over seven zeros followed by the `K` filtered samples `z`, for `i < H = K / 2`:
   `d[i] = z[2i + 7] * 0.5`, then for `k = 0, 2, 4, 6`: `d[i] = (z[2i + k] + z[2i + 14 - k]) * HALF_BAND[k] + d[i]`.
3. **Coarse correlation at half rate.** Segments of 20 decimated samples, the last ending at `H`: segment `s` starts at
   `H - 20 (B - s)`. For each segment and lag `l = 10..166` (157 lags): the correlation
   `c[s][l] = sum_{j<20} d[t + j] d[t - l + j]` (`t` the segment start), the floored segment energy `Es[s]`, and the
   floored energy `El[s][l]` of `d[t - l .. t - l + 20)`. The lag energies come from a sliding recursion: starting
   from the floored energy of the window of the smallest lag of the last segment, each step one sample further back
   is `e = max((a * a + e) - b * b, F)` (`a` the sample entering, `b` the sample leaving), so every lag of every
   segment is one step of a single walk backwards. The smoothed energy is `S[s][l] = m * m` with
   `m = (sqrt(Es[s] + T) + sqrt(El[s][l] + T)) * 0.5`.
4. **To full-rate lags.** Each segment's 157 correlations become a row where index `i` stands for the full-rate lag
   `20 + i`: `row[2m] = c[m]`, and `row[2m + 1]` is the half-sample interpolation
   `sum_{k<4} (c[m - 3 + k] + c[m + 4 - k]) * INTERPOLATOR[k]` (fast mode: `(c[m] + c[m + 1]) * 0.5`). The
   smoothed energies are always upsampled by averaging. The coarse normalized correlation of the 288 lags 32 to 319
   is `Nc[s][j] = row(32 + j) / Srow(32 + j)`.
5. **Model fit.** For each segment and each of 9 bands of 32 lags (band `b` covers lags `32 + 32b .. 63 + 32b`), the
   band's maximum of `Nc` (the first value, then any strictly larger). The segment shares are
   `share[s] = Es[s] / sum Es` (half-rate energies). Each contour model `c` names a band `b_c[s]` per segment and two
   weights `w32`, `w36`; its score is

       fit   = sum_s bandMax[s][b_c[s]] * share[s]
       score = (w36 * -0x1.ae147cp-4 + 1 / (1.1 - fit)) + ((320 / ((w32 + 1.5) * 32) + -1) * 0.04)

   The top-k tournament (`tournament.md`) keeps the best models (the per-complexity count), in its order.
6. **Fine correlation at full rate.** Segments of 40 full-rate samples, the last ending at `K`. Each segment's floored
   40-sample energy replaces `Es[s]`; the floored lag energies are recomputed for lags 20 to 331 with the same walk.
   In each band that one of the kept models uses for that segment, for the 33 lags of the band and the next band's
   first: the smoothed energy `m * (m * 0.5)` with `m = (sqrt(Es[s] + T) + sqrt(El + T)) * 0.5`; and for each of the
   band's 32 lags whose coarse `Nc` exceeds 0.25 (0 in fast mode), the exact correlation
   `(sum_{k<40} y[t + k] y[t - lag + k]) * 0.5` replaces the upsampled one. Then, segments from last to first and
   bands from 8 down to 0 (only the used ones), the band's 33 energies and 33 correlations are upsampled to 64
   half-sample values: `out[2j] = in[j]`, `out[2j + 1] = (in[j] + in[j + 1]) * 0.5` for energies; for correlations the
   interpolator of step 4 (averaging in fast mode). The fine normalized correlation is
   `Nf[s][64b + j] = corr / energy`, indexed directly by the coded lag `v`.
7. **Contour candidates.** For each kept model in order, its contours (a first contour and a count; a count of 0 gives
   none): for each contour and each of its runs (a coarse band and a repeat count, covering `repeat` segments from the
   run's first segment), the fine lag is the argmax (`tournament.md`) over `k < 64` of
   `sum over the run's segments q of Nf[q][(coarse << 6) + k] * Es[q]` (ascending `q`, as `v * e + acc`); the result
   is cached per (repeat, first segment, coarse band) within the frame. Each segment of the run gets the lag
   `(coarse << 6) + fine`.
8. **Choice.** The weighted spectrum is `P'[k] = P[k] * (k + 3)` for `k = 2..256`, `P'[0] = P'[1] = 0`. `loud` is the
   argmax of the shares (`tournament.md`). For each candidate `c` in order:

       num   = sum_s corr[s][v_c[s]]        den = sum_s energy[s][v_c[s]]     (the fine, halved values)
       ratio = num / den
       cost  = the contour's coding cost (parameters.md, cost mode, lag class 1, previous coarse lag and lag)
       h_c   = harmonic(v_c[loud] * 0.5 + 32) * 2.5          (its cache cleared before the first candidate)
       jumps = sum_{s>=1} |v_c[s] - v_c[s-1]|                (integer)
       dist  = |(v_c[0] * 0.5 + 32) - prevLagValue|;  near = prevLagValue * 0x1.333334p-3
       bonus = dist < near ? (1 - dist / near) * prevCorrelation * 0x1.666666p-1 : 0
       score = (bonus + ((h_c + ((float) jumps * -0x1.333334p-8 + 1 / (1.1 - ratio))) + 0)) - weight * cost

   with `weight = 0x1.cac084p-6` in the low-bitrate layout, else `0x1.6872bp-6`. The first candidate and every later
   one with a strictly greater score is chosen. `rho` is the largest `ratio` over all candidates.
9. **Outputs and state.** The chosen contour's lags and lag values; `lv = v[loud] * 0.5 + 32`; `h = harmonic(lv)` (from
   the cache); the previous lag value becomes the last segment's lag value, the previous lag `v[B - 1]`, the previous
   coarse lag `v[B - 1] / 64`, the previous correlation `rho`.

## Harmonic measure

`harmonic(lag)` measures how much of the spectrum lies on the harmonics of `16000 / lag` Hz, from the weighted
spectrum `P'`:

1. `b = 16000 / lag`; the cache slot is `trunc32(roundf((b + b) * 0x1.0624dep-5))` (50 slots, initially -10000); a
   cached value above -10000 is returned.
2. `sp = b * 0x1.0624dep-5` (bins per harmonic of the 512-point spectrum). When `(double) sp` is not above
   `0x1.f851eb851eb85p+0` the result is 0.1.
3. Otherwise, for each half harmonic `j = 0..8`: `ce = sp * ((float) j * 0.5)`, `first = trunc32(ceilf(ce))`,
   `fl = floorf(sp + ce)`, `width = trunc32(fl) - first`. When `width >= 0`, the bins `first + k`, `k = 0..width`, get
   the weights `u = (1 / sp) * (((float) first - ce) + k)`, `u = u - u * u`, `wgt = u * u`; `sum = P'[first + k] * wgt
   + sum` and `norm` the sum of the weights from the first; else `sum = 0` and `norm = fl`. The level is
   `L[j] = sqrt(sum / norm + T)`.
4. For `k = 0..3`, with `a = L[2k]`, `b = L[2k + 1]`, `c = L[2k + 2]`: `num = c + (a + b * 10)`,
   `den = c * 5 + (a * 5 + (b + b))`, `r_k = logf(num / den)`, `g_k = sqrt(num + den + T)`.
5. The result is `(sum g_k r_k) / (sum g_k)` (each sum ascending, the second from `g_0`), stored in the cache.

## Voicing decision

After the pitch search, with `a` the activity level of the frame's chunk (`vad.md`), `h`, `lv` and `rho` from the
search, and the voicing state `(prev, lastLag, sL, sH)` (initially 0):

    A     = 0x1.0a3d7p+0 / (a + 0x1.47ae14p-5)                  (1.04 / (a + 0.04))
    lowS  = sum_{p=2}^{84}  ((P[p] * (p + 3)) * (85 - p))
    A     = 1 - A
    highS = sum_{p=85}^{256} ((P[p] * (p + 3)) * (p - 85))
    tilt  = A * 0x1.47ae14p-5
    if tilt < -0x1.99999ap-4:                                    (-0.1)
        k  = tilt * -0.5
        sL = k * (lowS - sL) + sL;   sH = k * (highS - sH) + sH
    t     = (0x1.3p+5 - lv) * 0.25                               (38 - lv)
    sg    = t > 80 ? 1 : t < -80 ? 0 : 1 / (expf(-t) + 1)
    if lastLag > 0:
        m  = log2f(lagValue[0] / lastLag);  m = m > 0 ? m * 0.5 : m
        pv = prev / (m * m + 0x1.99999ap-2)                      (0.4)
    else pv = prev
    dl    = max(lowS - sL, 0);  dh = max(highS - sH, 0)
    d     = (dl - dh) / ((lowS + highS) + 0x1.12e0bep-30)
    cc    = min(max(rho, 0), 1)
    odds  = logf(1 / (cc * 0x1.8p-1 + 0x1.99999ap-4) + -1)
    x     = pv * 0x1.99999ap-5
            + ((((h * 0x1.666666p-1) + (((d * (d * d)) * 0.5) + ((tilt * 0.5) - odds))) + (sg * -0x1.333334p-2)) / 3
               + -0x1.0a3d7p-3)

The state takes `prev = tanhf(x * 3)` and `lastLag` the frame's last lag value. The frame's voicing measure is `x`,
and the frame is voiced when `x > 0` and the packet has speech. A frame that is not voiced has its lag values set to
0, which the subframe encoder reads as "no pitch" (`excitation.md`).

`expf`, `log2f`, `logf` and `tanhf` are musl's (`../math.md`).

## Tables

| Table | Type and size | Content |
|---|---|---|
| `DIFFERENCE` | 2 f32 | `(1, -1)` |
| `EMPHASIS` | 2 f32 | the second word, -0.96, is the IIR coefficient |
| `HALF_BAND` | 15 f32 | the decimator's half-band filter; taps 0, 2, 4, 6 are used |
| `INTERPOLATOR` | 4 f32 | half of the symmetric 8-tap half-sample interpolator |
| `PITCH` (two variants) | see below | the contour models, contours and their symbol tables |

`PITCH` holds two variants of 22276 bytes, the first for 10 ms frames (4 segments), the second for 20 ms frames (8
segments). In a variant: the models (40 bytes each: 8 i32 bands, f32 `w32`, f32 `w36`) from offset 0; the contours
(68 bytes each from offset 7480: 8 i32 coarse bands of the runs, 8 i32 repeat counts, i32 run count); at offset 22236
the model count (i32); then pointers to the contour code table, the absolute code cumulative table, the lag tables, the
model-to-contours pairs (u8 first contour, u8 count) and the window tables (`parameters.md`).

Implementation: `internal.encoder.PitchAnalysis`, `FrameEncoder` (voicing).
