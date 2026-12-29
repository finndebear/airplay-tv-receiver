#!/usr/bin/env python3
"""Build a CycloneDX inventory from Gradle's release graph and the actual APK."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import urllib.request
import xml.etree.ElementTree as ET
from zipfile import ZipFile


def licenses(group, name, version, resolved=None):
    """Resolve declarations from the POM Gradle fetched, including inherited licenses."""
    cache = Path(os.environ.get('GRADLE_USER_HOME', Path.home() / '.gradle'))
    if resolved is None:
        resolved = {}
    seen = set()
    entries = []
    while (group, name, version) not in seen:
        if (group, name, version) in resolved:
            entries = resolved[group, name, version]
            break
        seen.add((group, name, version))
        if not all(re.fullmatch(r'[A-Za-z0-9_][A-Za-z0-9_.+-]*', s) for s in (group, name, version)):
            break
        folder = cache / 'caches/modules-2/files-2.1' / group / name / version
        paths = list(folder.glob(f'*/{name}-{version}.pom'))
        if len(paths) != 1:
            raise ValueError(f'Expected one Gradle POM for {group}:{name}:{version}, found {len(paths)}')
        root = ET.parse(paths[0])
        for item in root.findall('./{*}licenses/{*}license'):
            label = item.findtext('{*}name', '').strip()
            if not label:
                continue
            declaration = dict(name=label)
            url = item.findtext('{*}url', '').strip()
            if url.startswith(('https://', 'http://')):
                declaration['url'] = url
            entries.append(dict(license=declaration))
        if entries:
            break
        group, name, version = (root.findtext('./{*}parent/{*}' + k, '').strip()
                                for k in ('groupId', 'artifactId', 'version'))
    if not entries:
        raise ValueError(f'No license declared in POM chain: {sorted(seen)}')
    for coordinate in seen:
        resolved[coordinate] = entries
    return entries


def inventory(apk, coordinates):
    components, queries = [], []
    resolved = {}
    for line in coordinates.read_text().splitlines():
        group, name, version = line.split(':')
        components.append(dict(type='library', group=group, name=name, version=version,
                               licenses=licenses(group, name, version, resolved),
                               purl=f'pkg:maven/{group}/{name}@{version}'))
        queries.append(dict(package=dict(ecosystem='Maven', name=f'{group}:{name}'), version=version))
    with ZipFile(apk) as archive:
        if any(x.startswith('lib/') or x.endswith('.so') for x in archive.namelist()):
            raise ValueError('Unexpected native code in receiver')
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
    print(f'OSV found matches for {matches} of {len(results)} Maven artifacts.')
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
    artifact = dict(type='application', name='com.airplay.android',
                    hashes=[dict(alg='SHA-256', content=hashlib.sha256(args.apk.read_bytes()).hexdigest())])
    bom = dict(bomFormat='CycloneDX', specVersion='1.6', version=1,
               metadata=dict(component=artifact), components=components)
    output.write_text(json.dumps(bom, indent=2) + '\n')
    print(f'{len(components)} components in {output}')
    if args.osv:
        check_osv(queries)
