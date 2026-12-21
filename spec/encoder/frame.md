# The MLow encoder and its frame encoder

The MLow encoder codes one packet of 10, 20, 60 or 120 ms: it runs the voice detector, splits the bitrate between
primary data and in-band redundancy, picks the layout, runs the frame encoder and builds the TOC byte. The frame
encoder converts the input to the internal rate, splits it into bands in the 32 kHz layouts, codes the previous
packet's redundancy, then analyses, quantizes and codes each frame.

## The MLow encoder (one packet)

Inputs: the packet's 16-bit samples at the input rate `Fs`, one or two channels interleaved, the encoder control
(`opus-layer.md`), the tonality analysis's activity verdict, and the range encoder. Outputs: the TOC byte and the
payload length.

State: the maximum internal rate `Rmax` (initially 48000), the voice detector (`vad.md`) with the DTX state and the
comfort-noise store, the voice detector's resampler (cleared), the frame encoder of each coded channel, the coded
channels of the last packet (initially 0), and the narrowing flag (initially off). Two input channels are coded as
one or two channels (below, "Two input channels"); this section describes one.

1. **Internal rate**: `f_int = 32000` when `min(Rmax, Fs) > 16000`, else 16000. 24 kHz input is therefore coded in a
   32 kHz layout.
2. **Checks**: the duration `D` must be 10, 20, 60 or 120 ms (else error -103); the input must have one or two
   channels and at most as many coded channels (else -111); the sample count per channel must be `D * Fs / 1000`
   (else -101).
3. **Voice detector** (`vad.md`) on `C` chunks: 1 for 10 and 20 ms packets, 3 for 60 ms, 6 for 120 ms; a chunk is
   `n / C` input samples. With `Fs <= 16000` the detector runs on the input samples at `Fs`. Above 16 kHz each chunk
   is first resampled to 16 kHz by SILK's resampler (`../math.md`), initialized from `Fs` to 16000 whenever its rate
   pair differs. The detector's duration argument is `(n / C) * C * 1000 / Fs` milliseconds.
4. **Rate split** (`rate.md`): the primary bitrate `R_p` and the FEC bitrate `R_f`.
5. **Layout** (`rate.md`): `low = (R_p <= trunc32(THRESHOLDS[f_int > 16000][d]))`, `d` = 0, 1, 2, 3 for
   10, 20, 60, 120 ms.
6. **Frame encoder** (below). It runs for every packet, DTX packets included.
7. **TOC** (`parameters.md`): a DTX packet without comfort-noise update gets a TOC carrying only the low-bitrate,
   rate and duration bits, and no payload. Otherwise the TOC carries the comfort-noise flag (the packet is DTX), the
   speech flag (a chunk is active or in hangover), the activity flag (a chunk is active), the low-bitrate flag, the
   rate, the duration and the redundancy flag.
8. **Rate limit**: `Rmax` becomes the control's maximum internal rate (set by requests 4004 and 4008, initially the
   input rate), unless the packet had an active chunk and request 4076 is set, in which case `Rmax` keeps its value.

## Two input channels

