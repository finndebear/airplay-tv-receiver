#!/usr/bin/env python3
"""Check release contents, stripped native binaries and 16 KiB ARM64 alignment."""
import argparse
import re
import struct
import subprocess
import zipfile
from pathlib import Path


def elf_sections(data):
    is64 = data[4] == 2
    endian = '<' if data[5] == 1 else '>'
    offset = struct.unpack_from(endian + ('Q' if is64 else 'I'), data, 40 if is64 else 32)[0]
    size, count, string_index = struct.unpack_from(endian + 'HHH', data, 58 if is64 else 46)
    headers = [struct.unpack_from(endian + ('IIQQQQIIQQ' if is64 else 'IIIIIIIIII'),
                                  data, offset + i * size) for i in range(count)]
    table = headers[string_index]
    strings = data[table[4]:table[4] + table[5]]
    return [strings[h[0]:].split(b'\0', 1)[0].decode('ascii') for h in headers]


def verify(apk, lean=False, abi=None, dexdump=None):
    with zipfile.ZipFile(apk) as archive, apk.open('rb') as raw:
        names = archive.namelist()
        assert all(f'table_s{i}' in names for i in range(1, 11)), 'Missing protocol resources'
        assert 'info-response.xml' in names, 'Missing receiver info'
        for name in ('baseline.prof', 'baseline.profm'):
            assert archive.getinfo('assets/dexopt/' + name).file_size > 0, 'Empty baseline profile'
        documents = {n for n in names if n.startswith('upnp/')}
        expected = {f'upnp/{n}.xml' for n in ('RenderingControl', 'AVTransport', 'ConnectionManager')}
        assert documents == (set() if lean else expected), 'Incorrect UPnP resources'
        forbidden = ('assets/table_s', 'res/raw/', 'META-INF/services/reactor.blockhound')
        assert not any(name.startswith(forbidden) for name in names), 'Unexpected content'
        assert not any(name.endswith(('.java', '.jks', '.keystore', '.log')) for name in names)
        libraries = {}
        for name in names:
            if name.endswith('.dex'):
                dex = archive.read(name)
                if lean:
                    assert b'Lorg/videolan/libvlc/' not in dex, 'VLC reference in AirPlay-only APK'
                for secret in (b'Shared secret:', b'FairPlay AES key decrypted:', b'Audio shk:'):
                    assert secret not in dex, 'Secret logging remains'
            if not name.startswith('lib/') or not name.endswith('.so'):
                continue
            libraries.setdefault(name.split('/')[1], set()).add(name.split('/')[-1])
            assert name.split('/')[1] in ('arm64-v8a', 'armeabi-v7a'), f'Unexpected ABI: {name}'
            data = archive.read(name)
            assert data[:4] == b'\x7fELF', f'Invalid native library: {name}'
            sections = elf_sections(data)
            assert not any(s.startswith(('.debug_', '.zdebug_')) or s == '.symtab'
                           for s in sections), f'Native debug symbols remain: {name}'
            if '/arm64-v8a/' not in name:
                continue
            offset = struct.unpack_from('<Q', data, 32)[0]
            size, count = struct.unpack_from('<HH', data, 54)
            for i in range(count):
                header = struct.unpack_from('<IIQQQQQQ', data, offset + i * size)
                if header[0] == 1:
                    assert header[7] >= 16384, f'ELF segment is not 16 KiB aligned: {name}'
            entry = archive.getinfo(name)
            assert entry.compress_type == zipfile.ZIP_STORED, f'Native library is compressed: {name}'
            raw.seek(entry.header_offset + 26)
            name_length, extra_length = struct.unpack('<HH', raw.read(4))
            data_offset = entry.header_offset + 30 + name_length + extra_length
            assert data_offset % 16384 == 0, f'APK entry is not 16 KiB aligned: {name}'
        expected_abis = set() if lean else {abi} if abi else {'arm64-v8a', 'armeabi-v7a'}
        assert set(libraries) == expected_abis, f'Incorrect ABI set: {set(libraries)}'
        for binaries in libraries.values():
            assert binaries == {'libvlc.so', 'libvlcjni.so', 'libc++_shared.so'}, 'Incorrect VLC binaries'
    if dexdump:
        with subprocess.Popen([dexdump, '-d', apk], stdout=subprocess.PIPE) as proc:
            log_call = re.compile(rb'invoke-.*Landroid/util/Log;\.[vdi]:')
            verbose = any(log_call.search(line) for line in proc.stdout)
            if verbose:
                proc.kill()
                raise ValueError('Verbose Android logging remains in the APK')
            if proc.wait():
                raise RuntimeError('dexdump failed')
    print(f'Verified release contents and native alignment: {apk.stat().st_size:,} bytes')


if __name__ == '__main__':
    if not __debug__:
        raise RuntimeError('Release checks require assertions')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path, nargs='?', default=Path('app/build/outputs/apk/release/app-release.apk'))
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--airplay-only', action='store_true')
    mode.add_argument('--abi', choices=['armeabi-v7a', 'arm64-v8a'])
    parser.add_argument('--dexdump', type=Path)
    args = parser.parse_args()
    verify(args.apk, args.airplay_only, args.abi, args.dexdump)
