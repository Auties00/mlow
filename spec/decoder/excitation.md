# Excitation

The excitation of a frame is built subframe by subframe from three components:

- the **pulses**: signed unit pulses at the coded positions, scaled by a gain per subframe;
- the **long-term predictor** (voiced frames): two taps applied to an adaptive codebook, the past excitation
  delayed by the pitch period;
- the **noise excitation**: noise whose level follows the coded gain and whose spectral shape and envelope follow
  the pulses and the LSFs, mixed so that sparse pulses still give a natural residual.

The excitation then drives the LPC synthesis filter (`synthesis.md`). All arithmetic is f32 in the order written;
`a * b + c` is a product then a sum, never fused. `expf`, `logf` and `log2f` are musl's (`../math.md`).

## Inputs, outputs and state

- Inputs: the parameter record (`parameters.md`), the subframe frequencies `lsf_s` (`lpc.md`), the layout (`L`,
  `S`, `low`), the internal rate, whether the LPC postfilter runs (`postfilter.md`), and for concealed frames the
  values `concealment.md` substitutes.
- Output: `e[0..N-1]`, the frame's excitation; per subframe the linear gain `g_s`; the frame's voicing weight `v`.
- State:

  | Field | Meaning | Initial value |
  |---|---|---|
  | `h[0..647]` | excitation history (pulses and long-term prediction, without the noise) | zeros |
  | `mag` | envelope state of the noise excitation | 0 |
  | `carry` | the noise level carried between subframes | 0 |
  | `tiltFir`, `tiltIir` | memories of the noise tilt filter | 0 |
  | `shapeMem[2]` | memory of the fixed shaping filter | 0 |
  | `R[0..2]` | smoothed correlations of the voiced excitation | 0 |
  | `voicedMem[2]` | memory of the voiced noise filter | 0 |
  | `prevVoiced`, `voicedCount` | whether the previous subframe was voiced, and how many voiced subframes in a row | 0 |
  | `seed` | the noise generator's seed | 0 |
  | `emph[2]` | memories of the unvoiced pulse emphasis (FIR, IIR) | 0 |
  | `tiltOut` | memory of the low-bitrate output tilt | 0 |

## Per frame

**Voicing weight.**

```
x = log2f((float)(pulses * N) / 320 + 1) * 0x1.666666p+0 + -6.5        (pulses * N in integers)
v = 1 if x > 80;  0 if x < -80;  else 1 / (expf(-x) + 1)
```

**Pulses.** The pulse gain of subframe `s` is `G[s] = PULSE_GAIN_VOICED[gainIndex[s]]` for a voiced frame, else
`PULSE_GAIN[gainIndex[s]]`. The excitation is cleared, then each distinct position `p` gets

```
e[p] = G[PULSE_SUBFRAME[p >> (L == 80 ? 4 : 5)]] * (float) amplitude[p]
```

**Long-term taps** of subframe `s`, from `LTP_TAPS` (wideband) or `LTP_TAPS_LOW`:
`t0 = (float) T[ltpIndex[s]][0] * 2^-14`, `t1 = (float) T[ltpIndex[s]][1] * 2^-14`. They are computed for every
frame type (concealment reads them, `concealment.md`) and cleared at the start of each frame.

**Pitch** of each 40-sample block `b`: `pitch[b] = (float) lag[b] * 0.5 + 32` (samples, in steps of half a sample)
for a voiced frame, 0 otherwise.

## Per subframe

For subframe `s` (samples `e[sL .. sL+L-1]`, written `e[n]` below):

1. **Long-term prediction**, voiced frames only.
   - `smoothing = v * -0x1.5c28f4p-3 + 0x1.666666p-2`.
   - Low-bitrate layout: with `P = trunc32(pitch of the subframe's last block)`, if `P < L`:
     `e[n] = e[n - P] * 0x1.e66666p-1 + e[n]` for `n = P .. L-1`, in order (a pitch sharpening of the pulses).
   - The adaptive codebook (below) gives two vectors `A[n]` and `B[n]`.
   - The tap smoothing (below) adjusts `(t0, t1)`.
   - `w[n] = t0 * A[n]`; `w[n] = t1 * B[n] + w[n]`; `e[n] = w[n] + e[n]`.
