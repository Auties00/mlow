# The 32 kHz layouts: high band, cutoff, band merge and rate changes

A packet of a 32 kHz layout (TOC bit 5) codes a 16 kHz low band exactly as the 16 kHz layout with the same
low-bitrate bit, plus two indices per frame for the high band, the 8 to 16 kHz band. The decoder synthesizes the
high band at 16 kHz, critically sampled and spectrally folded, from noise shaped by a coded order-4 envelope and set
to levels derived from the coded level index and the low band's energy; it then merges the two bands into a 32 kHz
signal with a two-band allpass filter bank and converts that to the output rate.

All arithmetic is f32 in the order written. `eps = 0x1.197998p-40`, `tiny = 0x1.4484cp-100`.

## State

| Field | Meaning | Initial value |
|---|---|---|
| `prevHighLsf[4]` | the interpolation start of the high-band frequencies | zeros |
| `measureMem[9]` | the low-band measuring filter's memory | zeros |
| `synthMem[4]` | the order-4 synthesis memory | zeros |
| `outMem` | the output FIR's memory | 0 |
| `env` | the envelope follower's state | 0 |
| `tail[48]` | the last 48 high-band samples of the previous packet | zeros |
| `seed` | the high band's noise seed | 0 |
| `lastLevel`, `lastFilter[5]` | the last decoded frame's last block level and last subframe filter | 0 |
| `decay` | the level decay of concealed frames | 0; set to 1 by every decoded packet |
| `mergeMem[8]` | the band merge's memories | zeros |
| `cutMem[8]` | the cutoff low-pass's memories | zeros |
| `upMem[12]` | the 2:3 upsampler's memories | zeros |

## Per frame

At either internal rate the frame's high-band filters (`S` filters of five coefficients) and block energies are
cleared first; at 16 kHz they stay zero and only feed the background-noise slots (`concealment.md`). In a 32 kHz
packet, after the output high-pass of the low band (`output.md`), with `B = N / 80` blocks of 80 samples:

### 1. Measure

The frame's low band `x` passes the 10-tap FIR `HIGHBAND_MEASURE`, `y[n] = sum_{k=0..9} c[k] x[n-k]` accumulated as
`acc = c[k] * x[n-k] + acc` from 0, `k` ascending, its memory the previous frame's last 9 samples. Then
`El = (sum y[n]^2) / (float) N + eps`.

### 2. Envelope and levels

**Decoded frames** (not concealed, and not a comfort-noise frame after the first):

- **Envelope.** The four frequencies `HIGHBAND_SECOND.codebook[type][low][high[1]]`; their interpolation per
  subframe from `prevHighLsf` with the frame's interpolation weights (the `INTERPOLATION_*` row of the frame's `interp`
  index, also in comfort-noise frames), the conversion to an order-4 filter and its stabilization, exactly as at
  order 16 (`lpc.md`, with the ordering `NLSF_ORDERING4`). Each subframe filter is then multiplied by
  `0x1.f5c29p-1^k`: `c = 0x1.f5c29p-1`, `a[k] = c * a[k]`, `c = c * 0x1.f5c29p-1`, `k = 1..4`.
- **Levels.** With `row = low + 2 type + 4 (B == 4)`, the exponent `sc = HIGHBAND_LEVEL_SCALE[row]` and the gain
  row `G = HIGHBAND_FIRST.gains[row][high[0]]` (`B` floats per row), for each block `j`:

  ```
  E  = sum_{n in block j} y[n]^2                          (the measured low band)
  gj = min(powf((G[j] * 0x1.99999ap-3) + 1, 5), 2)
  e  = (E / 80) + eps
  u  = (sc * (float)(bits(El / e) - 1064866805)) + 0x1.fbc4ap+29
  level[j] = (e * float(trunc32(u))) * gj
  ```

  The bit manipulation computes approximately `e * (El / e)^sc`: the level moves the block's own energy toward the
  frame's mean energy by the exponent `sc`.
