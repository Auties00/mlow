# Parameter coding

The encoder writes each frame's parameters with RFC 6716's range encoder, symbol by symbol, in exactly the order and
with exactly the cumulative tables the decoder reads them (`../bitstream.md`, `../decoder/parameters.md`). This
document describes how the encoder derives each symbol from its parameter record, the prediction state it keeps, the
coding cost it computes for the pitch search, the high-band symbols and the TOC byte.

## Range encoder

libopus's `ec_encode`, carry propagation and `ec_enc_done` (RFC 6716 section 5.1), unchanged. The range encoder
writes the payload from the byte after the TOC with `max - 1` bytes of storage and writes nothing at the back of the
buffer. `ec_tell` is libopus's (`nbits - clz(rng)` arithmetic).

Every symbol is coded as `ec_encode(fl, fh, ft)` with `fl`, `fh` the cumulative frequencies of the symbol and the
next, and `ft` the total. A cumulative table `c` starts at 0 unless it is used through a window (a run of entries
starting elsewhere), in which case the window's first entry `c[base]` is subtracted from all three values (16-bit
arithmetic, `& 0xFFFF`, where noted).

## The parameter record

The encoder's record of a frame:

| Field | Content |
|---|---|
| type | 1 voiced, 0 unvoiced |
| gain index per subframe | voiced: the pulse gain index (0 to 33); unvoiced: the shape index of the pulse gain |
| long-term index per subframe | 0 to 15 (voiced) |
| 17 LSF indices | first stage, then 16 second-stage indices |
| interpolation | 0 or 1 |
| contour | the pitch contour index |
| lags | the coded lag of each 2.5 ms segment (8); in unvoiced frames slots 8 and 9 hold the energy index and the energy shape |
| log gains | per subframe, Q14 (unvoiced frames) |
| pulses | one signed pulse count per sample of the frame |

## State

The prediction state, initially: previous long-term index -1, previous gain index -1, previous coarse lag -1,
previous lag -1, and the previous second high-band index 0. A frame that does not continue the previous one resets
the first four to -1 before its first LSF symbol.

## The symbols of a frame

