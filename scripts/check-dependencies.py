#!/usr/bin/env python3
"""Build a CycloneDX inventory from Gradle's release graph and the actual APK."""
import argparse
import hashlib
import json
from pathlib import Path
import urllib.request
from zipfile import ZipFile


def inventory(apk, coordinates):
    components, queries = [], []
    for line in coordinates.read_text().splitlines():
        group, name, version = line.split(':')
        components.append(dict(type='library', group=group, name=name, version=version,
                               purl=f'pkg:maven/{group}/{name}@{version}'))
        queries.append(dict(package=dict(ecosystem='Maven', name=f'{group}:{name}'), version=version))
    with ZipFile(apk) as archive:
        native = sorted(x for x in archive.namelist() if x.startswith('lib/') and x.endswith('.so'))
        if bool(native) != any(x['name'] == 'libvlc-all' for x in components):
            raise ValueError('Run receiverDependencies and assembleRelease with the same build properties')
        for path in native:
            digest = hashlib.sha256(archive.read(path)).hexdigest()
            components.append(dict(type='file', name=path, hashes=[dict(alg='SHA-256', content=digest)]))
    if not queries:
        raise ValueError('Empty dependency inventory')
    return components, queries


def check_osv(queries):
    # No APK, paths, application identity or credentials are sent.
    request = urllib.request.Request('https://api.osv.dev/v1/querybatch',
                                     data=json.dumps(dict(queries=queries)).encode(),
                                     headers={'Content-Type': 'application/json'})
    with urllib.request.urlopen(request, timeout=30) as response:
        results = json.load(response)['results']
    if len(results) != len(queries):
        raise ValueError('Incomplete OSV response')
    matches = 0
    for query, answer in zip(queries, results):
        if answer.get('vulns') or answer.get('next_page_token'):
            print(query['package']['name'], query['version'], [v['id'] for v in answer.get('vulns', [])])
            matches += 1
    print(f'OSV found matches for {matches} of {len(results)} Maven artifacts. Native internals excluded.')
    if matches:
        raise SystemExit(1)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path)
    parser.add_argument('--osv', action='store_true', help='Check public Maven coordinates via OSV')
    args = parser.parse_args()
    reports = Path('app/build/reports')
    components, queries = inventory(args.apk, reports / 'receiver-dependencies.txt')
    output = reports / (args.apk.stem + '.cdx.json')
    bom = dict(bomFormat='CycloneDX', specVersion='1.6', version=1, components=components)
    output.write_text(json.dumps(bom, indent=2) + '\n')
    print(f'{len(components)} components in {output}')
    if args.osv:
        check_osv(queries)
