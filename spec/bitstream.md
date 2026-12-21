# The MLow bitstream

This document describes what travels on the wire: packets and their framing, the table-of-contents (TOC) byte,
packets of several frames, in-band redundancy (FEC), DTX and comfort-noise packets, the range coder, and the order of
the symbols in an MLow payload. The meaning of the decoded values is in `decoder/parameters.md`; how the encoder
chooses them is in the `encoder/` documents.

## Packets

A packet is a sequence of bytes whose first byte is a TOC. The TOC tells two kinds of packets apart:

- a byte from `0x00` to `0xBF` (the two top bits not both set) starts an **MLow packet**;
- a byte from `0xC0` to `0xFF` starts a **CELT packet**, whose TOC is the Opus TOC of a CELT-only packet with the
  configuration moved down one bit.

The transport delivers each packet with its length; a packet of one frame has no length field.

## The MLow TOC byte

| Bit | Name | Meaning |
|---|---|---|
| 7 | comfort noise | the packet is a comfort-noise (SID) update sent during DTX |
| 6 | voice | the encoder's voice detector found an active chunk in the packet |
| 5 | rate | internal rate: 32 kHz (super-wideband layout) when set, 16 kHz when clear |
| 4-3 | duration | 0: 10 ms, 1: 20 ms, 2: 60 ms, 3: 120 ms |
| 2 | low bitrate | the low-bitrate layout (subframes of 10 ms) |
| 1 | hangover or redundancy | with bit 6 clear: the packet is in the encoder's hangover after voice, coded as active; with bit 6 set: the payload starts with in-band redundancy for the packet before |
| 0 | second channel | the payload carries a second coded channel |

Derived flags:

- **active** = bit 6 or bit 1. An active frame codes its signal type and its LSF interpolation index; an inactive
  frame codes neither and is unvoiced.
- **redundancy** = bit 6 and bit 1.
- **multiframe** = bit 7 and bit 1: a second byte counts the frames (below). A comfort-noise packet never sets bit 1,
  which leaves the combination free for this use.

The encoder sets the bits from its packet decision (`encoder/frame.md`):

- a coded packet: bit 7 when it is a DTX packet carrying a comfort-noise update; bit 6 when any 20 ms chunk of the
  packet was active; bit 5 for the 32 kHz layouts; bits 4-3 the duration; bit 2 the low-bitrate decision; bit 1 when
  the packet carries redundancy, or, with bit 6 clear, when a chunk was in hangover; bit 0 for a second coded channel.
  Redundancy is only sent in packets with an active chunk.
- a DTX packet without a comfort-noise update: only bits 5, 4-3 and 2, and the packet is the TOC alone.

The bytes of a 60 ms stream at 16 kHz: `0x50` active, `0x52` active with redundancy, `0x12` hangover, `0x10` DTX (one
byte), `0x90` comfort-noise update. The low-bitrate layout adds `0x04` (`0x54`, `0x16`, `0x14`, `0x94`) and the 32 kHz
layout `0x20` (`0x70`, `0x32`, `0x30`, `0xB0`).

## The CELT TOC byte

| Bits | Meaning |
|---|---|
| 7-6 | `11`: CELT |
| 5-4 | bandwidth: 0 narrowband (8 kHz, CELT end band 13), 1 wideband (16 kHz, end band 17), 2 super-wideband (24 kHz, end band 19), 3 fullband (48 kHz, end band 21) |
| 3-2 | frame duration: 2.5, 5, 10, 20 ms |
| 1 | two coded channels |
| 0 | a frame count byte follows |

Without bit 0 the packet is one CELT frame: the bytes after the TOC. With bit 0, the second byte is an Opus code 3
frame count byte (count in bits 0-5, padding flag in bit 6, variable-length flag in bit 7) and the frames are laid out
as RFC 6716 section 3.2.5 describes. A count of 0, a packet longer than 120 ms (5760 samples at 48 kHz) or a frame
longer than 1275 bytes is invalid. A count of 1 does not use that layout: the frame is taken from the byte after the
TOC, the count byte included.

## MLow framing

### One frame

An MLow packet whose TOC does not set both bits 7 and 1 is one frame: the whole packet, TOC included. The frame's
payload, given to the range decoder, is the bytes after the TOC.

- The frame length is kept in 16 bits and read back as signed: a packet of 32768 bytes or more has its length taken
  modulo 65536 as a signed 16-bit value. A negative length is a lost frame; 65540 bytes give a 4-byte frame.
