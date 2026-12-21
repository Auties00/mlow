# The subframe encoder

The subframe encoder turns one frame's analysis into its excitation parameters. After the LSF quantization
(`lsf.md`) it interpolates the subframe filters (trying a second interpolation at higher complexities), computes the
residual, derives a pulse budget and a rate weight per subframe, searches the long-term predictor's taps and the
pulses by analysis by synthesis in a perceptually weighted domain, quantizes the gains jointly with the long-term
index, quantizes the log gains of unvoiced frames, and, in the 32 kHz layouts, decodes the low band locally for the
high band's analysis (`highband.md`).

One search answers two pulse budgets at once: the main frame's, and a smaller one for the redundant copy that the
next packet carries as in-band FEC (`frame.md`). Budget 1 is the main one, budget 0 the redundant one.

All arithmetic is f32 in the order given; `a * b + c` is a rounded product then a rounded sum. Sums run from index 0
up from 0 as `acc = a * b + acc`. `eps = 0x1.197998p-40`, `tiny = 0x1.cd2b2ap-54`.

## Inputs

From the frame encoder (`frame.md`): the quantized LSFs and the quantizer's perceptual weights `W` (`lsf.md`); the
frame's signal in the analysis buffer (16 samples of history are read before the frame); each subframe's
autocorrelation (`P + 1` lags); the lag value of each 40-sample block and the coded lags; the contour; the voicing
measure `x_v` and the voiced flag `voiced` of the frame and of the frame before (`prevVoiced`, across packets too); the
residual energies `e_s` of the subframes (`frame.md`, step 9); the chunk's activity `a` (`vad.md`); `anySpeech`; whether
DTX is on and the packet is DTX; the primary and FEC bitrates `R_p`, `R_f`; the complexity parameters: interpolation
retry, noise feedback off, pulse budget per 320 samples `Q` (30 to 130), analysis order `P` (10 to 32) (`settings.md`);
requests 4060 (`q`, the importance factor over 100), 4062 (flatness) and 4072; the bit-rate feedback factors
(`rate.md`); the packet duration `D`, `N`, `L`, `S`, `low`, the internal rate.

## Outputs

The main record (`parameters.md`): type, interpolation index, contour, lags, and per subframe the pulse counts and
positions, the gain index and the long-term index; for unvoiced frames the energy index, the energy shape and the Q14
log gains. The redundant record's pulses, gain indices and long-term indices when the redundant budget is nonzero.
The frame's excitation, and in the 32 kHz layouts the locally decoded low band.

## State

