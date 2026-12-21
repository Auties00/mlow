# LSF quantization

The frame's order-16 LPC filter (`frame.md`, after its bandwidth expansion) is converted to line spectral frequencies
and quantized by the decoder's two-stage vector quantizer (`../decoder/lpc.md`) with a rate-distortion search: a few
first-stage candidates survive a perceptual score, each candidate's second stage is quantized by rounding, then a few
single-step moves are tried, and the combination of lowest cost wins.

## Inputs, outputs and state

- Inputs: the filter `a[0..16]`; the type `t` (the frame's voiced flag); the layout `low`; the number of survivors
  `K` (from the complexity: 2, 2, 3, 4, 6, 8; `settings.md`); the rate weight
  `lambda = sqrtf((float) R_p / (low ? 5000 : 14000))` (`R_p` the primary bitrate); and, for a frame that continues
  the previous one (`frame.md`), the prediction record built from the previous frame's quantized LSFs.
- Outputs: the 17 indices (the first-stage index, 0 to 15, or 16 for the predictive candidate; then 16 second-stage
  indices), the quantized and stabilized frequencies, the rate of the indices, the best cost, and the perceptual
  weights (which the excitation search's transient measure reads, `excitation.md`).
- State: none of its own; the previous quantized LSFs belong to the subframe encoder's interpolation state.

## Tables

The LSF codebook of type `t` is `LSF_CODEBOOK[t]` (the decoder's LSF tables). Within it:

| Table | Type and size | Content |
|---|---|---|
| `LSF_MEANS[c]` | 16 x 16 f32 | the first-stage vector `c` halved (the decoder's base is `2 LSF_MEANS[c]`) |
| `LSF_PREDICTION_TRANSFORM` | 16 x 16 f32 | the transform of the prediction's score weights |
| `LSF_FIRST_RATE_PREDICTED` | 17 f32 | the first-stage rates when a prediction exists |
| `LSF_FIRST_RATE` | 16 f32 | the first-stage rates without prediction |
| `LSF_PREDICTIVE_MATRIX[low]` | 2 x 16 x 16 f32 | the predictive candidate's second-stage matrix |
| `LSF_SCORE_WEIGHTS[c]` | 16 x 16 f32 | the score weights of vector `c` |
| `LSF_MATRIX[c]` | 16 x 16 x 16 f32 | candidate `c`'s reconstruction matrix (the decoder's) |
| `LSF_ANALYSIS[c]` | 16 x 16 x 16 f32 | candidate `c`'s analysis matrix |
| `LSF_STAGE2_VALUES[t][low][c][k]` | pointers to f32 rows | the value of each second-stage index of dimension `k` |
| `LSF_STAGE2_RATES[t][low][c][k]` | pointers to f32 rows | the rate of each second-stage index of dimension `k` |
| `LSF_INDEX_LOWER`, `LSF_INDEX_UPPER` | s8, `[t][low][c][k]` (2 x 2 x 17 x 16) | the bounds of each second-stage index |
| `LSF_RESIDUAL_SCALE` | 2 x 2 f32, `[t][low]` | the second stage's scale |
| `LSF_PREDICTION_WEIGHT`, `LSF_PREDICTION_MEAN_VOICED`, `LSF_PREDICTION_MEAN` | f32 | the prediction (the decoder's) |
| `LSF_MIN_DISTANCE_VOICED`, `LSF_MIN_DISTANCE` | 17 f32 | the stabilization's minimum distances (the decoder's) |

A matrix `M` applied to a vector `v` is `u[j] = sum_k v[k] M[16k + j]`, computed as `u[j] = v[0] * M[j]`, then for
`k = 1..15` `u[j] = M[16k + j] * v[k] + u[j]` (the decoder's VQ reconstruction).

## Conversion to frequencies

1. `q[k] = trunc32(roundf(a[k + 1] * -65536))` for `k < 16` (Q16, sign flipped to SILK's convention).
2. SILK's `A2NLSF` at order 16 (libopus `silk/A2NLSF.c`: a 128-interval grid search for the roots of the symmetric
   and antisymmetric polynomials, three bisections and a linear interpolation, and up to 16 bandwidth expansions when
   roots are missing) gives `nlsf[k]` in Q15, with these differences:
   - the polynomial evaluation's `SMLAWW` is the 32-bit form `a + (b >> 16) * lo + b * hi + (((b & 0xffff) * lo) >>
     16)`, with `lo` the low 16 bits of `x << 4` sign extended and `hi` its upper half rounded
     (`((x << 4) >> 15) + 1) >> 1`);
   - the bandwidth expansion's `SMULWW` likewise: `((lo * (chirp & 0xffff)) >> 16) + lo * (chirp >> 16) +
     (((x >> 15) + 1) >> 1) * chirp`, `lo` the coefficient's low 16 bits sign extended;
   - the grid is `NLSF_COS` (129 s16, the decoder's);
   - the interpolation's magnitude test is unsigned: `|ylo| < 65536` compared as unsigned.
3. `f[k] = (float) nlsf[k] * 0x1.921fb6p-14` (radians).

## Perceptual weights

For each frequency `w = f[i]`: `s = sinf(w)`, `c = cosf(w)` (musl), then evaluate `A(e^{jw})` by rotation:

    re = 1, im = 0, C = c, Sn = s
    for k = 1..15:
        t  = s * C
        im = im - Sn * a[k]
        re = C * a[k] + re
        C  = c * C + Sn * (-s)
        Sn = t + c * Sn
    re = C * a[16] + re
    im = im - Sn * a[16]
    P[i] = re * re + im * im

With `m = min_i P[i]` (the first comparison keeps the smaller, in index order), `W[i] = 1 / sqrtf((1 / m) * P[i])`.

## Prediction record

For a frame that continues the previous one, the record is built from the previous quantized frequencies `prev`:

1. `p[k] = LSF_PREDICTION_WEIGHT[t] * (mean[k] - prev[k]) + prev[k]`, `mean` the type's prediction mean.
2. `rec[0..16) = 0.5 * p`.
3. `rec[16..32) = p` through `LSF_PREDICTION_TRANSFORM` (the score weights of the predictive candidate).
4. With `w` the decoder's LSF weights of `p` (`../decoder/lpc.md`) and `rt[j] = sqrtf(w[j])`, `M` the matrix
   `LSF_PREDICTIVE_MATRIX[low]`: `rec[32 + 16i + j] = M[16i + j] * (1 / rt[j])` (the reconstruction matrix) and
   `rec[288 + 16j + i] = M[16i + j] * rt[j]` (the analysis matrix, which is transposed).

## Quantization

1. **Scores**: for `c < 16`, `score[c] = -sum_k (LSF_MEANS[c][k] - f[k]) * LSF_SCORE_WEIGHTS[c][k]`; with a prediction,
   `score[16] = -sum_k (rec[k] - f[k]) * rec[16 + k]`. The `K` highest scores are found by the top-k tournament
   (`tournament.md`), in its order.
2. For each survivor `c`, in that order (`s` its rank):
   1. `base[k] = m[k] + m[k]`, `m` the mean `LSF_MEANS[c]` or, for 16, `rec[0..16)`.
   2. `v = (f - base)` through the analysis matrix (`LSF_ANALYSIS[c]`, or `rec[288..544)`), then
      `v[k] = (1 / g) * v[k]` with `g = LSF_RESIDUAL_SCALE[t][low]`, or `g * 0x1.ccccccp-1` for the predictive
      candidate.
   3. The rate starts at the first-stage rate (`LSF_FIRST_RATE_PREDICTED[c]` when a prediction exists, else
      `LSF_FIRST_RATE[c]`). Per dimension `k`, with bounds `lo`, `hi`:
      - `i = max(lo, min(hi, trunc32(roundf(v[k]))))`, `e = v[k] - i`;
      - the sign `sg[k]` of `e` (1, -1, or 0 when `e == 0`);
      - the step error `err[k] = |e|`, or -1 when the step is blocked: `e < 0` with `i == lo` reached by clamping
        (`lo >= min(hi, round)`), or `e > 0` with `i == hi`;
      - the index `i - lo`, its value from `LSF_STAGE2_VALUES` and its rate from `LSF_STAGE2_RATES`; the rate is added.
   4. The `K` largest step errors by the top-k tournament give the order of the dimensions to try.
   5. The reconstruction `x = base + R v'` with `R` the reconstruction matrix (`LSF_MATRIX[c]`, or
      `rec[32..288)`) and `v'` the index values; it is kept as the trial's start.
   6. Up to `K - s` trials. Each trial stabilizes `x` (the decoder's stabilization with the type's minimum distances,
      `../decoder/lpc.md`), measures `E = sum_k (W[k] * d) * d` with `d = f[k] - x[k]`, and its cost
      `log2f(E) * 8 * lambda + rate` (as `((log2f(E) * 8) * lambda) + rate`). A cost strictly below the best so far
      (initially `FLT_MAX`) records the indices, the rate and the stabilized frequencies. After the last trial, or when
      the next dimension's step error is below 0.25, the candidate is done. Otherwise the previous trial's move is
      undone (its index moved back by its sign), the next dimension `dim` in the error order moves by its sign, and
      `x = (value[new] - value[old]) * R[dim] + start` (row `dim` of the reconstruction matrix, element by element), the
      rate `(rate0 + rate[new]) - rate[old]`; each trial moves exactly one dimension from the rounded start.
3. The best cost is the last output written.

The decoder reconstructs the same frequencies from the indices; the subframe encoder interpolates from them
(`excitation.md`).

## Precision

f32 throughout, in the order given; `roundf`, `sinf`, `cosf`, `log2f` are musl's (`../math.md`); the square roots are
correctly rounded. `A2NLSF` is SILK's fixed point.

Implementation: `internal.encoder.LsfQuantizer`, `A2Nlsf`.
