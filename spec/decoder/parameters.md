# Parameter decode

The parameter decoder reads the coded parameters of every frame of an MLow payload from the range decoder: the
signal type, the LSF indices, the interpolation index, the pulses, and either the pitch and long-term predictor of a
voiced frame or the energies of the others; in the 32 kHz layouts also two high-band indices per frame. Nothing here
produces a signal: `lpc.md`, `excitation.md` and `highband.md` turn the parameters into one.

The symbols are read in the order given below; `../bitstream.md` lists the order as a whole, and the encoder
(`../encoder/parameters.md`) writes the same symbols in the same order.

## Inputs, outputs and state

- Input: the payload (the frame's bytes after its TOC byte), the TOC fields (`../bitstream.md`), and whether the
  payload is decoded normally or recovered (FEC, `concealment.md`).
- Output: one parameter record per frame (below).
- State, the prediction state, kept from payload to payload:

  | Field | Meaning | Initial value |
  |---|---|---|
  | `prevLtp` | previous long-term predictor index | -1 |
  | `prevGain` | previous voiced gain index | -1 |
  | `prevCoarse` | previous coarse pitch lag | -1 |
  | `prevLag` | previous pitch lag | -1 |
  | `prevType` | previous signal type | 0 |
  | `prevHigh` | previous second high-band index | 0 |

### The parameter record

| Field | Content |
|---|---|
| `type` | signal type: 0, or 1 (voiced) |
| `lsfIndex[0..16]` | the first-stage LSF index (0 to 16; 16 is the predictive candidate), then 16 second-stage indices |
| `interp` | the LSF interpolation index, 0 or 1 |
| `pulses` | the frame's total pulse count |
| `count[s]` | the pulses of subframe `s` |
| `position[i]`, `amplitude[i]` | the distinct pulse positions (samples from the frame start) and their signed pulse counts |
| `ltpIndex[s]` | the long-term predictor index of subframe `s` (voiced) |
| `gainIndex[s]` | voiced: the pulse gain index; otherwise the pulse shape index (subframes with pulses only) |
| `contour` | the pitch contour, 0 to 216 (voiced) |
| `lag[b]` | the pitch lag of each 40-sample block (voiced) |
| `energyIndex`, `energyShape` | the energy indices (not voiced) |
| `gain[s]` | the log gain of subframe `s`, Q14 (not voiced) |
| `high[0]`, `high[1]` | the two high-band indices (32 kHz layouts) |

The record is cleared once per payload, before its first frame; each later frame starts from a copy of the
previous frame's record and overwrites what it decodes. A comfort-noise payload decodes only its first frame; the
frame decoder fills its later frames itself (`frame.md`).

## Symbol coding

The range decoder is RFC 6716's (section 4.1), unchanged: `ec_dec_init`, `ec_decode`, `ec_decode_bin`,
`ec_dec_update` and `ec_tell`. No symbol is read with `ec_dec_bits`: MLow writes no raw bits.

**Cumulative tables.** A cumulative table is a list of `n` unsigned 16-bit counts `c[0] <= c[1] <= ... <= c[n-1]`.
It codes `n - 1` symbols, symbol `k` having the frequency range `[c[k] - c[0], c[k+1] - c[0])` out of the total
`ft = c[n-1] - c[0]`, which need not be a power of two. To decode a symbol:

```
v = ec_decode(ft)
k = the smallest k with c[k+1] > c[0] + v        (a linear search from k = 0)
ec_dec_update(c[k] - c[0], c[k+1] - c[0], ft)
```

Many tables are windows of a longer list: the table "at entry `j` of `T` with `n` entries" is `T[j] .. T[j+n-1]`,
whose first entry plays `c[0]`. A table with `ft = 0` cannot occur in a valid stream; the reference implementation
treats it as a malformed packet.

**Bounded split.** To split a count `n` into two parts of at most `m` each, the first part is a symbol of the split
table of `n` (`PULSE_SPLIT[n]`) restricted to the admissible parts `lo = max(n - m, 0)` to `hi = min(n, m)`: the
window at entry `lo` with `hi - lo + 2` entries, the part being `lo` plus the symbol. When `lo == hi` the part is
`lo` and nothing is read. When `hi < lo` the split is invalid (see Pulses).

**Uniform symbols.** `uniform(b)`, for `b <= 15`, is a `b`-bit value of equal probabilities, range coded
(`../bitstream.md`, Uniform symbols): `v = ec_decode_bin(b)`, then `ec_dec_update(v, v + 1, 2^b)`; the value is
`v`.

## The frames of a payload

From the TOC: `D` the duration, `low` the low-bitrate bit, `active` (bit 6 or bit 1), `sid` (bit 7) and the rate.

- `F = (D + 10) / 20` frames of `N = 160` samples for `D = 10`, else 320; `S = 1 << ((D > 10) - low + 1)` subframes
  of `L = N / S` samples.
- A continuity flag `cont` is 0 before a payload's first frame and set to 1 after each frame; a frame clears it when
  its type differs from the previous frame's (step 2 below).
- A comfort-noise payload (`sid`) holds the parameters of its first frame only.
- In the 32 kHz layouts each frame's parameters are followed by its two high-band indices.

**Redundancy.** When the TOC announces in-band redundancy (bits 6 and 1 set), the payload starts with `F` redundant
frames that describe the previous packet, each followed by its high-band indices in the 32 kHz layouts.

- A normal decode reads them first, with `active = 1`, `sid = 0` and their own continuity flag (starting at 0), into
  a scratch record that is discarded. They still update the prediction state.
- A recovery (the previous packet was lost and is rebuilt from this one, `concealment.md`) reads the payload's
  first `F` frames as the output, with the TOC's flags; then it reads `F` more frames the way redundant frames are
  read, only to advance the range decoder for the consumption check.

The bytes the redundant frames take in a normal decode, `(t1 - t0 + 7) >> 3` with `t = nbits_total + clz(rng)`
before (`t0`) and after (`t1`) them, feed the bitrate meter (`highband.md`).

**Consumption check.** After the frames (and in a recovery after the second pass), with
`used = (ec_tell() + 7) >> 3` and `storage` the payload's length in bytes, the payload is consumed when
`storage <= used <= storage + 4` and the range decoder's error flag is clear. When the check applies (one coded
channel; see the end of this document) and fails, the packet decodes to silence (`frame.md`); its frames have still
run and changed the decoder's state.

