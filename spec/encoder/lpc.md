# LPC analysis

The encoder computes three kinds of linear prediction:

- a frame filter of order 16 from a long window, through the power spectrum of a 512-point FFT and fixed cosine
  tables; it is quantized as the frame's LSFs (`lsf.md`), and its power spectrum feeds the pitch search and the
  voicing decision (`pitch.md`);
- per subframe, an autocorrelation from a smoothed 576-point power spectrum, turned into the subframe's analysis filter
  (`frame.md`) and its perceptual weighting filter (`excitation.md`) by an emphasized LPC;
- an order-4 analysis of the high band (`highband.md`), with the frame analysis's first part.

A filter of order `p` is `p + 1` floats `(1, a[1], ..., a[p])` of `A(z) = 1 + sum a[k] z^-k`. All arithmetic is f32
unless stated; sums start from 0 and add each term after it (`acc = term + acc`).

## Analysis window

`window(x, L, frameMs, more, shortRise)` windows `L` samples `x[0..L)` into `y`:

1. The rising part: `y[i] = w[i] * x[i]` for `i < R`, with `(R, w)`:

   | | 10 ms frames | 20 ms frames |
   |---|---|---|
   | short rise | 120, `WINDOW_SHORT_10` | 264, `WINDOW_SHORT_20` |
   | long rise | 192, `WINDOW_LONG_10` | 352, `WINDOW_LONG_20` |

   Any frame duration other than 10 ms is treated as 20 ms.
2. The middle `x[R .. L - 64)` is copied.
3. The tail from `L - 64`: with `more`, 64 samples times `WINDOW_TAIL`; without, 32 samples times `WINDOW_TAIL_LAST`,
   and then the last 32 outputs are cleared. (`more` means the block's last 32 samples are lookahead that the window
   keeps; the last frame or subframe of a packet has no lookahead.)

## Frame analysis

`analyze(x, L, nf, order p, wantFilter)` on a windowed block of at most 512 samples:

1. The block, zero padded to 512, through PFFFT's forward real transform in ordered output (`../math.md`).
2. Power spectrum (f32): `P[0] = X0^2`, `P[256] = X1^2`, `P[k] = re^2 + im^2` (as `re * re + im * im`) for
   `k = 1..255`, `re`, `im` the ordered pairs from index 2.
3. In f64, with `d = P` promoted: for `i < 128`
   - `A[i] = d[i] - d[256 - i]`
   - `s = d[i] + d[256 - i]`
   - `E[i] = (d[i + 128] + s) + d[128 - i]`
   - `O[i] = (s - d[i + 128]) - d[128 - i]`
   - `T = T + (d[i] + d[i + 128])`

   then `A[0] = A[0] * 0.5`.
4. Autocorrelation, f64: `r[0] = (((T + T) - d[0]) + d[256]) * 2^-9`; when `p > 1`, for `j < p/2`:
   `r[2j + 1] = sum_{i<128} C1[j][i] A[i]`; when `p > 3`, for `j < p/4`: `r[4j + 2] = sum C2[j][i] O[i]`, then for
   `j < p/4`: `r[4j + 4] = sum C3[j][i] E[i]`. Each sum is over `i` ascending as `acc = c * v + acc` from 0. `C1`, `C2`,
   `C3` are the three groups of `COSINES`.
5. With a filter wanted: the Schur recursion (below) on `r` with `r[0]` replaced by `((double) nf + 1) * r[0]`, then the
   step-up of the `p` reflection coefficients.

Outputs: the autocorrelation `r[0..p]` (f64), the power spectrum (257 f32) and, when wanted, the filter.

The frame filter uses the 448-sample (304 in 10 ms packets) window with the short rise, `nf = 0x1.0c6f7ap-21`,
`p = 16`; the high band uses `nf = 0`, `p = 4`, no filter.

## Schur recursion

In f64, on two copies `X = Y = r[0..p]`, writing `p` reflection coefficients `k[i]` (f32, initially 0):

    for i = 0 .. p-1:
        n = X[i + 1];  e = Y[0]
        if n > e:   k[i] = -1; stop
        if -e > n:  k[i] = +1; stop
        if e == 0:  stop
        c = -n / e;  k[i] = (float) c
        for j = 0 .. p-i-1:
            a = Y[j];  b = X[i + 1 + j]
            X[i + 1 + j] = a * c + b
            Y[j]         = a + b * c

Coefficients not reached stay 0.

## Step-up

From reflection coefficients `k[0..p)` to a filter, in f32: `a[0] = 1`, `a[1..p] = 0`; for `m = 0..p-1`:
when `m > 0`, for `i < max(1, (m + 1) >> 1)`, read `u = a[m - i]` and `v = a[i + 1]`, then write
`a[i + 1] = u * k[m] + v` and `a[m - i] = u + v * k[m]` (for the middle pair, where both name the same coefficient,
the second write wins); then `a[m + 1] = k[m]`.

