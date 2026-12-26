#!/usr/bin/env python3
"""Exercise the minified APK on a disposable Android 17 emulator."""
import argparse
import base64
import re
import subprocess
import time

PACKAGE = 'com.airplay.android'
SERVICE = PACKAGE + '/.AirPlayService'
MAIN = PACKAGE + '/.MainActivity'


def adb(*args):
    return subprocess.check_output(['adb', '-s', serial, *args], timeout=90)


def await_result(probe, condition, seconds=35):
    limit = time.monotonic() + seconds
    while True:
        result = probe()
        if condition(result):
            return result
        if time.monotonic() > limit:
            raise RuntimeError(f'Timeout waiting for receiver, last response {result!r}')
        time.sleep(0.5)


def request(port, message):
    # The receiver binds to the active network, not the emulator's loopback interface.
    payload = base64.b64encode(message).decode()
    return adb('exec-out', f"(echo {payload} | base64 -d; sleep 1) | toybox nc -q 2 -w 4 {address} {port}")


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('serial')
    parser.add_argument('apk')
    args = parser.parse_args()
    serial = args.serial
    if not re.fullmatch('emulator-[0-9]+', serial):
        parser.error('Use a disposable emulator')
    adb('install', '-r', '-g', args.apk)
    adb('shell', 'am', 'start', '-W', '-n', MAIN)
    await_result(lambda: adb('shell', 'dumpsys', 'activity', 'service', SERVICE),
                 lambda r: b'AirPlay ready' in r)
    sockets = adb('shell', 'ss -ltn 2>/dev/null')
    address = re.search(rb'(\d+\.\d+\.\d+\.\d+)\]?:5000\s', sockets).group(1).decode()
    response = request(5000, b'GET /info RTSP/1.0\r\nCSeq: 1\r\nContent-Length: 0\r\n\r\n')
    if not response.startswith(b'RTSP/1.0 200') or b'bplist00' not in response:
        raise RuntimeError(response[:128])
    pid = adb('shell', 'pidof', PACKAGE)
    # Exercise reconnect after the app has lost and regained its surface.
    adb('shell', 'input', 'keyevent', 'KEYCODE_HOME')
    adb('shell', 'am', 'start', '-W', '-n', MAIN)
    again = request(5000, b'GET /info RTSP/1.0\r\nCSeq: 2\r\nContent-Length: 0\r\n\r\n')
    if not again.startswith(b'RTSP/1.0 200') or again.partition(b'\r\n\r\n')[2] != response.partition(b'\r\n\r\n')[2]:
        raise RuntimeError('Receiver info changed after resume')
    if pid != adb('shell', 'pidof', PACKAGE):
        raise RuntimeError('Receiver restarted during smoke test')
    print('Release smoke test passed')
