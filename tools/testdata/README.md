# Test data

[Back to mlow](../../README.md)

mlow's tests compare the codec with fixtures that the oracle derives from WhatsApp Web's shipped module. Each
fixture is stored in two parts. One is committed; the other, the hosted test data, is fetched with `testdata.py`.
This page explains what the hosted data is, how to fetch it, how it is packed and verified, and what the tests do
without it.

**Contents:** [The two parts](#the-two-parts) | [Fetching the data](#fetching-the-data) |
[Without the data](#without-the-data) | [How the data is packed](#how-the-data-is-packed) |
[How the data is verified](#how-the-data-is-verified) | [Changing the data](#changing-the-data)

## The two parts

- **The stream part**, committed under `codec/src/test/resources/fixtures` as `<recipe>.mlfx.gz`: the encoder's
  input, the packets and the encoder's final ranges, the PCM and final ranges of every decode pass, the tables and
  the metadata. Every end-to-end test runs from it, from a clone alone: decoder and encoder parity on every packet,
  final range and sample, the public API, the contracts, the fuzz seed replays and the allocation gate.
- **The probe part**, hosted, as `<recipe>.probes.mlfx.gz`: the per-stage probe records (a probed function's
  arguments and memory at entry and exit) that the stage tests feed to the Java code and compare with, with a copy of
  the metadata and sections. Only the recipes that probe have one.

`codec/src/test/resources/fixtures/manifest.json` records, for each recipe:

| Field | Hash of |
|---|---|
| `payload_sha256` | the whole payload, stream and probe parts together |
| `file_sha256` | the stream part |
| `probes_file`, `probes_sha256` | the probe part's file name and payload, for a recipe that probes |

The probe part ends with the positions of its records in the whole payload, so the two parts merge back into it.

## Fetching the data

You need Python 3. From the repository root:

```
python tools/testdata/testdata.py fetch
```

This downloads the archives listed in `tools/testdata/archives.tsv` from the OCI repository
`ghcr.io/auties00/mlow-testdata` with [oras](https://oras.land), which must be on `PATH`. Each archive is fetched by
its SHA-256, so the TSV pins the data by content alone. A failed download is retried, up to four attempts in all,
after pauses of 20, 40 and 60 seconds.

To fetch from a local store directory instead, which holds the archives as `<sha256>.tar`, pass it with `--from` or
set `MLOW_TESTDATA_DIR`:

```
python tools/testdata/testdata.py fetch --from DIR
```

The data goes into one directory, `MLOW_TESTDATA`, by default `~/.mlow/testdata`:

```
probes/<recipe>.probes.mlfx.gz   one per recipe that probes, as the manifest records it
archives/<name>.sha256           the SHA-256 of each archive last unpacked there
```

If you set `MLOW_TESTDATA`, give an absolute path: the tests run in `codec/`. The tests read the same variable, or
the system property `mlow.testdata`, which takes precedence. They never write to the directory.

`fetch` is safe to run again. It skips an archive whose probe parts are all present as the manifest records them,
and fetches again any archive with a missing, stale or damaged part.

## Without the data

The end-to-end tests do not need the hosted data. A test that needs a probe part that is absent skips with the
stable reason `env:mlow-testdata` (the `Skip` of Smalt's test kit), and its message names the missing file and the
`fetch` command. These are the stage tests (in `internal.decoder`, `internal.encoder` and `internal.math`) and a few
others that read a stage's records, such as `MlowPacketsTest.tocFields`.

- With the system property `mlow.test.requireTestdata=true`, or the environment variable
  `MLOW_TEST_REQUIRE_TESTDATA=true`, a missing probe part fails its test instead of skipping it.
- A probe part that is present but is not the one the manifest records always fails its test: fetch again.

CI's `build` job runs every test without the data. Its `stages` job fetches the data and runs the suite with
`MLOW_TEST_REQUIRE_TESTDATA=true`; it runs when the repository variable `MLOW_TESTDATA_PUBLISHED` is `true`, as it
is on the published repository.

## How the data is packed

- **Archives.** Each archive is an uncompressed tar of `probes/<file>` members; the members are gzip streams
  already. It is reproducible: members in sorted order, mode 644, user and group id 0, time 0. So the same probe
  parts always give the same bytes and the same SHA-256.
- **Groups.** `testdata.py` groups the probe parts into archives by recipe name (`GROUPS` in the script): `decoder`,
  `encoder-analysis`, `encoder-vad`, `encoder-pitch`, `encoder-lpc`, `encoder-highband`, `encoder-excitation` and
  `encoder-trunk`. A recipe that matches no group stops `pack`, so a new kind of recipe needs a new group.
- **`archives.tsv`** lists one archive per line: name, SHA-256, size in bytes, number of members, and contents (the
  recipes, comma-separated).

## How the data is verified

- **On fetch.** Each archive is checked against its size and SHA-256 in `archives.tsv` before it is unpacked. Every
  member must be a regular file listed in the archive's contents, and every listed member must be present. Members
  are unpacked through a staging directory, then moved into `probes/`. After unpacking, `fetch` runs `verify`.
- **`verify`** checks the data directory against the manifest: every probe part present, with the hash of its
  payload (the gzip stream's content) equal to `probes_sha256`.

  ```
  python tools/testdata/testdata.py verify
  ```

- **`covers`** checks, without the data, that `archives.tsv` lists every probe part of the manifest exactly once.
  CI's `build` job runs it.

  ```
  python tools/testdata/testdata.py covers
  ```

- **In the tests.** A committed stream part is checked against `file_sha256` each time it is loaded, and a probe
  part against `probes_sha256`. With the data present, `FixturesTest` merges every pair of parts and checks that the
  result hashes to `payload_sha256`.

## Changing the data

A derivation (the oracle's `Derive`) needs a pinned build of WhatsApp Web's module: set `MLOW_ORACLE_DIR` to a
directory that holds it under its file name, or `MLOW_SNAPSHOT_STORE` to a store of snapshots laid out as
`<snapshot>/natives/<file>`. There is no default location: without either, `Derive` stops before it runs a recipe,
and the oracle's test that reads the pinned builds skips with the reason `oracle:whatsapp-module`. `Derive` writes the
stream part into the fixtures directory and the probe part into `MLOW_TESTDATA/probes`, or into the directory given
with `--probes`. Then:

```
python tools/testdata/testdata.py pack --store DIR   # the archives into DIR (or MLOW_TESTDATA_DIR); archives.tsv
python tools/testdata/testdata.py pack --check       # archives.tsv matches the probe parts; writes nothing
python tools/testdata/testdata.py push --store DIR   # every archive of archives.tsv, with oras
```

`pack` reads the probe parts from `MLOW_TESTDATA/probes`, or from `--probes DIR`. Every probe part the manifest
lists must be there, with its hash; files the manifest does not list are left out.

An unchanged archive keeps its SHA-256, so only the archives whose probe parts changed need pushing again. `push`
needs `oras login ghcr.io` with a token that can write packages. It tags each archive as `<name>-<first 12 hex
digits of its SHA-256>`, which only keeps the blob referenced; `fetch` reads it by digest.

Push the archives first, then commit `manifest.json`, the stream parts and `archives.tsv` together, so that every
committed `archives.tsv` names archives that can be fetched.
