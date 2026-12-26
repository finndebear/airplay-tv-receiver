#!/usr/bin/env python3
"""Verify the portable AirPlay release, protocol assets, ART profile and logging."""
import argparse
import re
import subprocess
import zipfile
from pathlib import Path


def verify(apk, dexdump=None):
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        assert all(f'table_s{i}' in names for i in range(1, 11)), 'Missing protocol resources'
        assert 'info-response.xml' in names, 'Missing receiver info'
        assert 'META-INF/jap2lib-LICENSE.txt' in names, 'Missing protocol license'
        for name in ('baseline.prof', 'baseline.profm'):
            assert archive.getinfo('assets/dexopt/' + name).file_size > 0, 'Empty baseline profile'
        assert not any(n.startswith('lib/') or n.endswith('.so') for n in names), 'Unexpected native code'
        assert not any(n.startswith('assets/') and not n.startswith('assets/dexopt/') for n in names), 'Unexpected assets'
        forbidden = ('assets/table_s', 'res/raw/', 'META-INF/services/reactor.blockhound')
        assert not any(name.startswith(forbidden) for name in names), 'Unexpected content'
        assert not any(name.endswith(('.java', '.jks', '.keystore', '.log')) for name in names)
        for name in names:
            if name.endswith('.dex'):
                dex = archive.read(name)
                assert b'FrameBenchmarkActivity' not in dex, 'Benchmark code in release'
                for secret in (b'Shared secret:', b'FairPlay AES key decrypted:', b'Audio shk:'):
                    assert secret not in dex, 'Secret logging remains'
    if dexdump:
        with subprocess.Popen([dexdump, '-d', apk], stdout=subprocess.PIPE) as proc:
            log_call = re.compile(rb'invoke-.*Landroid/util/Log;\.[vdi]:')
            verbose = any(log_call.search(line) for line in proc.stdout)
            if verbose:
                proc.kill()
                raise ValueError('Verbose Android logging remains in the APK')
            if proc.wait():
                raise RuntimeError('dexdump failed')
    print(f'Verified portable release contents: {apk.stat().st_size:,} bytes')


if __name__ == '__main__':
    if not __debug__:
        raise RuntimeError('Release checks require assertions')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path, nargs='?', default=Path('app/build/outputs/apk/release/app-release.apk'))
    parser.add_argument('--dexdump', type=Path)
    args = parser.parse_args()
    verify(args.apk, args.dexdump)
