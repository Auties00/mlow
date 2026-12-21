# mlow

mlow is a pure-Java (Java 26) implementation of MLow, WhatsApp's low-bitrate voice codec: a decoder and an encoder,
built on Smalt (`smalt-core`, and optionally `smalt-aot`, imported through `smalt-bom`). Both are bit-exact against
the codec WhatsApp Web ships: a WebAssembly module that the oracle runs in the JVM through Chicory, and the only
reference for MLow's behavior. Contributors start at `CONTRIBUTING.md`; the provenance process is in
`PROVENANCE.md`; the codec is specified stage by stage in `spec/`.

## Scope

- **Decoder** (`MlowDecoder`): every packet an MLow stream carries: MLow frames of the 16 kHz layout (wideband and
  low rate) and of the 32 kHz layout (with the high band), of one or two coded channels, CELT frames, and the Opus
  layer's switches between them (cross-fade, redundancy frames both ways); MLow frames of 10, 20, 60 and 120 ms;
  concealment, recovery from in-band FEC, DTX and comfort noise; the LPC postfilter modes 0 to 7 and the high band's
  cutoff as options; 8, 16, 24 and 48 kHz output, mono or stereo, 16-bit or float.
- **Encoder** (`MlowEncoder`): mono or stereo input at 8, 12, 16, 24 or 48 kHz (24 and 48 kHz coded in the 32 kHz
  layout; stereo coded as two MLow channels, or their mix at low bitrates) in 10, 20, 60 or 120 ms frames, MLow
  packets only (the bitrate ceiling of 51000 bit/s keeps the Opus layer's mode decision on MLow), with each frame's
  voice activity and DTX outcome, and the settings WhatsApp sends during a call (bitrate, complexity, in-band FEC,
  packet loss, DTX and its hangover, the voice detector's tuning, subframe importance).
- **Packets** (`MlowPackets`, `MlowToc`, `MlowMode`): the TOC and frame helpers over plain arrays.
- **AOT** (`MlowTraining`): training workloads for an application's JDK ahead-of-time cache, through `smalt-aot`.
- The API is the raw codec kernel a VoIP stack consumes: no transport framing (RTP, redundancy packing), no jitter
  buffer. The postfilter and the cutoff are decoder options, not public stages; the bandwidth extension stays
  internal. What is left out on purpose is listed under "Known limits".

## Build

- Maven, JDK 26 (as `JAVA_HOME`); no Maven wrapper. `mvn install -DskipTests` from the root builds everything;
  `mvn -pl codec verify` runs the codec's tests, which never need the module.
- Smalt is resolved as `smalt-bom` at `smalt.version` (`pom.xml`), a release on Maven Central. The tests use Smalt's
  test kit (`Skip`, `testkit.io.TimedInterrupts`) from core's test jar, in test scope only; Smalt does not publish
  it, so building and testing mlow need it installed first, from Smalt's repository at the release's tag
  (`SMALT_REF` in `.github/workflows/ci.yml`): `git clone https://github.com/Auties00/Smalt`, `git checkout v1.0.0`,
  `mvn install -DskipTests -pl core -am`. `CopiedState` is mlow's own, in its `testkit` package.
- Run tests targeted (`mvn -pl codec test -Dtest=MlowPacketsTest`, or one stage test); the full suite, the fuzzing
  and the allocation gate run on CI. Keep heaps modest: `-Dmlow.test.jvmArgs=-Xmx1g` passes options to the test JVM
  (CI uses it; the oracle's tests default to `-Xmx1g`).
- The fuzz targets (`fuzz` test package, Jazzer) run in their own surefire execution, `fuzz`, so that Jazzer's Java
  agent never instruments the classes the allocation tests measure. A normal build replays their seeds and saved
  inputs. Fuzzing one target:
  `JAZZER_FUZZ=1 mvn -pl codec test-compile surefire:test@fuzz -Dtest='MlowDecoderFuzzTest#calls'`
  (targets: `MlowDecoderFuzzTest#calls`, `MlowDecoderFuzzTest#packets`, `MlowEncoderFuzzTest#calls`). CI adds
  `-Dmlow.fuzz.failIfNoSpecifiedTests=true`, so that a renamed target fails instead of fuzzing nothing. A finding is
  written under the target's `*FuzzTestInputs` directory and is kept there as a regression input.
- The allocation gate (JMH's `gc.alloc.rate.norm` with escape analysis off; budget 8 B/op in the worst measured
  iteration of each case, which leaves room only for JMH's own allocations): `mvn -pl codec test-compile exec:exec
  -Dexec.executable=java -Dexec.args="-Xmx512m -cp %classpath com.github.auties00.mlow.bench.AllocationGate"`, over
  `bench.MlowDecodeBenchmark` and `bench.MlowEncodeBenchmark`. A new hot path gets a case there.
- forbidden-apis runs in `verify` with `tools/lint/forbidden-math.txt` (no transcendental `java.lang.Math`) and
  `tools/lint/forbidden-exceptions.txt` (no `UncheckedIOException`, no `CancellationException`), Smalt's signatures.
- Test data variables (see "Fixtures and test data"): `MLOW_TESTDATA` (`-Dmlow.testdata`; default
  `~/.mlow/testdata`; give an absolute path, since the tests run in `codec/`), `MLOW_TEST_REQUIRE_TESTDATA=true`
  (`-Dmlow.test.requireTestdata=true`) to fail instead of skip, `MLOW_TESTDATA_DIR` (a local archive store for
  `testdata.py fetch`), `-Dmlow.devFixtures=<dir>` (a development fixtures directory, never committed).
- The oracle reads the module from `MLOW_ORACLE_DIR` (a directory holding the pinned files by name) or from a snapshot
  store, `MLOW_SNAPSHOT_STORE` (`<snapshot>/natives/<file>`, as `oracle/builds.tsv` names them). Deriving needs one of
  the two set; there is no default location, and the oracle's test that reads the pinned builds skips with
  `oracle:whatsapp-module` while neither holds them.

## Layout

| Path | Artifact | Contents |
|---|---|---|
| `codec` | `mlow` (JPMS `com.github.auties00.mlow`) | The codec; the only published artifact |
| `oracle` | `mlow-oracle`, never published | Runs the shipped module in Chicory; derives the fixtures and tables |
| `oracle/FUNCTIONS.md` | | The function map of the pinned builds: roles, call trees, settings, evidence |
| `spec` | | The specification of the codec, stage by stage |
| `tools/lint` | | forbidden-apis signatures |
| `tools/testdata` | | `testdata.py` and `archives.tsv`, for the hosted probe parts (see its `README.md`) |
| `provenance.tsv`, `THIRD-PARTY-NOTICES` | | Provenance per class; the notices of the permissive upstreams |

The root `pom.xml` is `mlow-parent`: it imports `smalt-bom` without inheriting Smalt's build, and follows Smalt's
plugin versions and its compiler, test and forbidden-apis configuration. Its `sign` profile builds sources, javadoc
and signatures for `mlow` and the parent pom only.

### The codec's packages

- `com.github.auties00.mlow`, the only exported package: `MlowDecoder` and `MlowDecoderOptions`, `MlowEncoder`,
  `MlowEncoderOptions` and `MlowEncodeResult`, `MlowPackets`, `MlowToc`, `MlowMode`, `MlowTraining`. Both codecs also
  implement Smalt's pulled `AudioDecoder`/`AudioEncoder` contracts. `codec()` is `Codec.UNKNOWN_AUDIO`: Smalt has no
  MLow constant, and `OPUS` would let an Opus decoder or an Opus container mapping misread MLow's TOC.
- `internal.framing`: `PacketParser`, a packet's frame layout (TOC, frame count, frame lengths) and its validation.
- `internal.bitstream`: the range decoder and encoder and their shared state (copied from Smalt's libopus port), and
  `Symbols`, MLow's symbol reads.
- `internal.decoder`: `PacketDecoder` is the module's Opus layer (MLow and CELT modes, transitions, redundancy,
  concealment chunks, recovery, the soft clip and the 16-bit conversion, in one or two output channels, and the MLow
  call's handling of two coded channels); `FrameDecoder` decodes the MLow frames of one coded channel, with
  `FrameParser`, `ParameterDecoder` and `FrameParameters` (a payload's parameters, parsed before any state changes),
  `Lsf` and `Nlsf2A` (LSF to filters), `Excitation`, `Filters`, `Highpass`, `HarmonicPostfilter`, `Concealment` (PLC,
  comfort noise, background noise), `Highband` and `Upsampler` (the 32 kHz layout), `Pffft` (the LPC postfilter's
  transform) and `Toc`.
- `internal.encoder`: `PacketEncoder` is the Opus layer in MLow mode (conversions, bitrate, the tonality verdict, the
  packet's finish); `EncoderControl` the module's encoder control block and rate split; `ChannelEncoder` the MLow
  encoder (one or two coded channels, the switches between them); `FrameEncoder` the frame encoder; then the stages:
  `Vad`, `TonalityAnalysis` with `AnalysisMlpData`, `LpcAnalysis`, `AnalysisFilters`, `SearchSetup`, `PitchAnalysis`,
  `Tournament`, `RateFeedback`, `LsfQuantizer` with `A2Nlsf`, `HighbandAnalysis`, `ExcitationStage`, `SubframeEncoder`
  with `SubframeState` and `SubframeInputs`, `PulseSearch`, `Correlation`, and `ParameterEncoder` with
  `ParameterRecord`. Decoder classes the encoder reuses are public in their package (internal packages are not
  exported).
- `internal.celt`: Smalt's CELT decoder, copied and adapted to the module's (its libopus 1.4 decoder shape, its
  twiddles read from the module's static data, musl's `exp` and `cos`).
- `internal.resampler`: SILK's resampler, copied from Smalt (scalar kernels only).
- `internal.math`: `Musl` and `MuslLog` (the musl libm functions the module links) and `Libm` (the module's `roundf`,
  `lrintf`, `fmaxf` and checked conversions).
- `internal.tables`: `Tables`, one little-endian arena holding the module's static-data ranges (`rodata.bin`,
  `rodata.tsv`) and the tables the module builds at initialization (`tNN.bin`, `tables.tsv`), with relocated
  pointers; `TableRoles`, the arena address of every table the codec reads, by role.
- `internal.aot`: the training workloads behind `MlowTraining` (`EncodeWorkload`, `DecodeWorkload`,
  `TrainingSignal`).

Tests: `fixtures` (`FixtureStream`, `FixtureFile`, `FixtureManifest`, `Testdata`, `FixturesTest`), `testkit`
(`CopiedState`, adapted from Smalt's; `AllocationRound`, the allocation tests' measure), `fuzz`, `bench`, the stage
tests under `internal.decoder`, `internal.encoder` and `internal.math`, and the API and contract tests at the top.

## The oracle

- `ModulePatcher` rewrites the module so that Chicory runs it on one thread (atomics turned into plain memory
  operations, helpers appended), exports the functions recipes name, and inserts probes (an imported call at a
  function's entry and exit, with its arguments and result). `EmscriptenHost` provides the imports the start-up
  reaches; the codec calls reach none. `OracleSession` patches and instantiates the module, runs `smpl_global_init`
  (which builds the tables on the heap), snapshots the memory and restores it before every recipe, so that a fixture
  depends only on its recipe and the build. `Spike` (with `oracle/node/spike.mjs`) encodes and decodes one stream
  under Chicory and under Node: the smoke test of a build.
- **Pinned builds.** `oracle/builds.tsv` pins two builds, `sep` and `nov`, by SHA-256 and size (`PROVENANCE.md` lists
  them); `OracleBuilds` refuses any other bytes. They are different compilations of the same codec: their function
  indices, structure offsets and heap layouts differ, their output does not.
- **Stage map.** `oracle/recipes/<build>/functions.tsv` names every mapped function by role (`mlow_toc_parse`,
  `mlow_encode_frame`, ...) and `offsets.tsv` the structure offsets of each build. Recipes, probes and the code's
  comments use roles, never indices; `oracle/FUNCTIONS.md` gives the method, the call trees and the evidence for each
  role.
- **Recipes** (`oracle/recipes/derivations/<name>.recipe`, format in `Recipe`'s documentation) are of kind `stream`
  (signal, encoder requests in order and scheduled, decoders, decode passes with their loss patterns, probes),
  `tables` (the heap tables after initialization) or `rodata` (ranges of static data, named by their `nov` address).
  `index.txt` lists the recipes `Derive` runs by default. Recipes are class-path resources: rebuild the oracle after
  adding one, or pass a path ending in `.recipe`.
- **Derive.** With `MLOW_ORACLE_DIR` or `MLOW_SNAPSHOT_STORE` set, after `mvn -q -pl oracle -am install
  -DskipTests`, from the repository root: `java -Xmx2g -cp
  <classpath> com.github.auties00.mlow.oracle.Derive [--builds nov,sep] [--recipes all|name,...] [--fixtures DIR]
  [--probes DIR] [--check]`, the class path being `oracle/target/classes` and the oracle's dependencies (`mvn -q -pl
  oracle dependency:build-classpath -Dmdep.outputFile=target/classpath.txt` lists them). Every selected recipe runs
  on every selected build; the first build writes, and every other must give the same payload byte for byte, or the
  run exits with status 2 and writes nothing: **the drift check**. With `--check` nothing is written: the payloads are
  compared with the manifest and the table files (status 3 on a difference). Chicory compiles each module when it
  instantiates it (minutes per build); a recipe then takes seconds. Run one derivation at a time.
- **Tables.** The heap tables need two builds: a value that differs between them and points into the same block in
  each is a pointer (relocated in the arena); anything else must agree. A one-build run neither writes nor checks
  them. The rodata check (`CodeConstants`) reads the code: every address a mapped `nov` function uses inside a rodata
  range must be read by the paired `sep` function with the same bytes, at one shift per range; a range reached only
  through a pointer table is named `*_by_pointer`.
- **Outputs.** Each fixture's stream part goes to `codec/src/test/resources/fixtures`, with its entry in
  `manifest.json` (`payload_sha256`, the hash the builds agreed on, `file_sha256`, the recipe's and the input's
  hashes, packet counts and TOC histograms); its probe part goes to `MLOW_TESTDATA/probes`; the tables go to
  `codec/src/main/resources/com/github/auties00/mlow/internal/tables`. The manifest keeps the entries of the recipes
  not run. A recipe's text is part of its fixture's identity: a changed recipe is derived again.

### Fixtures and test data

The stream part (input, packets, final ranges, every decode pass's PCM, tables, metadata) is committed, and every
end-to-end test runs from it. The probe part (the per-stage probe records) is hosted: pinned by SHA-256 in
`tools/testdata/archives.tsv`, unpacked into `MLOW_TESTDATA` by `python tools/testdata/testdata.py fetch` (from GHCR,
or from a store directory with `--from`). `Fixture.merge` rebuilds the whole payload from the two parts, and
`FixturesTest` checks it against `payload_sha256`. A stage test whose probe part is absent skips with
`[env:mlow-testdata]`. `tools/testdata/README.md` describes packing and publishing.

### Adding a fixture

1. Write `oracle/recipes/derivations/<name>.recipe`, starting from a recipe of the same family, with a low
   `probe.limit`. Every capture must be build-independent: capture memory at an argument (`mem(arg1,f32,16)`), never
   a pointer value or a heap address, and nothing past a buffer's end.
2. Develop against `nov` alone if that helps (`--builds nov --fixtures <scratch dir>`, read by the tests through
   `-Dmlow.devFixtures`), but commit only fixtures derived on both builds. A probe that captures a whole structure by
   its layout cannot pass the drift check: keep such recipes out of the repository.
3. Add the name to `index.txt`, rebuild the oracle, run `Derive --recipes <name>` on both builds, and write the test
   that reads it (`FixtureStream.load(name)`, `probes(role)`).
4. When the recipe probes, pack its probe part (`python tools/testdata/testdata.py pack --store <dir>`); a maintainer
   pushes the archives. The recipe, `index.txt`, the stream part, `manifest.json` and `archives.tsv` go in one commit.

### Adding a build

A new build gets a row in `builds.tsv` once `Spike` gives the same output on it under Chicory and Node, its own
`functions.tsv` and `offsets.tsv` (each role found by signature, constants and call graph, then confirmed by
tracing), and a `Derive --check` of every recipe with it in place of a pinned build. A table it moves changes
`TableRoles` and the rodata recipe only.

## Provenance rules

Never break these. `PROVENANCE.md` has the full text and the reasons.

- **The shipped WhatsApp Web voip module is the only reference for MLow.** Read it as a binary (sections,
  disassembly, data segments) and run it in the oracle; implement the behavior, constants and tables observed there,
  for interoperability. Record its arithmetic in `spec/` as facts (formula, order, precision, libm function), never as
  transcribed code.
- **Never open or read** the smpl C tree (a libopus fork with an `smpl/` directory, of unknown origin and without a
  license), the implementation code of whatsapp-rust and of its oracle tools, or the bodies of Cobalt's MLow classes
  (its `mlow` package and its NetEq decoder seam). Listing their file names is allowed; opening them is not. Never
  read GPL or LGPL source.
- **Allowed sources:** the module; RFC 6716; Smalt's source; the permissive upstreams as published (libopus, musl,
  PFFFT); Meta's public descriptions of MLow; whatsapp-rust's test data files, its test data `PROVENANCE.md` and
  `README.md`, and its published hashes; the JavaScript of a WhatsApp Web snapshot, read only; Cobalt's generic
  WebAssembly tooling and its extract of the voip parameters' wire paths (`tools/extracts/web/voip-params.json`),
  neither of which is MLow code.
- Code from a permissive source keeps its notice: a `/* Ports ... */` header naming the upstream, its version and
  files (and Smalt's class when it came through Smalt), and an entry in `THIRD-PARTY-NOTICES`.
- **Every main class** carries a header above `package` and a row in `provenance.tsv`:
  - `/* Implements MLow per spec/decoder/lpc.md. */` for code written from the module and the spec;
  - `/* Ports libopus 1.6.1 (celt/entdec.c) through Smalt 1.0.0 (RangeDecoder.java). Copyright ...; BSD 3-Clause.
    Copyright Smalt authors; MIT. Modified for mlow. */` for permissive code;
  - `/* Data: extracted from the WhatsApp Web voip module, builds 67bc7cef (sep) and 44ef0533 (nov), recipe ... */`
    for extracted data.

  A class that does more than one names each. `module-info.java` and `package-info.java` carry none. Headers and rows
  are kept by review, not by a lint.
- **Never commit the module**, patched or not, or its disassembly or decompiled text (`.gitignore` covers `*.wasm`,
  `*.wat`, `*.dis` and `*.objdump`). The repository holds the recipes, the fixtures the module produced from mlow's
  own synthetic input, and the tables extracted from it. Tools that print the module's code stay outside the
  repository too.
- The oracle runs only pinned builds; a build is pinned by hash before it is used.

## Correctness

- **Bit-exact or nothing.** The decoder's samples and final ranges, and the encoder's packets and final ranges, equal
  the module's on every fixture, end to end and at every probed stage. There is no tolerance: no `Tolerance`, no
  "close enough", no last-ULP exception; floats are compared by their raw bits. A stage that is not bit-exact is not
  done, and a setting whose output differs between the two pinned builds is not offered.
- Follow the module's arithmetic instruction by instruction: f32 where it computes in f32, f64 where it promotes;
  its summation order and its loop splits; no `Math.fma` (WebAssembly has no fused multiply-add, and the module uses
  no SIMD); its rounding (`Libm.roundf`, `Libm.lrintf`; `Math.round` and `Math.rint` differ); and its libm, which is
  musl's (`Musl`, `MuslLog`): neither `StrictMath` nor `Math` gives musl's last bits. A new libm function is ported
  from musl's source in the version and variant the module links (checked against its code) and tested on every call
  a probe recipe records.
- **Debugging a mismatch, stage by stage.**
  1. Find the first difference along the path: the end-to-end tests report the first packet or sample that differs;
     the stage tests feed the Java a probed function's entry capture and compare its exit capture.
  2. If that stage has no probe, add one to a development recipe (`nov` alone is fine) around the suspect function
     and its callees, and narrow down until one function's output differs.
  3. Read that function exactly: slice its body out of the module, print it with wabt's `wasm2wat --fold-exprs`, and
     convert the folded expressions to fully parenthesized infix with hex float constants. Never take arithmetic from
     `wasm-decompile`: it rounds float constants to six decimals (`2.4e-7` prints as `0.0f`) and drops the
     parentheses between operators of equal precedence (`-1 / (x * x)` prints as `-1.0f / a * a`).
  4. Fix the Java, record the fact in `spec/`, and keep the probe in a committed recipe if a test should hold it.
- **Tables are named by role.** Code reads a table through `TableRoles` (`Tables.rodata(<address in nov>)` or
  `Tables.heap(<index>)`) and follows the pointers the arena holds; never hard-code an arena offset or another build's
  address. A table the code starts to read needs its range in `rodata.recipe` (checked on both builds by the code
  check) and a constant in `TableRoles`.

## Codec contracts

These follow Smalt's rules (its `CLAUDE.md`, Rules) as they apply to a pair of audio codecs.

- **Exceptions.** Checked only. A malformed packet is `MediaException.Malformed`, found by explicit validation
  before the state changes ("no net"): a parser checks every length, index and count before it uses it, and nothing
  catches `RuntimeException`, `IndexOutOfBoundsException` or an `Error` to relabel it. What the format allows but
  mlow does not implement is `MediaException.Unsupported`. `IllegalArgumentException`, `IllegalStateException` and
  `IndexOutOfBoundsException` are for the caller's own mistakes (array bounds, option ranges, a pulled block still
  due), never for packet bytes. A broken bundled resource is an `InternalError`. Exported methods declare only
  `MediaException`'s categories and `InterruptedException`, never a leaf of `Unsupported`, and mlow defines no
  throwable. `ExceptionModelTest` checks all of this on the class files.
- **Interrupts.** Every codec call (`decode`, `conceal`, `recover`, `encode`, `poll`, `finish`) declares
  `InterruptedException`; no constructor does. A call checks the interrupt after its argument checks and before any
  state change, then codes at most one packet or frame without another check. So a call that ends with
  `InterruptedException` had no effect, and made again it gives the output of an uninterrupted run, bit for bit; an
  interrupt that arrives during the work leaves the status set for the next call. The contract tests interrupt every
  call from another thread at random moments (`TimedInterrupts`).
- **Atomic failures.** A call that throws leaves the codec as it was: parameters are parsed before synthesis, and a
  multi-frame packet or a recovery restores a full checkpoint when a later frame fails.
- **Checkpoints.** Every state class has a `copyFrom` next to its fields that copies every field. `CopiedState`
  checks it by reflection; each field it skips is listed with its reason (pull state, constants every instance shares,
  scratch), and the scramble test overwrites every skipped scratch field in a copy and requires the copy to continue
  bit for bit, which shows that the codec writes that memory before reading it. Skip the field that holds a scratch
  object, never every field of a class whose instances also hold kept state. `reset()` returns to the state of a new
  codec and keeps the options (the encoder also its live settings).
- **Pulled codecs.** The decoder's `decode(Packet)`/`poll()` and the encoder's `encode(AudioBuffer)`/`poll()` follow
  Smalt's pull contract (one block per packet, the drained rule, output valid until the next call). The encoder
  buffers samples and codes one frame per `poll()`, so `encode`, `poll` and `finish` are atomic without a checkpoint.
- **Allocation.** Once warm, the array methods of both codecs (decode, conceal, recover and encode, 16-bit and float)
  and the decoder's pull path allocate nothing: every `MlowEncodeResult` is created when the class loads, and buffers
  are sized at construction. The `ThreadMXBean` tests and the JMH gate hold it. The tests measure one round after three
  warm ones (`testkit.AllocationRound`), after interning the string constants of the codec's classes and the test's and
  loading their signatures' classes, which HotSpot otherwise does on the calling thread when it first queues one of a
  class's methods for C2.
- **No threads, no Vector API.** Codec work runs on the caller's thread; never start a thread. No Vector API until a
  measured need appears. Instances are not thread-safe.
- **Limits.** A packet is bounded by the format (120 ms, the frame count in its TOC); an input that declares a size or
  count that drives an allocation is checked against Smalt's `MediaLimits` first.

## Known limits

Each is deliberate; lifting one starts with a fixture derived on both builds.

- **Stereo at 48 kHz** takes an explicit bitrate: its automatic bitrate, above 96000 bit/s, would take the Opus
  layer to CELT. The encoder forces the coded channels to the input's (request 4022), as WhatsApp's codec does; the
  Opus layer's own decision (4022 automatic) is not offered.
- **CBR.** The encoder does not offer CBR padding: `sep`'s encoder refuses request 4006 = 0 (-3), so no CBR packet of
  the encoder passes the drift check. The decoder takes `nov`'s CBR packets (`multiframe-cbr`, given to both builds
  through `decoder.packet`) and packets of several frames framed by hand (`multiframe-joined`, `celt-padded`).
- **The decode gain** (request 4034) is not offered: `sep` and `nov` give different output for it. WhatsApp's codec
  wrapper sets it when the codec configuration carries a nonzero `decoder_gain` entry; a caller can apply the gain on
  its side. mlow decodes at gain 0, where the builds agree and the Opus layer passes the MLow samples unchanged.
- **Decoder complexity** (request 4010) is not offered and stays at its default, 10. It gates only the neural networks
  and the first of mode 7's two hysteresis evaluations (`spec/decoder/highband.md`), which differ from one only when
  `neuralBitrate + neuralMargin` wraps.
- **The neural networks** (the DNN postfilter, the bandwidth extension, deep PLC) are not implemented: their weights
  are not in the module, and no path that WhatsApp Web's settings take reaches them. Postfilter modes 5 to 7 carry
  only their non-neural effects (the gate, the high band's level, mode 7's bitrate meter, whose bitrate and margin,
  requests 4096 and 4098, are decoder options).
- **RED**, the secondary encode that reads requests 4054, 4056 and 4084, is out of scope; `HighbandAnalysis` has only
  the main encoder's plain mode of the module's high-band analysis; the modes for RED are not ported.
- **Encoder input**: float input is rounded to 16 bits as the Opus layer rounds it. The input rate and channels are
  fixed for the encoder's life.
- **Requests the encoder API does not offer:** 4052, 4064, 4070, 4072 and 4105, which WhatsApp never sends (they stay
  at the module's defaults); 4076, fixed at 1 as WhatsApp sets it; 4036, the input bit depth (16-bit input only);
  4092 and 4094, which WhatsApp sends when configured and which do not change MLow packets
  (`spec/encoder/settings.md`; `fec-r4094` for 4094). Rate switches and frame-duration changes inside one stream are
  not offered (the frame duration is an option, and `copyFrom` refuses another one); the oracle exercises rate changes
  only by restarting the encoder.

## Documentation

Smalt's `CLAUDE.md`, Documentation sections 1 to 10, applies as written: contract-only comments, the policy sentences
in `package-info`, the tag order and the `@throws` house order, settings documented on their options accessors,
ASCII, lines of at most 120 characters, American spelling, no history, no reference to a consumer. In addition:

- An exported doc never names an internal type, a function of the module or an upstream function. An internal doc
  may name the stage-map role or the upstream function in parentheses in its summary (`({@code mlow_encode_frame})`,
  `({@code celt_iir})`); a build's function indices belong in `functions.tsv` and `oracle/FUNCTIONS.md`, never in a
  comment.
- The spec carries a stage's derivation (formulas, state, the origin of constants); a class doc points to its spec
  through the provenance header and states only the contract. Bit-exactness is contract: the class doc says what the
  output equals.
- Markdown files follow the same prose rules: facts and rules, no narrative of how the work went.

## Tests

- JUnit 5, with `@DisplayName` on every class and test and `@Nested` groups; no javadoc beyond an optional class
  note. Tests declare `throws Exception`.
- Skips go only through Smalt's test kit `Skip`, with a stable reason id (`[family:name] detail`):
  `env:mlow-testdata` (a probe part is absent; a failure with `MLOW_TEST_REQUIRE_TESTDATA=true`), `input:public-api`
  (a recipe whose input or requests the public API does not take), `opt-in:dev-fixtures` (a development recipe with
  no committed fixture), and in the oracle `oracle:whatsapp-module` (no pinned build found). A new kind of skip gets a
  new stable id, never a bare assumption.
- The codec's tests never need the module, and CI never has it. The oracle's tests use synthetic modules, except
  `OracleBuildsTest`'s read of every pinned build, which skips with `oracle:whatsapp-module` when neither
  `MLOW_ORACLE_DIR` nor `MLOW_SNAPSHOT_STORE` holds them.
- End-to-end tests run from the committed stream parts; stage tests compare a probed function's records. A stage that
  keeps state between calls is also tested chained from the codec's initial state, so that the carried state is
  checked too.
- CI (`.github/workflows/ci.yml`): `build` runs `testdata.py covers`, `mvn verify` from the repository alone, the
  allocation gate and every fuzz target; `stages` pulls the probe parts and runs the suite again, failing on any
  `env:mlow-testdata` skip. It runs when the repository variable `MLOW_TESTDATA_PUBLISHED` is `true`, as it is on the
  published repository, whose archives are on GHCR; a fork without them leaves it unset.

## Releasing

See `CONTRIBUTING.md`, Releasing. Only maintainers sign and deploy, push tags, and push the test-data archives.
