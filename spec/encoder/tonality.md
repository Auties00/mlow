# Tonality analysis

The packet layer runs libopus's tonality analysis (`run_analysis`, with `tonality_analysis` and `tonality_get_info`)
at complexity 7 and above when the input rate is at least 16 kHz (`opus-layer.md`). In MLow mode only one of its
results is used: the activity probability, which with the packet's energy gives the voice detector its verdict
(`opus-layer.md`, `vad.md`). The analysis must still be computed exactly, because its state carries from packet to
packet.

The algorithm is that of libopus 1.3's `analysis.c` and `mlp.c`. This document lists every difference from libopus
1.6.1 (the version whose port the reference implementation adapts) and the precision rules; everything not listed
follows libopus, each expression in libopus's order, in IEEE single precision without fused operations.

## Inputs, outputs and state

- Inputs: the packet's 16-bit samples at the input rate (8 to 48 kHz; the analysis runs at 16 kHz and up),
  `analysis_size = frame_size` (no lookahead), the downmix selector `c2 = -2` (the sum of every channel, scaled by
  `1 / C`), the input's `C` channels, and the effective bit depth `min(16, lsbDepth)`.
- Output (libopus's `AnalysisInfo`): valid flag, tonality, tonality slope, noisiness, activity, music probability and
  its minimum and maximum over the lookahead, bandwidth (a band count 0 to 20), activity probability, maximum pitch
  ratio, and 19 bytes of leak boost.
- State: libopus's `TonalityAnalysisState`: the 240-bin phase history (angle, first and second differences), the
  720-sample input memory and its fill, the previous band tonalities and tonality, the previous bandwidth, the band
  energies and log energies of the last 8 windows, the band energy trackers (low, high, mean), the 32-value MFCC
  memory, the cepstral mean and standard deviation, the energy tracker, the counters, the analysis offset, the ring
  positions, the high-pass energy accumulator, the initialized flag, the 32-value GRU state, the downmix filter
  state, and the ring of 100 results.

A reset (libopus's `tonality_analysis_reset`) clears the state from the phase history on; it runs when the analysis
is skipped after having been initialized.

## Differences from libopus 1.6.1

- **Input scale.** The downmix gives `(float) s16` sums scaled by `2^-15` (by `2^-15 / channels` for `c2 = -2`, by
  `2^-16` for `c2 >= 0`): the analysis runs on unit-scale samples. Band energies are not scaled by `SCALE_ENER`, and
  the 48 kHz decimator's high-band energy is returned unscaled.
- **Digital silence.** When the buffered window's largest magnitude is at most `1 / 2^lsbDepth`, the result two
  places back in the ring is copied (libopus 1.3's rule).
- **Arctangent.** libopus 1.3's `fast_atan2f`, with coefficients `0x1.b9f00ap-2`, `0x1.5b6242p-1`, `0x1.6012cap-4`,
  `pi/2` as `0x1.921fb6p+0`, and zero where `x^2 + y^2 < 1e-18`. `float2int` is `lrintf` (`../math.md`).
- **Bandwidth.** `noise_floor = (0x1.2ad81ap-11 / 2^(max(lsbDepth, 8) - 8))^2` (5.7e-4); a band counts when
  `E * 1e9 > maxE` and `Em > 3 noise_floor width || E > noise_floor width`. At 48 kHz the band above 12 kHz uses
  `E = hp_ener / 3600` and `Em > 3 ratio noise_floor 160 || E > ratio noise_floor 160`, with `ratio` 10 after a
  bandwidth of 20, else 30. The bandwidth is 20 for the first three windows (`count <= 2`).
- **Stationarity.** `min(0x1.fae148p-1, L1 / (float) sqrt((double)(8 L2) + 1e-15))` (0.99).
- **Band tonality comparison.** `highE > lowE + 7.5` is compared in double precision.
- **Leak boost.** `min(255, trunc32(floor((double)(64 boost) + 0.5)))`, stored as a byte; an out-of-range conversion
  gives `INT_MIN`, stored as 0.
- **Logarithms.** The natural logarithm of `E + 1e-10` promoted to double, and the loudness's `log10`, are musl's
  FreeBSD-derived f64 functions (`../math.md`): `log` as in musl 1.1.19 (before musl took Arm's version), `log10` as in
  musl 1.2.6. Java's `StrictMath` gives other results.
- **FFT.** The 480-point KISS FFT of the CELT mode, with the reference codec's twiddles (`CELT_FFT_TWIDDLES`, which
  differ from libopus's static tables in their last bits) and its scale `0x1.11110ep-9` (the rounded `1/480` is
  `0x1.111112p-9`).
- **Result.** `tonality_get_info` is libopus 1.3.1's: the window at the read position (the next one for packets over
  20 ms); the bandwidth widened over up to 3 windows after and 6 in all; the tonality `max(average, max - 0.2)` over up
  to 4 windows; the music probability averaged over the windows after the frame, weighted by
  `max(0.1, activity probability)`, with its minimum and maximum bounds; and the correction from up to 15 past windows
  below 10 windows of lookahead.

## The network

The network is libopus's (dense 25 -> 32 with tanh, GRU 32 -> 24, dense 24 -> 2 with sigmoid), its weights equal to
libopus's, scaled by `2^-7`. Its arithmetic:

- `tansig_approx(x)`: 1 for `x >= 8` or NaN, -1 for `x <= -8`; otherwise, with `a = |x|`,
  `i = trunc32(floorf(a * 25 + 0.5))` (f32), `r = (float) i * -0x1.47ae14p-5 + a`, `y = ANALYSIS_TANSIG[i]`,
  `y = r * (1 - y * y) * (1 - y * r) + y` (products left to right), and the sign of `x` restored.
- the sigmoid is `0.5 + 0.5 tansig(0.5 x)` after the `2^-7` scaling;
- the GRU's candidate state sums `w * (state[j] * r[j])`.

## Tables

| Table | Type and size | Content |
|---|---|---|
| `ANALYSIS_TANSIG` | 201 f32 | `tanh` at steps of 0.04 |
| `ANALYSIS_WINDOW` | 240 f32 | the analysis window |
| `ANALYSIS_TBANDS` | 19 i32 | the band edges |
| `ANALYSIS_DCT` | 128 f32 | the 8 x 16 DCT |
| `ANALYSIS_STD_BIAS` | 9 f32 | the standard deviation biases |
| network weights | libopus's `mlp_data.c` | equal to libopus's |

Implementation: `internal.encoder.TonalityAnalysis`, `AnalysisMlpData`, `internal.math.MuslLog`.