## The parameters of a frame

Let `ctxType = 0` for the payload's first frame, else `1 + prevType`.

1. **Signal type**, active frames only: a symbol of the 3-entry table `CDF_TYPE[ctxType]` (0 or 1). Inactive frames
   have type 0.
2. **Continuity.** `cont = cont and (type == prevType)`. When `cont` is 0, `prevLtp`, `prevGain`, `prevCoarse` and
   `prevLag` become -1. Then `prevType = type`.
3. **First-stage LSF index**: with `cont`, a symbol of the 18-entry table `CDF_LSF_FIRST_VOICED_CONTINUED` or
   `CDF_LSF_FIRST_CONTINUED` (by type; symbols 0 to 16); without, of the 17-entry table `CDF_LSF_FIRST_VOICED` or
   `CDF_LSF_FIRST` (symbols 0 to 15). The predictive candidate 16 occurs only in a frame that continues the previous
   one.
4. **Second-stage LSF indices**, `k = 0..15`, with `c` the first-stage index: a symbol of the table
   `LSF_STAGE2[type][low][c].cdf[k]`, which has `LSF_STAGE2[type][low][c].symbols[k] + 1` entries.
5. **Interpolation index**, active frames with `S >= 2`: a symbol of `CDF_INTERPOLATION` (3 entries: 0 or 1).
   Otherwise 0.
