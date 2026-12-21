# Settings

MLow is configured through Opus-style requests (`opus_encoder_ctl` and `opus_decoder_ctl`). WhatsApp's codec wrapper
sets them from its call configuration, whose values the server sends per call as voip parameters; this document gives
each request's number, range, default, effect and, where WhatsApp sets it, the parameter's wire name. The defaults are
those of a new encoder or decoder of the reference codec; "WhatsApp" names what WhatsApp's wrapper does.

## Encoder requests

| Request | Range | Default | WhatsApp | Wire name | Effect |
|---|---|---|---|---|---|
| 4002 bitrate | 500 and up (lower values become 500), or automatic | automatic, `C Fs + 60 Fs / n` | at creation (only when automatic bitrate is off and the rate is at most 51000) and later | `encode.bitrate` | the target bitrate (`opus-layer.md`), split by `rate.md` |
| 4004, 4008 bandwidth, maximum bandwidth | Opus bandwidths | full | | | the maximum internal rate (8000, 16000, 32000 or 48000); above 16000 the 32 kHz layouts are allowed |
| 4006 VBR | 0, 1 | 1 | 0 when the configuration asks for CBR | | CBR pads every packet; not supported by the reference implementation |
| 4010 complexity | 0 to 10 | 9 | from `encoder_complexity`, wrapper default 1 | `encode.complexity` | the complexity levels below; 7 and up runs the tonality analysis |
| 4012 in-band FEC | 0 to 2 in the reference codec (nonzero: on); off and on (0 and 1) in the reference implementation, and no fixture uses 2 | 0 | at creation and later | `encode.fec` | in-band redundancy (`rate.md`, `frame.md`) |
| 4014 packet loss | 0 to 100 percent | 0 | from the call's loss estimate | none (not a server parameter) | the FEC share; with 0, in-band FEC codes nothing |
| 4016 DTX | 0, 1 | 0 | at creation and later | `rc.dtx` | DTX packets and comfort-noise updates (`vad.md`) |
| 4022 force channels | auto (-1000), 1, 2 | auto | the call's channel count | | the coded channels of a stereo input (`opus-layer.md`); with mono input, none. The reference implementation sends the input's channel count |
| 4024 signal | auto, voice, music | auto | 3001 (voice) | | voice keeps the packet layer in MLow (`opus-layer.md`) |
| 4028 reset | | | | | returns the encoder to its initial state, keeping its settings |
| 4031 final range (get) | | | | | the range coder's final state after the last packet |
| 4036 LSB depth | 8 to 24 | 24 | | | the tonality analysis and its digital-silence test use `min(16, depth)` |
| 4046 phase inversion disabled | 0, 1 | 0 | | | turns off CELT's stereo phase inversion; MLow packets do not use it |
| 4050 MLow | 0, 1 | 0 | 1, on the encoder and the decoder | `encode.use_mlow_codec_v1` | selects MLow in place of SILK |
| 4052 input high-pass | 0 to 250 Hz | 35 | no | | the input high-pass cutoff (`frame.md`); 0 turns it off |
| 4054 RED complexity | 0 to 10 | 9 | at creation and later ("RED secondary complexity") | `rc.mlow_red_secondary_complexity` | the RED encoder's complexity (below) |
| 4056 RED bitrate | 1 to the bitrate | 0 | at creation and later ("RED secondary target bitrate") | `rc.mlow_red_secondary_bitrate` | the RED encoder's bitrate (below) |
| 4060 subframe importance | 0 to 300 (hundredths) | 20 | later ("subframe importance factor") | `rc.mlow_sf_imp_factor` | the importance blend of the pulse rate weight (`excitation.md`) |
| 4062 speech activity flatness | 0, 1 | 0 | later | `rc.mlow_use_sp_act_flat` | scales the transient threshold's bitrate by the root of the activity (`excitation.md`) |
| 4064 VAD noise adaptation | 0 to 100 | 0 | no | | scales the detector's noise-level adaptation (`vad.md`) |
| 4066 VAD output binariness | 0 to 100 | 0 | at creation and later | `encode.mlow_vad_non_binary` | lowers the detector's SNR-to-activity slope (`vad.md`) |
| 4068 VAD high-pass sharpness | 0 to 100 | 0 | at creation and later | `encode.mlow_vad_hp_sharpness` | the detector's low-band high-pass (`vad.md`) |
| 4070 feedback rule | 0, 1 | 0 | no | | selects the faster bit-rate feedback rule (`rate.md`) |
| 4072 redundant budget curve | 0, 1 | 0 | no | | the redundant copy's pulse budget is linear between the knee and 9 kbit/s (`excitation.md`) |
| 4076 hold internal rate | 0, 1 | 0 | 1 | | an active packet keeps the previous packets' maximum internal rate (`frame.md`) |
| 4080 DTX hangover | 1 to 200 ms | 60 | at creation and later ("DTX Hangover period") | `encode.mlow_dtx_hangover_ms`, and the `uaqc.*_mlow_dtx_hangover_ms` profiles | the detector's hangover (`vad.md`) |
| 4082 FEC bitrate | 0, or 4500 to 30000 | 0 | at creation and later ("inband FEC bitrate") | `rc.mlow_inband_fec_fixed_bitrate` | a fixed FEC bitrate in place of the loss-dependent split (`rate.md`) |
| 4084 reuse high band | 0, 1 | 0 | at creation, from a configuration byte | `encode.mlow_reuse_hb_data` (by its meaning) | the RED encoder reuses the main encoding's high band (below) |
| 4090 VAD threshold | 0 to 100 (hundredths) | 5 | at creation and later ("Opus DTX VAD threshold") | `rc.opus_vad_threshold` | the detector's activity threshold (`vad.md`) |
| 4092 non-speech bitrate | | 0 | at creation and later | `rc.opus_non_speech_bitrate` | none: the MLow path does not read it |
| 4094 FEC loss threshold | 1 to 100 percent | 5 | at creation, when configured | | the loss up to which the packet layer's FEC decision (libopus's `decide_fec`, where the threshold is a fixed 5) turns FEC off instead of narrowing the bandwidth; none: the decision does not reach the MLow encoder (fixture `fec-r4094`) |
| 4102 DRED duration | | 0 | | | off; no bitrate goes to DRED |
| 4105 CELT bitrate | | 0 | no | | forces CELT at or above the given bitrate; not supported by the reference implementation |
| 10024 LFE, 10026 energy mask | | off | no | | libopus's requests for the channels of a multistream surround encoder (an LFE channel is coded as CELT only) |
| 11002 force mode | auto, 1000 to 1002 | auto | no | | 1002 forces CELT; the oracle's CELT recipes use it |
| 11018 voice ratio | -1, 0 to 100 | -1 | | | libopus's voice estimate override; with request 4024 = 3001 the estimate is 127 already |