With two input channels `l` and `r` and two coded channels asked (the control's, `opus-layer.md`), the MLow encoder
first decides the packet's coded channels from the control's bitrate `R` and the last packet's coded channels `k`:

- `R <= 17999`: one channel when `k = 1`, when `R < 14001`, or when the narrowing flag is on; otherwise two, the
  packet narrowing.
- `R > 17999`: two when `k != 1`; with `k = 1`, two above 22000, the packet widening, and one up to 22000.

A packet of one coded channel codes the mix `m[n] = (l[n] + r[n] + 1) / 2` (the quotient truncated toward zero) as
the mono input of the section above, with the first channel's frame encoder.

A packet of two coded channels:

1. **Copy.** When `k = 1`, the second channel's encoder becomes a byte copy of the first's whole state, before the
   packet is coded. The copy includes the subframe encoder's pointer to its noise-feedback output (`excitation.md`):
   from then on, until the encoder is reset, the second channel's subframe encoder reads and writes the first
   channel's noise-feedback buffer, and the first channel's sees the second's writes. (Its own memory of the last 16
   samples, which the filter's memory comes from, stays its own.)
2. **Voice detector** on the mix `m` (as step 3 above). The DTX state is then cleared and the hangover restarts at
   the full hangover setting: a packet of two coded channels is never DTX.
3. **Rate**: the control's bitrate becomes `R / 2` (integer division); the rate split (`rate.md`) and the layout
   decision run once, for both channels.
4. **First channel**: its input is `l`, or when narrowing `l w + (1 - w) r` with `w` from 1 down by `0.5 / n` per
   sample (`mlow_stereo_narrow`), or when widening with `w` from 0.5 up by `0.5 / n` (`mlow_stereo_widen`),
   computed in f32 (`(l * w) + ((1 - w) * r)`, `w = step + w` after each sample), truncated to an integer and
   wrapped to 16 bits. The narrowing flag turns off unless narrowing. The first channel's frame encoder codes it.
5. **Second channel**: its input is `r`, or when narrowing the same expression with `w` from 0 up by `0.5 / n`, or
   when widening from 0.5 down by `0.5 / n`. Narrowing turns the narrowing flag on. The second channel's frame
   encoder codes it into the same range encoder, after the first.
6. **TOC** as step 7 above (never the DTX form), with bit 0 set; the redundancy flag is the second channel's.
7. The control's bitrate, primary bitrate and FEC bitrate are doubled back.

Both channels share the encoder control: the previous internal rate the first channel's frame encoder writes is the
one the second reads, so only the first clears its band split history on a change of internal rate. They also share
the voice detector and the comfort-noise store: each channel's first frame may be stored, in turn, and a later
comfort-noise update chooses among the frames both stored. After the packet, `k` becomes its coded channels and
step 8 applies.

## The frame encoder (one packet)

### Packet layout

- `F = C` frames. Frame duration 10 ms in a 10 ms packet, else 20 ms; frame length `N = 16 * frameMs` (160 or 320
  at 16 kHz). Subframe length `L = 160` when `low`, else 80; `S = N / L` subframes; `L / 40` pitch blocks per
  subframe; `N / 80` high-band blocks of 80 samples.
- The complexity parameters come from request 4010 (`settings.md`, complexity levels): the LSF survivors, the
  interpolation retry, the noise-feedback switch, the pulse budget per 320 samples, the analysis order `P` (10 to
  32), the analysis filter's `taps` (5 to 17) and its kernel.

### State kept between packets

| State | Initial value |
|---|---|
| input resampler to the internal rate | cleared |
| input high-pass coefficients, the cutoff they were designed for, four words of memory | 35 Hz, memory 0 |
| the last 64 input samples at 32 kHz (band split history) | 0 |
| the high band at 16 kHz: 32 samples of the previous packet, then the packet but its last 32 samples | 0 |
| the analysis buffer's history, 144 samples at 16 kHz | 0 |
| the subframe autocorrelation's 576-sample signal state (`lpc.md`) | 0 |
| the residual buffer: 332 samples of history, a frame, 7 of lookahead | 0 |
| the last odd subframe's autocorrelation (wideband) | 0 |
| the subframe autocorrelations of each frame slot (4 subframes of 34 values per frame slot, 6 slots) | 0 |
| the pitch search state (`pitch.md`) | see there |
| the voicing state: smoothed measure, last lag value, two smoothed band sums | 0 |
| the bit-rate feedback (`rate.md`) | deviations 0, factors 1 |
| the parameter coder's prediction state (`parameters.md`) | see there |
| the subframe encoder's state (`excitation.md`) | see there |
| the frames stored for redundancy with their high-band indices, and the pending flag | cleared, off |
| the last packet's low-bitrate flag, internal rate, duration, and its last frame's voiced flag | 0 |
| the high band's analysis state (`highband.md`) | 0 |

### 1. In-band redundancy of the previous packet

When frames of the previous packet were stored for redundancy (the pending flag), this packet has an active chunk,
and its low-bitrate flag, internal rate and duration equal the previous packet's, every stored frame `f` is coded
first, in order, by the parameter coder (`parameters.md`): as active, not comfort noise, continuing when its type
equals the type of the stored frame before it and `f > 0` (the type before the first is 0), with the first-frame flag
`f == 0` and the previous voiced flag "the previous stored frame's type is not 0"; in the 32 kHz layouts its stored
high-band indices follow. The packet's redundancy flag is then set.

The redundancy's bits per frame are `((float) tell - (float) tell0) / (float) F`, `tell0` the range encoder's
`ec_tell` at the packet's start (0 when no redundancy is coded). The pending flag is then cleared, whether or not the
stored frames were coded: redundancy only ever carries the frames of the packet just before.

### 2. Input high-pass design

When request 4052 is positive and differs from the cutoff the filter was designed for, the filter is redesigned for
`w = max((float) cutoff, 5) / 16000`; a new encoder's filter is designed for `w = 0x1.1eb852p-9` (35 Hz). The cutoff
in use then becomes request 4052, so 0 turns the filter off. The design, in f32 in this order:

    b0 = 1, b2 = 1
    u  = w * 0x1.41b2f8p-1
    b1 = ((u * -0.5) * u + 1) * -2
    q  = (-0x1.17489p+2 * w) + ((0x1.0e23acp+3 * w) * w)
    a2 = ((q + q) + q * q) + 1
    r  = ((0x1.74ff08p-1 * w) + ((0x1.e776fep-2 * w) * w)) * 0x1.921fb6p+2
    a1 = (q + 1) * (((r * -0.5) * r + 1) * -2)
    g  = (a2 + (1 - a1)) / ((1 - b1) + b2)
    b_k = g * b_k    for k = 0, 1, 2

The filter is the three-tap FIR `(b0, b1, b2)` followed by the two-pole IIR `y[n] = x[n] - a1 y[n-1] - a2 y[n-2]`,
the decoder's kernels with their block structure (`../decoder/synthesis.md`), each with two samples of memory.

### 3. Conversion to the internal rate

The packet's samples are converted to float as `x * 2^-15`: directly when `Fs` equals the internal rate, else after
SILK's resampler from `Fs` to the internal rate (re-initialized whenever its rate pair changes; it produces 32 kHz on
its 16 kHz delay column). `M` is the packet's sample count at the internal rate and `M16` at 16 kHz.