2. **History.** `h` moves `L` samples back (`h[i] = h[i + L]` for `i < 648 - L`) and `h[648 - L + n] = e[n]`.
3. **Gain.** The Q14 log gain `G14 = gain[s]` (`parameters.md`) becomes a linear energy:

   ```
   u = ((((float) G14 * 2^-14) * 0x1.99999ap-4) * 0x1.a76c0cp+24) + 0x1.fbc4ap+29
   g = float(trunc32(u)) + -0x1.b29ecp-29          (an approximation of 10^(G/10), built in the float's bits)
   g = max(g, 0) * (float) L
   ```

   On a comfort-noise packet, or a lost packet after one, `g = g * 0x1.99999ap-3 + gs * 0x1.99999ap-1` with `gs` the
   smoothed gain (initially 0). Every unvoiced subframe, whatever the packet, then sets `gs = g`. `g_s = g`.
4. **Noise excitation** (below) gives `z[n]`.
5. **Unvoiced pulse emphasis.** When the frame is not voiced, the subframe has pulses and
   `PULSE_EMPHASIS[low][0] < 1`: the first-order FIR `(PULSE_EMPHASIS[low][0], PULSE_EMPHASIS[low][1])` with memory
   `emph[0]`, then the first-order IIR with `c1 = PULSE_EMPHASIS[low][3]` and memory `emph[1]`, in place on `e`
   (`synthesis.md`). Otherwise both memories are cleared. (In the shipped table only the low-bitrate row has a first
   coefficient below 1.)
6. `e[n] = z[n] + e[n]`.
7. **Output tilt**, only when the LPC postfilter does not run: in the low-bitrate layout at a 16 kHz internal rate,
   when `LOW_RATE_TILT[type][0] < 1`, the first-order FIR `(LOW_RATE_TILT[type][0], LOW_RATE_TILT[type][1])` with
   memory `tiltOut`, in place; otherwise `tiltOut = e[L-1]`. When the postfilter runs, `tiltOut` is left alone.
8. **Concealment**: in a concealed frame of an active packet, noise or a decay (`concealment.md`).
9. **Energy history**: `sum e[n]^2` is appended to the last `320 / L` subframe energies (`concealment.md`).

### Adaptive codebook

For each 40-sample block `b` of the subframe, `c = 648 + 40 b` (the history is extended past its end; `h[648..]` is
the work area of the current subframe) and `p = pitch[b]`, `P = trunc32(floor(p))`:

- **Whole period** (`(float) P == p`): `h[c+n] = h[c+n-P]` for `n = 0..39` in order (a period shorter than 40
  repeats); `A[40b+n] = h[c+n]`; `B[40b+n] = h[c+n-P-1] + h[c+n-P+1]`, read after the copy.
- **Half-sample period** (`p = P + 0.5`), with `k[0..15]` the interpolator `HALF_SAMPLE` (its halves mirror each
  other only to within a few last bits, so the taps each sum reads matter):

  ```
  head   = sum_{i=0..15} h[c - 9 - P + i] * k[i]                                  (accumulated from 0)
  h[c+n] = sum_{i=0..7} (h[c+n+i-P-8] + h[c+n+7-i-P]) * k[i]                    n = 0..39, in order
  tail   = sum_{i=0..15} h[c + 32 - P + i] * k[i]                                 (after the interpolation)
  A[40b+n] = h[c+n]
  B[40b]   = head + h[c+1]
  B[40b+n] = h[c+n-1] + h[c+n+1]                                                  n = 1..38
  B[40b+39] = tail + h[c+38]
  ```

  Each sum is accumulated as `acc = term * k[i] + acc` from 0, `i` ascending.

The work area `h[648..]` is overwritten by the next subframe.

### Tap smoothing

When `smoothing != 0`:

```
sum = (t1 + t1) + t0
d   = t0 - t1
p   = d * (min(|d| + smoothing, |sum|) / (|d| + 0x1.197998p-40))
t1  = (sum - p) / 3
t0  = ((p + p) + sum) / 3
```

The adjusted taps replace the frame's taps of the subframe.

## Noise excitation

Input: `x[n] = e[n]` after step 1 (pulses and long-term prediction), the gain `g`, the subframe's pulse count and
shape index, its frequencies `lsf_s`, `v`, and whether the frame is voiced. Output `z[n]`. `eps = 0x1.197998p-40`,
`tiny = 0x1.4484cp-100`.

### Voiced subframes

1. **Correlations**: `r[k] = sum_{i=0}^{L-1-k} x[i] x[i+k]` for `k = 0, 1, 2`; `r[0] = r[0] + eps`.
   `R[k] = a * (r[k] - R[k]) + R[k]` with `a = 0x1.99999ap-2` (`L = 160`) or `0x1.47ae14p-3` (`L = 80`).