6. **Pulses**, unless the payload is a comfort-noise payload, whose frame has none (`pulses = 0`, `count[s] = 0`).
7. **Voiced parameters** when the frame is active and voiced; otherwise **energies**.

### Pulses

Let `ctx = active + type` (0 to 2), `max = MAX_PULSES[ctx + 3 low] * N / 320` (integers) the most pulses of the
frame, and `P = max / S` the most per subframe.

**Total.**

- Low-bitrate layout: a symbol of the table `PULSE_COUNT_LOW[ctx]`.
- Wideband layout: a symbol over `0..max` whose cumulative counts come from a formula, in wrapping 32-bit
  arithmetic:

  ```
  C(k)  = ((k + 2) * (max + 1) - (((k - 1) * (k + 131070)) >>> 1)) & 0xFFFF,   C(-1) = 0
  ft    = C(max)
  v     = ec_decode(ft)
  total = the first k in 0..max with C(k-1) <= v < C(k)
  ec_dec_update(C(k-1), C(k), ft)
  ```

  When no `k` matches, the total stays 0 and the range decoder is not updated; no valid stream does this.

With a total of 0 the pulses end here.

**Split over the subframes.**

- `S = 4`: let `h0 = max(total - 2 P, 0)` and `fl = total - 80` when `total > 80`, else 0. If `h0 < fl`, the counts
  stay 0 and no position is read (no valid stream does this). Let `span = total - fl`. If `h0 < span`, the first
  half's count is `h = h0 +` a symbol of `PULSE_SPLIT[total]` at entry `h0 - fl` with `span - h0 + 2` entries;
  otherwise `h = h0`. Then, if `h > 0`, `count[0]` is the bounded split of `h` with parts at most `P`, and
  `count[1] = h - count[0]`; if `h < total`, `count[2]` is the bounded split of `total - h`, and
  `count[3] = total - (count[2] + h)`.
- `S = 2`: `count[0]` is the bounded split of `total`, `count[1] = total - count[0]`.
- `S = 1`: `count[0] = total`.

An invalid bounded split clears every count and the total; no position is read.

