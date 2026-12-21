#!/usr/bin/env python3
"""Builds, fetches and checks mlow's hosted test data: the probe parts of the derived fixtures.

A derivation's payload is stored in two parts (the oracle's Fixture.split): the stream part (packets, input, decoded
PCM, final ranges, tables), committed under codec/src/test/resources/fixtures, and the probe part (the per-stage
probe records, with a copy of the metadata and the sections), which is not committed. The probe parts are packed
into archives that archives.tsv pins by SHA-256, published as blobs of the OCI repository below, and unpacked into
one directory, MLOW_TESTDATA (default ~/.mlow/testdata, -Dmlow.testdata for the tests):

  probes/<recipe>.probes.mlfx.gz   the probe part of each recipe that probes, as the manifest records it
  archives/<name>.sha256           the SHA-256 of the archive of archives.tsv last unpacked there

The stage tests read the probe parts there and skip with the reason env:mlow-testdata when one is absent; data that
is present but differs from the manifest fails them.

An archive is an uncompressed, reproducible tar of probes/<file> members (the members are gzip streams already),
named <sha256>.tar in a store directory. archives.tsv lists each archive: name, sha256, bytes, members and contents
(the recipes, comma-separated). The probe part of a recipe goes to the first archive whose pattern (GROUPS below)
matches the recipe's name.

Commands:
  pack [--probes DIR] [--store DIR] [--check]
                         packs the probe parts of DIR (default MLOW_TESTDATA/probes) into the store directory
                         (default MLOW_TESTDATA_DIR) and rewrites archives.tsv; every probe part the manifest lists
                         must be there with its hash. --check writes nothing and fails when archives.tsv differs.
  fetch [--from DIR]     unpacks every archive of archives.tsv whose probe parts are not all in MLOW_TESTDATA as the
                         manifest records them: from the store directory DIR (or MLOW_TESTDATA_DIR) when given,
                         else downloaded by its hash from the OCI repository with oras; each archive is checked
                         against its SHA-256 and size before it is unpacked. Give MLOW_TESTDATA as an absolute path.
  verify                 checks MLOW_TESTDATA against the manifest: every probe part present with its hash.
  covers                 checks, without the data, that archives.tsv lists every probe part of the manifest once.
  push [--store DIR]     pushes each archive of archives.tsv from the store directory (default MLOW_TESTDATA_DIR)
                         with oras; needs oras login ghcr.io with a token that can write packages.
"""
import argparse
import gzip
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
ARCHIVES = os.path.join(HERE, 'archives.tsv')
MANIFEST = os.path.join(ROOT, 'codec', 'src', 'test', 'resources', 'fixtures', 'manifest.json')
COLUMNS = ['name', 'sha256', 'bytes', 'members', 'contents']
REPOSITORY = 'ghcr.io/auties00/mlow-testdata'
SOURCE = 'org.opencontainers.image.source=https://github.com/Auties00/mlow'
LAYER = 'application/vnd.oci.image.layer.v1.tar'
ARTIFACT_TYPE = 'application/vnd.mlow.testdata.v1'
PROBES = 'probes'
SUFFIX = '.probes.mlfx.gz'

# The archives, by the recipes whose probe parts they hold: the first pattern that matches a recipe's name wins, and a
# probe part that matches none stops pack (add an archive for it).
GROUPS = [
    ('encoder-analysis', r'stages-enc-analysis(-.+)?'),
    ('encoder-vad', r'stages-enc-vad(-.+)?'),
    ('encoder-pitch', r'enc-pitch-.+'),
    ('encoder-lpc', r'enc-lpc-.+'),
    ('encoder-highband', r'enc-hb-.+'),
    ('encoder-excitation', r'enc-exc-.+'),
    ('encoder-trunk', r'trunk-.+'),
    ('decoder', r'stages-(wb16k|lr8k|exc-.+)|.+-speech-dtx'),
]


def data_dir():
    configured = os.environ.get('MLOW_TESTDATA', '').strip()
    return configured or os.path.join(os.path.expanduser('~'), '.mlow', 'testdata')


def store_dir(given):
    directory = given or os.environ.get('MLOW_TESTDATA_DIR', '').strip()
    return directory or None


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, 'rb') as source:
        for block in iter(lambda: source.read(1 << 20), b''):
            digest.update(block)
    return digest.hexdigest()


