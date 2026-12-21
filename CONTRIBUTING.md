# Contributing to mlow

mlow is a pure-Java (JDK 26) implementation of WhatsApp's MLow voice codec, decoder and encoder, built on Smalt and
bit-exact against the codec WhatsApp Web ships. See the [README](README.md).

[Back to mlow](README.md)

**Contents:** [Before you start](#before-you-start) | [Build and test](#build-and-test) | [Test data](#test-data) |
[Deriving fixtures](#deriving-fixtures) | [Provenance](#provenance) | [Commits](#commits) | [Releasing](#releasing)

## Before you start

- Read [PROVENANCE.md](PROVENANCE.md) before you change the codec. The shipped WhatsApp Web module is the only
  reference for MLow, and some sources must never be read, not even as a map.
- The code, documentation and test conventions are in [CLAUDE.md](CLAUDE.md), the project guide, which builds on
  Smalt's.
- The codec is specified stage by stage in [spec/](spec/). A change to the codec's arithmetic comes with the
  spec's update and a fixture that shows it bit-exact.

## Build and test

You need **JDK 26** (as `JAVA_HOME`), **Maven** and **Python 3**. There is no Maven wrapper.

mlow depends on Smalt through `smalt-bom` (`smalt.version` in `pom.xml`), a release on Maven Central. Its tests use
Smalt's test kit from core's test jar, which Smalt does not publish, so building mlow and running its tests need it
installed first, from Smalt's repository at the tag of that release (`SMALT_REF` in `.github/workflows/ci.yml`):

```
git clone https://github.com/Auties00/Smalt
cd Smalt
git checkout v1.0.0
mvn install -DskipTests -pl core -am
```

| Task | Command |
|---|---|
| Build everything | `mvn install -DskipTests` |
| Test the codec | `mvn -pl codec verify` |
| Run one test class | `mvn -pl codec test -Dtest=MlowDecoderTest` |
| Pull the hosted test data | `python tools/testdata/testdata.py fetch` |
| Fuzz one target | `JAZZER_FUZZ=1 mvn -pl codec test-compile surefire:test@fuzz -Dtest='MlowDecoderFuzzTest#calls'` |
| The allocation gate | `mvn -pl codec test-compile exec:exec -Dexec.executable=java -Dexec.args="-Xmx512m -cp %classpath com.github.auties00.mlow.bench.AllocationGate"` |

Extra options for the test JVM go in `-Dmlow.test.jvmArgs` (for example `-Dmlow.test.jvmArgs=-Xmx1g`).

Run the tests you need locally; CI runs the whole suite, the allocation gate and every fuzz target on each push and
nightly. No test needs WhatsApp's module.

## Test data

The tests compare mlow with fixtures the oracle derived from WhatsApp Web's module. Each fixture has two parts:

- the **stream part** (input, packets, final ranges, decoded PCM), committed under
  `codec/src/test/resources/fixtures` with `manifest.json`. Every end-to-end test runs from it, from a clone alone;
- the **probe part** (the records of each probed stage), hosted and pinned by SHA-256 in
  `tools/testdata/archives.tsv`. `python tools/testdata/testdata.py fetch` downloads it into `MLOW_TESTDATA` (default
  `~/.mlow/testdata`; `-Dmlow.testdata` for the tests, as an absolute path).

Without the probe parts the stage tests skip with the reason `[env:mlow-testdata]`; with
`MLOW_TEST_REQUIRE_TESTDATA=true` they fail instead, as in CI's `stages` job. `fetch --from DIR` (or
`MLOW_TESTDATA_DIR`) reads the archives from a local store instead of the registry. See
[tools/testdata](tools/testdata/README.md) for the format, packing and publishing.

## Deriving fixtures

New or changed fixtures come from the oracle (`oracle/`), which runs WhatsApp Web's voip module in the JVM. The module
is WhatsApp's: it is **never redistributed**, never committed, and you need your own copy of a pinned build:

- `oracle/builds.tsv` pins each build by file name, size and SHA-256; the oracle refuses any other bytes;
- point `MLOW_ORACLE_DIR` at a directory that holds the module under its file name, or `MLOW_SNAPSHOT_STORE` at a
  store of WhatsApp Web snapshots laid out as `<snapshot>/natives/<file>`. One of the two must be set: there is no
  default location. Without either, `Derive` stops before it runs a recipe, and the oracle's test that reads the
  pinned builds skips with the reason `[oracle:whatsapp-module]`.

Then, from the repository root:

1. Write the recipe, `oracle/recipes/derivations/<name>.recipe` (the format is in the `Recipe` class's
   documentation), and add its name to `index.txt` in the same directory.
2. `mvn -q -pl oracle -am install -DskipTests`, then
   `mvn -q -pl oracle dependency:build-classpath -Dmdep.outputFile=target/classpath.txt`.
3. `java -Xmx2g -cp <oracle/target/classes plus that class path> com.github.auties00.mlow.oracle.Derive --recipes
   <name>`. It runs the recipe on both pinned builds and writes only if they agree byte for byte; `--check` compares
   with the committed files without writing.
4. Write or update the test that reads the fixture, and commit the recipe, `index.txt`, the stream part and
   `manifest.json` together. A recipe that probes also writes a probe part into `MLOW_TESTDATA/probes`: pack it with
   `testdata.py pack` and leave the publishing to a maintainer, who commits `archives.tsv` once the archives are pushed.

Compiling the module takes a few minutes per build, so run one derivation at a time. [CLAUDE.md](CLAUDE.md) (The
oracle) explains the drift check between builds, the tables, and what makes a recipe build-independent.

## Provenance

In short (the full rules are in [PROVENANCE.md](PROVENANCE.md)):

- The shipped WhatsApp Web voip module is the only reference for MLow; what mlow implements from it is the behavior,
  constants and tables observed there, for interoperability.
- Never open the smpl C tree, the implementation code of whatsapp-rust, or the bodies of Cobalt's MLow classes; never
  read GPL or LGPL source.
- Everything else comes from permissive sources (libopus and SILK through Smalt, musl, PFFFT) and keeps its notice in
  `THIRD-PARTY-NOTICES`.
- Every main class carries a provenance header above `package` (`/* Implements MLow per spec/... */`,
  `/* Ports ... */` or `/* Data: extracted from ... */`) and a row in `provenance.tsv`.
- Never commit the module, patched or not, or its disassembly.

## Commits

- One logical change per commit, with the tests and the spec it needs. A commit builds and its tests pass.
- The subject line names the area and says what changed, in plain words: `MlowDecoder: conceal 5 ms losses as the
  Opus layer does`, `Oracle: the recipe key encoder.max_bytes`, `Spec: the high band's cutoff`. A body explains why
  when the subject cannot.
- Fixtures go in the same commit as the recipe and the test that reads them; regenerated tables with the recipe that
  produced them.
- Write the message yourself, and add no `Co-Authored-By` or tool-attribution trailers.

## Releasing

Maintainers release from their machine, as Smalt is released; settings.xml holds the Central Portal token (server
`central`) and GPG the signing key. Only `mlow` and the `mlow-parent` pom it names are deployed, signed: never the
oracle or a test jar. The commands are written for PowerShell (the `-D` arguments quoted) and work as they are in
Git Bash.

A release `X.Y.Z` (the next one in `pom.xml`, as `X.Y.Z-SNAPSHOT`) goes as follows.

1. Depend on a released Smalt: `smalt.version` in `pom.xml` (the `smalt-bom` import) names a Smalt release on Maven
   Central, never a snapshot, and `SMALT_REF` in `.github/workflows/ci.yml` its tag. When they change, install
   core's test jar from the new tag ([Build and test](#build-and-test)), then commit and push.
2. Set the version of every pom: `mvn org.codehaus.mojo:versions-maven-plugin:2.19.1:set "-DnewVersion=X.Y.Z" "-DprocessAllModules=true" "-DgenerateBackupPoms=false"`;
   update the coordinates in `README.md` (Install) to `X.Y.Z`, then commit and push.
3. Wait for CI to be green on that commit: the release itself runs no tests.
4. Publish: `mvn clean deploy -Psign`, from the root; GPG asks for the passphrase, and the command waits until Central
   has published. Optionally, first a dry run that uploads and validates without publishing:
   `mvn clean deploy -Psign "-Dcentral.autoPublish=false" "-Dcentral.waitUntil=validated"` (drop the deployment on the
   Portal after).
5. Tag the published commit: `git tag vX.Y.Z`, then `git push origin vX.Y.Z`.
6. Move to the next snapshot: step 2's command with the next version, `"-DnewVersion=X.Y.(Z+1)-SNAPSHOT"`, leaving the
   README's coordinates at the release; commit and push.

A local rehearsal stops at the bundle without signing or uploading:
`mvn clean deploy -Psign "-Dgpg.skip" "-DskipPublishing=true" "-Dmaven.install.skip=true"` writes
`target/central-publishing/central-bundle.zip`, which holds `mlow` (jar, sources, javadoc, pom) and the `mlow-parent`
pom with their checksums; the jar carries `LICENSE` and `THIRD-PARTY-NOTICES` under `META-INF`. It needs Maven online
(with `-o` the publishing plugin skips itself and writes no bundle), but uploads nothing. Without
`-Dmaven.install.skip=true` it also copies the artifacts into the local repository, as `install` does.