**Positions.** For each subframe `s` with `count[s] > 0`, in order, start with `pos = s L` and `free = L` (the
samples from the current position to the subframe's end). For each of its pulses `j = 0..count[s]-1`, with
`r = count[s] - 1 - j` the pulses left after this one:

```
g    = (free + 7) / 8                                      the free-sample group, 1 to 20
step = a symbol of PULSE_POSITIONS[g].cdf[r] at entry PULSE_POSITIONS[g].base - free, with free + 1 entries
if step > 0 or j == 0:  a new position at pos + step, amplitude 1;  pos += step;  free -= step
else:                   the previous position's amplitude += 1
```

A step of 0 after a subframe's first pulse stacks a pulse on the previous position; the first pulse always starts a
position, even with a step of 0.

**Signs.** The `M` distinct positions of the frame get one sign each, read as uniform symbols in chunks: while
positions remain, `b = min(remaining, 15)` and `w = uniform(b)`; the chunk's positions take the bits of `w` from the
most significant down. A bit 1 keeps the amplitude positive, a bit 0 negates it.

### Voiced parameters

For each subframe `s`, in order:

1. The long-term predictor index: a symbol of the 17-entry table `LTP_CDF[prevLtp + 1]` (`LTP_CDF_LOW` in the
   low-bitrate layout). It is `ltpIndex[s]` and becomes `prevLtp`.
2. Where `count[s] > 0`, the gain index: a symbol of `GAIN_CDF` (35 entries) when `prevGain = -1`, else of the
   35-entry window `GAIN_DELTA_CDF[prevGain]`. The symbol is the index; it becomes `prevGain`.
3. The tap sum: `sum += T[ltpIndex[s]][0] + 2 T[ltpIndex[s]][1]`, `T` the Q14 table `LTP_TAPS` (wideband) or
   `LTP_TAPS_LOW`, in integers.

Then the pitch, from the pitch model of the frame length (`PITCH_MODEL_20` for `N = 320`, `PITCH_MODEL_10` for
`N = 160`; `../tables.md` gives its parts):

1. **Contour code.** When `prevCoarse < 0`: a symbol of the model's absolute table. Otherwise a symbol `w` of the
   model's 10-entry window table for `prevCoarse`, which gives the range `from = CONTOUR_WINDOWS[2 w]`,
   `to = CONTOUR_WINDOWS[2 w + 1]`; the code is `from +` a symbol of the absolute table at entry `from` with
   `to - from + 2` entries.
2. **Contour.** The contour is the first `c` in `0..216` whose entry in the model's code map is `code + 1`. A
   contour divides the frame into `segments` runs; run `i` has a coarse lag `coarse[i]` and covers `repeat[i]`
   blocks of 40 samples.
3. **First run.** When `prevCoarse < 0`, or `coarse[0] - prevCoarse < -1`, or `coarse[0] - prevCoarse >= 3`: a fine
   lag `fine = uniform(6)` is read, `lag = (coarse[0] << 6) + fine`, the first `repeat[0]` blocks take it,
   `prevLag = lag`, `prevCoarse = coarse[0]`, and the first run is done.
4. **Further runs**, from the first run not done, each with `nc = coarse[i]`:

   ```
   shift = ((prevCoarse << 6) - prevLag) + ((nc - prevCoarse) << 6)
   lag   = prevLag + shift + a symbol of the model's lag table of class q at entry 127 + shift, 65 entries
   ```

   `repeat[i]` blocks take `lag`; then `prevLag = lag` and `prevCoarse = nc`.

The lag class `q` is 0 when `sum / S` (integer division) is below 10007, 1 when below 14085, else 2.

The decoder turns a block's lag into a pitch period in samples as `lag * 0.5 + 32` (`excitation.md`).

### Energies (frames that are not active and voiced)

| `S` | Energy index | Shape index | `gain[s]` (Q14) |
|---|---|---|---|
| 1 | `ENERGY_CDF_1`, 87 entries | none | `(energyIndex << 14) - 1392640` |
| 2 | `ENERGY_CDF_2`, 72 entries | `SHAPE_CDF_2`, 23 entries | `energyIndex * ENERGY_SCALE[1] - 1392640 + (ENERGY_SHAPES[2 shape + s] << 4)` |
| 4 | `ENERGY_CDF_4`, 85 entries | `SHAPE_CDF_4`, 99 entries | `energyIndex * ENERGY_SCALE[2] - 1392640 + (ENERGY_SHAPES_4[4 shape + s] << 4)` |

`1392640 = 85 * 2^14`: a gain is a level in decibels, Q14, from -85 dB up (the conversion is in `excitation.md`).

Then for each subframe with `count[s] > 0`, the shape index:

```
level        = max((gain[s] + 8192) >> 14, -85)
group        = count[s] >= 30 ? 3 : count[s] / 10
gainIndex[s] = a symbol of PULSE_SHAPE_CDF[sc][group] at entry -min(level, 0), 92 entries
```

with `sc` the subframe-count class: 0, 1 and 2 for `S` = 1, 2 and 4.

### High-band indices (32 kHz layouts)

After the frame's parameters (redundant frames included), with `row = low + 2 type + 4 (N == 320)`:

1. `high[0]`: a symbol of `HIGHBAND_FIRST.cdf[row]`, which has `HIGHBAND_FIRST_ENTRIES[row] + 1` entries.
2. `high[1]`, from tables of `n = HIGHBAND_SECOND_ENTRIES[type][low] + 1` entries: when the frame continues the
   previous one (`cont` as step 2 left it) in the low-bitrate layout, row
   `HIGHBAND_CONTEXT_VOICED[prevHigh]` (voiced) or `HIGHBAND_CONTEXT_UNVOICED[prevHigh]` of the context tables
   `HIGHBAND_SECOND.context[type]`; otherwise the plain table `HIGHBAND_SECOND.cdf[type][low]`. It becomes
   `prevHigh`.

## Two coded channels

TOC bit 0 announces a second coded channel. The reference codec then decodes both channels from the same range
decoder one after the other, applies the consumption check to the second only, keeps a second channel decoder
(whose state is copied from the first when a two-channel packet follows a one-channel one), and for mono output
averages the two 16-bit outputs as `(a + b + 1) >> 1`. WhatsApp's encoder configuration never produces such
packets; the reference implementation refuses them as unsupported.

## Edge cases

- A frame of at most one payload byte is not parsed: the packet layer conceals it (`frame.md`).
- A recovery from a packet without the redundancy flag parses nothing: the packet layer conceals instead.
- The prediction state changes only through frames that are parsed. The reference implementation parses every
  frame of a payload before synthesizing any, so a malformed payload leaves the decoder as it was; the order is
  free, since parsing depends only on the range decoder and the prediction state.

## Tables

| Table | Element | Content |
|---|---|---|
| `CDF_TYPE` | u16 | 3 rows of 3 entries, by `ctxType` |
| `CDF_LSF_FIRST`, `CDF_LSF_FIRST_VOICED` | u16 | 17 entries |
| `CDF_LSF_FIRST_CONTINUED`, `CDF_LSF_FIRST_VOICED_CONTINUED` | u16 | 18 entries |
| `LSF_STAGE2` | directory | per type, layout and first-stage index, per dimension: the symbol count, the values, the rates, the cumulative table |
| `CDF_INTERPOLATION` | u16 | 3 entries |
| `MAX_PULSES` | u8 | 6 entries, by `ctx + 3 low` |
| `PULSE_COUNT_LOW` | directory | 3 (table, entry count) pairs, by `ctx` |
| `PULSE_SPLIT` | directory | the split table of each count `n` |
| `PULSE_POSITIONS` | directory | per free-sample group: 40 tables by pulses left, and the window base |
| `LTP_CDF`, `LTP_CDF_LOW` | u16 | 17 rows of 17 entries |
| `GAIN_CDF` | u16 | 35 entries |
| `GAIN_DELTA_CDF` | u16 | 35-entry windows, by previous gain index |
| `LTP_TAPS`, `LTP_TAPS_LOW` | s16 | 16 tap pairs, Q14 |
| `PITCH_MODEL_10`, `PITCH_MODEL_20` | directory | 217 contours (coarse lags, repeats, run counts), the code map, the absolute, window and lag tables |
| `CONTOUR_WINDOWS` | u8 | (from, to) pairs |
| `ENERGY_CDF_1`, `ENERGY_CDF_2`, `ENERGY_CDF_4` | u16 | 87, 72, 85 entries |
| `SHAPE_CDF_2`, `SHAPE_CDF_4` | u16 | 23, 99 entries |
| `ENERGY_SCALE` | s16 | 3 entries |
| `ENERGY_SHAPES`, `ENERGY_SHAPES_4` | s16 | rows of 2 and of 4 |
| `PULSE_SHAPE_CDF` | u16 | per subframe-count class and group, a 177-entry list read in 92-entry windows |
| `HIGHBAND_FIRST`, `HIGHBAND_FIRST_ENTRIES` | directory, s32 | by `row` |
| `HIGHBAND_SECOND`, `HIGHBAND_SECOND_ENTRIES` | directory, s16 | by type and layout |
| `HIGHBAND_CONTEXT_VOICED`, `HIGHBAND_CONTEXT_UNVOICED` | s8 | the context row of each previous index |

`../tables.md` gives every layout.

Implementation: `internal.bitstream.Symbols`, `internal.decoder.ParameterDecoder`, `FrameParser`, `FrameParameters`.