- A frame whose payload is at most one byte (a packet of one or two bytes) is not decoded: it is lost and concealed
  (RFC 6716's `len <= 1` rule). DTX reaches the decoder this way.

### Several frames

An MLow packet whose TOC sets bits 7 and 1 carries several frames:

1. Byte 1: bits 0-5 the frame count `M`, 1 to 18 (anything else is invalid); bit 6 a padding flag; bit 7 ignored.
2. With the padding flag, Opus padding lengths follow: a byte `p` below 255 adds `p` bytes of padding and ends the
   list; a byte of 255 adds 254 and another length byte follows. The padding bytes are the last of the packet.
3. The lengths of the first `M - 1` frames, each one or two bytes as in RFC 6716 section 3.2.1: a first byte `b <
   252` is the length, otherwise the length is `b + 4 b2` with `b2` the next byte. A length of zero is invalid.
4. The frames, in order. Each frame starts with its own TOC byte, which must not set both bits 7 and 1 (the framing
   does not check the last frame's); a frame's payload is its bytes after that TOC.
5. The last frame takes the bytes left before the padding: 1 to 32767 bytes, else the packet is invalid.

Every frame takes one slot of the duration the packet's first TOC gives: a frame whose own TOC gives a shorter
duration is followed by silence to the end of its slot, and one whose TOC gives a longer duration makes the packet
invalid. A packet whose frame count times that duration exceeds 120 ms is invalid. A frame of at most one payload
byte is concealed in its slot.

The reference codec's encoder uses this framing only with constant bitrate (request 4006 = 0, which one of its two
pinned builds refuses): in the streams derived with it, every packet holds one frame with a count of 1, padded to
the packet's capacity (`max_data_bytes`, at most 1276 bytes, whatever the bitrate), or without the padding flag when
the frame fills the capacity. In the variable-bitrate operation WhatsApp uses, every packet is one frame without this
framing. Decoders must accept both, and packets of several frames.

## Payload structure

An MLow payload holds, in order:

1. **Redundant frames**, when the TOC has the redundancy flag: one coded frame for each frame of the packet before
   (`F` frames; the encoder sends redundancy only when the duration, the internal rate and the layout equal those of
   the packet before). They are coded as active, never as comfort noise, with a continuity of their own; in the
   32 kHz layouts each is followed by its two high-band indices.
2. **The frames of the packet**: `F` frames, or one for a comfort-noise packet, whose payload codes the parameters of
   its first frame only (the decoder builds the packet's other frames from them). In the 32 kHz layouts each frame is
   followed by its two high-band indices.
3. Optionally, a **CELT redundancy frame**, which leads into or out of CELT (`decoder/celt.md`). When a normal decode
   (not a recovery) has 17 bits or more left after the MLow frames, it reads one bit of probability 1/2
   (`ec_dec_bit_logp(1)`; 1 means the frame leads from CELT into MLow), and the bytes from the next whole byte to the
   end of the payload are a 5 ms CELT frame. It never writes one; other encoders of the packet
   layer may. A payload that carries one is never consumed exactly, so its MLow frames decode to silence.

A second coded channel (TOC bit 0) follows the first in the same range coder, with its own redundant frames and
frames in the same layout (`decoder/frame.md`, `encoder/frame.md`).

### Consumption

After the frames, the decoder checks the payload: with `tell` the range decoder's bit count (`ec_tell`), the bytes it
used, `(tell + 7) >> 3`, must be at least the payload's length and at most 4 more, and the range decoder must not be in
error. A payload that fails the check decodes to silence (`decoder/frame.md`). The check applies to payloads of one
coded channel; with two, only the second channel's pass checks it.

The encoder's payloads always pass: it writes a payload of `n = (nbits + clz(rng) - 25) >> 3` bytes, a packet of
`n + 1` bytes with the TOC byte, with `nbits` the range encoder's bit total and `clz` the count of leading zeros of its
32-bit range; the packet layer then drops trailing zero bytes (`encoder/opus-layer.md`).

## The range coder

The range coder is RFC 6716's, unchanged: the decoder of section 4.1 (`ec_dec_init`, `ec_decode`, `ec_decode_bin`,
`ec_dec_update`, `ec_dec_bit_logp`, renormalization by bytes) and the encoder of section 5.1 (`ec_encode`, carry
propagation, `ec_enc_done`). An MLow payload uses only the front of the buffer: no raw bits are written at the back.

MLow codes four kinds of symbols with it.

### Table symbols

A cumulative table `c` of `n` unsigned 16-bit entries codes `n - 1` symbols. Symbol `k` has the frequency range
`[c[k] - c[0], c[k+1] - c[0])` out of the total `ft = c[n-1] - c[0]`, which need not be a power of two (at most
`2^16`). The decoder computes `v = ec_decode(ft)`, takes the first `k` with `c[k+1] - c[0] > v`, and calls
`ec_dec_update(c[k] - c[0], c[k+1] - c[0], ft)`. The encoder calls `ec_encode` with the same three values.

A **window** of a table is the same rule applied to a run of consecutive entries of a longer table, whose first entry
plays the part of `c[0]`: predicted indices and bounded values are coded this way.

A total of zero makes a symbol undecodable. No valid stream reaches it; an implementation must treat it as a
malformed payload.

### Uniform symbols

A value of `b` bits (`b <= 15`) coded with equal probabilities: `v = ec_decode_bin(b)`, then
`ec_dec_update(v, v + 1, 2^b)`. This is not RFC 6716's raw-bit coding (`ec_dec_bits`): the bits are range coded. MLow
uses it for the pulse signs (chunks of up to 15) and the 6-bit fine pitch lag.

### Bounded splits

A count `n` is split into two parts `(p, n - p)`, each at most `m`. The valid `p` run from `lo = max(n - m, 0)` to
`hi = min(n, m)`:

- `hi < lo`: no valid split; the decoder sets the frame's pulse counts to zero (only a corrupt stream gets here);
- `hi = lo`: `p = lo` and nothing is coded;
- otherwise `p - lo` is a symbol of the window `[lo, hi + 1]` of the split table for `n` (`decoder/parameters.md`).

### The triangular pulse total

The wideband layouts code a frame's pulse total `k` in `0..max` with a distribution given by a formula, in 32-bit
wrapping integers:

```
C(k) = ((k + 2)(max + 1) - (((k - 1)(k + 131070)) >>> 1)) & 0xFFFF     upper bound of symbol k
ft   = C(max)
```

Symbol `k` has the range `[C(k - 1), C(k))` with `C(-1) = 0`. The decoder finds the `k` whose range holds
`ec_decode(ft)` by a linear search from 0; if none does (only a corrupt stream), the total is 0 and the range decoder
is not updated.

## The symbols of a frame

In decode order, for one frame (`decoder/parameters.md` gives the tables and the use of every value):

| # | Symbol | Values | Present when |
|---|---|---|---|
| 1 | signal type | 2 (unvoiced, voiced) | active frames; three tables: the payload's first frame, after an unvoiced frame, after a voiced frame |
| 2 | first-stage LSF index | 17 (0-16, 16 meaning predicted from the previous frame) when the frame continues the previous one, else 16 | always; four tables by continuity and type |
| 3 | second-stage LSF indices | 16 symbols, each from a table of its dimension, chosen by type, layout and first index | always |
| 4 | LSF interpolation index | 2 | active frames of two subframes or more |
| 5 | pulse total | low bitrate: a table by activity and type; wideband: the triangular distribution | not comfort noise |
| 6 | pulse split | four subframes: the first half's count (a window), then a bounded split of each half; two subframes: one bounded split | a positive total |
| 7 | pulse positions | per pulse, the step from the previous position (0 repeats it); tables by free samples and remaining pulses | each subframe with pulses |
| 8 | pulse signs | uniform chunks of up to 15 bits, the first pulse in the high bit | at least one pulse |
| 9 | long-term predictor index, then gain index where the subframe has pulses | 16; 34 | per subframe, active voiced frames |
| 10 | pitch contour | 44 (10 ms frames) or 217 (20 ms frames); coded absolutely, or as one of 9 windows chosen by the previous coarse lag and a code within it | active voiced frames |
| 11 | fine lag | uniform, 6 bits | voiced frames without a previous coarse lag, or whose coarse lag moves by less than -1 or more than +2 |
| 12 | lag of each further contour segment | 64, relative to the previous lag; three tables by the mean long-term step | voiced frames |
| 13 | energy index, and energy shape with two or four subframes | 86 (one subframe); 71 and 22 (two); 84 and 98 (four) | all but active voiced frames |
| 14 | shape index | 91 | per subframe with pulses, in those frames |
| 15 | high-band envelope index, then high-band level index | by type, layout and frame length | 32 kHz layouts |

A frame **continues** the previous one when it is not the first frame of its payload (or of the payload's redundant
frames) and has the previous frame's signal type. When a frame does not continue, the parameter prediction (previous
long-term index, gain index, coarse lag and lag) is reset.