| State | Initial value |
|---|---|
| interpolation start (16 LSFs) | 0, which makes the first frame start from its own LSFs (`../decoder/lpc.md`) |
| search set-up: weighting order, its window, its FIR kernel, subframe length, low-bitrate flag, noise-feedback switch | as for order 32, 160-sample subframes, low bitrate |
| prediction markers: long-term index and gain index of each budget, and a subframe counter | -1, -1, -1, -1; 0 |
| excitation history of the long-term predictor | 328 samples of 0, plus room for one subframe |
| noise-feedback output: 16 samples of memory, then the last subframe (the first coded channel's after a copy, `frame.md`) | 0 |
| transient energy history: the last five 16-sample energies | 0 |
| budget state: last voiced flag, smoothed residual energy, the pulse cost and the bitrate it was made for, per budget | 0 |
| local decoder (32 kHz): the decoder's noise-excitation state, the emphasis FIR and IIR memories, 16 samples of synthesis memory | the decoder's initial values, 0 |

## Set-up per frame

- **Weighting window**: when the order `P` changed, `win[i] = sinf(((float)(i + P + 1) * 0x1.921fb6p+1) *
  0x1.f81f82p-7)` for `i < P` (musl `sinf`; `sin((i + P + 1) pi / 65)`), and the search's FIR kernel is the ten-tap
  kernel for `P = 10`, else the generic one (`lpc.md`).
- **Markers**: when the number of subframes per packet `(16 D) / L` changed, the counter is 0 and the four markers -1.
- The noise-feedback switch is the complexity's (off at complexity 0 and 1).

## Filters and residual

1. The subframe filters are interpolated from the start with the weights of interpolation index 0
   (`INTERPOLATION_1`, `_2`, `_4` by subframe count), converted and stabilized as the decoder does
   (`../decoder/lpc.md`); the start becomes the last subframe's set.
2. The residual of each subframe: `r[n] = x[n]`, then `r[n] = a[k] * x[n - k] + r[n]` for `k = 1..16`.
3. **Interpolation retry** (complexity 4 and up, `S >= 2`, the packet has speech): with `rms_s = sqrtf(sum r^2 +
   0x1.4484cp-100)` per subframe, the interpolation is redone from the old start with index 1
   (`INTERPOLATION_ALT_2` or `INTERPOLATION_ALT_4`: entry 1 of `INTERPOLATION_2` and `INTERPOLATION_4`), with its
   residual `r'` and `rms'`. When `sum rms' < sum rms * 0x1.fef9dcp-1` (each sum
   from its first element), the alternative replaces the filters, the LSFs, the residual and the start, and the
   interpolation index is 1; otherwise it is 0.
4. **Weighting filters**: each subframe's weighting filter `Wt_s` is the emphasized LPC (`lpc.md`) of its
   autocorrelation with `c = WEIGHTING_GAMMA_VOICED[low]` for voiced frames, else `WEIGHTING_GAMMA[low]`, and
   `count = P`: a filter of `P` taps (order `P - 1`).

## Transient measure and threshold

The threshold `thr`: 0.5 in the low-bitrate layout; otherwise from `rate = R_p`, or, with request 4062 and `a < 1`,
`rate = trunc32(sqrtf(a + eps) * (float) R_p)`:

    y   = (float) rate * -0x1.0624dep-14 + 1.125
    thr = y > 0 ? (y < 0.5 ? y : 0.5) : 0          (NaN gives 0)

The measure `m_s` of each subframe: `thr + 0x1.99999ap-4` in a voiced frame. In an unvoiced frame:

1. The energies of the residual's 16-sample blocks, each `+ 0x1.b7cdfep-29`: `L / 16` blocks (5 or 10).
2. When the sum of the first five blocks' energies exceeds the sum of the five kept from before, the kept five are
   prepended. The last five blocks' energies are kept for the next subframe.
3. `peak = (sum e^2 * count) / (sum e)^2 - 1` over the blocks in use (-1 when `(sum e)^2` is not positive).
4. `flat = (16 sum W^2) / (sum W)^2 - 1` over the LSF quantizer's weights (computed as `((e2 * 16) / sq) + -1`; -1
   when `sq <= 0`).
5. `m_s = flat * 0x1.99999ap-5 + peak`.

## Pulse budgets and rate weights

Per subframe `s`, with `e_s` and the next subframe's `e_n` (`e_s` itself for the last):

- the smoothed energy `Es = (e_s - Es) * 0x1.333334p-1 + Es` (once per subframe);
- the row `R = 0, 1, 2, 3` for 10, 20, 60 and other packet durations; `nl = 1 - low`;
- the offset `o = 0` at 16 kHz, else `([D == 10] 450) + (low ? 450 : 750)`;
- `maxIndex = 3 low + (anySpeech ? (voiced ? 2 : 1) : 0)`;
- `knee = BUDGET_KNEE[R][nl]` (u16), `slope = (float) knee / -1000 + 9`;
- `wU = sigma(m_s - 2) * 0x1.333334p-2 + 0x1.ccccccp-1` (the logistic saturating at +-80);
- `root = sqrtf(a + eps)`, `spread = root * 0.5 + 0.5`;
- `wV = 0x1.333334p-2 / ((x_v * 25) * x_v + 1) + 0x1.ccccccp-1`;
- `eT = e_n * 0x1.47ae14p-7 + e_s` and `eN = e_n * 0x1.47ae14p-6`.

The budgets are computed for the redundant copy first (when `R_f != 0` and `R_f != R_p`), then for the main one, each
with its bitrate `b` (`R_f`, then `R_p`):

1. `c = min(b, 30000)`, `x = (c - o) / 1000`; in the wideband layout `x` is scaled by `COMPLEXITY_SCALE[cx - 1]` at
   complexity 1 to 3 and by `0x1.0295fap+0` at complexity 4.
