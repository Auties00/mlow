# Voice activity detection, hangover and DTX

The voice detector classifies each chunk of a packet as active, in hangover or inactive, and decides whether the
packet is a DTX packet and whether it carries a comfort-noise update. It is SILK's fixed-point detector (libopus
`silk/VAD.c`) with other filter-bank coefficients, three tuning settings, and a sigmoid of the SNR in place of SILK's
smoothed speech probability.

## Inputs, outputs and state

Inputs per packet: the samples (16-bit, at the input rate when it is at most 16 kHz, else resampled to 16 kHz;
`frame.md`), the chunk count `C` (1, 1, 3, 6 for 10, 20, 60, 120 ms), the chunk length `n`, the packet duration
`T_ms`, requests 4064, 4066 and 4068 (each clamped to `[0, 100]`), the activity threshold `theta` (request 4090 / 100
as f32, default 0.05), the tonality verdict `v` (`opus-layer.md`: 1 active, 0 inactive, -1 none), the hangover
`H` (request 4080, milliseconds, default 60) and the DTX switch (request 4016).

Outputs: per chunk, the state (2 active, 1 hangover, 0 inactive) and the activity level `a_c = level / 256` (f32);
for the packet, `anyActive`, `anySpeech` (a chunk active or in hangover), `dtx` and `update`.

State and initial values:

| State | Initial value |
|---|---|
| filter bank: three stages, two words each | 0 |
| low-band high-pass memory | 0 |
| last subframe energy of each band | 0 |
| noise bias of band `b` | `max(50 / (b + 1), 1)`: 50, 25, 16, 12 |
| noise level of each band | `100 * bias` |
| inverse noise level | `INT_MAX / noise` |
| adaptation counter | 15 |
| hangover left (ms) | 60 |
| comfort-noise update interval (ms) | 400 |
| time to the next update (ms) | 0 |

Arithmetic is 32-bit integer; `smulwb(a, b) = (a >> 16) * (short) b + (((a & 0xFFFF) * (short) b) >> 16)`,
`smlawb(a, b, c) = a + smulwb(b, c)`, `smulww(a, b) = smulwb(a, b) + a * (((b >> 15) + 1) >> 1)`, as SILK's macros.

## Per chunk

Let `q = n / 8`, `x1 = q + n/4`, `x2 = q + x1`, `x3 = n/4 + x2` (so `x1 = 3n/8`, `x2 = n/2`, `x3 = 3n/4`).

### Filter bank

Three stages of SILK's two-band analysis filter bank (`ana_filt_bank_1`) split the chunk into four bands, with the
coefficients `-29322` for the even samples and `7788` for the odd samples (SILK: `-24290`, `10788`). One stage on `m`
input samples, with state `(s0, s1)`, for `k < m/2`:

    odd   = in[2k + 1] << 10
    y     = odd - s1;   t = smulwb(y, 7788);          out2 = s1 + t;  s1 = odd + t
    even  = in[2k] << 10
    y     = even - s0;  t = smlawb(y, y, -29322);     out1 = s0 + t;  s0 = even + t
    low[k]  = sat16(round(out2 + out1))
    high[k] = sat16(round(out2 - out1))

with `round(v) = ((v >> 10) + 1) >> 1`, saturating to 32767 above `67107839` and to -32768 below `-67109888`. The
stages run on the chunk (high half to offset `x3`), then on its low half (`n/2` samples, high half to `x2`), then on
that low half (`n/4` samples, high half to `x1`), each stage with its own state. The bands are, from low to high, the
`n/8` samples at offset 0, `n/8` at `x1`, `n/4` at `x2` and `n/2` at `x3`.

### Low-band high-pass

When `n >= 8`, the lowest band passes a first-order high-pass controlled by request 4068 (`cut`):

    A = (100 - cut) * 53084 / 100;  B = (A + 65536) / 2
    for each sample x:
        t = ((B_lo * x) >> 16) + x * B_hi
        y = clamp(m - t, -32768, 32767)
        m = y * A_hi + t + ((y * A_lo) >> 16)
        x = y

(`_lo` the low 16 bits as an unsigned value, `_hi` the value shifted right by 16), `m` the memory.

