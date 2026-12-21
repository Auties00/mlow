# CELT frames and the MLow/CELT transitions

A packet whose first byte is `0xC0` or more carries CELT frames. The packet layer decodes them with libopus's CELT
decoder and switches between MLow and CELT with libopus's transition rules, MLow taking the place of SILK. WhatsApp's
encoder configuration never produces CELT; the decoder handles it for interoperability with encoders configured
otherwise.

## CELT packets

The TOC of a CELT packet (`../bitstream.md`): bits 5-4 the bandwidth (narrowband, wideband, super-wideband,
fullband: CELT end bands 13, 17, 19, 21), bits 3-2 the frame duration (2.5, 5, 10 or 20 ms), bit 1 two coded
channels, bit 0 a frame count byte as in an Opus code 3 packet. A CELT frame is at most 1275 bytes.

## The packet layer

The packet layer is libopus 1.4's `opus_decode_native` and `opus_decode_frame` with MLow in SILK's place and no
hybrid mode. It keeps the mode of the previous frame (none, MLow or CELT), whether that frame ended with a
redundancy frame leading into CELT, the last frame duration, the bandwidth and the soft clip's memory.

### Per frame

For a frame of mode `m` (MLow or CELT; a lost frame takes the previous mode, or CELT when the previous frame ended
with a redundancy frame into CELT):

1. **Transition.** A coded frame whose mode differs from the previous frame's (a previous mode existing) needs a
   transition: a CELT frame after MLow, unless MLow ended with a redundancy frame into CELT; or an MLow frame after
   CELT. For a CELT frame the transition signal is computed first: `min(5 ms, frame)` concealed in the previous mode.
2. **MLow frame**: decoded (`frame.md`), from a reset MLow decoder when the previous frame was CELT.
3. **Redundancy frame.** After a normally decoded MLow frame (not a recovery), when the range decoder has no error
   and `ec_tell() + 17 <= 8 len`: one bit `celtToMlow = ec_dec_bit_logp(1)`; the redundancy frame takes the rest of
   the payload from the next whole byte, `rb = len - ((ec_tell() + 7) >> 3)` bytes, provided `rb >= 0`, the range
   decoder's storage is at least `rb`, and its end offset plus `rb` does not exceed its storage. The payload then
   shrinks by `rb` and the transition of step 1 is cancelled. Because the MLow frame was decoded with the whole
   payload, its parameters leave at least 17 bits unread and it fails the consumption check: such an MLow frame
   decodes to silence.
4. For an MLow frame after CELT that needs a transition, the transition signal is computed now:
   `min(5 ms, frame)` concealed in CELT.
5. **CELT settings**: the end band from the coded bandwidth (for an MLow frame, 21 at 32 kHz and 17 at 16 kHz, used by
   its redundancy frame); the start band 0 for CELT frames and redundancy frames.
6. **CELT to MLow** (`celtToMlow = 1`): the 5 ms redundancy frame is decoded now, with start band 0, from its own
   range decoder over its `rb` bytes, into a buffer cleared first (a frame the CELT decoder refuses, over 1275 bytes,
   leaves it silent).
7. **The frame**: an MLow frame writes zeros, then adds its 16-bit samples as `s * 2^-15`; a CELT frame is decoded
   (or concealed, in a recovery or a loss) by the CELT decoder, which is reset first when the previous mode was MLow
   without a redundancy frame into CELT. A CELT frame that reads more bits than it holds makes the packet malformed.
8. **MLow to CELT** (`celtToMlow = 0`): the CELT decoder is reset, the 5 ms redundancy frame is decoded (start band
   0, buffer cleared first), and the frame's last 2.5 ms are cross-faded into the redundancy frame's second half.
   The next frame then continues in CELT without a transition.
9. **CELT to MLow, applied**, when the previous frame was not MLow or ended with a redundancy frame: the frame's first
   2.5 ms are replaced by the redundancy frame's first 2.5 ms, and the next 2.5 ms cross-fade from the redundancy
   frame's second half into the frame.
10. **Transition, applied**: for a frame of at least 5 ms, the first 2.5 ms are the transition signal's and the next
    2.5 ms cross-fade from it into the frame; a shorter frame cross-fades over its first 2.5 ms.
11. The previous mode becomes `m`; "ended with a redundancy frame into CELT" becomes `redundancy and not
    celtToMlow`.

**Cross-fade.** From signal `a` to signal `b` over 2.5 ms: `y[i] = (w * b[i]) + ((1 - w) * a[i])` with
`w = W[i * 48000 / fo]^2`, `W` the CELT mode's window (its 120-sample overlap at 48 kHz), on every output channel
with the same `w`. Every buffer of the packet layer (the frame, the transition signal, the redundancy frame) holds
the output channels interleaved, and its offsets and lengths are counted in samples per channel.

**Lost spans** follow `frame.md`, with CELT concealing 5 ms for requests between 5 and 10 ms.

**Recovery** from a CELT packet, or after a CELT packet, conceals (`frame.md`); the next packet is parsed first, so
a malformed one fails the call.

**Soft clip** runs after the frames of a CELT packet (`output.md`).

## The CELT decoder

The CELT decoder is libopus 1.4's float decoder (`celt_decode_with_ec`) with the decoder's output channels, at its
output rate: a frame's coded channels (TOC bit 1; an MLow frame's TOC bit 0 for its redundancy frame) are set before
each frame, a mono frame giving the same samples on both sides of a stereo output and a stereo frame mixed down for a
mono one as libopus does (phase inversion on for stereo output). These are its specifics (they also distinguish it
from later libopus releases):

- **Concealment** (`celt_decode_lost`) follows the loss duration counted in short blocks. Noise at the decaying band
  energies (lowered by 1.5 on the first lost frame and 0.5 after, in CELT's base-2 log-energy units, floored at the
  background energies) is used when the
  start band is not 0, after 40 short blocks of loss, or while the pitch-based concealment is skipped: after a reset
  until a frame decodes, and after a loss until two frames decode in a row. Otherwise the pitch search runs on the
  first lost frame (fade 1; later lost frames reuse its pitch with fade 0.8), the excitation is extrapolated through
  the history's LPC filter, and the extrapolated overlap is comb-filtered with the current post-filter at the
  negated gain and folded (TDAC) at the loss, not before the next frame.
- **History**: both a decoded and a noise-concealed frame move the 2048-sample history back by `N`, over
  `2048 - N + overlap / 2` samples; the noise frame has no comb filter.
- After a loss there is no energy safety; the fine energy has no bit-budget check; there is no deep concealment
  (neural PLC), no quality extension and no accumulation into the output.
- `celt_exp2(x)` is musl's double-precision `exp(x * ln 2)` rounded to float; `celt_cos_norm(x)` is musl's
  double-precision `cos` of the single-precision product `x * 0x1.921fb6p+0` (`../math.md`).
- The mode's MDCT twiddles (1800 floats) and FFT twiddles (480 complex values) are the tables
  `CELT_MDCT_TWIDDLES` and `CELT_FFT_TWIDDLES`, which differ in their last bits from libopus's static tables. The
  window and the other static tables are libopus's.

Implementation: `internal.celt` (libopus's CELT decoder, adapted as above), `internal.decoder.PacketDecoder`.