2. **Spectral weights**: `q = (r[0] * 0x1.f5c28ep-4) / R[0]`; `u[k] = q * R[k]`; `u[1] = u[1] + u[1]`,
   `u[2] = u[2] + u[2]`. With `E` the 3 x 16 table `EXCITATION`: `t[j] = u[0] * E[0][j]`, then
   `t[j] = E[1][j] * u[1] + t[j]`, then `t[j] = E[2][j] * u[2] + t[j]`. `mx` is the largest `t[j]` (scanning from
   `t[0]`, replacing on `t[j] > mx`); `wgt[j] = mx * 1.5 - t[j]`; `proj[r] = sum_j E[r][j] * wgt[j]` for
   `r = 0, 1, 2`.
3. **Shaped noise**: `n` = `L` values of the noise generator (`synthesis.md`, seed `seed`). If `prevVoiced = 0`,
   `mag = carry`. The envelope `m` of `x` with leak `0x1.e66666p-1` and state `mag` (`synthesis.md`);
   `n[i] = m[i] * n[i]`; `En = sum n[i]^2 + eps`.
4. **Three taps** from `proj` and `1 / En`:

   ```
   proj[r] = (1 / En) * proj[r];  proj[0] = proj[0] + tiny
   P0 = proj[0]; P1 = proj[1]; P2 = proj[2]; iP0 = 1 / P0
   b = P2 * iP0;  a = P1 / (P0 * (b + 1));  refine = 1
   loop:
       s   = (b * b) + ((a * a) + 1)
       q   = -2 / s
       l23 = a * q
       l20 = b * l23
       l26 = (a * b) + a
       l21 = (l26 * l23) + (b + 1)
       l24 = (a + a) + (s * l23)
       n1  = (l20 * l20) + ((l21 * l21) + (l24 * l24))
       l25 = b * q
       m0  = (b * l25) + 1
       m1  = (l26 * l25) + a
       m2  = (b + b) + (s * l25)
       n2  = (m0 * m0) + ((m1 * m1) + (m2 * m2))
       x12 = (l20 * m0) + ((l21 * m1) + (l24 * m2))
       det = (n1 * n2) - (x12 * x12)
       if det < 0x1.a36e2ep-14: stop
       x12 = -x12
       f   = iP0 * s
       c0  = (f * P2) - b
       c1  = (f * P1) - l26
       r0  = (l20 * c0) + (c1 * l21)
       r1  = (m0 * c0) + (c1 * m1)
       inv = 1 / det
       b   = (((x12 * r0) + (r1 * n1)) * inv) + b
       a   = (((n2 * r0) + (r1 * x12)) * inv) + a
       if refine == 0: s = (b * b) + ((a * a) + 1); stop
       refine = 0
   scale = sqrtf(P0 / s)
   taps  = (scale, a * scale, b * scale)
   ```

   (At most two refinements; the value of `s` used for `scale` is the one current when the loop stops.)
5. `y` = the shaped noise through the three-tap FIR `taps` with memory `voicedMem` (`synthesis.md`).
6. **Second noise layer** `n2`: when `prevVoiced = 0`, `L` fresh noise values (same generator and seed) scaled by
   a decaying gain, in pairs: `gg = carry * 0x1.fae148p-1`; for each pair `i`: `n2[i] = gg * n2[i]`,
   `n2[i+1] = (gg * 0x1.fae148p-1) * n2[i+1]`, `gg = gg * 0x1.f5cfacp-1`. When `prevVoiced = 1` and
   `voicedCount <= 1`, `n2 = 0`. Otherwise `n2` is not used.
7. `carry = m[L-1]`; the tilt's ratio `rt = 1`.

### Unvoiced subframes

`R`, `voicedMem` and `y` are cleared (`y[n] = 0`).

**With pulses:** `E = sum x[i]^2`; the envelope `m` of `x` with leak `0x1.fd70a4p-1` and state `mag`;
`wv = v * 20 + 10`; `rt = E / (g + 0x1.79ca1p-67)`; the level

```
g' = (logf(expf(wv * (1 - rt)) + 1) * g) / wv
```

**Without pulses:** a decaying envelope continues from the state (`rt = 0`, `g' = g`):

```
p = (mag + 0x1.5798eep-27) * 0x1.fd70a4p-1
m[0] = m[1] = p
for i = 2, 6, 10, ... while i < L - 2:
    nx = p * 0x1.fae48ep-1;  m[i+2] = m[i+3] = nx
    p  = p * 0x1.fd70a4p-1;  m[i]   = m[i+1] = p
    p  = nx
p = m[L-3] * 0x1.fd70a4p-1;  m[L-2] = m[L-1] = p;  mag = p
```