Packet durations: 10, 20, 60 and 120 ms (`opus-layer.md`). Application: VoIP (2048), WhatsApp's default (its
configuration selects 2048, 2049 or 2051).

The reference implementation's public encoder offers the requests WhatsApp sets: duration, bitrate (1 to 51000 or
automatic), complexity (default 1, as WhatsApp's wrapper), in-band FEC (off or on), packet loss, FEC bitrate, DTX,
hangover, VAD threshold, VAD binariness, VAD high-pass sharpness, flatness and subframe importance. The others keep
their defaults; 4076 is fixed at 1.

## Complexity levels

| Complexity | 0-1 | 2 | 3 | 4 | 5-8 | 9-10 |
|---|---|---|---|---|---|---|
| LSF survivors `K` (`lsf.md`) | 2 | 2 | 3 | 4 | 6 | 8 |
| interpolation retry (`excitation.md`) | no | no | no | yes | yes | yes |
| noise feedback (`excitation.md`) | off | on | on | on | on | on |
| contour models kept (`pitch.md`) | 4 | 7 | 10 | 16 | 24 | 30 |
| fast pitch search (`pitch.md`) | yes | no | no | no | no | no |
| pulse budget per 320 samples `Q` (`excitation.md`) | 30 | 42 | 60 | 80 | 100 | 130 |
| analysis order `P`: subframe lags, weighting filter taps (`frame.md`, `excitation.md`) | 10 | 10 | 16 | 24 | 32 | 32 |
| search FIR kernel (`lpc.md`) | ten-tap | ten-tap | generic | generic | generic | generic |
| residual filter taps (`frame.md`) | 5 | 8 | 10 | 12 | 17 | 17 |
| residual FIR kernel (`lpc.md`) | generic | generic | generic | generic | seventeen-tap | seventeen-tap |
| wideband budget curve scale (`excitation.md`) | `COMPLEXITY_SCALE[0]` at 1, none at 0 | `[1]` | `[2]` | `0x1.0295fap+0` | none | none |
| tonality analysis (`tonality.md`) | no | no | no | no | at 7 and 8 | yes |

The packet layer's mode decision also weights the bitrate by `(90 + complexity) / 100` (`opus-layer.md`).

## The RED secondary encoder

The reference codec contains a second MLow encode of the same input, the RED (redundant encoding) secondary encoder,
reached through WhatsApp's codec table and not through `opus_encode`. It returns an error when MLow mode is off, when
the input has more than one channel, or when in-band FEC (request 4012) is on; it does nothing when request 4056 is
unset or the packet layer is in CELT mode. Otherwise it copies the encoder control, sets its primary bitrate to request
4056, its FEC bitrate to 0 and its complexity to request 4054, and runs the subframe encoder with its own state (the
interpolation start, the transient history, the budget state, the search state, the local decoder, the last voiced
flag and the high band's state are separate; the emphasis memories, the redundancy records and the frame analysis are
shared with the main encoder). It skips the local decoder when request 4084 is 1 and then codes the high band from the
main encoding's redundancy store (`highband.md`); otherwise it measures the high band itself without writing the
store. The reference implementation does not implement the RED encoder.

## Decoder requests

| Request | Range | Default | WhatsApp | Wire name | Effect |
|---|---|---|---|---|---|
| 4050 MLow | 0, 1 | 0 | 1 | `encode.use_mlow_codec_v1` | reads MLow frames in place of SILK |
| 4058 postfilter mode | 0 to 7 | 3 | from `lpcPostfilterMode` (8 or more becomes 3) | `decode.mlow_post_filter` (parameter `mlow_enable_lpc_postfilter`, field trial `WebRTC-MLowDecoder-lpcPostfilterMode`) | the LPC postfilter and the neural modes' high-band gain (`../decoder/postfilter.md`, `../decoder/highband.md`) |
| 4074 cutoff | 8000, 12000, 16000, 24000 Hz | 24000 | from `lpfCutoffHz` (other values become 24000) | `decode.mlow_dec_cutoff_hz` (field trial `WebRTC-MLowDecoder-lowPassCutoffFrequencyHz`) | the 32 kHz layouts' high band and 48 kHz output path (`../decoder/highband.md`) |
| 4096 neural postfilter bitrate | 0 and up | 15000 | from `dnnPfBitrate` | `mlow_dnn_pf_activating_bitrate` | mode 7's hysteresis threshold (`../decoder/highband.md`) |
| 4098 neural postfilter margin | 0 and up | 2000 | from `dnnPfMargin` | `mlow_dnn_pf_margin` | mode 7's hysteresis margin |
| 4100 neural postfilter warm-up | | 0 | from `dnnPfWarmup` | `mlow_dnn_pf_warmup_frames` | no effect on the output (the networks never run) |
| 4107 bandwidth extension | 0, 1 | 0 | from `bwenetRequested` | `mlow_bwenet_enable` | no effect on the output (the network never runs) |
| 4009 bandwidth (get) | | | | | the last packet's bandwidth |
| 4010 complexity | 0 to 10 | 10 | | | gates the neural networks (they need weights the decoder never receives) and, from 7 up, the MLow call's first evaluation of mode 7's hysteresis (`../decoder/highband.md`): no effect on the output unless 4096 + 4098 wraps; the reference implementation decodes at 10 |
| 4028 reset, 4031 final range (get) | | | | | the decoder's initial state, keeping its settings; the range decoder's final state |
| 4034 gain | Q8 dB, -32768 to 32767 | 0 | at codec creation, when the codec configuration carries a nonzero `decoder_gain` entry | | the Opus decode gain; the two pinned builds of the reference codec apply it differently, so the reference implementation does not offer it and decodes at gain 0 |
| 4046 phase inversion disabled | 0, 1 | 0 | | | turns off CELT's stereo phase inversion; the reference implementation decodes at the default |
| 4078, 4110 | flags | 0 | 4110 = 0 | | no effect on the output |
| 4085, 4089, 4109, 4113, 4114 | weight blobs | none | never issued | | load neural network weights; the decoder never receives any |

The decoder's output rate is 8, 16, 24 or 48 kHz (`../decoder/output.md`). The reference implementation's public
decoder offers the output rate, the postfilter mode, the cutoff, and mode 7's bitrate and margin.

Implementation: `MlowEncoderOptions`, `MlowDecoderOptions`, `internal.encoder.PacketEncoder`, `EncoderControl`,
`FrameEncoder` (complexity), `PitchAnalysis.configure`.
