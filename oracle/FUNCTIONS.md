# Function map of the shipped modules

Reference for writing recipes: which function of each pinned build of WhatsApp Web's voip module does what on the
MLow decode and encode paths, how the ctl requests map to state fields, and where the two builds differ. The
machine-readable maps are `recipes/<build>/functions.tsv` (role to function index) and `recipes/<build>/offsets.tsv`
(structure offsets); `FunctionMap` loads them, and recipes name functions by role so that one recipe runs on both
builds. The codec itself is specified in `spec/`; this file only locates it in the modules.

The builds are `sep` (revision 1048738070, `qCNGOPPshq1.wasm`) and `nov` (revision 1052938686, `-qEX3G_xaHP.wasm`),
pinned in `builds.tsv`. Function numbers below are `nov` indices unless stated.

## How the map was built

- **Static fingerprints**: function signatures, the constants and data addresses each function uses, the strings at
  those addresses, and the call graph, from the disassembly; single functions read as structured pseudo-code on a
  copy of the patched module in which every other body is replaced by `unreachable`.
- **Traced runs**: the 341 functions of the codec's static call closure (`opus_encode`, `opus_decode`, both ctls,
  `opus_decoder_create`, `opus_encoder_init`, `smpl_global_init`) traced over 51 runs: 16 kHz input at 6 to 64 kbps,
  DTX on and off, in-band FEC with FEC decoding, 120 ms packets, complexity 1, 48 kHz input (the 32 kHz layout), CELT
  at 64 kbps and a 16-64-16 kbps switch, each decoded plainly, with losses, at 48 kHz and with the LPC postfilter
  forced on. 205 functions ran in `nov` (203 in `sep`); they and the functions they can reach make the map.
- **Settings by state diff**: every ctl request of the encoder (4000-4130, 8000-8012, 10000-10030, 11000-11030) and
  of the decoder issued on a fresh state with the values 1, 2 and 7, and the state compared before and after
  (`offsets.tsv`).