**Level.** With `iL = 1 / (float) L`, `lv = (g' * iL) + tiny`, `M2 = iL * sum m[i]^2`, `m0 = m[0]`,
`sc = sqrtf(lv / M2)`, `env = m0 * sc` (the envelope's first value scaled to the level), `flat = sqrtf(lv)`, and
`c = carry`, the noise follows `slope * m[i] + offset`, with:

- if `c < min(flat, env)`: the nearer of the two, `(slope, offset) = (0, flat)` when `flat < env`, else `(sc, 0)`;
- else if `max(flat, env) < c`: the nearer, `(0, flat)` when `flat > env`, else `(sc, 0)`;
- else a ramp continuing from `c`: with `mean = iL * sum m[i]` (accumulated as `mean = mean + m[i]`),

  ```
  B    = (c + c) * (mean - m0)
  A    = ((mean * -2) * m0) + ((m0 * m0) + M2)
  disc = (B * B) + (((c * c) - lv) * (A * -4))
  slope = 0, offset = 0
  if not (disc < 0x1.a95a5cp-117) and not (A < 0x1.ef2d1p-84):
      hA = 0.5 / A;  root = sqrtf(disc)
      slope = hA * (root - B);  offset = c - (m0 * slope)
      if offset < 0:  slope = hA * (-B - root);  offset = (-m0 * slope) + c
  ```

Then `n2` = `L` fresh noise values; without pulses `n2[i] = n2[i] * ((slope * m[i]) + offset)` and
`carry = (slope * m[L-1]) + offset`. With pulses, with `cap = PULSE_GAIN[gainIndex] * 0.5`: at samples where
`x[i] == 0`, `n2[i] = n2[i] * min(cap, (slope * m[i]) + offset)`; elsewhere `n2[i] = 0`; and
`carry = min((slope * m[L-1]) + offset, cap)`.

### Output and tilt

- `z = ` `y` through the fixed three-tap FIR `SHAPE_FILTER` with memory `shapeMem`, when this or the previous subframe
  is voiced; otherwise `z = 0` and `shapeMem` is untouched.
- A voiced subframe with `voicedCount > 1` ends here: `tiltFir = tiltIir = 0`, `prevVoiced = 1`,
  `voicedCount = voicedCount + 1`.
- Otherwise the second layer is tilted and added. With `lo = lsf_s[0]`, `hi = lsf_s[1]`:

  ```
  sx     = (0x1.99999ap-3 / ((hi - lo) + tiny)) + -3
  lg     = 1 if sx > 80;  0 if sx < -80;  else 1 / (expf(-sx) + 1)
  limit  = (rt * 0x1.99999ap-2) + 0x1.333334p-1;  limit = limit > 1 ? 800 : limit * 800
  corner = ((((lo + hi) * 16000) / 0x1.921fb6p+3) * 3) * lg;  corner = max(corner, limit)
  pole   = corner < 1500 ? (corner * 6) / 16000 : 0x1.2p-1
  c0     = ((pole * -0.5) + 1) * 0x1.99999ap-1
  ```

  `n2` passes the first-order FIR `(c0, -c0)` with memory `tiltFir`, then the first-order IIR with
  `c1 = pole + -1` and memory `tiltIir`, and is added: `z[n] = n2'[n] + z[n]`. Then `prevVoiced` takes the
  subframe's type and `voicedCount` is incremented (voiced) or cleared.

`corner` is a frequency in hertz derived from the first two LSFs; the tilt is a low-pass of the noise below it.

## Tables

| Table | Element | Size |
|---|---|---|
| `PULSE_GAIN_VOICED` | f32 | 34, by gain index |
| `PULSE_GAIN` | f32 | 91, by shape index |
| `PULSE_SUBFRAME` | s8 | 20, by position / 16 (wideband) or / 32 |
| `LTP_TAPS`, `LTP_TAPS_LOW` | s16 | 16 pairs, Q14 |
| `HALF_SAMPLE` | f32 | 16; the halves mirror each other to within a few last bits |
| `EXCITATION` | f32 | 3 x 16 |
| `SHAPE_FILTER` | f32 | 3 |
| `PULSE_EMPHASIS` | f32 | 2 rows of 4 (FIR c0, FIR c1, unused, IIR c1), by layout |
| `LOW_RATE_TILT` | f32 | 2 rows of 2, by type |

Implementation: `internal.decoder.Excitation`, `FrameDecoder` (pulses, adaptive codebook, tap smoothing, gains).