Arguments: the record, the frame length `N`, the subframe count `S`, `active` (the decoder's "active" bit of the TOC),
`continues`, `low`, `notFirst` (the frame is not the packet's first coded frame), `previousVoiced`, and whether the
frame is a comfort-noise frame.

1. **Signal type**, when active: row `ctx` of `CDF_TYPE` (rows of 3 u16; `ctx` 0 for the packet's first frame, else 1
   after an unvoiced and 2 after a voiced frame), symbol `type`, total entry 2.
2. **First LSF index**: with `continues`, the 17-symbol table `CDF_LSF_FIRST_VOICED_CONTINUED` or
   `CDF_LSF_FIRST_CONTINUED` (by type); otherwise the prediction state is reset and the 16-symbol table
   `CDF_LSF_FIRST_VOICED` or `CDF_LSF_FIRST`.
3. **Second-stage indices** `k = 0..15`: the cumulative table of dimension `k` of `LSF_STAGE2[type][low][first]`, its
   symbol count the total entry.
4. **Interpolation index**, when active and `S >= 2`: entries `CDF_INTERPOLATION[i]`, `[i + 1]`, total 7.
5. **Pulses**, unless comfort noise (below).
6. **Voiced** (active and type 1): long-term indices, gains and the contour (below). **Otherwise**: the energy indices
   and the pulse gain shapes (below).

### Pulses

From the record: `n_s = sum |pulse|` over subframe `s`, the total `n = sum n_s`, and the positions: every sample with
a nonzero count, in order. The layout's maximum is `max = N * MAX_PULSES[active + type + 3 low] / 320` and
`perSubframe = max / S`.

1. **Total**: in the low-bitrate layout, the table `PULSE_COUNT_LOW[active + type]` (its symbol count stored with
   it). In the wideband layout, a triangular distribution over `0..max`, all products in 32-bit wrapping arithmetic:

       F(k) = ((k + 1)(max + 1) - (((k + 131070)(k + 131069)) >>> 1)) & 0xFFFF
       fl   = n == 0 ? 0 : F(n);   fh = F(n + 1)
       ft   = ((max + 2)(max + 1) - (((max - 1)(max + 131070)) >>> 1)) & 0xFFFF

   Nothing more is coded when `n = 0`.
2. **Split over subframes**:
   - Four subframes: the first half's count `h = n_0 + n_1`, with `top = max(n, 80)`, `floor = top - 80`,
     `least = max(n - 2 perSubframe, 0)`: when `n - floor > least`, the symbol `h - floor` of `PULSE_SPLIT[n]` in the
     window from entry `least - floor` (total entry `n - 2 top + 161`, which is `n + 1` when `n <= 80`). Then the
     bounded split of `h` into `n_0` and of `n - h` into `n_2`, each skipped when its count is 0.
   - Two subframes: the bounded split of `n` into `n_0`.
   - One subframe: nothing.

   The bounded split of a count `m` into a first part `p`, each part at most `perSubframe`: with
   `hi = min(m, perSubframe)` and `lo = max(m - perSubframe, 0)`, nothing when `hi == lo`; otherwise the symbol `p` of
   `PULSE_SPLIT[m]` in the window from entry `lo`, total entry `hi + 1`.
3. **Positions**, per subframe with pulses: `free = L` (the subframe length), `prev = 1`; each position `q` (relative
   to the subframe) with count `|a|` codes `|a|` symbols, one per pulse: with `g = (free + 7) / 8`, its size
   `size = PULSE_POSITION_SIZE[g]`, `r` the pulses still to code in the subframe after this one, the table
   `PULSE_POSITIONS[g][r]`, `skip = size - free` and the symbol `skip + (q + 1 - prev)`: coded directly when
   `skip <= 0`, else in the window from entry `skip` with total entry `size`. After each symbol `free = L - q` and
   `prev = q + 1`. The first pulse codes its distance from the subframe start; a repeated position codes 0.
4. **Signs**: one per position (not per pulse), positive as 1, in order, packed most significant first into chunks of
   15 bits, each coded as `ec_encode(w, w + 1, 32768)`; the last, shorter chunk of `b` bits as
   `ec_encode(w, w + 1, 1 << b)`.

### Voiced frames

1. Per subframe `s`: the long-term index `i_s` in row `ltpPrev + 1` of `LTP_CDF_LOW` or `LTP_CDF` (by
   layout; 17 rows of 17 entries, row 0 for no previous index); then `ltpPrev = i_s`. When the subframe has pulses,
   its gain index `g`: with no previous gain index, in `GAIN_CDF` (total entry 34); else in the 35-entry window
   `GAIN_DELTA_CDF[gPrev]` (from entry `-gPrev` to entry `34 - gPrev` of the table centred at `VOICED + 3660`), symbol
   `g`; then `gPrev = g`.
2. The lag class: with `(t0, t1)` the Q14 taps of `i_s` (`LTP_TAPS_LOW` or `LTP_TAPS`), the sum over subframes of
   `t0 + 2 t1` (as `(sum + t0) + (t1 << 1)`) divided by `S` (integer division): class 0 below 10007, 1 below 14085,
   else 2.
3. The contour and lags (below), in encode mode with that class.
4. The previous coarse lag becomes the coarse band of the contour's last run, and the previous lag the lag of the
   last segment `N / 40 - 1`.

### Unvoiced frames (and comfort-noise frames)

1. The energy index in `ENERGY_CDF_1`, `ENERGY_CDF_2` or `ENERGY_CDF_4` by subframe count; for two and four
   subframes, the energy shape in `SHAPE_CDF_2` (22 shapes) or `SHAPE_CDF_4` (98 shapes).
2. Per subframe with pulses: the shape index of its pulse gain, in `PULSE_SHAPE_CDF[sc][group]` (`sc` 0, 1 and 2
   for one, two and four subframes), `group = min(n_s / 10, 3)`, in the window from entry `-l` to entry `91 - l`,
   `l = max((gain_s + 8192) >> 14, -85)` clamped to at most 0 (`gain_s` the subframe's Q14 log gain): a sliding
   window of 92 entries over a 177-entry table.

## Contour and lags

`contour(table, v[], class)` codes, or costs, the pitch contour and the lags `v[s]` (`pitch.md`). The table variant is
the 20 ms one for frame lengths 320 to 359, else the 10 ms one. With `code = CONTOUR_CODE[contour]` and `coarse0` the
contour's first run's coarse band:

1. Without a previous coarse lag: the symbol `code` (entries `code - 1`, `code`) of the absolute code table.
2. With one: `coarse0` in the window table row of the previous coarse lag (10 entries, total entry 9), then the code in
   the window of the absolute code table from entry `from` to entry `to + 1`, `(from, to) = CONTOUR_WINDOWS[coarse0]`,
   symbol entries `code - 1`, `code` (all differences `& 0xFFFF`).
3. When there is no previous coarse lag, or `coarse0 - previousCoarse` is below -1 or above 2, the first fine lag
   `v[0] - (coarse0 << 6)` is coded uniformly over 64 (`ec_encode(f, f + 1, 64)`), the first run is done, and the
   previous lag becomes `v[0]`. Otherwise every run is coded relatively, starting from the previous coarse lag and lag.
4. Each further run, with `next` its coarse band and `lag` the previous lag: the symbol `v_run - (next << 6)` (64
   symbols) of the class's lag table, in the window starting at entry `(next << 6) - lag + 127`, total 64 entries
   further; then the previous lag becomes the run's first lag `v_run`.

In cost mode (the pitch search, no encoder) every symbol costs `-log2f((float)(fh - fl) / (float) ft)` (`ft` as an
unsigned value; musl `log2f`) and the uniform fine lag 6 bits; the costs add in coding order in f32, the first symbol's
cost plus 0.0. With the 10 ms tables a window symbol may have no frequency, which makes the cost infinite (`pitch.md`).

## High band (32 kHz layouts)

After each frame's parameters, the two high-band indices (`highband.md`):

1. The level index in the table of layout `16 [N == 320] + 8 type + 4 low` of `HIGHBAND_FIRST` (its symbol count in
   `HIGHBAND_FIRST_ENTRIES`).
2. The envelope index: `last = HIGHBAND_SECOND_ENTRIES[type][low]`; when the frame continues the previous one in the
   low-bitrate layout, in the context row `HIGHBAND_CONTEXT_[UN]VOICED[prevSecond]` of the type's context tables (rows
   of `last + 1` entries); otherwise in the plain table of `[type][low]`; total entry `last`.
3. The previous second index becomes this one.

## TOC byte

From the packet's flags (`frame.md`):

    b = ((activity << 6) + (comfortNoise << 7)) | ((rate != 16000) << 5)
    120 ms: b = b | 24;   60 ms: b = (b & 224) | 16;   20 ms: b = (b & 224) | 8;   10 ms: unchanged
    flag = redundancy ? 2 : activity ? 0 : (speech ? 2 : 0)
    toc  = (channelBit + (flag + ((low << 2) + b))) & 255

`speech` is "a chunk is active or in hangover", so an inactive packet in hangover sets bit 1 without bit 6. A DTX
packet without comfort-noise update has all flags 0 but `low`, the rate and the duration. The channel bit is 1 for a
packet of two coded channels (`frame.md`), else 0.

Implementation: `internal.encoder.ParameterEncoder`, `ParameterRecord`, `internal.bitstream.RangeEncoder`.