### Band energies

For band `b` of length `l_b = n >> min(4 - b, 3)`, split in four subframes of `l_b / 4` samples (at least one
sample, none when `l_b < 4`): the energy starts from the band's last-subframe energy of the previous chunk; each
subframe adds `sum (x >> 3)^2`, the fourth one shifted right by one (logical); a negative result saturates to
`INT_MAX`. The fourth subframe's unshifted sum becomes the band's last-subframe energy.

### Noise levels

The floor: when the counter is at most 999, `floor = 32767 / ((counter >> 4) + 1)` and the counter increments; else
`floor = 0`. For each band, with `nrg = bias + E` (saturated to `INT_MAX`), `inv = INT_MAX / nrg` and the noise level
`N`:

- coefficient `c = 128` when `nrg > N << 3`; `c = 1024` when `N > nrg`; else
  `c = ((v >> 5) & -2048) | ((v >>> 5) & 2047)` with `v = smulww(inv, N)`;
- `c = c * (adapt + 100) / 100` (`adapt` request 4064), then `c = (short) max(floor, c)`;
- the inverse noise level becomes `smlawb(invN, inv - invN, c)`, and `N = min(INT_MAX / invN, 0xFFFFFF)`.

### SNR, activity and tilt

For each band whose energy exceeds its noise level (`speech = E - N > 0`):

    ratio = (E unsigned < 2^23) ? (E << 8) / (N + 1) : E / ((N >> 8) + 1)
    snr   = (short)(lin2log(ratio) - 1024)
    sumSq = sumSq + snr * snr
    if speech unsigned <= 0xFFFFF:
        snr = (((sqrtApprox(speech) << 6) & 0xFFC0) * snr) >> 16
    tilt  = smlawb(tilt, w[b], snr)          w = {30000, 6000, -12000, -12000}

`lin2log` and `sqrtApprox` are SILK's (`silk_lin2log`, `silk_SQRT_APPROX`). Then:

    snrDb    = (sumSq >= 4) ? (short)(3 * sqrtApprox(sumSq / 4)) : 0
    level    = min(sigm_Q15(smulwb((150 - slope) * 300, snrDb) - 128) >> 7, 255)
    tiltOut  = 2 * sigm_Q15(tilt) - 32768

with `slope` request 4066 and `sigm_Q15` SILK's piecewise-linear sigmoid (slopes 237, 153, 73, 30, 12, 7 in Q10;
values 16384, 23955, 28861, 31213, 32178, 32548 above zero and 16384, 8812, 3906, 1554, 589, 219 below; 0 below
-191, 32767 above 191). There is no per-band quality smoothing. At the defaults (`slope = 0`) the SNR factor is
45000, SILK's.

### Chunk decision

- When the tonality verdict is 0 (inactive) and `level >= l = trunc32((double)(theta * 256) + 0.5)`, the level is
  lowered to `l - 1`.
- `a_c = (float) level * 2^-8`; the chunk is active (2) when `theta < a_c`, else inactive (0).

## Hangover

After all chunks, in chunk order: an active chunk reloads the hangover counter with `H` and sets `anyActive`; an
inactive chunk while the counter is positive becomes a hangover chunk (1) and lowers the counter by `T_ms / C`
(integer division). `anySpeech` is set by any chunk that is active or in hangover.

## DTX and comfort-noise updates

With DTX on:

- `dtx = !anySpeech`. A speech packet sets the time to the next update to 0.
- A DTX packet carries an update (`update = 1`) unless the interval (400 ms) is longer than the packet and the time to
  the next update is at least the packet's duration, in which case it lowers that time by `T_ms`. When the interval is
  longer than the packet and the time has run out (`T_ms > time`), the update is sent and the time restarts at 400.
  So with 20 ms packets the first DTX packet after speech is an update, then one in every 20 or so; with 120 ms packets
  one in four.

With DTX off, `dtx = 0` and the time to the next update is 0.

A DTX packet without update is coded as a TOC byte alone; a DTX packet with update carries a comfort-noise frame
(`frame.md`).

Implementation: `internal.encoder.Vad`.
