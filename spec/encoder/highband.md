# High band (32 kHz layouts)

In the 32 kHz layouts the encoder codes the 8 to 16 kHz band parametrically: two indices per frame, an envelope index
(an order-4 spectral shape of the high band) and a level index (the high band's energy per 80-sample block relative to
the low band's). The decoder synthesizes the band from shaped noise (`../decoder/highband.md`). The encoder needs a
band split, an order-4 analysis of the high band, and a local decode of the low band (`excitation.md`) to measure the
levels against what the decoder will have.

All arithmetic is f32 in the order given; sums start at 0 and add each term after it.

## Band split

`split(x, n)` splits a block of `n` samples at 32 kHz into `n / 2` low and `n / 2` high samples at 16 kHz, with eight
words of memory:

1. The odd samples `x[2i + 1]` pass the allpass section `MERGE_ALLPASS_EVEN` (memory words 0 to 3); the even samples
   `x[2i]` pass `MERGE_ALLPASS_ODD` (words 4 to 7). A section with coefficients `(1, c1, c2)` is the three-tap FIR
   `(c2, c1, 1)` (two words of input memory) followed by the two-pole IIR `y[n] = x[n] - c1 y[n-1] - c2 y[n-2]` (two
   words of output memory): the decoder's merge sections and kernels (`../decoder/synthesis.md`).
2. With `p` the first section's output and `q` the second's: `low = (p + q) * 0.5`, `high = (p - q) * 0.5`.

The frame encoder runs the split backwards in time (`frame.md`).

## Inputs, outputs and state

Per frame: the high band of the frame (`80 B` samples, `B = N / 80` blocks: 2 or 4), the locally decoded low band
with at least 9 samples of history before it, the type, whether the frame continues the previous one, `low`, the
bitrate `R` (the packet's total bitrate, `opus-layer.md`), and the context: the parameter coder's previous second
high-band index (`parameters.md`). Outputs: the level index and the envelope index, and the frame's redundancy store
(9 floats: the 5 lags and 4 levels).

State: the high band's signal history (448 samples, initially 0).

## Envelope index

1. The signal history shifts left by `80 B` and the frame's high band is appended at `W - 80 B`, with `W = 304`
   (`B = 2`) or 448.
2. The window (`lpc.md`) of the `W` samples with the short rise, as a 10 ms (`B = 2`) or 20 ms frame, without
   lookahead (the 32-sample tail, the last 32 samples cleared).
3. The frame analysis (`lpc.md`) at order 4 with no white-noise correction and no filter gives `r[0..4]` (f64);
   `r[0] = r[0] * 0x1.00418ap+0` (f64, the f32 constant). The lags are converted to f32: `g[j] = (float) r[j]`.
4. With `E = HIGHBAND_SECOND_ENTRIES[type][low]` entries, the codebook `HIGHBAND_ENVELOPE[type][low]` (5 f32 per
   entry) and the weights: in the low-bitrate layout when the frame continues, `HIGHBAND_ENVELOPE_WEIGHTS_CONTEXT`
   of the type, row `HIGHBAND_CONTEXT_[UN]VOICED[context]` (rows of `E` f32); otherwise
   `HIGHBAND_ENVELOPE_WEIGHTS[type][low]`. The score of entry `e` is `(sum_{j<5} cb[5e + j] * g[j]) * u[e]` (the sum
   from 0, `j` ascending); the index is the first strict minimum (from `0x1.93e594p+99`).

## Level index

1. The slope: `t = (B == 4 ? 0x1.89374cp-9 : 0x1.d7dbf4p-10) * (float)(R - (B == 4 ? 5000 : 8500))`;
   `g = 1` above 80, 0 below -80, else `1 / (expf(-t) + 1)`; the exponent `xe = 1 - (1 - s) * g`, with
   `s = HIGHBAND_LEVEL_SCALE[B == 4][type][low]`.
2. Per block `j < B`: the low band's 80 samples through the 10-tap FIR `HIGHBAND_MEASURE`
   (`acc = c[k] * x[n - k] + acc`, `k` ascending from 0, reading the low band's history) and their energy `El[j]`
   (`v * v + acc`); the block's high band (in the signal history, reading its history) through the 4-tap FIR
   `HIGHBAND_SHAPE` the same way, and its energy `Eh[j]`. `mean = (sum El) / B` (the sum in block order).
3. Per block:

       k     = bits(mean / (El[j] + 0x1.197998p-40)) - 1064866805            (integer)
       El'   = El[j] * float(trunc32((xe * (float) k) + 0x1.fbc4ap+29))     (El[j] times (mean / El[j])^xe)
       ratio = min(Eh[j] / (El' + 0x1.b7cdfep-34), 0x1.c9089p+2)
       lev[j] = (powf(ratio, 0x1.99999ap-3) + -1) / 0x1.99999ap-3

   The decoder inverts this level with `min(powf(G * 0.2 + 1, 5), 2)` (`../decoder/highband.md`).
4. Over the `HIGHBAND_FIRST_ENTRIES[layout]` entries of the layout `16 [B == 4] + 8 type + 4 low`, with the gains
   `HIGHBAND_LEVELS[layout]` (`B` f32 per entry) and the rates `HIGHBAND_LEVEL_RATES[layout]` (1 f32 per entry):
   `J_e = sum_{j<B} (gain[e][j] - lev[j])^2 + rate[e]` (the squares summed from 0, the rate added last); the index is
   the first strict minimum.

## Redundancy store

In the main encoder's plain mode the five lags `g` and four levels are written to the frame's redundancy store. With
`B = 2` the last two level slots hold samples 2 and 3 of the last block's high band after `HIGHBAND_SHAPE` (the scratch
values of the block filter); nothing reads them in the main encoder.

The store serves the secondary (RED) encoder of the reference codec, which can reuse the high band of the main
encoding instead of measuring it (`settings.md`, request 4084): in that mode the lags and levels are read from the
store and the history is not updated. The reference implementation does not implement the RED encoder.

## Tables

| Table | Type and size | Content |
|---|---|---|
| `MERGE_ALLPASS_EVEN`, `MERGE_ALLPASS_ODD` | 3 f32 each | the band split's allpass sections (the decoder's merge) |
| `HIGHBAND_SECOND_ENTRIES` | s16 `[type][low]` | envelope codebook sizes |
| `HIGHBAND_ENVELOPE` | pointers `[type][low]` to 5-f32 entries | envelope codebooks |
| `HIGHBAND_ENVELOPE_WEIGHTS` | pointers `[type][low]` to f32 per entry | envelope score weights |
| `HIGHBAND_ENVELOPE_WEIGHTS_CONTEXT` | pointers `[type]` to rows of f32 | context-dependent weights (low bitrate) |
| `HIGHBAND_CONTEXT_VOICED`, `HIGHBAND_CONTEXT_UNVOICED` | s8 | context row of each previous index (the decoder's) |
| `HIGHBAND_FIRST_ENTRIES` | i32 by layout | level codebook sizes |
| `HIGHBAND_LEVELS` | pointers by layout to `B` f32 per entry | level codebooks (the decoder's gain rows) |
| `HIGHBAND_LEVEL_RATES` | pointers by layout to f32 per entry | level rates |
| `HIGHBAND_LEVEL_SCALE` | f32 by layout | the level exponent's scale (the decoder's) |
| `HIGHBAND_MEASURE` | 10 f32 | low-band measuring FIR (the decoder's) |
| `HIGHBAND_SHAPE` | 4 f32 | high-band shaping FIR (the decoder's) |

Implementation: `internal.encoder.HighbandAnalysis`, `FrameEncoder.encodeHighband`.