The analysis buffer holds the 144-sample history, then the packet's 16 kHz signal from index 144:

- **16 kHz**: the converted packet, high-passed when the cutoff is positive (the whole packet through the FIR, then
  the IIR), else copied.
- **32 kHz**: the low band of the band split (below).

### 4. Band split (32 kHz layouts)

The packet is split into a low and a high band at 16 kHz backwards in time, with the split filter of `highband.md`,
whose eight words of memory are cleared for every packet:

1. When the internal rate differs from the previous packet's, the 64-sample split history is cleared.
2. The packet's 320-sample blocks, from the last to the first, each reversed in time, pass through the split; the low
   outputs fill the analysis buffer from index 144 onward and the high outputs the high-band buffer from index 0, 160
   samples per block.
3. The split history (the previous packet's last 64 samples), reversed, passes through the split: its 32 low outputs
   follow in the analysis buffer, its 32 high outputs go to a scratch area. The history becomes the packet's last 64
   samples.
4. The low band's `M/2 + 32` samples from index 144 are reversed in place, so that the analysis buffer holds the
   history, 32 samples of the previous packet, then the packet. The high band's `M/2 - 32` samples from index 32 are
   reversed in place, and its first 32 samples are the scratch outputs reversed: the high band holds 32 samples of the
   previous packet, then the packet less its last 32 samples.
5. When the cutoff is positive the low band is high-passed frame by frame (the `N` samples from index `144 + f N`,
   through the FIR into a scratch buffer, then the IIR back; the frame-sized calls matter to the IIR's four-sample
   blocks), then its last 32 samples (from index `144 + M/2`) with a copy of the filter's memory, so that the filter
   continues from the end of the last frame in the next packet.

The frames then start 32 samples later than at 16 kHz: `lookahead = 32` at 32 kHz, 0 at 16 kHz.

### 5. Per frame

Frames are coded in order, `f = 0..F-1`. Frame `f` starts at index `s_f = 112 + lookahead + f N` of the analysis
buffer, 32 samples before the corresponding input sample of the packet. `last = F - 1`.

1. The frame's parameter record is cleared and its high-band indices are 0. When `R_f > 0` and `R_f != R_p`, the
   redundancy slot of frame `f` and its high-band indices are cleared too.
2. **Energy**: `E_f = sum_n x[s_f + n]^2` over the frame.
3. **Frame LPC** (`lpc.md`): the window of `W = 448` samples (304 in 10 ms packets) that ends 64 samples after the
   frame, from `w_f = s_f + N + 64 - W`, with the short rise, and with the 64-sample tail unless `f` is the last
   frame (then the 32-sample tail and the last 32 samples cleared). The frame analysis at order 16 with the
   white-noise correction `0x1.0c6f7ap-21` gives the frame filter, its autocorrelation and the 257-bin power
   spectrum. The filter is bandwidth expanded: `a[k] = c_k * a[k]` for `k = 1..16`, with `c_1 = 0x1.ff3b64p-1` and
   `c_{k+1} = c_k * 0x1.ff3b64p-1`.
4. **Subframe autocorrelations** (`lpc.md`), with `lag0 = W - N - 32`:
   - low bitrate: for each subframe `s`, the subframe autocorrelation of the `L + 32` samples from
     `w_f + s L + lag0`, 33 lags;
   - wideband: for each odd subframe `s`, the subframe autocorrelation of the 192 samples from
     `w_f + (s - 1) 80 + lag0` with `P | 1` lags; the even subframe `s - 1` takes `(R_s[k] + R_prev[k]) * 0.5` for
     `k < P`, `R_prev` the last odd subframe's autocorrelation (that of the previous frame, or of the previous packet,
     for `s = 1`); `R_prev` then takes `R_s[0..P]`.
   - The call for the packet's last subframe is marked last (its window drops the lookahead).
   - Lag `P` of an even subframe is not written: it keeps the value its frame slot held from an earlier packet (0
     initially), and the weighting filter of `excitation.md` reads it.
