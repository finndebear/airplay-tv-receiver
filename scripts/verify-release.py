#!/usr/bin/env python3
"""Fail a release if debug-only or duplicate content is packaged."""
import sys, zipfile
from pathlib import Path
apk = Path(sys.argv[1] if len(sys.argv) > 1 else 'app/build/outputs/apk/release/app-release.apk')
with zipfile.ZipFile(apk) as archive:
    names = archive.namelist()
    assert sum(name.startswith('table_s') for name in names) == 10, 'Missing crypto resources'
    assert 'info-response.xml' in names, 'Missing receiver info'
    forbidden = ('assets/table_s', 'res/raw/', 'META-INF/services/reactor.blockhound')
    assert not any(name.startswith(forbidden) for name in names), 'Unexpected content'
    assert not any(name.endswith(('.java', '.jks', '.keystore', '.log')) for name in names)
    for name in names:
        if name.endswith('.dex'):
            dex = archive.read(name)
            for secret in (b'Shared secret:', b'FairPlay AES key decrypted:', b'Audio shk:'):
                assert secret not in dex, 'Secret logging remains'
print(f'Verified release contents: {apk.stat().st_size:,} bytes')
