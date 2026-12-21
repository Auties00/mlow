# Arithmetic, libm, FFTs and fixed-point pieces

MLow is a floating-point codec with a few fixed-point islands taken from SILK. Bit-exactness depends on three things
this document pins down: the conversions and roundings, the exact libm (musl's, not the platform's), and the FFTs.
The arithmetic conventions themselves (f32 by default, no fused operations, written association) are in `README.md`.

## Conversions and rounding

| Name | Definition | Used by |
|---|---|---|
| `trunc32(x)` | `x` truncated toward zero when `|x| < 2^31` (f32 or f64 argument), else `INT_MIN`; NaN gives `INT_MIN` | every float-to-integer conversion |
| `roundf(x)` | `y = x + copysign(0x1.fffffep-2, x)` in f32, then `y` with its fraction bits cleared (truncation toward zero; a zero keeps its sign; `|y| >= 2^23` is returned as is) | NLSF to Q15, LSF quantization, pitch blocks, harmonic postfilter lag, concealment, rate split |
| `lrintf(x)` | nearest integer, ties to even, then `trunc32` (so `INT_MIN` out of range and for NaN) | the packet layer's 16-bit conversions, the tonality analysis |
| `sqrtf(x)` | correctly rounded f32 square root | everywhere |
| `floor`, `ceil` | exact | pitch search |

`roundf` rounds halves away from zero, as C's `roundf` does. `0x1.fffffep-2` is the largest f32 below one half: adding
it, rather than one half, keeps `0.49999997` from rounding up, and the f32 rounding of the sum carries exact halves
up (`0.5 + 0x1.fffffep-2` rounds to 1).

### 16-bit conversions

- **MLow's float to 16 bits** (the decoder's output stage and the resampler's input): `x * 32767` (the f32
  `0x1.fffcp+14`), clamped to `[-32767, 32767]`, then truncated toward zero. The full-scale negative value is -32767.