def payload_sha256(path):
    """The SHA-256 of a fixture file's payload (the gzip stream's content), as the manifest records it, or None for a
    file that is not a whole gzip stream (a damaged part, which fetch replaces and verify reports)."""
    try:
        with gzip.open(path, 'rb') as source:
            return hashlib.sha256(source.read()).hexdigest()
    except (OSError, EOFError, zlib.error):
        return None


def manifest_probes():
    """The probe parts the manifest lists: recipe -> (file, payload sha256)."""
    with open(MANIFEST, encoding='utf-8') as source:
        fixtures = json.load(source)['fixtures']
    return {f['recipe']: (f['probes_file'], f['probes_sha256']) for f in fixtures if 'probes_file' in f}


def group_of(recipe):
    for name, pattern in GROUPS:
        if re.fullmatch(pattern, recipe):
            return name
    sys.exit(f'{recipe}: no archive of GROUPS in tools/testdata/testdata.py takes its probe part; add one')


def read_rows():
    if not os.path.exists(ARCHIVES):
        return []
    rows = []
    with open(ARCHIVES, encoding='utf-8') as source:
        for line in source:
            line = line.rstrip('\r\n')
            if not line or line.startswith('#'):
                continue
            values = line.split('\t')
            if len(values) != len(COLUMNS):
                sys.exit(f'archives.tsv: {len(values)} columns in "{line[:60]}", expected {len(COLUMNS)}')
            rows.append(dict(zip(COLUMNS, values)))
    return rows


def render_rows(rows):
    out = io.StringIO()
    out.write('# The hosted test data: the archives of the probe parts of the derived fixtures, pinned by SHA-256 and\n'
              '# published as blobs of ' + REPOSITORY + '. See tools/testdata/README.md and testdata.py.\n'
              '# ' + '\t'.join(COLUMNS) + '\n')
    for row in sorted(rows, key=lambda r: r['name']):
        out.write('\t'.join(str(row[c]) for c in COLUMNS) + '\n')
    return out.getvalue()


def build_archive(members):
    """A reproducible tar of the given (arcname, path) members: fixed order, owner, mode and time."""
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode='w', format=tarfile.USTAR_FORMAT) as tar:
        for arcname, path in sorted(members):
            with open(path, 'rb') as source:
                data = source.read()
            info = tarfile.TarInfo(arcname)
            info.size = len(data)
            info.mode = 0o644
            info.uid = info.gid = 0
            info.uname = info.gname = ''
            info.mtime = 0
            tar.addfile(info, io.BytesIO(data))
    return buffer.getvalue()


def command_pack(arguments):
    probes = arguments.probes or os.path.join(data_dir(), PROBES)
    listed = manifest_probes()
    groups = {}
    for recipe, (file, sha) in sorted(listed.items()):
        path = os.path.join(probes, file)
        if not os.path.isfile(path):
            sys.exit(f'{file} is not in {probes}')
        if payload_sha256(path) != sha:
            sys.exit(f'{file} in {probes} is not the probe part the manifest records')
        groups.setdefault(group_of(recipe), []).append((recipe, file, path))
    extra = sorted(set(f for f in os.listdir(probes) if f.endswith(SUFFIX)) - {v[0] for v in listed.values()})
    if extra:
        print(f'not in the manifest, left out: {", ".join(extra)}')
    rows, archives = [], {}
    for name, entries in sorted(groups.items()):
        data = build_archive([(f'{PROBES}/{file}', path) for _, file, path in entries])
        sha = hashlib.sha256(data).hexdigest()
        archives[sha] = data
        rows.append({'name': name, 'sha256': sha, 'bytes': len(data), 'members': len(entries),
                     'contents': ','.join(recipe for recipe, _, _ in entries)})
    text = render_rows(rows)
    if arguments.check:
        current = open(ARCHIVES, encoding='utf-8').read() if os.path.exists(ARCHIVES) else ''
        if current != text:
            sys.exit('archives.tsv differs from the archives of ' + probes)
        print(f'archives.tsv matches the {len(rows)} archives of {probes}')
        return
    store = store_dir(arguments.store)
    if store is None:
        sys.exit('pack needs a store directory: --store DIR or MLOW_TESTDATA_DIR')
    os.makedirs(store, exist_ok=True)
    for sha, data in archives.items():
        target = os.path.join(store, sha + '.tar')
        if not os.path.exists(target) or sha256_file(target) != sha:
            with open(target + '.part', 'wb') as sink:
                sink.write(data)
            os.replace(target + '.part', target)
    with open(ARCHIVES, 'w', encoding='utf-8', newline='\n') as sink:
        sink.write(text)
    for row in rows:
        print(f'{row["name"]}: {row["members"]} probe parts, {row["bytes"]} bytes, {row["sha256"]}')
    print(f'{len(rows)} archives in {store}; archives.tsv written')