2. The curve value `y = 1`. When `c - o >= knee`:
   - with request 4072, for the redundant copy in the wideband layout: when `x >= 9`, `y = curve(x)` with
     `BUDGET_CURVE_REDUNDANT[R]` (the same eight coefficients as `BUDGET_CURVE[R][1]`); otherwise, unless
     `knee > 8999`, `y = y9 - ((9 - x) / slope) * (y9 + -1)` (a straight line from 1 at the knee to `y9 = curve(9)`);
   - otherwise `y = curve(x)`;
   - in both cases `y` is kept only when it is above 1.

   `curve(x) = c5 * powf(e, (x - c6) * c7) + ((c4 * powf(x, 4)) + ((c3 * powf(x, 3)) + (((x * c2) * x) + (c0 + c1 *
   x))))` with the eight coefficients `BUDGET_CURVE[R][nl]` and `e = 0x1.5bf0a8p+1`; `curve(9)` uses the constants
   6561 and 729 for the powers and `((c2 * 9) * 9)`.
3. When `c` differs from the bitrate the budget's pulse cost was made for: `u = (320 / N) * (y * 2^-4)`,
   `cost = (u * 26) * (((logf(u) * 0x1.99999ap-2) * logf(u)) + 1)`, and the bitrate is remembered.
4. The budget: 0 when DTX is on and the packet is DTX; otherwise
   `min(trunc32(roundf(spread * (float)(short)(trunc32(roundf((y * 1.5) / S)) + 1))), limit)` as a 16-bit value, with
   `limit = ((MAX_PULSES[maxIndex] * N) / 320) / S`.
5. The rate weight: `e = eT / ((eN + Es) + eps)`; voiced: `e = sqrtf(e + eps)` when `c <= 9000`; unvoiced:
   `e = (wU * e) * 0x1.99999ap-1`. Then `p = wV * (voiced == lastVoiced ? e : e * 0x1.19999ap+0)`, where `lastVoiced`
   is the voiced flag at the previous budget computation (so the factor 1.1 applies only to the first budget computed
   after a change of type), and `lastVoiced = voiced`.
6. The importance blend `f`: `q <= 1`: `q * root + (1 - q)`; `q <= 2`: `(q - 1) * a + (1 - (q - 1))`; else
   `((q - 2) * a) * a + (1 - (q - 2))` (each `q - k` computed as `q + -k` first).
7. `lambda = (p * f) * (fac * cost)`, `fac` the budget's bit-rate feedback factor (`rate.md`).

Then:

- When `m_s < thr` and neither this frame nor the previous one is voiced, both budgets are 0.
- The beam width: `Pmax = (L * Q) / 320`; in a voiced low-bitrate frame
  `Pmax = trunc32(roundf(min(lv / L, 1) * Pmax))`, `lv` the lag value of the subframe's last block.
- The stage schedule from the main budget `n`: when `n > 1`, `step = min((Pmax - n) / (n - 1), 3)` (integer
  division), stages `0..n-2` keep `1 + step` candidates and stage `n - 1` keeps 1; then, from stage `n - 2` down to 0,
  while `Pmax > (n - 1) step + n + added`, a stage keeping at most 3 gets one more (each stage visited once). When
  `n <= 1` the schedule is `[1]`.

## Weighted impulse response and backward target

Per subframe, with `A` the subframe filter, `Wt` its weighting filter (`P` taps) and the order `P`:

1. `h`: the `P` taps of `Wt` through the synthesis filter `1 / A` (the decoder's order-16 synthesis with zero memory),
   times `win[i]`.
2. Its autocorrelation `rh[i] = sum_k h[k] h[i + k]` for `i < P`, computed as the search's FIR kernel with
   coefficients `h` over the reversed `h` (with zeros before), the result reversed; `rh[i] = 0` from `P` to `L`. The
   symmetric kernel `Sym` has `rh[|j|]` at `j = -(P-1)..P-1` (and 0 beyond).
3. The backward target `d = Sym * r` (correlation): `d[n] = sum_j Sym[j] r[n + j]` over the taps that fall inside
   the subframe, from the first such tap up (three runs: a growing head over the first `P - 1` outputs, full sums, a
   shrinking tail).

## Noise feedback

With noise feedback on (complexity 2 and up):

1. The zero-input response of the synthesis filter from the last subframe's noise-feedback output (its last
   `max(P - 1, 16)` samples as memory): `P` samples of zero input through `1 / A`.