- `lastLevel = level[B-1]`, `lastFilter` = the last subframe's filter.

**A lost frame after a comfort-noise packet, or a comfort-noise frame after the first:** every subframe takes
`lastFilter` and every block `lastLevel`.

**Other lost frames:** per block `j`, `decay = decay * 0x1.99999ap-1`, `level[j] = decay * lastLevel`, and the
block's filter is `(1, lastFilter[1..4])`. Nothing is remembered.

### 3. Synthesis

Per block `j`, with `f = (j * S) / B` the subframe whose filter it uses (integers):

1. 80 values of the noise generator (`synthesis.md`) with the high band's own seed.
2. In an active packet, the noise is multiplied by the envelope (`synthesis.md`) of the frame's low-band
   excitation block `j` (`excitation.md`'s `e`, final values), with leak `0x1.e66666p-1` (voiced) or `0x1.fced92p-1`
   and state `env`. In an inactive packet `env = 0` and the noise is used as is.
3. `Eh`: the energy of the first 16 samples of the filter's impulse response (order-4 synthesis of `1, 0, 0, ...`
   from zero memory) after the 4-tap FIR `HIGHBAND_SHAPE` (`acc = c[k] * h[i-k] + acc`, `k = 0..3`); `En`: the
   noise's energy.
4. `q = sqrtf((level[j] / (((Eh * En) / 80) + eps)) + tiny) * gain`, `gain` from step 4 below; the noise is
   multiplied by `q`.
5. Order-4 synthesis (`synthesis.md`) with memory `synthMem`, continuous across blocks, frames and packets.
6. Low-bitrate frames: the result as is (`outMem` takes its last sample); others: the first-order FIR
   `HIGHBAND_OUTPUT` with memory `outMem`.
7. The block's energy for the background-noise slots: `q^2` for inactive or voiced frames, else
   `gain^2 * (level[j] / (Eh + eps))`.

The frame is written into the packet's high-band signal 48 samples later than its low band: the packet's high band
starts with `tail`, the 48 samples the previous packet left over, and its last 48 samples become the next `tail`.
This matches the 48-sample delay of the harmonic postfilter on the low band (`postfilter.md`).

### 4. Gain

`gain = 1`, or `0x1.99999ap-1` (0.8) for a decoded low-bitrate frame in a packet longer than 10 ms while the neural
gate is on (below); then, when the LPC postfilter runs (modes 0 and 1 at 32 kHz), `gain = gain * (sum / S)` with
`sum` the postfilter's high-band measure (`postfilter.md`). The gain is computed before the synthesis of step 3.

### 5. Background-noise slots

When a frame is stored in a background-noise slot (`concealment.md`), the slot also keeps the quietest subframe's
high-band filter and the mean of that subframe's block energies (zeros at 16 kHz).

## Per packet

After the frames and the low band's harmonic postfilter and background noise:

1. **Background noise of the high band**, unless the cutoff is 8000: the low band's rule (`concealment.md`) with the
   quietest slot's high-band filter (order 4, its own synthesis memory) and energy, the same noise generator and seed
   as the low band's background noise (continuing after it), its own 48-sample tail, and no noise-ratio update. It
   reads the noise-active flag that the low band's call has just set.
2. **Cutoff** (below).
3. **Band merge** (below), giving 2 x `F N` samples at 32 kHz.
4. The output stage (`output.md`) and the rate-change flush (below).

### Cutoff

Request 4074, the decoder's low-pass cutoff: 8000, 12000, 16000 or 24000 Hz, default 24000. WhatsApp sets it from its
`decode.mlow_dec_cutoff_hz` parameter and maps any other value to 24000. It acts on 32 kHz packets only:

- 8000: the high band is cleared (and its background noise skipped);
- 12000: the high band is low-passed, in chunks of `min(length, 320)` samples, by two biquads in series: the
  three-tap FIR `CUTOFF_LOWPASS.fir[0]` (memory `cutMem[0..1]`), the second-order IIR `(CUTOFF_LOWPASS.iir[0][1],
  CUTOFF_LOWPASS.iir[0][2])` (memory `cutMem[2..3]`), then `CUTOFF_LOWPASS.fir[1]` (`cutMem[4..5]`) and
  `CUTOFF_LOWPASS.iir[1]` (`cutMem[6..7]`);
- 16000 and 24000: the high band is kept; they differ only at a 48 kHz output, where 24000 uses the 2:3 upsampler and
  16000 SILK's resampler.

### Band merge

With `lo` the low band and `hi` the high band (both 16 kHz, `M` samples):

```
s[n] = lo[n] + hi[n]   through the allpass section MERGE_ALLPASS_EVEN  (memory mergeMem[0..3])
d[n] = lo[n] - hi[n]   through the allpass section MERGE_ALLPASS_ODD   (memory mergeMem[4..7])
out[2n] = s'[n];  out[2n+1] = d'[n]
```

An allpass section with coefficients `(1, c1, c2)` is the three-tap FIR `(c2, c1, 1)` (two input memories) followed
by the second-order IIR `(c1, c2)` (two output memories), `synthesis.md`.

### 2:3 upsampler (32 to 48 kHz)

Used when the output is 48 kHz and the cutoff is 24000. Per block of 320 input samples, with `a`, `b` the two
coefficients `UPSAMPLE_ALLPASS` and the states `s0 = upMem[0]`, `s1 = upMem[1]`:

1. Two first-order allpass branches produce 640 samples at 64 kHz, `u`, from each input pair `(c, x) = (in[n],
   in[n+1])`, `n` even:

   ```
   db = b * (c - s1);   u[2n+1] = s1 + db
   da = a * (c - s0);   u[2n]   = s0 + da
   s0 = ((a * a) * s0) + ((a * x) + (c * -(a + (a * a))))
   u[2n+2] = (c + da) + s0
   s1 = ((b * b) * s1) + ((b * x) + (c * -(b + (b * b))))
   u[2n+3] = (c + db) + s1
   s1 = x + s1;  s0 = x + s0
   ```