def obtain(row, store, scratch):
    """Copies or downloads an archive into the scratch directory and checks it; returns its path."""
    target = os.path.join(scratch, row['sha256'] + '.tar')
    if store is not None:
        source = os.path.join(store, row['sha256'] + '.tar')
        if not os.path.isfile(source):
            sys.exit(f'{row["name"]}: {source} is missing')
        shutil.copyfile(source, target)
    else:
        if shutil.which('oras') is None:
            sys.exit('fetch needs oras on PATH (https://oras.land), or a store directory (--from or MLOW_TESTDATA_DIR)')
        # GHCR drops a connection now and then: four attempts, after pauses of 20, 40 and 60 s
        for attempt in range(1, 5):
            result = subprocess.run(['oras', 'blob', 'fetch', '--output', target,
                                     f'{REPOSITORY}@sha256:{row["sha256"]}'])
            if result.returncode == 0:
                break
            if attempt == 4:
                sys.exit(f'{row["name"]}: oras blob fetch failed 4 times')
            print(f'{row["name"]}: attempt {attempt} of 4 failed, trying again in {20 * attempt} s')
            time.sleep(20 * attempt)
    if os.path.getsize(target) != int(row['bytes']) or sha256_file(target) != row['sha256']:
        sys.exit(f'{row["name"]}: the archive is not the one archives.tsv pins ({row["sha256"]})')
    return target


def unpack(row, archive, root):
    """Unpacks an archive's members into the data directory, through a staging directory on the same filesystem."""
    staging = os.path.join(root, '.unpack')
    shutil.rmtree(staging, ignore_errors=True)
    os.makedirs(staging)
    expected = {f'{PROBES}/{recipe}{SUFFIX}' for recipe in row['contents'].split(',')}
    seen = set()
    with tarfile.open(archive, 'r:') as tar:
        for member in tar.getmembers():
            name = member.name
            if not member.isreg() or name not in expected or name in seen:
                sys.exit(f'{row["name"]}: unexpected member {name}')
            seen.add(name)
            source = tar.extractfile(member)
            target = os.path.join(staging, *name.split('/'))
            os.makedirs(os.path.dirname(target), exist_ok=True)
            with open(target, 'wb') as sink:
                shutil.copyfileobj(source, sink)
    if seen != expected:
        sys.exit(f'{row["name"]}: members missing: {", ".join(sorted(expected - seen))}')
    os.makedirs(os.path.join(root, PROBES), exist_ok=True)
    for name in sorted(seen):
        os.replace(os.path.join(staging, *name.split('/')), os.path.join(root, *name.split('/')))
    shutil.rmtree(staging, ignore_errors=True)
    marker = os.path.join(root, 'archives', row['name'] + '.sha256')
    os.makedirs(os.path.dirname(marker), exist_ok=True)
    with open(marker, 'w', encoding='utf-8', newline='\n') as sink:
        sink.write(row['sha256'] + '\n')


def unpacked(row, root, listed):
    """Whether every member of an archive is in the data directory as the manifest records it: then the archive is
    not fetched again, and a stale or damaged member makes it fetched and unpacked again."""
    for recipe in row['contents'].split(','):
        path = os.path.join(root, PROBES, recipe + SUFFIX)
        if recipe not in listed or not os.path.isfile(path) or payload_sha256(path) != listed[recipe][1]:
            return False
    return True


def command_fetch(arguments):
    root = data_dir()
    store = store_dir(arguments.source)
    rows = read_rows()
    if not rows:
        sys.exit('archives.tsv lists no archive')
    listed = manifest_probes()
    os.makedirs(root, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=root, prefix='.fetch-') as scratch:
        for row in rows:
            if unpacked(row, root, listed):
                print(f'{row["name"]}: already unpacked')
                continue
            archive = obtain(row, store, scratch)
            unpack(row, archive, root)
            os.remove(archive)
            print(f'{row["name"]}: {row["members"]} probe parts unpacked into {root}')
    command_verify(arguments)