- **The packet layer's float to 16 bits** (decoder output, encoder input of the MLow path): `lrintf(clamp(32768 x,
  -32768, 32767))`, clamping with `x > -32768 ? x : -32768` then `x < 32767 ? x : 32767` (the bound `0x1.fffcp+14`),
  so NaN becomes -32768.
- **16 bits to float**: `s * 2^-15` (exact).

### The bit-pattern exponential and logarithm

Several stages evaluate a power of a number through the bit pattern of an f32, the integer reinterpretation that makes
`bits(x)` an approximate `2^23 (log2 x + 127)`:

- **exponential**: `float(trunc32(u))` with `u = c * v + 0x1.fbc4ap+29` approximates `2^(c v / 2^23)`. The constant
  `0x1.fbc4ap+29 = 1064866816` is `127 * 2^23 - 486400`, a bias that centres the error. The decoder's subframe gain
  uses `c = 0x1.a76c0cp+24` (`2^23 log2 10`) with `v` a level in decibels times 0.1, which gives `10^v`
  (`decoder/excitation.md`).
- **power by the pattern**: `float(trunc32(s * (float)(bits(x) - 1064866805) + 0x1.fbc4ap+29))` approximates
  `x^s`; the high band's levels use it in the decoder and the encoder (`decoder/highband.md`,
  `encoder/highband.md`).

The conversion is `trunc32`, so an argument out of range gives `INT_MIN`, whose pattern is `-0.0`.

## libm

The codec's transcendental functions are musl's (libm of musl 1.2.x, the round-to-nearest build without the
`TOINT_INTRINSICS` option, so `POWF_SCALE` is 1), with the exceptions below. Platform functions (Java's `StrictMath`,
glibc, a CPU's instructions) give different results in the last bit for some arguments, and those differences
propagate; a bit-exact implementation ports these functions.

| Function | Precision | musl source | Used by |
|---|---|---|---|
| `expf` | f32 in, f64 inside | `expf.c` with `exp2f_data.c` (Arm optimized routines, `N = 32`) | logistic functions of the decoder's excitation and concealment, encoder gains and high band |
| `logf` | f32, f64 inside | `logf.c`, `logf_data.c` (Arm) | excitation gain shaping, encoder pitch harmonic measure, voicing decision, pulse cost |
| `log2f` | f32, f64 inside | `log2f.c`, `log2f_data.c` (Arm) | the decoder's voicing weight, symbol costs, LSF rate-distortion cost |
| `powf` | f32, f64 inside | `powf.c`, `powf_data.c` with `exp2f_data.c` (Arm) | concealment, long-term gains, high-band levels, pulse budgets |
| `log10f` | f32 | `log10f.c` (FreeBSD msun, single precision) | concealment fade-back, encoder gain indices |
| `sinf`, `cosf` | f32, f64 kernels | `sinf.c`, `cosf.c`, `__sindf.c`, `__cosdf.c`, `__rem_pio2f.c` (FreeBSD msun) | LSF quantization weights, the excitation search's window |
| `tanhf` | f32 | `tanhf.c` with `expm1f.c` (FreeBSD msun) | the encoder's voicing decision |
| `exp` | f64 | `exp.c`, `exp_data.c` (Arm, `N = 128`) | CELT's `celt_exp2(x)`, computed as `(float) exp(x * ln 2)` |
| `cos` | f64 | `cos.c`, `__cos.c`, `__sin.c`, `__rem_pio2.c` (FreeBSD msun) | CELT's `celt_cos_norm(x)`, computed as `(float) cos((double)(x * 0x1.921fb6p+0))` with the product in f32 |
| `log` | f64 | musl 1.1.19's `log.c` (FreeBSD msun `e_log.c`), not the Arm version of later musl | the tonality analysis |
| `log10` | f64 | `log10.c` (FreeBSD msun `e_log10.c`) | the tonality analysis's loudness |

The data tables of the Arm routines (`exp2f`'s 32 entries, `logf`'s and `log2f`'s 16, `powf`'s own copy of the
`log2` table, `exp`'s 128 pairs) are musl's; the reference codec ships them with its static data and the Java port
checks that the copies are equal.

Every libm call in the codec is listed in the stage documents at its use, with its argument expression.

## FFTs

### PFFFT

Real FFTs of the MLow stages are PFFFT's scalar path (Julien Pommier's PFFFT, the `PFFFT_SIMD_DISABLE` build, itself
FFTPACK's real transforms): `rffti1_ps` for the setup, `rfftf1_ps` and `rfftb1_ps` with the radix-2, 3, 4 and 5
butterflies, and `pffft_zreorder` to the ordered layout. The transforms are unnormalized.

| Size | Factors | Direction | Used by |
|---|---|---|---|
| 32 | 2, 4, 4 | forward | the decoder's LPC postfilter (`decoder/postfilter.md`) |
| 512 | as PFFFT factors it | forward | the encoder's frame LPC analysis (`encoder/lpc.md`) |
| 576 | as PFFFT factors it | forward and backward | the encoder's subframe autocorrelation (`encoder/lpc.md`) |

- **Ordered layout** of a forward transform of size `n`: `X[0]` the DC term, `X[1]` the Nyquist term, then
  `X[2k], X[2k+1]` the real and imaginary parts of bin `k` for `k = 1 .. n/2 - 1`. The backward transform takes the
  same layout.
- **Twiddles** (`rffti1_ps`): with `argh = (float)(2 pi / n)` and, per factor, `argld = ld * argh` in f32 (`ld` an
  integer), each twiddle is `(float) cos((double)(fi * argld))` and `(float) sin((double)(fi * argld))` with the
  product `fi * argld` in f32 and the cosine and sine in f64. The reference codec builds these tables once at start-up;
  they equal this computation.
- The scalar butterflies compute in f32 in FFTPACK's order of operations; an implementation must follow it.

### KISS FFT

The packet layer's tonality analysis and the CELT decoder use the CELT mode's complex FFT (libopus's KISS FFT,
480 points at 48 kHz, with its sub-FFTs of 240, 120 and 60 points for the MDCT). Two details differ from libopus's
static mode tables:

- the twiddles are the reference codec's own: 3 of the 480 FFT twiddles and 1017 of the 1800 MDCT twiddles differ in
  their last bits from libopus 1.6.1's static tables. They are part of the codec's static data (`tables.md`,
  `CELT_FFT_TWIDDLES` and `CELT_MDCT_TWIDDLES`);
- the forward transform's scale is `0x1.11110ep-9`, not the rounded `1/480` (`0x1.111112p-9`); only the tonality
  analysis uses the forward transform.

## Fixed-point pieces

These pieces are SILK's integer code inside the float codec. They are exact once ported; the float conversions
around them are specified where they are used.

| Piece | Origin | Differences | Used by |
|---|---|---|---|
| NLSF to LPC | SILK's `silk_NLSF2A` | stops at the Q17 polynomial coefficients: no fit to Q12, no stabilization; any even order up to 16, the cosines of orders 16 and 10 ordered as SILK does and of other orders by `NLSF_ORDERING4` | `decoder/lpc.md`, `decoder/highband.md` |
| LPC to NLSF | SILK's `silk_A2NLSF` with `silk_bwexpander_32` | `SMLAWW` and `SMULWW` in their 32-bit forms (below), the cosine grid `NLSF_COS`, an unsigned magnitude test in the interpolation | `encoder/lsf.md` |
| Resampler | SILK's `silk_resampler` (`resampler.c`, `resampler_private_*.c`, `resampler_rom.c`), scalar | the decoder side also takes 32 kHz input, and the encoder side also produces 32 kHz output; SILK's `rateID` maps 32 kHz to the 16 kHz row or column of the delay tables | `decoder/output.md`, `decoder/highband.md`, `encoder/frame.md`, `encoder/vad.md` |
| Voice detector | SILK's `silk_VAD_GetSA_Q8` with `ana_filt_bank_1`, `lin2log`, `sigm_Q15`, `SQRT_APPROX` | other filter-bank coefficients, a tunable low-band high-pass and noise adaptation, another activity mapping | `encoder/vad.md` |
| Noise generator | SILK's random generator, `s = 196314165 s + 907633515` (wrapping) | values are `(float) s * 0x1.bd4d5ep-31`; four values per step in blocks (`decoder/synthesis.md`) | the decoder's noise excitation, high band, comfort noise |
| Range coder | RFC 6716 sections 4.1 and 5.1 | none | `bitstream.md` |

### SILK multiply helpers in their 32-bit forms

The codec's `silk_A2NLSF` and `silk_bwexpander_32` compute SILK's `SMLAWW` and `SMULWW` without 64-bit products. For
a 32-bit `v`, let `lo(v)` be its low 16 bits sign extended and `hi(v) = ((v >> 15) + 1) >> 1`, its high half rounded,
so that `v = hi(v) 2^16 + lo(v)`.

- The polynomial evaluation of `A2NLSF`, at a grid point `x` (Q12): with `c = x << 4`, each Horner step is
  `y = p[n] + (((y >> 16) * lo(c) + y * hi(c)) + (((y & 0xffff) * lo(c)) >> 16))`, in that grouping, wrapping.
- The bandwidth expansion multiplies each coefficient `a` by the chirp `g` (Q16) as
  `((lo(a) * (g & 0xffff)) >> 16) + lo(a) * (g >> 16) + hi(a) * g`, and advances the chirp as
  `g = ((((g * (g0 - 65536)) >> 15) + 1) >> 1) + g`, where `g0` is the initial chirp (SILK's `chirp_minus_one_Q16`
  is taken once, before the loop).
- The interpolation between grid points tests `|ylo| < 65536` as an unsigned comparison.