2. Three 12-tap phases `UPSAMPLE_PHASES[0..2]` produce three outputs per four samples of `u`, reading `u` with ten
   samples of history before it (`upMem[2..11]`, the previous block's last ten):

   ```
   out[3k + i] = sum_{p=0..11} u[4k + i + p - 10] * PH_i[p]          i = 0, 1, 2;  accumulated from 0
   ```

3. The 480 outputs are converted to 16 bits (`output.md`).

## Rate changes

When a packet's internal rate differs from the previous packet's (not for the first packet), the previous rate's
filters are flushed:

- from 32 kHz: the band merge runs on 160 zero samples of each band (its ringing, 320 samples at 32 kHz);
- from 16 kHz: the cutoff low-pass's memories are cleared, and the flush is 160 zero samples.

The flush goes through the previous rate's output path: the 16-bit conversion when that rate is the output rate,
the 2:3 upsampler (32 kHz, 48 kHz output, cutoff 24000), or SILK's resampler as last initialized, on 10 ms of its
input rate. Its samples are added to the start of the packet's 16-bit output with saturation to
`[-32768, 32767]`.

## Neural modes and the bitrate meter

Postfilter modes 5 to 7 (`postfilter.md`) keep a gate that lowers the high band's gain (step 4). The gate is
evaluated on every packet decode, lost ones included (but not a lost span below 10 ms, which gives silence before):
mode 5 is on for low-bitrate packets, mode 6 always, and mode 7 follows a hysteresis on a measured bitrate `R`.
With `rb` and `margin` the values of requests 4096 and 4098 (WhatsApp's `dnnPfBitrate` and `dnnPfMargin`, defaults
15000 and 2000, both 0 or more), once the meter has started and `R > 0`: an on state turns off when
`R > (float)(rb + margin)`, the sum taken in 32-bit two's complement, and an off state turns on when `R < (float) rb`.
The state starts off.

In mode 7 the MLow decoder's call (`mlow_decode`) evaluates this hysteresis once before its frame decode, at decoder
complexity 7 or more (the default is 10), and the frame decode evaluates it again, except for a concealed piece of 2.5
or 7.5 ms (the packet layer conceals 5 ms as 10, `frame.md`); both update the state. CELT packets, and the spans
concealed after them, evaluate nothing. The second evaluation repeats the first unless `rb + margin` wraps below `rb`:
then an on state turns off at every evaluation and an off state turns on. With two coded channels each channel keeps
its own meter and state: the call's evaluation reads the first channel's and writes a change to both, and each
channel's frame decode evaluates its own again (`frame.md`), so the channels part when their meters, which count the
whole payload less their own redundancy, straddle a threshold.


**The meter** runs after the frames of every normal decode (not concealed, not recovered) of an active packet,
before the consumption check. State: `R` (initially 0), the variance `P` (initially `1e9`), the noise `Q`
(initially `4e7`), a started flag and a low-measure counter, all floats but the last two.

1. `b` = the payload's bytes minus the bytes its redundant frames took (`parameters.md`); nothing when `b = 0` or the
   duration `D <= 0`. `r = (((float) b * 8) * 1000) / (float) D`; nothing when `r < 4000` or `r > 30000`.
2. The first measure starts the meter: `R = r`, `P = Q = 4e7`.
3. When `R * 0x1.333334p-2 > r` (below 0.3 R), the low-measure counter rises, and the measure is ignored unless the
   counter was already 2 or more; otherwise the counter is cleared.
4. A Kalman-like update:

   ```
   d   = r - R;  d2 = d * d
   q   = ((float) D * 15000) / 20
   Pp  = q + P
   z   = d2 - Pp
   Q'  = (Q * 0x1.fae148p-1) + (z > 4e6 ? z * 0x1.47ae14p-7 : 40000);  Q' = clamp(Q', 4e6, 4e8)
   P'  = d2 > ((Pp + Q') * 5) ? min(q * 5, 1e6) + P : Pp
   Q   = Q'
   if d2 > (Q' + P') * 9:  P = P'                                     (an outlier: R is kept)
   else:  k = P' / (Q' + P');  P = P' * (1 - k);  R = (k * d) + R
   ```

   (`0x1.fae148p-1` is 0.99 and `0x1.47ae14p-7` 0.01.)

The reference codec has further decoder settings for its networks that change nothing here: `dnnPfWarmup` (request
4100), `bwenetRequested` (request 4107, the neural bandwidth extension, which has no weights either), and two flags
(requests 4078 and 4110).

## Tables

| Table | Element | Size |
|---|---|---|
| `HIGHBAND_MEASURE` | f32 | 10 |
| `HIGHBAND_SECOND` | directory | the envelope codebooks: 4 f32 per entry, by type and layout |
| `HIGHBAND_FIRST` | directory | the level gain rows: `B` f32 per entry, by `row` |
| `HIGHBAND_LEVEL_SCALE` | f32 | by `8 type + 16 (B == 4) + 4 low` |
| `HIGHBAND_SHAPE` | f32 | 4 |
| `HIGHBAND_OUTPUT` | f32 | 2 |
| `NLSF_ORDERING4` | u8 | 4 |
| `CUTOFF_LOWPASS` | f32 | two FIRs of 3, two IIR sections of 3 (`1, a1, a2`) |
| `MERGE_ALLPASS_EVEN`, `MERGE_ALLPASS_ODD` | f32 | 3 each (`1, c1, c2`) |
| `UPSAMPLE_ALLPASS` | f32 | 2 |
| `UPSAMPLE_PHASES` | f32 | 3 x 12 |

Implementation: `internal.decoder.Highband`, `Upsampler`, `Concealment` (the slots' high-band fields and the high
band's background noise), `FrameDecoder` (gain, output stage, flush, gate and meter).
