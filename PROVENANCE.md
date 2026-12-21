# Provenance

How mlow is derived, and what may and may not be read while working on it. `provenance.tsv` records each class;
this file records the process and the rules.

## The reference

**The shipped WhatsApp Web voip module is the only normative reference.** It is the WebAssembly module that
WhatsApp Web downloads for calls, which carries Meta's MLow codec inside its Opus build (the "SMPL" mode). mlow reads
it as a binary (sections, disassembly, data segments; it has no name section) and runs it in the oracle (`oracle/`)
on synthetic input. Nothing else describes MLow's behavior authoritatively.

**No permissive source of MLow exists**, so Smalt's rule "port only from permissive sources" cannot be met for it,
and the trained tables a decoder needs exist only in the module. mlow therefore makes one written exception to that
rule:

> **Behavior, constants and tables observed in the shipped module, for interoperability**, may be implemented and
> extracted. Every other port in mlow (libopus and SILK through Smalt, musl's libm, PFFFT) stays under the permissive
> rule and keeps its upstream notices (`THIRD-PARTY-NOTICES`).

The project's position is that this is legitimate reverse engineering of a public product, for interoperability: mlow
observes what the shipped codec does and implements it so that its packets and samples interoperate with WhatsApp's.

The spec (`spec/`) records the module's arithmetic as functional facts (formula, summation order, precision, the libm
function used), never as transcribed code. The repository never contains the module, patched or not, or its
disassembly or decompiled text: only its outputs on mlow's own synthetic input (the fixtures), the recipes that
produce them, and the tables extracted from it.

## Clean-room level: lenient

The same person may read the shipped module (binary, sections, disassembly, data segments, oracle runs) and write the
Java from it. A strict clean room (separate readers and writers, implementation only from a spec) was considered and
declined: the target is bit-exact, and every last-ULP difference would have to travel through a spec revision. `spec/`
documents each stage (formulas, state, precision, table names) alongside the code; it is not a gate between separate
readers and writers.

## What may and may not be read

These hold for everyone working on mlow, in every role, review included.

- **Never read: the smpl C tree.** It is a libopus fork with an `smpl/` directory, of unknown origin and with no
  license. It is not used at all, not even as a map.
- **Never read: the implementation code of whatsapp-rust** (oxidezap/whatsapp-rust) and of its oracle tools, and **the
  bodies of Cobalt's MLow classes** (the `mlow` package of Cobalt and its NetEq decoder seam). Both derive from the C
  tree. Listing their file names is allowed; opening them is not.
- **Never read: GPL or LGPL source.**
- **May be read:**
  - the shipped module, as a binary and through oracle runs;
  - RFC 6716;
  - Smalt's source;
  - the permissive upstreams as published (libopus, musl, PFFFT);
  - Meta's public descriptions of MLow;
  - whatsapp-rust's test data files, its test data `PROVENANCE.md` and `README.md`, and its published hashes;
  - the JavaScript of a WhatsApp Web snapshot, read only;
  - Cobalt's generic WebAssembly tooling, which is not MLow code;
  - Cobalt's `tools/extracts/web/voip-params.json`: the wire paths and types of the voip parameters, extracted from
    the voip module, not MLow code.
- One functional description of how Cobalt's NetEq decoder calls the MLow postfilter (no code) informed only the API
  decision that the postfilter is a decoder option and not a public stage.
