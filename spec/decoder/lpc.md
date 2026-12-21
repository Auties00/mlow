# LSF reconstruction, interpolation and LPC filters

This stage turns a frame's LSF indices into one order-16 synthesis filter per subframe: it reconstructs the frame's
line spectral frequencies, keeps them ordered, interpolates them per subframe from the previous frame's, converts
each set to LPC coefficients through SILK's fixed-point NLSF conversion, and makes each filter stable. The 32 kHz
layouts run the same interpolation, conversion and stabilization at order 4 for the high band (`highband.md`).

All arithmetic is f32 in the order written unless stated; a product followed by a sum is never fused.

## Inputs, outputs and state

- Inputs: the record's `type`, `lsfIndex[0..16]` and `interp` (`parameters.md`), the layout bit `low`, the subframe
  count `S`, and whether the packet is a comfort-noise packet.
- Outputs: per subframe `s`, the filter `a_s[0..16]` (`a_s[0] = 1`) and the interpolated frequencies
  `lsf_s[0..15]`; also the frame's frequencies `lsf[0..15]`.
- State:

  | Field | Meaning | Initial value |
  |---|---|---|
  | `prev[0..15]` | the previous frame's reconstructed frequencies (prediction) | zeros |
  | `start[0..15]` | the interpolation's start: the last interpolated set | zeros |

## Reconstruction

With `c = lsfIndex[0]`, the second-stage values are `r[k] = LSF_STAGE2[type][low][c].values[k][lsfIndex[k+1]]`
(f32), `k = 0..15`.

**Predictive candidate (`c = 16`).**

```
alpha = LSF_PREDICTION_WEIGHT[type]
mean  = LSF_PREDICTION_MEAN_VOICED (voiced) or LSF_PREDICTION_MEAN
b[k]  = alpha * (mean[k] - prev[k]) + prev[k]
w[k]  = sqrtf(weights(b)[k])
d     = M r,  M = LSF_PREDICTIVE_MATRIX[type][low]
d[k]  = d[k] / w[k]
```

**Other candidates (`c < 16`).**

```
m     = LSF_MEANS[type][c]
b[k]  = m[k] + m[k]
d     = M r,  M = LSF_MATRIX[type][c]
```

The matrix product `d = M r` is computed row by row of `M` (16 x 16 f32, row `k` holding the contribution of
`r[k]`):

```
d[j] = r[0] * M[0][j]                         j = 0..15
for k = 1..15:  d[j] = M[k][j] * r[k] + d[j]  j = 0..15
```

Then `lsf[k] = b[k] + d[k]`, the stabilization below with the minimum distances `LSF_MIN_DISTANCE_VOICED` or
`LSF_MIN_DISTANCE` (17 f32), and `prev = lsf`.

**Weights.** `weights(x)` gives the sum of the inverse distances of each frequency to its neighbours (0 below the
first, pi above the last):

```
inv(d)     = d > 0x1.0624dep-10 ? 1 / d : 0x1.f3fffep+9          (999.99994)
i[0]       = inv(x[0])
i[k]       = inv(x[k] - x[k-1])                                  k = 1..15
i[16]      = inv(0x1.921fb6p+1 - x[15])
weights[k] = i[k] + i[k+1]
```

**Stabilization** with minimum distances `m[0..16]`:

1. Distances above the minima: `d[0] = x[0] - m[0]`, `d[k] = (x[k] - x[k-1]) - m[k]` for `k = 1..15`,
   `d[16] = (0x1.921fb6p+1 - x[15]) - m[16]`.
2. Let `v` be the smallest `d` and `at` its first index. If `v > 0`, nothing changes.
3. Otherwise, for tries `t = 0, 1, ...`: `delta = t * 0x1.0c6f7ap-20 - v`; `d[at] = delta + d[at]`; then
   `d[1] = d[1] - delta` when `at = 0`, `d[15] = d[15] - delta` when `at = 16`, and otherwise
   `d[at-1] = d[at-1] - delta * 0.5` and `d[at+1] = d[at+1] - delta * 0.5`. Recompute `v` and `at` (first index of
   the smallest). Stop when `v >= 0`. After 1000 tries without success the frequencies are left unchanged.
4. Rebuild: `x[0] = m[0] + d[0]`, then `acc = x[0]` and `acc = acc + (d[k] + m[k])`, `x[k] = acc` for `k = 1..15`.

## Interpolation

Per frame, from `start` to `lsf`, with the weights `W[0..S-1]` of one table row:

- decoded frames: `INTERPOLATION_1`, `INTERPOLATION_2` or `INTERPOLATION_4` (by `S`), row `interp`
  (`S` floats per row);
- comfort-noise frames: `COMFORT_INTERPOLATION_1`, `_2` or `_4` (one row).

The table of `S = 2` is used for both 20 ms low-bitrate frames and 10 ms wideband frames.

1. If `start[15] == 0` (no previous set), `start = lsf`.
2. For each subframe `s`, with `w = W[s]`:
   - if `w` equals the previous subframe's weight, the subframe takes the previous subframe's filter and
     frequencies unchanged;
   - else if `w == 1`, `lsf_s = lsf`;
   - else `lsf_s[k] = (1 - w) * start[k]`, then `lsf_s[k] = w * lsf[k] + lsf_s[k]`;
   - and in the two last cases the filter is converted and stabilized (below).
3. `start = lsf_{S-1}` (the last interpolated set).

## Conversion to a filter

1. Q15 frequencies: `nlsf[k] = (short) trunc32(roundf(lsf_s[k] * 0x1.45f306p+13))` (`0x1.45f306p+13 = 2^15 / pi`;
   `roundf` is the codec's, `../math.md`).
2. SILK's `silk_NLSF2A` (RFC 6716 section 4.2.7.5.8) up to its 32-bit Q17 coefficients: the cosine table
   `NLSF_COS` with linear interpolation, the coefficient ordering `NLSF_ORDERING16` (order 16), `NLSF_ORDERING10`
   (order 10) or `NLSF_ORDERING4` (order 4: `0, 3, 2, 1`), and the two polynomials. MLow stops there: there is no fit
   to Q12 and no bandwidth expansion of the Q12 filter.
3. `a[0] = 1`, `a[k+1] = (float)(-q17[k]) * 2^-17`.

A frequency outside `[0, pi)` (possible only when the stabilization gave up) gives a negative cosine-table index; the
reference codec then reads data that precedes its table, which differs between builds. No valid stream does this.

## Stability

`stable(a)` runs the Levinson step-down two orders at a time in f64 on the f32 coefficients:

```
if a[p]^2 > 0x1.ffbe76p-1 (computed in f32): unstable
x[i] = a[i+1] (i = 0..p-1);  m = p - 1;  k = x[m]
loop:
    e = 1 - k^2;  if e == 0: unstable
    if m > 0: k = -k; e = 1 / e; y[i] = e * (k * x[m-1-i] + x[i])  for i < m
    k = y[m-1];  if k^2 > 0x1.ffbe76p-1: unstable;  if m == 1: stable
    e = 1 - k^2;  if e == 0: unstable
    if m > 1: k = -k; e = 1 / e; x[i] = e * (k * y[m-2-i] + y[i])  for i < m - 1
    m = m - 2;  k = x[m];  if k^2 > 0x1.ffbe76p-1: unstable;  if m == 0: stable
```

with `p` the order (16, or 4 for the high band). While the filter is unstable, on try `t = 1, 2, ...`:
`g = t * -0x1.0624dep-10 + 1` (f32); if `g > 0`, `a[k] = c * a[k]` for `k = 1..p` with `c = g, g^2, ...`
(`c = g * c` after each coefficient), applied to the previous try's result; otherwise `a[1..p] = 0`.

## Tables

| Table | Element | Size |
|---|---|---|
| `LSF_STAGE2` | directory | see `parameters.md` |
| `LSF_MEANS` | f32 | 2 types x 16 candidates x 16 |
| `LSF_MATRIX` | f32 | 2 types x 16 candidates x 16 x 16 |
| `LSF_PREDICTIVE_MATRIX` | f32 | 2 types x 2 layouts x 16 x 16 |
| `LSF_PREDICTION_WEIGHT` | f32 | 2, by type |
| `LSF_PREDICTION_MEAN`, `LSF_PREDICTION_MEAN_VOICED` | f32 | 16 each |
| `LSF_MIN_DISTANCE`, `LSF_MIN_DISTANCE_VOICED` | f32 | 17 each |
| `INTERPOLATION_1`, `INTERPOLATION_2`, `INTERPOLATION_4` | f32 | 2 rows of 1, 2, 4 weights |
| `COMFORT_INTERPOLATION_1`, `_2`, `_4` | f32 | 1, 2, 4 weights |
| `NLSF_COS` | s16 | 129, Q12 |
| `NLSF_ORDERING16`, `NLSF_ORDERING10`, `NLSF_ORDERING4` | u8 | 16, 10, 4 |

Implementation: `internal.decoder.Lsf`, `Nlsf2A`.