- **libm by value**: each candidate called on 0.3, 2, 8 and -0.7 and compared with reference functions.
- **Build pairing**: per traced function, the vector of call counts over the runs together with the signature pairs
  197 functions one to one; the rest pair by signature, constant multiset and size, or by call position (the
  `evidence` column of `sep`'s TSV says which).

Role names follow libopus where the function is libopus's (`ec_dec_init`, `silk_nlsf2a`, the resampler stages);
`smpl_global_init` and SMPL name the module's table initializer and the MLow switch (request 4050). A role name is
the stable key the recipes use; where it does not cover all a function does, the note column of the tables below says
what the function does.

## The decode path

```
opus_decode 7819 ─ s16 output: lrintf(clamp(x * 32768, -32768, 32767)) of the float from decode_native
└ opus_decode_native 7817 ─ packet parse 7798 (MLow TOC 7799/7708, frame count 7800)
  └ opus_decode_frame 7801 ─ MLow frames to 7787, CELT frames to 7789, both plus opus_smooth_fade 7802 at a switch
    ├ mlow_decode 7787 ─ rate checks, TOC 7708, neural mode, TOC bit 0 = two channel instances (90220 bytes each,
    │   the second copied from the first after a one-channel frame; mono output averages them, stereo interleaves)
    │ └ mlow_decode_frame 7782 (12,009 instructions; sep 10471, 8,848)
    │   ├ range decoder: ec_dec_init 7593, ec_dec_normalize 7594, ec_dec_update 7595
    │   │   mlow_dec_cdf_symbol 7643, mlow_dec_bounded_symbol 7701
    │   ├ parameters: mlow_decode_parameters 7709; 32 kHz layout: mlow_decode_highband_parameters 7710
    │   ├ LSF -> LPC: mlow_lsf_interpolate_to_lpc 7682 -> mlow_nlsf_to_lpc 7677 -> silk_nlsf2a 7625
    │   │   -> mlow_lpc_stabilize 7683 / mlow_lpc_is_stable 7684; weights 7694, stabilization 7697, VQ 7649
    │   ├ excitation: mlow_excitation_subframe 7688, adaptive codebook 7687 with interpolator 7668,
    │   │   noise mlow_noise_lcg 7653, envelope 7651, tap smoothing 7686
    │   ├ synthesis: mlow_lpc_synthesis16 7666; filters 7657/7658/7663/7664/7667
    │   ├ concealment: mlow_plc_conceal 7771, mlow_plc_pitch_extend 7772
    │   ├ background and comfort noise: mlow_cng 7773
    │   ├ LPC postfilter: code inside 7782 with PFFFT 7676 (7675) and the FIR 7662
    │   ├ output high-pass: mlow_output_highpass 7775 (designs 7722/7718; inlined in sep)
    │   ├ 32 kHz layout: band merge 7712, mlow_iir4 7665, to 48 kHz mlow_swb_upsample_48k 7784
    │   ├ other output rates: mlow_resample_out 7783 -> silk_resampler 7581 (7576-7580)
    │   ├ s16 hand-off: mlow_float_to_s16_32767 7652
    │   └ neural-network hooks, never reached (below): 7764, 7774, 7780, 7785
    └ celt_decode_with_ec 7789 (ctl 7788, init 7786) and the CELT kernels
```

Per 60 ms wideband packet at 16 kbps: 7782 once, 7709 once, 7643 about 220 times, 7688 and 7666 12 times each,
7677/7683 about ten times; 7773 for comfort-noise frames, 7771/7772 for losses.

## The encode path

```
opus_encode 7850 ─ s16 to float * 2^-15
└ opus_encode_native_smpl 7836 ─ libopus's opus_encode_native with MLow in SILK's place:
  │   tonality analysis 7768 at complexity >= 7 (its activity flag reaches the voice detector),
  │   mode decision, no input high-pass for the VOIP application in MLow mode, float to s16
  └ mlow_encode 7726 ─ checks, mono/stereo split (two channel states of 50336 bytes, the second copied from the
    │   first after a one-channel packet; mlow_stereo_narrow 7727 and mlow_stereo_widen 7728 at the switches), then
    │   for each coded channel:
    ├ 7642 the voice detector (filter bank 7641/15876, lin2log 7572, sigm_Q15 7574), hangover, DTX schedule
    ├ 7725 rate split
    ├ 7720 the frame encoder: input to float, band split 7711 (32 kHz layout), per frame: LPC analysis
    │   7679/7680/7713/7714, analysis filters (function-table elements 5644 = 7659, 5645 = 7662, 5646 = 7660),
    │   pitch search (inline, with 7715/7716/7654/7655/7704/7717), voicing decision, 7721 (LSF quantization
    │   7696, excitation search 7685, gains; high band 7702), FEC store, parameter coding 7706 (7707 high band),
    │   bit-rate feedback 7656
    └ 7703 TOC
```

7851 (function-table element 7203, in the codec table 9934 fills) is a second MLow encode of the same input, the RED
secondary encoder: it reads requests 4054, 4056 and 4084 and runs 7721 with its second state slot. `opus_encode` does
not reach it.

## Settings

**Decoder** (`opus_decoder_ctl` 7821; `nov` state offsets, `sep`'s in its `offsets.tsv`): 4009 bandwidth (get), 4010
complexity (+76 and +116, default 10), 4028 reset, 4031 final range, 4034 gain (+108), 4046 phase inversion, 4050
SMPL (+104), 4058 postfilter mode (+60, default 3), 4074 cutoff (8000, 12000, 16000 or 24000 Hz), 4078 (+64, a flag),
4096 neural postfilter bitrate (+80, 15000), 4098 its margin (+84, 2000), 4100 its warm-up (+88, 0), 4107 bandwidth
extension requested (+92, `nov`), 4110 (+100, a flag, `nov`), weight blobs 4085, 4089, 4109, 4113, 4114.

**Encoder** (`opus_encoder_ctl` 7853; `nov` offsets): 4002 bitrate (+76496), 4006 VBR, 4010 complexity (+44, +76312,
+393456; default 9), 4012 in-band FEC (+48, +76320, +76520), 4014 packet loss (+40, +76308, +393488), 4016 DTX (+76516),
4022 force channels (+76448), 4024 signal, 4028 reset, 4031 final range, 4046 phase inversion, 4050 SMPL (+76432), 4052
input high-pass cutoff (+76356, default 35), 4054 RED complexity (+76316, default 9), 4060 subframe importance (value /
100 as a float at +76360, default 0.2), 4062 (+76364), 4064 (+76372), 4066 (+76376), 4068 (+76380), 4070 (+76388), 4072
(+76384), 4076 (+76368), 4080 DTX hangover in ms (+76424, default 60), 4084 (+76428), 4090 (+60, and value / 100 at
+76420; defaults 5 and 0.05), 4092 (+64), 4094 (+94912, default 5, 1 to 100: the loss threshold of the FEC decision in
`opus_encode_native_classic` 7845, libopus's fixed 5 in `decide_fec`), 4102 (+94468), 4105 (+76468), 10024 LFE, 10026
energy mask, 11002 force mode, 11018 voice ratio. The meaning of each, and of the decoder requests above, is in
`spec/encoder/settings.md`; `offsets.tsv` names the field of 4080 `encoder_dtx_hangover_ms`.

**Who sets them.** WhatsApp's codec wrapper (`wa_opus.cc`, 9937) creates the encoder with the call's rate, channels and
application and sends 4024 = 3001 (voice), 4012, its complexity (parameter `encoder_complexity`, default 1), 4002 only
without `auto_bitrate` and at most 51000, 4006 = 0 with `cbr`, 4016, 4092 and 4094 when configured, 4022, then for MLow
4050 = 1 on the encoder and the decoder, 4066, 4068 and 4080 from its configuration, 4076 = 1, decoder 4058 and 4074,
and 4056, 4054, 4082 and 4084. It also looks up a `decoder_gain` entry among the codec configuration's key and value
strings (a string compare, 4676, and an integer parse, 4682; its assertions name the function `opus_codec_open`) and,
when the value is nonzero and fits 16 bits, sends decoder request 4034 with it. The WebRTC decoder factory (7556) builds
`AudioDecoderMLowImpl` (constructor 7887), which sends 4050 = 1, 4110 = 0, 4058 (8 or more becomes 3), 4074 (anything
but 8, 12, 16 or 24 kHz becomes 24000), 4096, 4098, 4100, a get of 8010, and 4107. The values come from server-delivered
voip parameters (`spec/encoder/settings.md` lists their names).

## The neural networks

No path in these builds runs the module's neural networks on WhatsApp Web, so recipes need none:

- The decoder can host four networks in libopus's DNN style (blob parser 7755, `linear_init` 7756): `mlowcompanion`
  (a LACE/NoLACE-like postfilter, both builds, initialized by 7779), `bwenet` (bandwidth extension, `nov`), a deep
  PLC model (7762, `nov`) and FARGAN (`nov`); generic kernels 7758-7763.
- Their weights are not in the module. They enter only as weight blobs through decoder requests 4085 and 4089
  (companion), 4109 (bwenet), 4113 (deep PLC) and 4114 (FARGAN), and the encoder's 4085 (DRED's encoder shape).
- No code issues those requests: the constants occur nowhere as call arguments; the ctl's direct callers and its two
  forwarders (15848, 15849) pass other fixed requests; the codec table's requests have constant numbers (4034,
  4090, 4050, 4058, 4074). The module's model manager passes model files to an ExecuTorch loader, not to these
  requests.
- With every gate open that the module honours (decoder complexity 10, postfilter modes 5-7, 4107 = 1, every layout
  and output rate), none of 7755-7764, 7774, 7777-7780 or 7785 runs, and the output equals the output with the
  networks' modes off.

The argument covers every constant request and every direct or forwarded call; it does not trace every
`call_indirect` of the `(i32, i32, i32) -> i32` signature (532 sites in 256 functions) back to its target. A build
that loads weights would show up as changed outputs in the drift check.

## The postfilter gates as measured

LPC postfilter on or off by mode and layout, 16 kHz output (48 kHz for the 32 kHz layout):

| mode | wideband (`0x50`) | low bitrate (`0x54`) | 32 kHz (`0x70`) |
|---|---|---|---|
| 0 | off | off | on |
| 1 | on | on | on |
| 2 | on | on | off |
| 3 (default) | off | off | off |
| 4 | off | on | off |
| 5, 6, 7 | off | off | off (the high band's gain changes, `spec/decoder/highband.md`) |

Decoder complexity (4010) does not change the output, nor do 4078, 4107 and 4110.

## Static data and tables

- `smpl_global_init` (7723) builds 40 heap tables (513,956 bytes), whose pointers sit in the globals 1589420-1589488;
  the MLow encoder and decoder return -112 until it has run. The tables are extracted to
  `codec/src/main/resources/com/github/auties00/mlow/internal/tables` (`tables.tsv`). The word at 1589452 points to
  heap table t28 (the excitation tables 7688 reads); PFFFT's 32-point setup is heap table t25 with its twiddles in
  t26, reached through the first word of t24 (1589480), which also holds the output high-pass's cross-fade windows.
- The static ranges the codec reads are listed by `nov` address in the `rodata` recipe and extracted to `rodata.bin`
  with `rodata.tsv`.

## Differences between the builds

The codec agrees: every derivation gives identical payloads on `sep` and `nov`. The code differs where `nov` added
networks: `nov`'s decoder state is 192,444 bytes against 69,516; `mlow_decode_frame` has 12,009 instructions against
8,848; `nov` has `bwenet`, FARGAN and the deep PLC model, `sep` only `mlowcompanion`; the output high-pass 7775 and
the SMPL decision 7837 are separate functions in `nov` and inlined in `sep`; the encoder's structure is laid out
differently (SMPL flag at +292 in `sep`, encoder size 317,096 + 4,912 per channel), and `opus_encode_native_smpl`
takes 13 arguments in `nov` and 12 in `sep`.

## The function map by area

`nov` and `sep` indices side by side; evidence per row in the TSVs.

#### opus-api

| nov | sep | role | note |
|---:|---:|---|---|
| 7632 | 10345 | `opus_smpl_bandwidth_helper` |  |
| 7752 | 10408 | `opus_frame_size_select` |  |
| 7801 | 10463 | `opus_decode_frame` |  |
| 7802 | 10390 | `opus_smooth_fade` |  |
| 7815 | 10386 | `opus_decoder_init` |  |
| 7816 | 10387 | `opus_decoder_create` |  |
| 7817 | 10388 | `opus_decode_native` |  |
| 7819 | 10391 | `opus_decode` |  |
| 7821 | 10393 | `opus_decoder_ctl` |  |
| 7836 | 10464 | `opus_encode_native_smpl` |  |
| 7837 | - | `opus_smpl_mode_decision` |  |
| 7841 | 10416 | `opus_encoder_init` |  |
| 7844 | 10419 | `opus_is_digital_silence` |  |
| 7845 | 10420 | `opus_encode_native_classic` |  |
| 7850 | 10426 | `opus_encode` |  |
| 7853 | 10429 | `opus_encoder_ctl` |  |

#### framing

| nov | sep | role | note |
|---:|---:|---|---|
| 7703 | 10497 | `mlow_toc_build` |  |
| 7708 | 10502 | `mlow_toc_parse` |  |
| 7798 | 10460 | `opus_packet_parse_smpl` |  |
| 7799 | 10461 | `mlow_packet_samples` |  |
| 7800 | 10462 | `mlow_frame_count` |  |

#### range-coder

| nov | sep | role | note |
|---:|---:|---|---|
| 7583 | 10336 | `ec_encode` |  |
| 7584 | 10337 | `ec_enc_carry_out` |  |
| 7585 | 10338 | `ec_enc_celt_7585` |  |
| 7586 | 10339 | `ec_enc_celt_7586` |  |
| 7587 | 10340 | `ec_enc_celt_7587` |  |
| 7588 | 10341 | `ec_enc_celt_7588` |  |
| 7589 | 10342 | `ec_enc_done` |  |
| 7593 | 10326 | `ec_dec_init` |  |
| 7594 | 10327 | `ec_dec_normalize` |  |
| 7595 | 10328 | `ec_dec_update` |  |
| 7596 | 10329 | `ec_dec_celt_7596` |  |
| 7597 | 10330 | `ec_dec_celt_7597` |  |
| 7598 | 10331 | `ec_dec_celt_7598` |  |
| 7599 | 10332 | `ec_dec_celt_7599` |  |
| 7643 | 10496 | `mlow_dec_cdf_symbol` |  |
| 7700 | 10515 | `mlow_enc_bounded_symbol` |  |
| 7701 | 10516 | `mlow_dec_bounded_symbol` |  |

#### mlow-dec

| nov | sep | role | note |
|---:|---:|---|---|
| 7709 | 10503 | `mlow_decode_parameters` |  |
| 7782 | 10471 | `mlow_decode_frame` |  |
| 7787 | 10475 | `mlow_decode` |  |

#### lsf

| nov | sep | role | note |
|---:|---:|---|---|
| 7620 | 10312 | `silk_a2nlsf_trans_poly` |  |
| 7621 | 10454 | `silk_a2nlsf` |  |
| 7622 | 10455 | `silk_a2nlsf_init` |  |
| 7623 | 10456 | `silk_a2nlsf_eval_poly` |  |
| 7625 | 10314 | `silk_nlsf2a` |  |
| 7649 | 10523 | `mlow_vq_reconstruct16` |  |
| 7677 | 10495 | `mlow_nlsf_to_lpc` |  |
| 7682 | 10544 | `mlow_lsf_interpolate_to_lpc` |  |
| 7683 | 10545 | `mlow_lpc_stabilize` |  |
| 7684 | 10546 | `mlow_lpc_is_stable` |  |
| 7694 | 10547 | `mlow_nlsf_weights` |  |
| 7697 | 10550 | `mlow_nlsf_stabilize` |  |

#### excitation

| nov | sep | role | note |
|---:|---:|---|---|
| 7651 | 10525 | `mlow_magnitude_smooth` | leaky magnitude envelope |
| 7653 | 10527 | `mlow_noise_lcg` |  |
| 7668 | 10541 | `mlow_frac_interp16` |  |
| 7686 | 10520 | `mlow_gain_interpolate` | long-term tap smoothing of the adaptive codebook |
| 7687 | 10521 | `mlow_adaptive_codebook` |  |
| 7688 | 10522 | `mlow_excitation_subframe` | the noise excitation of a subframe |

#### synthesis

| nov | sep | role | note |
|---:|---:|---|---|
| 7666 | 10539 | `mlow_lpc_synthesis16` |  |

#### dsp

| nov | sep | role | note |
|---:|---:|---|---|
| 7572 | 10344 | `silk_lin2log` |  |
| 7574 | 10398 | `silk_log2lin` | SILK's `sigm_Q15` (not `log2lin`) |
| 7650 | 10524 | `mlow_correlation` |  |
| 7657 | 10530 | `mlow_fir1` |  |
| 7658 | 10531 | `mlow_fir1_b` |  |
| 7661 | 10534 | `mlow_symmetric_fir17` |  |
| 7662 | 10535 | `mlow_fir_filter` |  |
| 7663 | 10536 | `mlow_iir1` |  |
| 7664 | 10537 | `mlow_iir2` |  |
| 7667 | 10540 | `mlow_biquad` |  |

#### postfilter

| nov | sep | role | note |
|---:|---:|---|---|
| 7675 | 7471 | `mlow_lpc_reorder` | PFFFT's `zreorder` |
| 7676 | 7472 | `mlow_lpc_postfilter` | PFFFT's real transform (scalar FFTPACK path with the reordering); the LPC postfilter itself is code inside 7782 that calls it |
| 7718 | 10479 | `mlow_biquad_design` |  |
| 7722 | 10512 | `mlow_highpass_design` |  |
| 7775 | - | `mlow_output_highpass` |  |

#### output

| nov | sep | role | note |
|---:|---:|---|---|
| 7652 | 10526 | `mlow_float_to_s16_32767` |  |

#### resampler

| nov | sep | role | note |
|---:|---:|---|---|
| 7576 | 10320 | `silk_resampler_private_up2_hq` |  |
| 7577 | 10321 | `silk_resampler_private_iir_fir` |  |
| 7578 | 10322 | `silk_resampler_private_ar2` |  |
| 7579 | 10323 | `silk_resampler_private_down_fir` |  |
| 7580 | 10324 | `silk_resampler_init` |  |
| 7581 | 10325 | `silk_resampler` |  |
| 7783 | 10473 | `mlow_resample_out` |  |

#### plc

| nov | sep | role | note |
|---:|---:|---|---|
| 7771 | 10509 | `mlow_plc_conceal` |  |
| 7772 | 10510 | `mlow_plc_pitch_extend` |  |

#### dtx

| nov | sep | role | note |
|---:|---:|---|---|
| 7773 | 10511 | `mlow_cng` |  |

#### highband

| nov | sep | role | note |
|---:|---:|---|---|
| 7665 | 10538 | `mlow_iir4` |  |
| 7702 | 10468 | `mlow_encode_highband` | high-band envelope and level indices (encoder) |
| 7707 | 10501 | `mlow_encode_highband_parameters` |  |
| 7710 | 10504 | `mlow_decode_highband_parameters` |  |
| 7711 | 10488 | `mlow_highband_split` | band split into low and high bands (encoder) |
| 7712 | 10489 | `mlow_highband_synthesis` | band merge of the low and high bands (decoder) |
| 7784 | 10472 | `mlow_swb_upsample_48k` |  |

#### mlow-enc

| nov | sep | role | note |
|---:|---:|---|---|
| 7641 | 10517 | `mlow_input_filter` | the voice detector's analysis filter bank |
| 7642 | 10518 | `mlow_encoder_front_end` | the voice detector (SILK's, fixed point) with hangover and DTX |
| 7679 | 10494 | `mlow_analysis_window` |  |
| 7680 | 10542 | `mlow_lpc_analysis` |  |
| 7681 | 10543 | `mlow_reflection_to_lpc` |  |
| 7693 | 10478 | `mlow_analysis_window_init` | excitation search set-up |
| 7706 | 10500 | `mlow_encode_parameters` |  |
| 7713 | 10505 | `mlow_lpc_analysis_b` | subframe autocorrelation by FFT |
| 7714 | 10506 | `mlow_lpc_bwe` | LPC of an emphasized autocorrelation |
| 7720 | 10481 | `mlow_encode_frame` |  |
| 7721 | 10482 | `mlow_encode_subframes` |  |
| 7726 | 10485 | `mlow_encode` |  |
| 15876 | 15398 | `mlow_input_biquad_s16` | the voice detector's filter-bank stage |

#### quant

| nov | sep | role | note |
|---:|---:|---|---|
| 7685 | 10519 | `mlow_excitation_search` | pulse search (greedy and beam) |
| 7695 | 10548 | `mlow_lsf_weights_encoder` | prediction record of the LSF quantizer |
| 7696 | 10549 | `mlow_lsf_quantize` |  |
| 7704 | 10498 | `mlow_vq_rd_search` |  |
| 7705 | 10499 | `mlow_symbol_cost` |  |

#### pitch

| nov | sep | role | note |
|---:|---:|---|---|
| 7654 | 10528 | `mlow_median_small` | argmax by tournament tree |
| 7655 | 10529 | `mlow_median` | indices of the `k` largest values by tournament tree |
| 7656 | 10476 | `mlow_pitch_tracker` | the encoder's bit-rate feedback (not a pitch tracker) |
| 7715 | 10551 | `mlow_pitch_energy` | sliding lag energies of the pitch search |
| 7716 | 10552 | `mlow_upsample2_avg` | 2x upsampling by averaging (pitch search) |
| 7717 | 10553 | `mlow_harmonic_analysis` | harmonic measure of the pitch search |

#### rate

| nov | sep | role | note |
|---:|---:|---|---|
| 7725 | 10484 | `mlow_rate_control` | rate split between primary and in-band FEC bitrates |

#### opus-enc

| nov | sep | role | note |
|---:|---:|---|---|
| 7767 | 10411 | `opus_analysis_mlp` |  |
| 7768 | 10412 | `opus_tonality_analysis` |  |
| 7769 | 10413 | `opus_downmix_and_resample` |  |
| 7770 | 10414 | `silk_resampler_down2_hp` |  |
| 7842 | 10417 | `opus_downmix_int` |  |

#### mlow-init

| nov | sep | role | note |
|---:|---:|---|---|
| 268 | 262 | `init_helper_268` |  |
| 557 | 579 | `init_helper_557` |  |
| 7645 | 10490 | `mlow_init_table_a` |  |
| 7646 | 10491 | `mlow_init_table_b` |  |
| 7647 | 10507 | `mlow_init_table_c` |  |
| 7648 | 10508 | `mlow_init_table_d` |  |
| 7698 | 10513 | `mlow_init_table_e` |  |
| 7699 | 10514 | `mlow_init_table_f` |  |
| 7723 | 10492 | `smpl_global_init` |  |

#### fft

| nov | sep | role | note |
|---:|---:|---|---|
| 7669 | 7466 | `mlow_fft_alloc_helper` |  |
| 7671 | 7467 | `mlow_fft_factor` |  |
| 7673 | 7469 | `mlow_fft_alloc` | PFFFT's setup |
| 7750 | 10379 | `opus_fft` |  |

#### libm

| nov | sep | role | note |
|---:|---:|---|---|
| 259 | 253 | `libm_f32_from_exponent` |  |
| 617 | 634 | `log` | musl 1.1.19's `log`, ported in `MuslLog` |
| 629 | 646 | `exp` |  |
| 630 | 647 | `libm_exp_helper` |  |
| 634 | 651 | `__math_uflowf` |  |
| 643 | 660 | `log10` | musl 1.2.6's `log10`, ported in `MuslLog` |
| 645 | 662 | `libm_eval_as_float` |  |
| 647 | 664 | `logf` |  |
| 679 | 696 | `roundf` |  |
| 1481 | 1497 | `fmod` |  |
| 2951 | - | `fminf` |  |
| 5886 | 7624 | `exp2` |  |
| 7644 | 10469 | `log2f` |  |
| 7689 | 7346 | `exp2f` |  |
| 7690 | 7347 | `libm_top12f` |  |
| 7691 | 7462 | `mlow_log10f_approx` | musl's `log10f` (fdlibm, single precision) |
| 14496 | 14026 | `__cos` |  |
| 14498 | 14028 | `__rem_pio2` |  |
| 14499 | 14029 | `__sin` |  |
| 14500 | 14030 | `cos` |  |
| 14510 | 14041 | `__math_xflowf` |  |
| 14511 | 14042 | `expf` |  |
| 14513 | 14044 | `expm1f` |  |
| 14654 | 14178 | `sin` |  |
| 14698 | 14222 | `tanhf` |  |
| 15779 | 15302 | `__sindf` |  |
| 15780 | 15303 | `__cosdf` |  |
| 15781 | 15304 | `sinf` |  |
| 15782 | 15305 | `cosf` |  |
| 15783 | 15306 | `powf` |  |
| 15784 | 15307 | `libm_zeroinfnan` |  |
| 15789 | 15312 | `lrintf` |  |

#### celt-dec

| nov | sep | role | note |
|---:|---:|---|---|
| 7781 | 10470 | `celt_decoder_reset_helper` |  |
| 7786 | 10474 | `celt_decoder_init` |  |
| 7788 | 10381 | `celt_decoder_ctl` |  |
| 7789 | 10382 | `celt_decode_with_ec` |  |
| 7790 | 10383 | `celt_synthesis` |  |
| 7791 | 10384 | `celt_deemphasis` |  |

#### celt

| nov | sep | role | note |
|---:|---:|---|---|
| 7611 | 10377 | `celt_kernel_7611` |  |
| 7612 | - | `celt_kernel_7612` |  |
| 7613 | 10378 | `celt_kernel_7613` |  |
| 7614 | 10373 | `celt_kernel_7614` |  |
| 7615 | 10374 | `celt_kernel_7615` |  |
| 7616 | 10375 | `celt_kernel_7616` |  |
| 7617 | 10376 | `celt_kernel_7617` |  |
| 7729 | 10352 | `celt_7729` |  |
| 7730 | 10353 | `celt_7730` |  |
| 7731 | 10358 | `celt_7731` |  |
| 7732 | 10359 | `celt_7732` |  |
| 7733 | 10360 | `celt_7733` |  |
| 7734 | 10354 | `celt_7734` |  |
| 7735 | 10355 | `celt_7735` |  |
| 7736 | 10356 | `celt_7736` |  |
| 7737 | 10361 | `celt_7737` |  |
| 7738 | 10362 | `celt_7738` |  |
| 7739 | 10363 | `celt_7739` |  |
| 7740 | 10364 | `celt_7740` |  |
| 7741 | 10365 | `celt_7741` |  |
| 7742 | 10366 | `celt_7742` |  |
| 7745 | 10369 | `celt_7745` |  |
| 7746 | 10370 | `celt_7746` |  |
| 7747 | 10371 | `celt_7747` |  |
| 7749 | 10357 | `celt_7749` |  |
| 7751 | 10380 | `celt_7751` |  |

#### celt-enc

| nov | sep | role | note |
|---:|---:|---|---|
| 7692 | 10477 | `celt_enc_7692` | pulse position hashes (libc `rand`) |
| 7719 | 10480 | `celt_enc_7719` | MLow encoder channel init |
| 7724 | 10483 | `celt_enc_7724` | MLow encoder init |
| 7753 | 10409 | `celt_enc_7753` |  |
| 7754 | 10410 | `celt_enc_7754` |  |
| 7803 | 10466 | `celt_enc_7803` |  |
| 7804 | 10467 | `celt_enc_7804` |  |
| 7838 | 10423 | `celt_enc_7838` |  |
| 7839 | 10465 | `celt_enc_7839` |  |

#### nn

| nov | sep | role | note |
|---:|---:|---|---|
| 7755 | 10561 | `dnn_parse_weights` |  |
| 7756 | - | `dnn_linear_init` |  |
| 7758 | 10554 | `dnn_compute_activation` |  |
| 7759 | 10555 | `dnn_compute_linear` |  |
| 7760 | - | `dnn_kernel_7760` |  |
| 7761 | 10556 | `dnn_kernel_7761` |  |
| 7762 | - | `dnn_plc_model_init` |  |
| 7763 | - | `dnn_kernel_7763` |  |
| 7764 | - | `dnn_postfilter_forward` |  |
| 7774 | - | `dnn_adaptive_filter` |  |
| 7779 | 10560 | `mlowcompanion_init` |  |
| 7780 | 10559 | `dnn_bwe_forward` |  |
| 7785 | - | `dnn_plc_forward` |  |

#### runtime

| nov | sep | role | note |
|---:|---:|---|---|
| 655 | 672 | `malloc` |  |
| 657 | 674 | `free` |  |
| 663 | 680 | `calloc` |  |
| 14613 | 14138 | `malloc_internal` |  |
| 14616 | 14141 | `free_internal` |  |
| 14617 | 14142 | `allocator_helper` |  |
| 14644 | 14169 | `runtime_helper` |  |