- libopus names and constants used in the function map (`oracle/FUNCTIONS.md` and each build's `functions.tsv`) and
  in `spec/` come from general knowledge of BSD libopus and from Smalt's port, never from the C tree.

## Oracle builds

The oracle runs builds pinned by file name, size and SHA-256 in `oracle/builds.tsv`, read from `MLOW_ORACLE_DIR` or a
snapshot store (`MLOW_SNAPSHOT_STORE`), and refuses any mismatch. Every fixture and table is derived on both pinned
builds, which must agree byte for byte (the drift check):

| Id | Web revision | Snapshot | Module | Size | SHA-256 |
|---|---|---|---|---:|---|
| `sep` | 1048738070 | `1048738070-6343e6aa870c` (2026-09-29) | `qCNGOPPshq1.wasm` | 11,060,464 | `67bc7cefb07b65282640413b25c1ad9712bb19f84663ff40680a1b68d5e693c0` |
| `nov` | 1052938686 | `1052938686-7b0055476afb` (2026-11-03) | `-qEX3G_xaHP.wasm` | 11,490,048 | `44ef0533bb825ebee97f304f85ab1ac3ca50f4c4243ff1a066ee774f9fd418e7` |

A third build (`O4cDmmXP6rI.wasm`, 10,264,273 bytes,
`c2244b76511e2c6293e660754797a267a090437edea34d8d50d1e543f4ab5b73`, revision unknown) was examined only for the
voip parameters' keys and is not pinned. None of the three equals either of the captures whatsapp-rust publishes
hashes for (`JgwtTQVeWPm`, `97259423...`, and `S_ivh1PriOA`, `e55e43ba...`), so mlow's output has not been checked
against those published hashes.

## What comes from permissive sources

Each of these is copied or ported with its notice, named in the class's `/* Ports ... */` header and listed in
`THIRD-PARTY-NOTICES`.

| Upstream | License | Through | What | Where |
|---|---|---|---|---|
| libopus 1.6.1 | BSD 3-Clause | Smalt 1.0.0 (MIT) | The range decoder and encoder (`celt/entcode.c`, `entdec.c`, `entenc.c`) | `internal.bitstream` |
| libopus 1.6.1 (SILK) | BSD 3-Clause | Smalt 1.0.0 (MIT) | The front part of `silk/NLSF2A.c` (cut after the Q17 polynomial, as the module is) | `internal.decoder.Nlsf2A` |
| libopus 1.6.1 (SILK) | BSD 3-Clause | Smalt 1.0.0 (MIT) | `silk/A2NLSF.c`, `silk/bwexpander_32.c` | `internal.encoder.A2Nlsf` |
| libopus 1.6.1 (SILK) | BSD 3-Clause | Smalt 1.0.0 (MIT) | SILK's resampler (`silk/resampler*.c`, its ROM, structures and macros), scalar kernels only | `internal.resampler` |
| libopus 1.6.1 (CELT) | BSD 3-Clause | Smalt 1.0.0 (MIT) | The CELT decoder with the band, energy, PVQ, LPC, pitch, MDCT and mode code it uses, and KISS FFT as modified in libopus; adapted to the module's decoder (libopus 1.4 shape, the module's twiddles, musl's `exp` and `cos`) | `internal.celt` |
| libopus 1.6.1 | BSD 3-Clause | Smalt 1.0.0 (MIT) | The tonality analysis (`src/analysis.c`) and its network's weights (`src/mlp_data.c`); the network's layers are implemented from the module's code | `internal.encoder.TonalityAnalysis`, `AnalysisMlpData` |
| musl 1.2.6 | MIT (Arm Limited, MIT; FreeBSD msun, Sun Microsystems notice) | Emscripten's copy, as the module links it | `expf`, `logf`, `log2f`, `powf`, `exp` and their data; `log10f`; `cos`, `sinf`, `cosf` with their kernels and argument reduction; `tanhf`, `expm1f`; `log10` | `internal.math.Musl`, `MuslLog` |
| musl 1.1.19 | MIT (FreeBSD msun, Sun Microsystems notice) | | `log` (`src/math/log.c`), the form the module links | `internal.math.MuslLog` |
| PFFFT (webrtc-audio-processing 2.1, scalar code) | FFTPACK license (Julien Pommier; UCAR) | Smalt 1.0.0 (MIT) | The scalar forward and backward real transforms | `internal.decoder.Pffft` |

The test kit's `CopiedState` is adapted from Smalt's (MIT). Every libm port was checked against the module's code and
tested on the calls the oracle records.

## Records

- **A header above `package`** in every main class (`module-info.java` and `package-info.java` carry none):
  - `/* Implements MLow per spec/decoder/lpc.md. */` for code written from the module and the spec;
  - `/* Ports libopus 1.6.1 (celt/entdec.c) through Smalt 1.0.0 (RangeDecoder.java). Copyright Xiph.Org Foundation
    and contributors; BSD 3-Clause. Copyright Smalt authors; MIT. Modified for mlow. */` for permissive code;
  - `/* Data: extracted from the WhatsApp Web voip module, builds 67bc7cef (sep) and 44ef0533 (nov), recipe
    tables.recipe. */` for extracted data.

  A class that combines kinds names each.
- **`provenance.tsv`**, one row per class and per data file: class, kind (implements, ports, data, generated), inputs
  (spec files, upstream files and versions, module builds and recipes), role, date.
- **`THIRD-PARTY-NOTICES`**: libopus, Smalt, musl and PFFFT, with their license texts; shipped in the jar.
- Headers, rows and notices are kept by review, not by a lint. A new class gets its header and row in the commit that
  adds it.
