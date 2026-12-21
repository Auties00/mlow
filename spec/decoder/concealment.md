# Concealment, comfort noise and recovery

This document covers what the decoder does without a coded frame: packet loss concealment (PLC), the comfort noise
of DTX, the background noise mixed in while packets are lost, and the recovery of a lost packet from the in-band
redundancy (FEC) of the next one. The packet layer decides when to conceal and for how long (`frame.md`); this
document describes what a concealed or comfort-noise frame contains.

All arithmetic is f32 in the order written. `powf`, `expf` and `log10f` are musl's (`../math.md`).

## State

The concealment record, updated by every decoded frame (`frame.md`, step 4):

| Field | Meaning | Initial value |
|---|---|---|
| `lastToc` | the last decoded packet's TOC | 20 ms, 16 kHz, every flag clear |
| `lastType`, `lastGain`, `lastPulses`, `lastGainIndex` | the last decoded subframe's type, Q14 log gain, pulse count, gain or shape index | 0, -1474560 (-90 dB), 0, 0 |
| `lastLsf[16]`, `lastFilter[17]`, `lastPitch` | the last subframe's frequencies and filter, the last block's pitch | zeros |
| `ltpGain[4]` | the long-term gains of the last `320 / L` subframes | zeros |
| `energy[4]` | the excitation energies of the last `320 / L` subframes | zeros |
| `pitches[16]` | the block pitches of the last 16 blocks | zeros |
| `concealed` | subframes concealed since the last decoded packet | 0 |
| `lostMs` | milliseconds concealed since the last decoded packet | 0 |
| `concealedType`, `concealedFilter[17]`, `concealedEnergy`, `recovery` | the fade-back after a loss | 0 |
| `decay`, `plcMag`, `plcSeed` | the active-packet noise and decay | 0 |
| slots | eight background-noise slots, `slotNext`, `slotCount`, `slotBest` | one slot, below |
| `noiseActive`, `noiseRatio`, `noiseSeed`, `noiseMem[16]`, `noiseTail[48]` | the background noise | 0 |
| `highNoiseMem[4]`, `highNoiseTail[48]` | the high band's background noise | zeros |
| `smoothedGain` | the comfort-noise gain smoothing (`excitation.md`) | 0 |

A new decoder has one background-noise slot filled (slot 0, `slotNext = 1`, `slotCount = 1`): the flat spectrum

```
0x1.0e2d4ep-4, 0x1.c10d2ap-3, 0x1.9e9792p-2, 0x1.31dd0ep-1, 0x1.9511b2p-1, 0x1.f90f64p-1,
0x1.2e931cp+0, 0x1.60a4d0p+0, 0x1.92c312p+0, 0x1.c4ede8p+0, 0x1.f70c2cp+0, 0x1.149ea4p+1,
0x1.2dbd7cp+1, 0x1.46cfc2p+1, 0x1.5ff1bcp+1, 0x1.7916dcp+1
```

with gain `0x1.b7cdfep-34` and energy `0x1.5798eep-27`.

## The record of a decoded frame

After a decoded frame's LSFs, pitch and filters (`frame.md`), with `S` subframes of `L` samples and `B` blocks:

- `lastType = type`; `lastGain`, `lastPulses`, `lastGainIndex` from the last subframe (`gain`, `count`,
  `gainIndex` of the parameter record, which a voiced frame copies from the previous record of the payload);
  `lastLsf` and `lastFilter` from the last subframe; `lastPitch` = the last block's pitch.
- In a comfort-noise packet `ltpGain`, `energy` and the first `2 * 320 / L` entries of `pitches` are cleared first.
- `pitches` shifts by `B` and takes the frame's block pitches at its end.
- `ltpGain` shifts by `n = min(320 / L, S)` and takes, for the frame's first `n` subframes,

  ```
  t   = t0 * 1 + 0;  t = t1 * 2 + t                     (the subframe's long-term taps, any frame type)
  g   = powf(|t|, lastPitch / ((L / 80) * L))
  g   = min(max(g, 0x1.666666p-1), 0x1.e66666p-1)       (0.7 to 0.95)
  ```

- The excitation appends each subframe's energy to `energy` (`excitation.md`, step 9).

## A concealed frame

A lost frame (not after a comfort-noise packet) is concealed from the record. The frame's parameters are:
`type = lastType`, `pulses = lastPulses * S`, and per subframe `gain[s] = lastGain`, `count[s] = lastPulses`,
`gainIndex[s] = lastGainIndex`; no pulse positions (the excitation has no pulses, only the long-term prediction and
the noise). Per subframe `s`, with `sc = (float) L / 80`:

1. `concealed = concealed + 1`.
2. **Filter.** `lastFilter[k] = c * lastFilter[k]`, `c = g, g^2, ...` with
   `g = powf(lastType ? 0x1.fd70a4p-1 : 0x1.e66666p-1, sc)` (all zero when `g <= 0`), cumulatively from subframe to
   subframe; the subframe's filter is `(1, lastFilter[1..16])`, its frequencies `lastLsf`.
3. **Pitch.** `lastPitch = min(powf(0x1.028f5cp+0, sc) * lastPitch, 320)`; each block of the subframe gets
   `roundf(lastPitch + lastPitch) * 0.5 + 0`.
4. **Long-term taps**, voiced records only (otherwise both taps stay 0):

   ```
   periods = trunc32(ceil(lastPitch / L))
   best    = the index of the largest energy[k], k = 320/L - periods .. 320/L - 1 (first on ties); 0 if periods <= 0
   x       = (10 - (float) concealed) * 0.5
   lg      = 1 if x > 80;  0 if x < -80;  else 1 / (expf(-x) + 1)
   G       = ltpGain[best] * powf(lg, sc)
   if 640 / L >= concealed:   w = powf((float)(L * concealed) / 640, 3);  t0 = (powf(0x1.fae148p-1, sc) * (1 - w)) + (w * G)
   else:                      t0 = G
   t1      = 0
   ```

After the subframes, **pitch extension**, voiced records only: with `p` the packet's first block pitch and `h` the
excitation history (`excitation.md`, 648 samples), the last `cnt = trunc32(ceil(p))` samples of `h` are blended
with a copy one period earlier:

```
o     = 648 - trunc32(p + p)
ext   = whole p:  ext[i] = h[o + i]                                                   i < p
        else:     ext[i] = sum_{j=0..7} (h[o - 7 + i + j] + h[o + 8 + i - j]) * k[j]   i < cnt
                  (k the interpolator HALF_SAMPLE, accumulated from 0 as acc = (..) * k[j] + acc)
per   = (p + p) / 40;  wh = floor(per)
spread = sum_{k < trunc32(wh)} |pitches[15 - k] - p|  (spread = spread + |...|)
d     = |pitches[16 - trunc32(ceil(per))] - p|
x     = ((d * (per - wh)) + spread + -0x1.ep+0) * -8
wt    = 0.5 if x > 80;  0 if x < -80;  else (1 / (expf(-x) + 1)) * 0.5
h[648 - cnt + i] = (wt * ext[i]) + ((1 - wt) * h[648 - cnt + i])
```

A stable pitch (small `spread`) blends up to half of the previous period in, which smooths the period boundary.

Then `concealedFilter = lastFilter`, `concealedType = lastType`, `recovery = 0`.

The concealed frame is excited and synthesized as a decoded one (`excitation.md`, `synthesis.md`), with these
additions in step 8 of the excitation, when the lost packet's saved TOC is active:

- **voiced:** noise is added at 0.8 of the subframe's level: `E = sum e[n]^2`; `L` noise values (seed `plcSeed`)
  times the envelope of `e` (leak `0x1.ff7ceep-1`, state `plcMag`), through the first-order FIR
  `NOISE_DECORRELATION` (`(0.5, -0.5)`) from a zero memory; `En` its energy;
  `e[n] = (sqrtf(E / (En + 0x1.4484cp-100)) * 0x1.99999ap-1) * noise[n] + e[n]`;
- **unvoiced:** `decay = (L == 80 ? 0x1.ccccccp-1 : 0x1.9eb85p-1) * decay` and `e[n] = decay * e[n]`.

In every subframe that is not concealed in an active packet, `decay = 1`.

## Fade-back after a loss

For a decoded voiced frame when `concealedType` is voiced: if time was lost (`lostMs > 0`), `concealedEnergy` is
measured first; the fade-back then applies when time was lost or while `1 <= recovery <= 59`:

```
Ec    = energy of the first 12 samples of the impulse response of concealedFilter (order-16 synthesis of 1, 0, ...)
El    = the same for the frame's last subframe filter
ratio = log10f(El / (Ec + 0x1.197998p-40))
hh    = min(max(ratio * 0.5, 0), 1)
g     = (hh * -0x1.9999ap-5) + 1
```

and every subframe filter of the frame is multiplied by `g^k` (coefficient `k`, cumulatively as in step 2; zero
when `g <= 0`); `recovery = recovery + D_f`, the frame's duration in ms (`D * N / (F N)`). A spectrum louder than
the one concealed is brought in gradually.

## Comfort noise

A comfort-noise packet (TOC bit 7, DTX) codes its first frame like an inactive frame without pulses (LSFs and
energies, `parameters.md`). Its later frames, and every frame of a lost packet that follows a comfort-noise packet,
repeat the last spectrum and level:

- the filters come from interpolating `lastLsf` with the comfort-noise weights `COMFORT_INTERPOLATION_*`
  (`lpc.md`);
- every subframe's gain is `lastGain`, with no pulses and no pitch;
- the excitation smooths the linear gain over subframes (`excitation.md`, step 3).

With no pulses, the excitation of these frames is the noise excitation alone: shaped noise at the coded level.

## Background-noise slots

A decoded unvoiced frame (comfort-noise frames and concealed frames after comfort noise included; voiced and other
concealed frames are not stored) is a candidate:

```
e_s   = sum of the squares of the frame's output in subframe s (after the output high-pass)
q     = the first subframe with the smallest e_s (strictly below the running minimum, from 0x1.93e594p+99)
sum   = sum of e_s
```

It is stored when its packet is inactive, or when a stored slot (among the `slotCount` filled) has an energy above
`sum`. Storing writes slot `slotNext`: energy `sum`, gain `g_q / L` (the linear gain of `excitation.md`, step 3,
per sample), frequencies `lsf_q`, and in the 32 kHz layouts the high-band filter of subframe `q` and the mean of its
block energies (`highband.md`); then `slotNext = (slotNext + 1) mod 8`, `slotCount = min(slotCount + 1, 8)`, and
`slotBest` becomes the first slot of smallest energy.

## Background noise

Per packet, after the harmonic postfilter (`postfilter.md`), on the packet's `M` samples at 16 kHz:

1. **Generate** when the packet is lost and the saved TOC is not a comfort-noise packet: `M` noise values (seed
   `noiseSeed`) times `sqrtf(slotGain[slotBest] + 0x1.4484cp-100)`, through the synthesis filter of
   `slotLsf[slotBest]` (converted and stabilized as in `lpc.md`) with memory `noiseMem`.
2. Otherwise, when `noiseActive` is clear, nothing is added: `noiseRatio = 0`, and the packet is done. When it is
   set (the previous packet generated noise), the noise of this packet is zero: only the tail is faded out.
3. **Overlap.** The added signal is `noiseTail` (the previous packet's last 48 noise samples) followed by the first
   `M - 48` noise samples; `noiseTail` takes the last 48.
   - When `lostMs == 0` (the first lost packet), the noise's first 48 samples (positions 48 to 95 of the added
     signal) are faded in: times `k * 0x1.555556p-6` (`k / 48`).
   - When `lostMs > 0` and nothing is generated (the first packet after the loss), the tail (positions 0 to 47) is
     faded out: times `(k * -0x1.555556p-6) + 1`.
4. `noiseRatio = (sum of the added signal's squares) / ((sum of the packet's squares) + 0x1.197998p-40)`, the
   packet's samples taken before the addition; then the signal is added; `noiseActive` takes whether noise was
   generated.

At the first decoded packet after a loss, when `noiseRatio > 100` (the loss ended in noise louder than speech), the
interpolation of its first frame starts from `slotLsf[slotBest]` instead of `lastLsf` (`frame.md`).

The 32 kHz layouts add the same background noise to the high band (`highband.md`).

**Lost time.** After the background noise: `lostMs = lostMs + D` for a lost packet not after a comfort-noise packet;
otherwise `lostMs = 0`.

## Recovery (FEC)

When a packet is lost and the next one is at hand, the packet layer can rebuild the lost one from the next packet's
in-band redundancy (`frame.md`): a span of the lost packet's duration is decoded from the next packet's redundant
frames (`parameters.md`), which are coded like active frames of the packet's layout. The rules:

- the span must be at least the packet's frame duration, else the span is concealed;
- a CELT packet, or a previous packet that was CELT, conceals instead;
- the span before the last frame duration is concealed, then one frame duration is decoded from the redundancy;
- a packet without the redundancy flag, or whose payload is at most one byte, gives a concealment of one frame
  duration instead (which the packet layer still counts as an MLow frame, so later losses conceal in MLow);
- a frame decoded from the redundancy is a decoded packet for what follows: it resets `concealed`, saves its TOC,
  sets `decay = 1` and ends the lost time.

The redundant frames are complete frames: their decode is a normal decode in every respect but the parse
(`parameters.md`), and the bitrate meter does not run.

## Tables

| Table | Element | Size |
|---|---|---|
| `NOISE_DECORRELATION` | f32 | 2 |
| `COMFORT_INTERPOLATION_1`, `_2`, `_4` | f32 | 1, 2, 4 |

Implementation: `internal.decoder.Concealment`, `FrameDecoder` (the record, the fade-back, the active-packet noise).