## Subframe autocorrelation

`subframeAutocorrelation(state, x, n, frameMs, last, count)` keeps a 576-sample signal state (initially zero) whose
last 32 samples are lookahead:

1. `state[0 .. 576 - n) = state[n - 32 .. 544)`, then the `n` new samples are appended: the old lookahead is replaced
   by the new block, whose own last 32 samples are the new lookahead.
2. A 576-sample buffer: zeros before `B = 320 - 16 frameMs`, then `window(state[B..], 16 frameMs + 256, frameMs,
   more = !last, shortRise = false)`.
3. PFFFT's forward real transform (576 points, ordered). The power spectrum in place: `X[0] = X0^2`, `X[1] = X1^2`,
   and for bins `k = 1..287`: `X[2k] = re^2 + im^2`, `X[2k + 1] = 0`.
4. Smoothing across bins with `c = SMOOTHING` (289 f32), `y = c[k] * (y - v) + v`: forward from `y = X[0]`
   over `k = 1..287` (writing each bin), then the Nyquist bin `X[1]` with `c[288]`, then backward over `k = 287..1`
   (writing each bin), then the DC bin `X[0] = c[0] * (y - X0^2) + X0^2`.
5. PFFFT's backward transform (ordered input); lag `i` is `out[i] * 0x1.c71c72p-10` (1/576), for `i < count`.

The frame encoder (`frame.md`) calls it with `L + 32` samples per low-bitrate subframe (33 lags), or 192 samples per
pair of wideband subframes (`P | 1` lags, `P` the analysis order).

## Emphasized LPC

`emphasizedLpc(r, c, count)`: the filter of order `count - 1` of an autocorrelation after the first-order emphasis
`1 + c z^-1`:

1. The lags `r[1..count]` pass the three-tap FIR with taps `(c, c^2 + 1, c)` (the second computed as `(c * c) + 1`)
   and memory `(r[0], r[1])`, the decoder's three-tap FIR (`../decoder/synthesis.md`): this gives
   `r'[m] = c r[m + 1] + (c^2 + 1) r[m] + c r[|m - 1|]` for `m = 0..count-1` in the kernel's order of operations.
   It reads `count + 1` lags.
2. The Schur recursion (f64, from the f32 values) on `r'[0..count-1]` with `r'[0] = r'[0] * 0x1.004189378p+0`
   (an f64 constant near 1.001), then the step-up to order `count - 1`.

Uses: the subframe analysis filter with `c = -0x1.a3d70ap-1` (-0.82) and `count = taps`; the weighting filter with
`c = WEIGHTING_GAMMA_VOICED[low]` or `WEIGHTING_GAMMA[low]` and `count = P` (`excitation.md`).

## Analysis filters

The residual and the excitation search filter with an FIR `y[n] = sum_k c[k] x[n - k]`, reading the input's history
before its start. Three kernels, each with its own order of operations:

- **ten taps** (used when the weighting order is 10): `acc = 0`, then `acc = c[k] * x[n - k] + acc` for `k = 0..9`;
- **seventeen taps** (the residual's filter at complexity 5 and up; `c[0] = 1`): `acc = x[n]`, then
  `acc = c[k] * x[n - k] + acc` for `k = 1..16`;
- **generic, `T` taps**, computed tap by tap over the whole block: first `y[n] = c[0] * x[n]`, or, when `c[0] == 1`,
  `y[n] = c[1] * x[n - 1] + x[n]` (the first two taps at once); then for each further tap `k`,
  `y[n] = c[k] * x[n - k] + y[n]`.

The residual filter uses the generic kernel with 5, 8, 10 or 12 taps at complexity 0-1, 2, 3, 4, and the seventeen-tap
kernel from complexity 5 (`settings.md`).

## libm

`sinf` and `cosf` (the LSF quantizer, the weighting window) are musl's (`../math.md`).

## Tables

| Table | Type and size | Content |
|---|---|---|
| `WINDOW_SHORT_10`, `WINDOW_SHORT_20` | 120, 264 f32 | short rising windows |
| `WINDOW_LONG_10`, `WINDOW_LONG_20` | 192, 352 f32 | long rising windows |
| `WINDOW_TAIL` | 64 f32 | falling tail with lookahead |
| `WINDOW_TAIL_LAST` | 32 f32 | falling tail without lookahead |
| `COSINES` | 3 x 8 x 128 f64 | the cosine rows `C1`, `C2`, `C3` |
| `SMOOTHING` | 289 f32 | the smoothing coefficient of each bin |

The two FFT setups (512 and 576 points) are PFFFT's, built for those sizes (`../math.md`).

Implementation: `internal.encoder.LpcAnalysis`, `AnalysisFilters`.
