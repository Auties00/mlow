# Rate control

The encoder has no rate loop over the bitstream. It controls its rate in three places: the split of the bitrate
between primary data and in-band redundancy, the choice of the low-bitrate layout, and the bit-rate feedback that
scales the pulse search's rate weight (`excitation.md`) by how far the coded rate is from its target.
The pulse budgets themselves follow the bitrate through fixed curves (`excitation.md`).

## Rate split

Inputs: the bitrate `R` (`opus-layer.md`), in-band FEC (request 4012), the expected loss `p` in percent (request
4014), the fixed FEC bitrate `f` (request 4082: 0, or 4500 to 30000). Outputs: the primary bitrate `R_p` and the FEC
bitrate `R_f`.

1. Without in-band FEC, or with `p <= 0`: `R_p = R`, `R_f = 0`. In-band FEC with no expected loss codes no redundancy.
2. With a fixed FEC bitrate: `R_f = R >= 2f ? f : 0`, `R_p = R - R_f`.
3. Otherwise, a loss-dependent split, in f32 where floats appear:

       x     = clamp(((float) p + -2) / 18, 0, 1)                 (min with 1 first, then max with 0)
       lo    = trunc32(x * -7500 + 12000)
       share = max(trunc32(roundf((x * 0.25 + 0.25) * (float) R)), 4500)
       if lo > R - share:
           R_p = (R - lo < 4500) ? R : lo;   R_f = (R - lo < 4500) ? 0 : R - lo
       else:
           R_p = R - share;  R_f = share
       if R_p - R_f <= 1000:
           R_f = R / 2;  R_p = R - R_f

4. Finally `R_f = max(min(R_f, 30000), 0)` and `R_p = max(min(R_p, 30000), 3000)`.

The primary bitrate drives the layout, the pulse budgets and the LSF rate weight; the FEC bitrate drives the
redundant copy's pulse budget and whether frames are stored for redundancy (`frame.md`).

## Low-bitrate decision

`low = R_p <= trunc32(THRESHOLDS[f_int > 16000][d])` with `d` = 0, 1, 2, 3 for 10, 20, 60, 120 ms packets:

| Internal rate | 10 ms | 20 ms | 60 ms | 120 ms |
|---|---|---|---|---|
| 16 kHz | 12000 | 10200 | 8700 | 8700 |
| 32 kHz | 12500 | 10700 | 9200 | 9200 |

## Bit-rate feedback

After every frame (`frame.md`), the feedback compares the bits spent with the target and updates a deviation and a
factor for each of two streams: stream 0 the redundancy (target `R_f`) and stream 1 the primary data (target `R_p`).
The factors multiply the rate weight `lambda` of the corresponding pulse budget in the next subframes
(`excitation.md`); the cost of a pulse is inversely proportional to `lambda`.

Inputs: `R_p`, `R_f`, request 4070, the frame duration `ms` (10 or 20), the frames per packet `F`, the bits
`bits[0]` (the redundancy's bits per frame of this packet) and `bits[1]` (the frame's own bits), and whether the packet
has speech (`active`). State: the deviations `dev[0..1]` (initially 0) and the factors `fac[0..1]` (initially 1).

- When `R_f == 0` or `R_f == R_p`, only stream 1 is updated and `split = 1`; otherwise both, `split = 2`.
- `overhead = (8 / F) / split + (4.5 / F) / split` (f32, as `((8 / F) / split) + ((4.5 / F) / split)`), and
  `perSecond = 1000 / ms`.
- For each updated stream `i` with target `R_i` and `rel = (perSecond * (overhead + bits[i]) - R_i) / R_i`:
  - **Request 4070 set** (the faster rule): an inactive frame sets `dev = (ms * -0x1.47ae14p-10 + 1) * dev`. An active
    frame sets `dev = dev + ((rel * 0x1.99999ap-5) * ms) / 20`, clamps it to at most `0x1.ccccccp-1` (0.9) and then to
    at least `-0x1.333334p-2` (-0.3), and sets `fac = max(1 - dev, 0)`.
  - **Otherwise**, with `keep = ms / -400 + 1`: an inactive frame sets `dev = sqrtf(keep) * dev`. An active frame sets
    `dev = (1 - keep) * rel + keep * dev`, clamps it to at most 0.25 and then to at least -0.25, and sets
    `fac = max(dev * -1.5 + 1, 0)`.

So a stream coding above its target lowers its factor, which raises the cost of a pulse and lowers the number of
pulses the search accepts.

Implementation: `internal.encoder.EncoderControl` (split), `ChannelEncoder` (layout), `RateFeedback`.