2. That response (with its memory) through the weighting FIR `Wt`: `w` (`P` samples).
3. `qb`: the reversed `w` through the FIR `h` (zeros before), reversed back: `P` samples.
4. The target energy: in a voiced subframe (the subframe's second block has a positive lag value),
   `E0 = ((2 (qb . r) + (d . r)) + (w . w))` (as `((b + b) + a) + c`, `a = d . r` over `L` before the update, `b` and
   `c` over `P` samples); otherwise `E0 = 0`.
5. `d[i] = qb[i] + d[i]` for `i < P`.

Without noise feedback: `w = 0`, and `E0 = d . r` in a voiced subframe, else 0.

## Long-term predictor

In a voiced subframe (second block's lag value positive):

1. The adaptive codebook from the excitation history, as the decoder builds it (`../decoder/excitation.md`): per
   40-sample block, the history one pitch period back, whole or half-sample, extending the history in place, into a
   vector `A`, and the sum of the two neighbours into `B`.
2. `HA = Sym * A`, `HB = Sym * B` (the correlation above); `rAA = A . HA`, `rBA = B . HA`, `cA = A . d`,
   `rAB = A . HB`, `rBB = B . HB`, `cB = B . d`.
3. **Tap pre-search**: for each of the 16 tap pairs `(t0, t1) = LTP_TAPS[i] * 2^-14` (`LTP_TAPS_LOW` in the
   low-bitrate layout), with `c = cA * t0 + cB * t1`:
   `J_i = LTP_RATE[row][i] * ((E0 + ((t0 * (rAA * t0 + rBA * t1)) + (t1 * (rAB * t0 + rBB * t1)))) - (c + c))`,
   `row` the main budget's previous long-term index plus 1 (`LTP_RATE_LOW` in the low-bitrate layout). The first
   strict minimum (from `0x1.93e594p+99`) wins.
4. The pulse target `dL = (-t0) * HA + d`, then `dL = (-t1) * HB + dL`, with the winner's taps.
5. The prediction `pr = t0 * A`, then `pr = t1 * B + pr`; the time-domain target is
   `tg[n] = pr[n] * -0x1.ccccccp-1 + r[n]` (the residual less 0.9 of the prediction).

In an unvoiced subframe `tg = r` and the pulse target is `d`.

## Per-pulse costs

The target `tg`, with `P - 1` zeros before and `P` after, through the FIR `h` over `L + P` samples, plus `w` on its
first `P` samples, gives `f`; `E = sum f^2`. The per-pulse costs are `k0 = E / (lambda_0 + 0x1.0624dep-10)` and
`k1 = E / (lambda_1 + 0x1.0624dep-10)`.

## Pulse search

The search adds signed unit pulses at positions of the subframe. The sign of a pulse at `i` is the sign of the target
`t[i]` (`dL` or `d`; positive when `t[i] > 0`), and its magnitude `|t[i]|`. A set's correlation is the sum of its
pulses' magnitudes, `c = sum |t[p]|`, and its energy
`e = sum_p sum_q s_p s_q Sym[p - q]` (with `Sym[0] + tiny` for a single pulse), built incrementally; its criterion is
`c^2 / e`. A pulse is added only when the criterion exceeds the running sum of the budget's per-pulse costs.

**Greedy search**, when the main budget is at least 2, the stage before its last keeps one candidate, and the layout is
wideband:

1. `corr[i] = |t[i]|`, `en[i] = Sym[0] + tiny`; the first pulse is the argmax of `corr` (`tournament.md`); its
   criterion `c * (c / e)`. It is accepted for the main budget when `k1 + 0 < criterion`, and then for the redundant one
   too when that budget is positive (the redundant running sum stays 0).
2. For each further pulse `j = 1 .. n - 1`: every `corr[i]` gains the last pulse's magnitude; every `en[i]` gains
   `2 s_last * X + Sym[0]` (`X = sum over the earlier pulses p of Sym[p - last] s_p`) and, for `|i - last| < P`,
   `(2 s_last * s_i) * Sym[i - last]`; the criterion `corr[i]^2 / en[i]` of every position; the argmax is the next
   pulse. The main running sum gains `k1`; when it is below the criterion the main count becomes `j + 1` and the running
   sum the criterion. For `j <= budget_0` the redundant running sum gains `k0` and the same test sets the redundant
   count.
3. A budget whose running sum is not positive gets no pulse.

**Beam search** otherwise. Candidates are pulse sets; each stage extends the kept candidates by one pulse and keeps
the best, by the schedule. In the low-bitrate layout, with the subframe's lag `T` (the integer part of its last block's
lag value, when `0 < T < L`), every pulse also stands for its periodic continuation at `T, 2T, ...` with gains
`0.95^k`: the target becomes `t[i] + 0.95 t[i + T] + 0.95^2 t[i + 2T] + ...`, and the energies include the
continuations' cross terms.

1. The root (no pulse): `corr = |t|`; energies `Sym[0] + tiny` (or, with continuations, the energy of each position's
   pulse train). The first stage's candidates are the top `schedule[0]` positions (`tournament.md`) ranked by `corr`
   itself without continuations, by `corr^2 / en` with them; each candidate's criterion is `corr^2 / en`.
2. After each stage the best candidate's criterion is compared with each budget's running sum plus its per-pulse cost,
   as in the greedy search; a better set is kept as that budget's result.
3. Each stage `2 .. n - 1` extends every candidate by every position: the running correlations and energies of adding
   a pulse at each position, then the top `schedule[stage - 1]` children of each candidate; a child whose set of
   positions was already produced in this stage (detected by the sum of per-position hashes) is dropped. The stage
   keeps the top `schedule[stage - 1]` children over all candidates.
4. The last stage extends each candidate by its single best pulse; the best child replaces the main result when its
   criterion exceeds the main running sum plus `k1`.
5. Each budget's result gives its pulses, its gain `c / e` and its energy `e`.

The position hashes only tell sets apart: any values whose sums do not collide give the same result. The reference
encoder draws them from the C library's random generator, two draws per position (`(rand() << 31) + rand()`).

The exact order of every update is that of `PulseSearch` in the reference implementation.

## Gains and long-term index

For each budget with pulses, the pulse vector `z` (counts per position; in a voiced low-bitrate subframe with
`L > T`, `z[i] = z[i - T] * 0x1.e66666p-1 + z[i]` for `i` from `T` up) and the search's gain `g` and energy `e`:

- **Voiced**: `lev = max(log10f(g > 0 ? g + tiny : tiny) * 20, -100)`; `eA = HA . z`, `eB = HB . z`, `eD = d . z`;
  `g0 = clamp(trunc32(floorf(lev < 0 ? (lev + 100) / 3 : 0x1.0aaaaap+5)), 0, 32)`. The candidates `g0` and `g0 + 1`
  have the gain `PULSE_GAIN_VOICED[k]` and the rate `GAIN_RATE_ABSOLUTE[k]` (no previous gain index for this budget)
  or `GAIN_RATE_RELATIVE[prev + 34 - k]`. Jointly over the 16 tap pairs `i` and the 2 gains `G`:

      c  = cA * t0 + cB * t1;   pe = eA * t0 + eB * t1
      qa = rAA * t0 + rBA * t1; qb = rAB * t0 + rBB * t1;   cc = eD * G + c
      J  = LTP_RATE[row][i] * (rateG * ((E0 + ((G * (e * G + pe)) + ((t0 * (eA * G + qa)) + (t1 * (eB * G + qb)))))
                                         - (cc + cc)))

  with `row` the budget's previous long-term index plus 1. The first strict minimum wins (`best > J` replaces). The
  gain index is the winner clamped to `[0, 33]` and the long-term index the winner's `i`. The pulse gain is
  `PULSE_GAIN_VOICED[index]`.
- **Unvoiced**: `lev = max(log10f(g + tiny) * 20, -90)` (NaN gives -90), index
  `trunc32(roundf(lev < 0 ? lev + 90 : 90))`, gain `PULSE_GAIN[index]`.

`z` is scaled by its gain. The main budget's scaled pulses are the subframe's pulse excitation; in a voiced subframe
the prediction with the main budget's long-term index is added: `exc = pulses + (t0 A + t1 B)`.

## Updates per subframe

1. The excitation history shifts left by `L` and the excitation is appended (328 samples kept).
2. With noise feedback on: `r - exc` through `1 / A` with the 16 samples of memory gives the new noise-feedback output;
   its last 16 samples are the memory for the next subframe.
3. The markers: the subframe counter increments; when it reaches the subframes per packet, it returns to 0 and all four
   markers become -1 (the prediction does not cross packets); otherwise each budget's long-term and gain markers take
   the subframe's indices in a voiced subframe (-1 for a budget without pulses' gain), and -1 otherwise.