5. **Subframe analysis filters**: each subframe's filter is the emphasized LPC (`lpc.md`) of its autocorrelation with
   emphasis `-0x1.a3d70ap-1` and `taps` lags: a filter of order `taps - 1`.
6. **Residual**: the residual buffer shifts left by `N`; each subframe's residual is its filter's analysis FIR
   (`lpc.md`, the complexity's kernel) over its `L` samples; the 7 samples after the frame pass the last subframe's
   filter as lookahead.
7. **Pitch search** (`pitch.md`): the frame's lag values are cleared, then the search runs on the residual (332
   samples before the frame, the frame, 7 after) with the frame's power spectrum. It is active when a chunk of the
   packet is active or in hangover.
8. **Voicing decision** (`pitch.md`): the voicing measure and the voiced flag; a frame that is not voiced has its
   lag values zeroed.
9. **Residual energies**: `e_s = sum r[n]^2` over each subframe of the residual.
10. **Subframe encoder** (`excitation.md`). The frame continues the previous one when its voiced flag equals that of
    the frame before it in the packet (0 before the first) and `f > 0`. The subframe encoder quantizes the LSFs
    (`lsf.md`), searches the excitation and, in the 32 kHz layouts, chooses the high-band indices (`highband.md`).
11. **Pitch state**: unless the frame is voiced and not the last of the packet, the pitch search's previous coarse
    lag and previous lag are reset to -1. A packet's first frame therefore never continues a pitch contour.
12. **Comfort-noise store** (the MLow encoder's, kept with the DTX state: three slots of a record, an energy, a
    low-bitrate flag and two high-band indices, and the last slot written; energies `FLT_MAX` and last slot 0
    initially): when `f = 0`, the frame is not voiced and chunk 0 is inactive or in hangover, the next slot
    (`(last + 1) mod 3`) takes the frame's record, the energy `E_f`, the low-bitrate flag and the high-band indices.
13. **Coding**:
    - In a packet that is not DTX, the frame is coded (`parameters.md`): active when a chunk is active or in
      hangover, continuing as above, with the first-frame flag and the previous frame's voiced flag; in the 32 kHz
      layouts its high-band indices follow. When `R_f > 0` and a chunk is active or in hangover, the frame is stored
      for redundancy: the whole record when `R_f == R_p`; otherwise its type, 17 LSF indices, interpolation index,
      contour, lags, energy indices and gains go on top of the redundant copy's pulses, gain and long-term indices
      that the subframe encoder wrote. The high-band indices are stored too, and the pending flag is set.
    - In a DTX packet with a comfort-noise update, the first frame codes the stored slot of lowest energy among those
      stored with the packet's low-bitrate flag (energy strictly below `FLT_MAX`; on equal energies the earlier
      slot) as a comfort-noise frame: not active, not continuing, not a later frame; at 32 kHz its stored high-band
      indices follow. When no slot qualifies, an empty record and indices 0 are coded; this cannot happen with
      finite input, since the packet's first frame was just stored.
    - Otherwise (a DTX packet without update, or the later frames of a comfort-noise packet) nothing is coded, and
      the parameter coder's previous high-band index takes the frame's second high-band index.
14. **Bit-rate feedback** (`rate.md`) after every frame, with the frame's bits `(float) tell - (float) tell_before`
    (the range encoder's `ec_tell` around the frame's coding, 0 when nothing was coded), the redundancy's bits per
    frame, and the frame duration.
15. The history for the next packet becomes the 144 samples of the analysis buffer from index `M16`: at 16 kHz the
    packet's last 144 samples, at 32 kHz the 144 low-band samples ending 32 before the packet's end (the next packet's
    band split rebuilds those 32).

After the frames the packet's duration, internal rate, low-bitrate flag and the last frame's voiced flag are kept.

## Precision

Everything here is f32 except the resampler and the voice detector (fixed point) and the f64 parts of the LPC
analysis (`lpc.md`). Energies are summed in ascending order from 0 as `x * x + acc`.

## Tables

`THRESHOLDS`: 8 f32, `[rate][duration]`, rate 0 for 16 kHz and 1 for 32 kHz, duration 10, 20, 60,
120 ms: 12000, 10200, 8700, 8700, 12500, 10700, 9200, 9200.

Implementation: `internal.encoder.ChannelEncoder`, `FrameEncoder`, `ExcitationStage`.