## In-band redundancy (FEC)

With in-band FEC on (request 4012) and a positive expected loss (request 4014), the rate split gives the redundancy a
bitrate (`encoder/rate.md`; request 4082 fixes it). The encoder then stores a lower-rate copy of each frame of a packet
that holds speech, and codes those copies at the start of the next packet, which then sets the redundancy flag. A copy
has the frame's signal type, LSF indices, interpolation, contour and lags, energy indices and gains, and its own pulses
from the redundancy budget (`encoder/excitation.md`); when the redundancy bitrate equals the primary bitrate, the copy
is the frame itself.

A decoder that receives the packet normally decodes the redundant frames, for their effect on the range decoder and
the parameter prediction, and discards them. A decoder that lost the packet before uses them as the output for that
packet's span instead of concealment (`decoder/concealment.md`).

## DTX and comfort noise

With DTX on (request 4016), a packet with no active and no hangover chunk is a DTX packet (`encoder/vad.md`):

- **without update**: the packet is the TOC alone (one byte). The decoder treats it as lost and continues the comfort
  noise of the last update;
- **with update** (when DTX starts, then every 400 ms): TOC bit 7 and a payload of one coded inactive frame without
  pulses: the LSF indices and the energy indices of the quietest frame of the encoder's comfort-noise store. The
  decoder builds the packet's other frames by interpolating that frame's spectrum and keeping its gain.

A packet of two bytes, the TOC and a zero byte, is what the encoder emits when a frame overflows the packet space; its
one-byte payload is concealed like a DTX packet.

## Final range

The decoder's final range (request 4031) after a packet of two bytes or more is the range decoder's `rng` after the
last frame, exclusive-or'ed with the final range of a CELT redundancy frame (zero without one). After a shorter packet
or a concealed span it is zero. The encoder's final range is its `rng` at the end of the payload; it is zero when the
packet is the TOC alone or overflowed.
