# Tables

MLow's constant data: the codebooks, the cumulative frequency tables of its symbols, the filters and the windows.
This document names every table the specification uses, gives its element type, size and layout, and says where its
data lives. The values themselves are data, not restated here: they ship with the codec.

## Where the data lives

The reference codec keeps its constants in two places, and the Java codec ships both as resources in
`codec/src/main/resources/com/github/auties00/mlow/internal/tables/`:

- **Heap tables** `t00` to `t39`: 40 blocks that the reference codec computes once at start-up (from seeds in its
  static data, partly by running its own range decoder over them) and keeps for its lifetime. Each is stored as
  `tNN.bin`. `tables.tsv` lists each block's size and SHA-256, and its *relocations*: the words that hold a pointer
  into another block (`offset:tMM+delta`) or into the static data (`offset:static@address`). The files hold zero in
  those words; a reader resolves them to the target's location.
- **Static tables**: ranges of the reference codec's read-only data, concatenated in `rodata.bin`. `rodata.tsv` lists
  each range with its offset in the file, its size, its SHA-256 and its *address*, the location the range has in the
  reference build. A static table is named by that address: the table at address `A` is in the range whose address
  `R` satisfies `R <= A < R + size`, at file offset `offset + A - R`.

Every multi-byte value is little-endian. Element types: `u8`, `s8`, `u16`, `s16`, `i32` (two's complement), `f32`,
`f64` (IEEE 754), and `ptr`, a 32-bit word that locates another table (a relocation). A heap table is referenced
below as `tNN + offset`, a static table by its address.

A table name followed by `+ n` is the location `n` bytes further on. `NAME[i]` is element `i` in the table's element
type.

## Symbol tables (cumulative frequencies)

Each cumulative table is `u16`; a table of `n` entries codes `n - 1` symbols (`bitstream.md`).

| Name | Location | Size | Content |
|---|---|---|---|
| `CDF_TYPE` | `1157344` | 3 rows of 3 `u16`, 6 bytes apart | the signal type: row 0 for the payload's first frame, 1 after an unvoiced frame, 2 after a voiced one |
| `CDF_LSF_FIRST` | `1168800` | 17 `u16` | first LSF index, unvoiced frame not continuing the previous one |
| `CDF_LSF_FIRST_VOICED` | `1168752` | 17 `u16` | first LSF index, voiced frame not continuing |
| `CDF_LSF_FIRST_CONTINUED` | `1168896` | 18 `u16` | first LSF index, unvoiced frame continuing the previous one (index 16: predicted) |
| `CDF_LSF_FIRST_VOICED_CONTINUED` | `1168848` | 18 `u16` | first LSF index, voiced frame continuing |
| `CDF_INTERPOLATION` | `1156880` | 3 `u16` | LSF interpolation index |
| second-stage LSF tables | in `LSF` (below) | | |
| pulse tables | in `PULSES` (below) | | |
| long-term and gain tables | in `VOICED` (below) | | |
| energy and shape tables | in `UNVOICED` (below) | | |
| pitch tables | in `PITCH` (below) | | |
| high-band tables | in `HIGHBAND_FIRST`, `HIGHBAND_SECOND` (below) | | |

## Structured heap tables

### `LSF` (`t00`, 93460 bytes)

The LSF codebooks of both signal types and both layouts. With `t` the signal type (0 unvoiced, 1 voiced), the
codebook of type `t`, `LSF_CODEBOOK[t]`, starts at `LSF + 38020 t`:

| Offset in the codebook | Type and size | Content |
|---|---|---|
| `64 c` | 16 `f32`, `c < 16` | `LSF_MEANS[type][c]`, first-stage vector `m_c` (the LSFs are reconstructed around `2 m_c`) |
| `1024` | 16 x 16 `f32` | `LSF_PREDICTION_TRANSFORM`, the matrix that turns the prediction into the predicted candidate's score weights (encoder) |
| `2048` | 17 `f32` | `LSF_FIRST_RATE_PREDICTED`, first-stage rates (bits) when a prediction is available, index 16 included (encoder) |
| `2116 + 1024 low` | 16 x 16 `f32` | `LSF_PREDICTIVE_MATRIX[type][low]`, the predicted candidate's reconstruction matrix, by layout |
| `4164 + 64 c` | 16 `f32` | `LSF_SCORE_WEIGHTS[c]`, score weights of first-stage vector `c` (encoder) |
| `5188 + 1024 c` | 16 x 16 `f32` | `LSF_MATRIX[type][c]`, the reconstruction matrix of first-stage vector `c` |
| `21572` | 16 `f32` | `LSF_FIRST_RATE`, first-stage rates without a prediction (encoder) |
| `21636 + 1024 c` | 16 x 16 `f32` | `LSF_ANALYSIS[c]`, the analysis matrix of first-stage vector `c` (encoder) |

The second-stage indices, `LSF_STAGE2[type][low][c]`: for type `t`, layout `low`, first index `c` (0 to 16) and
dimension `k` (0 to 15), the entry `E = LSF + 76040 + 8704 t + 4352 low + 256 c + 4 k` holds:

| Word | Type | Content |
|---|---|---|
| `E + 0` | `i32` | `n`, the number of values of the index |
| `E + 64` | `ptr` | `LSF_STAGE2_VALUES`: `n` `f32` values, the quantized residual of dimension `k` |
| `E + 128` | `ptr` | `LSF_STAGE2_RATES`: `n` `f32` rates (bits), encoder |
| `E + 192` | `ptr` | `n + 1` `u16`, the cumulative table of the index |

### `PULSES` (`t15`, 4592 bytes)

| Location | Type | Content |
|---|---|---|
| `PULSES + 3280 + 8 n` | `ptr` | `PULSE_SPLIT[n]`: the cumulative table of the first part of a count `n` split in two (`n >= 1`); bounded splits and the four-subframe half split read windows of it |
| `PULSES + 4568 + 8 x` | `ptr` | `PULSE_COUNT_LOW[x]`: the low-bitrate layout's pulse-total table for context `x = active + type` (0 to 2) |
| `PULSES + 4572 + 8 x` | `i32` | its number of entries |
| `PULSES + 164 g - 160 + 4 r` | `ptr` | `PULSE_POSITIONS[g]`, `g = (free + 7) / 8` from 1 to 20: the position-step table with `r` pulses still to place after this one (40 pointers) |
| `PULSES + 164 g` | `i32` | `PULSE_POSITION_SIZE[g]`, the base of group `g`: a symbol reads the window of `free + 1` entries from entry `base_g - free` |

### `VOICED` (`t28`, 4636 bytes)

| Location | Type and size | Content |
|---|---|---|
| `VOICED + 0` (`EXCITATION`) | 3 x 16 `f32` | the transform of the voiced noise's correlations into spectral weights |
| `VOICED + 192` (`LTP_CDF_LOW`) | 17 rows of 17 `u16` | long-term index tables, low-bitrate layout; row `p + 1` after a previous index `p` (-1 for none) |
| `VOICED + 770` (`LTP_CDF`) | 17 rows of 17 `u16` | long-term index tables, wideband layout, likewise |
| `VOICED + 1348` (`LTP_RATE_LOW`) | 17 rows of 16 `f32` | rates of the long-term tap pairs, low-bitrate layout, row `p + 1` (encoder) |
| `VOICED + 2436` (`LTP_RATE`) | 17 rows of 16 `f32` | the same, wideband layout (encoder) |
| `VOICED + 3524` (`GAIN_CDF`) | 35 `u16` | gain index table without a previous gain index |
| `VOICED + 3594` | 68 `u16` | relative gain index table: after a previous index `p` the symbol reads the window of 35 entries from entry `33 - p`, at `VOICED + 3660 - 2 p` (`GAIN_DELTA_CDF[p]`) |
| `VOICED + 3732` (`PULSE_GAIN_VOICED`) | 34 `f32` | pulse gain of a voiced subframe, by gain index |
| `VOICED + 3868` (`PULSE_GAIN`) | 91 `f32` | pulse gain of an unvoiced subframe, by shape index |
| `VOICED + 4232` (`GAIN_RATE_ABSOLUTE`) | 34 `f32` | rates of the absolute gain indices (encoder) |
| `VOICED + 4368` (`GAIN_RATE_RELATIVE`) | 67 `f32` | rates of the relative gain indices, entry `prev - g + 34` for index `g` after `prev` (encoder) |

### `UNVOICED` (`t29`, 5132 bytes)

| Location | Type and size | Content |
|---|---|---|
| `UNVOICED + 1416 s + 354 g` (`PULSE_SHAPE_CDF[s][g]`) | 177 `u16` | shape index table of subframe-count class `s` (0: one subframe, 1: two, 2: four) and pulse-count group `g = min(count / 10, 3)`; the symbol reads the window of 92 entries from entry `-level` (`level` in -85..0) |
| `UNVOICED + 4248` (`SHAPE_CDF_4`) | 99 `u16` | energy shape table, four subframes |
| `UNVOICED + 4446` (`SHAPE_CDF_2`) | 23 `u16` | energy shape table, two subframes |
| `UNVOICED + 4644` (`ENERGY_CDF_1`) | 87 `u16` | energy index table, one subframe |
| `UNVOICED + 4818` (`ENERGY_CDF_2`) | 72 `u16` | energy index table, two subframes |
| `UNVOICED + 4962` (`ENERGY_CDF_4`) | 85 `u16` | energy index table, four subframes |

With them, in the static data:

| Name | Location | Type and size | Content |
|---|---|---|---|
| `ENERGY_SCALE` | `1201152` | 3 `s16` | the Q14 step of the energy index, by class `s` (entry 0 unused) |
| `ENERGY_SHAPES_4` | `1201168` | 98 x 4 `s16` | per-subframe energy offsets of the four-subframe shapes, in units of `2^-10` (shifted left by 4 to Q14) |
| `ENERGY_SHAPES` | `1202064` | 22 x 2 `s16` | the same for two subframes |
| `ENERGY_SHAPE_TABLE` | `1204576` | 4 `i32` | the class `s` by subframe count minus one, for the encoder's energy step |

### `PITCH` (`t30`, 47180 bytes)

Two contour models: `P = PITCH_MODEL_10 = PITCH + 0` for 10 ms frames and `P = PITCH_MODEL_20 = PITCH + 22276` for
20 ms frames. Each holds:

| Location | Type and size | Content |
|---|---|---|
| `P + 40 m` | 8 `i32`, 2 `f32` | contour model `m` as the encoder scores it: a band per segment, then the weights `w32` and `w36` (`encoder/pitch.md`) |
| `P + 68 j + 7480` | 8 `i32` | the coarse lag of each segment run of contour `j` |
| `P + 68 j + 7512` | 8 `i32` | the number of 40-sample blocks of each segment run of contour `j` |
| `P + 68 j + 7544` | `i32` | the number of segment runs of contour `j` |
| `P + 22236` | `i32` | the number of contour models |
| `P + 22240` | `i32` | the number of contour codes: 44 (10 ms) or 217 (20 ms) |
| `P + 22244` | `ptr` | `CONTOUR_CODE`: one `u8` per contour (217), its code plus one, 0 for a contour without a code |
| `P + 22248` | `ptr` | the cumulative table of the contour codes |
| `P + 22252` | `ptr` | three tables of the relative lag, 640 bytes apart, by lag class; a symbol reads the window of 65 entries from entry `127 + shift` |
| `P + 22256` | `ptr` | the contours of each model: pairs of `u8` (first contour, count) |
| `P + 22268` | `ptr` | the window tables, one row of 10 `u16` per previous coarse lag (20 bytes apart) |

`CONTOUR_WINDOWS` (`1154608`, 9 pairs of `u8`) gives each window's first and last contour code.

### `HIGHBAND_FIRST` (`t11`, 108 bytes) and `HIGHBAND_SECOND` (`t04`, 104 bytes)

Pointer tables into the high band's codebooks (`t12` to `t14` and `t05` to `t10`). With `row = 4 low + 8 type + 16
long` (`long` = 1 for 20 ms frames, whose high band has four 80-sample blocks):

| Location | Type | Content |
|---|---|---|
| `HIGHBAND_FIRST + 4 + row` | `ptr` | `HIGHBAND_LEVELS`: the level gains, `blocks` `f32` per entry (`blocks` = 4 or 2) |
| `HIGHBAND_FIRST + 40 + row` | `ptr` | the cumulative table of the level index |
| `HIGHBAND_FIRST + 76 + row` | `ptr` | `HIGHBAND_LEVEL_RATES`: the level index rates (encoder) |
| `HIGHBAND_FIRST_ENTRIES` (`1200992`) `+ row` | `i32` | the number of level index values |
| `HIGHBAND_SECOND + 4 + 8 type + 4 low` | `ptr` | the cumulative table of the envelope index without context |
| `HIGHBAND_SECOND + 24 + 8 type + 4 low` | `ptr` | `HIGHBAND_ENVELOPE`: the envelope codebook as the encoder scores it: 5 `f32` per entry, weighting the measured autocorrelation lags |
| `HIGHBAND_SECOND + 44 + 8 type + 4 low` | `ptr` | the envelope codebook as the decoder reads it: 4 `f32` frequencies (order-4 LSFs) per entry |
| `HIGHBAND_SECOND + 64 + 4 type` | `ptr` | the context tables of the envelope index (low-bitrate layout, continuing frames) |
| `HIGHBAND_SECOND + 76 + 8 type + 4 low` | `ptr` | `HIGHBAND_ENVELOPE_WEIGHTS`: the envelope index weights (encoder) |
| `HIGHBAND_SECOND + 96 + 4 type` | `ptr` | `HIGHBAND_ENVELOPE_WEIGHTS_CONTEXT`: the context weights (encoder), by previous index |
| `HIGHBAND_SECOND_ENTRIES` (`1194888`) `+ 4 type + 2 low` | `s16` | the number of envelope index values |
| `HIGHBAND_CONTEXT_UNVOICED` (`1194048`), `HIGHBAND_CONTEXT_VOICED` (`1191648`) | `s8` | the context row of each previous envelope index |

## Filters, gains and constants

| Name | Location | Type and size | Content |
|---|---|---|---|
| `NLSF_COS` | `1152016` | 129 `s16` | SILK's cosine table, `2 cos(pi k / 128)` in Q12 |
| `NLSF_ORDERING16` | `1152288` | 16 `u8` | SILK's coefficient order of the order-16 NLSF conversion |
| `NLSF_ORDERING10` | `1152304` | 10 `u8` | SILK's order for order 10 |
| `NLSF_ORDERING4` | `1152314` | 4 `u8` | the order for other orders: 0, 3, 2, 1 (the high band's order 4) |
| `LSF_PREDICTION_WEIGHT` | `1168608` | 2 `f32` | the LSF prediction weight, by type |
| `LSF_PREDICTION_MEAN` | `1168688` | 16 `f32` | the LSF prediction mean, unvoiced |
| `LSF_PREDICTION_MEAN_VOICED` | `1168624` | 16 `f32` | the LSF prediction mean, voiced |
| `LSF_MIN_DISTANCE` | `1169024` | 17 `f32` | minimum LSF distances, unvoiced |
| `LSF_MIN_DISTANCE_VOICED` | `1168944` | 17 `f32` | minimum LSF distances, voiced |
| `LSF_INDEX_LOWER` | `1169104` | `s8`, at `544 type + 272 low + 16 c + k` | lowest value of second-stage index `k` after first index `c` (encoder) |
| `LSF_INDEX_UPPER` | `1170192` | `s8`, the same layout | highest value (encoder) |
| `LSF_RESIDUAL_SCALE` | `1171280` | `f32`, at `8 type + 4 low` | the scale of the second-stage residual (encoder) |
| `INTERPOLATION_1` | `1157160` | 2 x 1 `f32` | LSF interpolation weights of one subframe, by index |
| `INTERPOLATION_2` | `1157168` | 2 x 2 `f32` | of two subframes |
| `INTERPOLATION_4` | `1157184` | 2 x 4 `f32` | of four subframes |
| `INTERPOLATION_ALT_2`, `INTERPOLATION_ALT_4` | `1157176`, `1157200` | 2, 4 `f32` | the second rows of `INTERPOLATION_2` and `INTERPOLATION_4`, which the encoder tries as an alternative |
| `COMFORT_INTERPOLATION_1`, `_2`, `_4` | `1157216`, `1157220`, `1157232` | 1, 2, 4 `f32` | interpolation weights of comfort-noise frames |
| `MAX_PULSES` | `1157328` | 6 `u8`, at `3 low + context` | the most pulses per 320 samples; context `active + type` in the decoder, the speech and voicing class in the encoder |
| `LTP_TAPS_LOW` | `1156000` | 16 x 2 `s16` | long-term predictor taps per index, Q14, low-bitrate layout |
| `LTP_TAPS` | `1156336` | 16 x 2 `s16` | the same, wideband layout |
| `HALF_SAMPLE` | `1156800` | 16 `f32` | the adaptive codebook's half-sample interpolator; its halves mirror each other to within a few last bits |
| `NOISE_DECORRELATION` | `1156864` | 2 `f32` | first-order filter of the voiced noise's correlation |
| `SHAPE_FILTER` | `1157780` | 3 `f32` | the three-tap shaping filter of the noise excitation: `0.25, -0x1.fbe76cp-2, 0.25` |
| `PULSE_SUBFRAME` | `1157792` | 20 `s8` | the subframe of each pulse position, by position over 16 (wideband) or 32 (low bitrate) |
| `PULSE_EMPHASIS` | `1157264` | 2 x 4 `f32` | unvoiced pulse emphasis by layout: FIR `c0`, FIR `c1`, unused, IIR `c1` |
| `LOW_RATE_TILT` | `1157248` | 2 x 2 `f32` | the low-bitrate output tilt, by type |
| `HARMONIC_FILTERS` | `t27` (1700 bytes) | 25 x 17 `f32` | the harmonic postfilter's 17-tap filters, rows for `q = 7` to 31 (`decoder/postfilter.md`) |
| `POSTFILTER_FACTORS` | `1204720` | 4 x 2 `f32`, at `16 low + 8 type` | the LPC postfilter's (numerator, denominator) factors |
| `HIGHPASS` | `1434240` | 2 `f32` | the output high-pass's fixed first-order section |
| `HIGHPASS_FADES` | `t24` (1924 bytes) | a `ptr`, then 320 and 160 `f32` | the output high-pass's cross-fade windows: `HIGHPASS_FADES_320` at `+4` and `HIGHPASS_FADES_160` at `+1284`, for frames of 320 and 160 samples (the pointer locates PFFFT's 32-point setup, `t25` with twiddles `t26`) |
| `HIGHBAND_MEASURE` | `1157104` | 10 `f32` | the FIR that measures the low band for the high band's levels |
| `HIGHBAND_SHAPE` | `1157072` | 4 `f32` | the high band's shaping FIR |
| `HIGHBAND_OUTPUT` | `1157088` | 2 `f32` | the high band's first-order output FIR |
| `HIGHBAND_LEVEL_SCALE` | `1201120` | 8 `f32`, at `8 type + 16 long + 4 low` | the exponent scale of the high band's levels |
| `MERGE_ALLPASS_EVEN` | `1156888` | 3 `f32` | the allpass section of the bands' sum (the first value 1) |
| `MERGE_ALLPASS_ODD` | `1156900` | 3 `f32` | the allpass section of the bands' difference |
| `CUTOFF_LOWPASS` | `1245808` | 56 bytes | the 12 kHz cutoff low-pass: 3-tap FIRs at `+0` and `+12`, 2-pole IIRs at `+32` and `+44` (3 `f32` each, `1, a1, a2`) |
| `UPSAMPLE_ALLPASS` | `1156912` | 2 `f32` | the 32-to-48 kHz upsampler's first-order allpass coefficients |
| `UPSAMPLE_PHASES` | `1156928` | 3 x 12 `f32` | its three polyphase filters |

## Encoder tables

| Name | Location | Type and size | Content |
|---|---|---|---|
| `THRESHOLDS` | `1157296` | 2 x 4 `f32` | the low-bitrate thresholds by internal rate and duration: 12000, 10200, 8700, 8700 (16 kHz); 12500, 10700, 9200, 9200 (32 kHz) |
| `WINDOW_SHORT_10`, `WINDOW_SHORT_20` | `t31`, `t32` | 120, 264 `f32` | rising halves of the short analysis windows |
| `WINDOW_LONG_10`, `WINDOW_LONG_20` | `t33`, `t34` | 192, 352 `f32` | rising halves of the long analysis windows |
| `WINDOW_TAIL_LAST`, `WINDOW_TAIL` | `t35`, `t36` | 32, 64 `f32` | falling tails of the analysis windows |
| `COSINES` | `t21 + 8` | 3 x 8 x 128 `f64` | the cosine rows that turn a power spectrum into autocorrelation lags (`t21 + 0` locates PFFFT's 512-point setup, `t22` with arrays `t23`) |
| `SMOOTHING` | `t37 + 4` | 289 `f32` | the spectral smoothing coefficients of the subframe autocorrelation (`t37 + 0` locates PFFFT's 576-point setup, `t38` with arrays `t39`) |
| `WEIGHTING_GAMMA_VOICED`, `WEIGHTING_GAMMA` | `1157144`, `1157152` | 2 `f32` each, by layout | the emphasis coefficient of the weighting filters |
| `BUDGET_CURVE` | `1157376` | 4 x 2 x 8 `f32`, at `64 R + 32 !low` | the pulse budget curves by duration row `R` and layout |
| `BUDGET_CURVE_REDUNDANT` | `1157408` | `BUDGET_CURVE + 32`, rows `64 R` apart | the curve of the redundant copy |
| `BUDGET_KNEE` | `1157632` | 4 x 2 `u16`, at `2 R + !low` | the knee of each budget curve, in bit/s |
| `COMPLEXITY_SCALE` | `1157712` | 3 `f32` | the budget scale at complexity 1 to 3 |
| `HALF_BAND` | `1204608` | 15 `f32` | the pitch search's half-band decimation filter (taps 0, 2, 4, 6 used) |
| `DIFFERENCE` | `1204668` | 2 `f32` | `1, -1` |
| `EMPHASIS` | `1204676` | 2 `f32` | `1, -0.96` (the second used) |
| `INTERPOLATOR` | `1204688` | 8 `f32` | the pitch search's half-sample interpolator (taps 0-3 used symmetrically) |

## Tonality analysis tables

| Name | Location | Type and size | Content |
|---|---|---|---|
| `ANALYSIS_TANSIG` | `1236032` | 201 `f32` | `tanh` at steps of 0.04 |
| `ANALYSIS_WINDOW` | `1241936` | 240 `f32` | the analysis window |
| `ANALYSIS_TBANDS` | `1242896` | 19 `i32` | band edges |
| `ANALYSIS_DCT` | `1242976` | 128 `f32` | the 8 x 16 DCT |
| `ANALYSIS_STD_BIAS` | `1243488` | 9 `f32` | standard deviation biases |

The network's weights are libopus's `analysis` MLP weights (`mlp_data.c`), unchanged.

## CELT and libm tables

| Name | Location | Type and size | Content |
|---|---|---|---|
| `CELT_MDCT_TWIDDLES` | `1205744` | 1800 `f32` | the 48 kHz mode's MDCT twiddles |
| `CELT_FFT_TWIDDLES` | `1214704` | 480 x 2 `f32` | the mode's FFT twiddles |
| musl data | `1092160` (2752 bytes), `1422912` (256), `1152800` (288) | | `exp`'s 128-entry table and the `expf`, `logf` and `powf` data; `powf`'s copy of the `log2` table; `log2f`'s table |

Every other CELT table is libopus's static mode data, unchanged.