def command_covers(arguments):
    covered(manifest_probes(), read_rows())
    print('archives.tsv lists every probe part of the manifest once')


def covered(listed, rows):
    """Exits unless the archives of archives.tsv hold every probe part of the manifest, each once."""
    archived = {}
    for row in rows:
        for recipe in row['contents'].split(','):
            if recipe in archived:
                sys.exit(f'{recipe}: in archives {archived[recipe]} and {row["name"]}')
            archived[recipe] = row['name']
    if set(archived) != set(listed):
        missing = sorted(set(listed) - set(archived))
        stale = sorted(set(archived) - set(listed))
        sys.exit(f'archives.tsv and the manifest disagree: not archived {missing}, not in the manifest {stale}')


def command_verify(arguments):
    root = data_dir()
    listed = manifest_probes()
    covered(listed, read_rows())
    bad = []
    for recipe, (file, sha) in sorted(listed.items()):
        path = os.path.join(root, PROBES, file)
        if not os.path.isfile(path):
            bad.append(f'{file}: missing')
        elif payload_sha256(path) != sha:
            bad.append(f'{file}: not the probe part the manifest records')
    if bad:
        sys.exit(f'{root}:\n  ' + '\n  '.join(bad))
    print(f'{root}: {len(listed)} probe parts, as the manifest records them')


def command_push(arguments):
    if shutil.which('oras') is None:
        sys.exit('push needs oras on PATH (https://oras.land)')
    store = store_dir(arguments.store)
    if store is None:
        sys.exit('push needs a store directory: --store DIR or MLOW_TESTDATA_DIR')
    for row in read_rows():
        file = row['sha256'] + '.tar'
        if not os.path.isfile(os.path.join(store, file)) or sha256_file(os.path.join(store, file)) != row['sha256']:
            sys.exit(f'{row["name"]}: {file} is not in {store}, or not the archive archives.tsv pins')
        # The tag only keeps the blob referenced; fetch reads the blob by its digest, the archive's SHA-256. The
        # source annotation links the package to the repository, whose workflow token can then read it.
        subprocess.run(['oras', 'push', '--artifact-type', ARTIFACT_TYPE, '--annotation', SOURCE,
                        f'{REPOSITORY}:{row["name"]}-{row["sha256"][:12]}', f'{file}:{LAYER}'],
                       cwd=store, check=True)
        print(f'{row["name"]}: pushed')


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest='command', required=True)
    summary = 'packs the probe parts into the store directory and rewrites archives.tsv'
    pack = commands.add_parser('pack', help=summary, description=summary)
    pack.add_argument('--probes', metavar='DIR', help='the probe parts (default MLOW_TESTDATA/probes)')
    pack.add_argument('--store', metavar='DIR', help='the store directory (default MLOW_TESTDATA_DIR)')
    pack.add_argument('--check', action='store_true', help='write nothing; fail when archives.tsv differs')
    pack.set_defaults(handler=command_pack)
    summary = 'unpacks the archives of archives.tsv into MLOW_TESTDATA, checked against their SHA-256'
    fetch = commands.add_parser('fetch', help=summary, description=summary)
    fetch.add_argument('--from', dest='source', metavar='DIR',
                       help='read the archives from this store directory (or MLOW_TESTDATA_DIR) instead of GHCR')
    fetch.set_defaults(handler=command_fetch)
    summary = 'checks every probe part in MLOW_TESTDATA against the manifest'
    verify = commands.add_parser('verify', help=summary, description=summary)
    verify.set_defaults(handler=command_verify)
    summary = 'checks, without the data, that archives.tsv lists every probe part of the manifest once'
    covers = commands.add_parser('covers', help=summary, description=summary)
    covers.set_defaults(handler=command_covers)
    summary = 'pushes each archive of archives.tsv to GHCR with oras (needs oras login ghcr.io)'
    push = commands.add_parser('push', help=summary, description=summary)
    push.add_argument('--store', metavar='DIR', help='the store directory (default MLOW_TESTDATA_DIR)')
    push.set_defaults(handler=command_push)
    arguments = parser.parse_args()
    arguments.handler(arguments)


if __name__ == '__main__':
    main()