4. The records: the main record, and the redundant one when the redundant budget is positive, receive the subframe's
   pulse count, positions and signs (accumulated per sample), gain index and long-term index (-1 when unvoiced).
5. In an unvoiced frame the subframe's energy `sum r^2 / L` is kept for the log gains.

## Log gains of unvoiced frames

1. Per subframe `v_s = min(log10f(E_s + 0x1.b29ecp-29) * 10, 0)`, and their sum.
2. `step = ENERGY_SCALE[ENERGY_SHAPE_TABLE[S - 1]]` (s16, Q14);
   `level = trunc32(roundf(((sum / S) + 85) / ((float) step * 2^-14)))`, the energy index.
3. `base = step * level - 85 * 2^14`; `v_s = (float) base * -2^-14 + v_s`.
4. One subframe: the log gain is `base`. Otherwise the shape: over the 98 four-value shapes `ENERGY_SHAPES_4` or the 22
   two-value shapes `ENERGY_SHAPES`, the first strict minimum of `sum_s (v_s + shape[s] * -2^-10)^2`; the energy shape
   index is the winner, and the log gains are `(shape[s] << 4) + base` (Q14).

## Local decoder (32 kHz layouts)

The high band's level analysis needs the decoded low band (`highband.md`), which the encoder reproduces from the
frame's excitation without the decoder's post-processing:

1. The voicing weight from the frame's total pulse count `n`: `sigma(log2f((float)(N n) / 320 + 1) * 0x1.666666p+0 +
   -6.5)` (saturating at +-80), as the decoder computes it.
2. Per subframe: the pulse gain from the Q14 log gain as the decoder computes it; the decoder's noise excitation
   (`../decoder/excitation.md`) on the subframe's excitation with its own state; in an unvoiced subframe with pulses
   and `PULSE_EMPHASIS[low]`'s first coefficient below 1, the pulse emphasis FIR then IIR, else their memories
   cleared; the noise added; the order-16 synthesis with the subframe filter.
3. The result follows 16 samples of the previous synthesis; its last 16 samples are kept.

## Tables

| Table | Type and size | Content |
|---|---|---|
| `WEIGHTING_GAMMA_VOICED`, `WEIGHTING_GAMMA` | 2 f32 each, by layout | weighting filter emphasis |
| `BUDGET_CURVE` | 4 x 2 x 8 f32, `[R][nl]` | pulse budget curve coefficients `c0..c7` |
| `BUDGET_CURVE_REDUNDANT` | 4 x 8 f32, `[R]`, 64 bytes apart | the redundant curve: the wideband rows of `BUDGET_CURVE` |
| `BUDGET_KNEE` | 4 x 2 u16, `[R][nl]` | the bitrate below which the budget curve is 1 |
| `COMPLEXITY_SCALE` | 3 f32 | budget curve scale at complexity 1 to 3 |
| `MAX_PULSES` | u8, 6 entries | most pulses per 320 samples by layout and type (the decoder's) |
| `LTP_TAPS`, `LTP_TAPS_LOW` | 16 pairs of s16, Q14 | long-term taps (the decoder's) |
| `LTP_RATE`, `LTP_RATE_LOW` | 17 x 16 f32 | tap rates by previous index (row 0: none) |
| `PULSE_GAIN_VOICED` | 34 f32 | voiced pulse gains (the decoder's) |
| `PULSE_GAIN` | 91 f32 | unvoiced pulse gains (the decoder's) |
| `GAIN_RATE_ABSOLUTE` | 34 f32 | voiced gain rates without a previous index |
| `GAIN_RATE_RELATIVE` | f32, by `prev - k + 34` | voiced gain rates relative to the previous index |
| `ENERGY_SHAPE_TABLE` | 4 i32 | the energy step's index by subframe count |
| `ENERGY_SCALE` | 3 s16, Q14 | energy steps |
| `ENERGY_SHAPES_4`, `ENERGY_SHAPES` | 98 x 4, 22 x 2 s16 | energy shapes in `2^-10` units (the decoder's) |
| `INTERPOLATION_1`, `_2`, `_4` | f32 | interpolation weights (the decoder's) |
| `INTERPOLATION_ALT_2`, `INTERPOLATION_ALT_4` | 2, 4 f32 | entry 1 of `INTERPOLATION_2`, `INTERPOLATION_4` |
| `HALF_SAMPLE` | 16 f32 | half-sample interpolator (the decoder's) |
| `PULSE_EMPHASIS` | 2 x 4 f32 | unvoiced pulse emphasis (the decoder's) |

Implementation: `internal.encoder.SubframeEncoder`, `PulseSearch`, `Correlation`, `SearchSetup`, `SubframeState`.
