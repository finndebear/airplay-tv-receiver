#!/usr/bin/env python3
"""Exercise the minified APK on a disposable Android 17 emulator."""
import argparse
import base64
import http.server
import io
import re
import subprocess
import threading
import time
import wave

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


def soap(action, args=''):
    body = (f'<u:{action} xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">'
            f'<InstanceID>0</InstanceID>{args}</u:{action}>').encode()
    header = ('POST /control/AVTransport HTTP/1.1\r\nHost: receiver\r\n'
              f'Content-Length: {len(body)}\r\nConnection: close\r\n\r\n').encode()
    reply = request(49152, header + body)
    if not reply.startswith(b'HTTP/1.1 200'):
        raise RuntimeError(reply[:512])
    return reply


class Fixture(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != '/silence.wav':
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header('Content-Type', 'audio/wav')
        self.send_header('Content-Length', str(len(audio)))
        self.end_headers()
        try:
            self.wfile.write(audio)
        except (BrokenPipeError, ConnectionResetError):
            pass


def check_vlc():
    with http.server.ThreadingHTTPServer(('127.0.0.1', 0), Fixture) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        url = f'http://10.0.2.2:{server.server_port}/silence.wav'
        for _ in range(2):
            soap('SetAVTransportURI', f'<CurrentURI>{url}</CurrentURI>')
            soap('Play', '<Speed>1</Speed>')
            await_result(lambda: soap('GetTransportInfo'), lambda r: b'>PLAYING<' in r)
            soap('Stop')
            await_result(lambda: soap('GetTransportInfo'), lambda r: b'>STOPPED<' in r)
            await_result(lambda: adb('shell', 'dumpsys activity activities'),
                         lambda r: re.search(rb'(?:topResumedActivity|mResumedActivity).*\.MainActivity', r))
        server.shutdown()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('serial')
    parser.add_argument('apk')
    parser.add_argument('--airplay-only', action='store_true')
    args = parser.parse_args()
    serial = args.serial
    if not re.fullmatch('emulator-[0-9]+', serial):
        parser.error('Use a disposable emulator')
    adb('install', '-r', '-g', args.apk)
    adb('shell', 'am', 'start', '-W', '-n', MAIN)
    expected = b'DLNA off' if args.airplay_only else b'DLNA ready'
    await_result(lambda: adb('shell', 'dumpsys', 'activity', 'service', SERVICE),
                 lambda r: b'AirPlay ready' in r and expected in r)
    sockets = adb('shell', 'ss -ltn 2>/dev/null')
    address = re.search(rb'(\d+\.\d+\.\d+\.\d+)\]?:5000\s', sockets).group(1).decode()
    response = request(5000, b'GET /info RTSP/1.0\r\nCSeq: 1\r\nContent-Length: 0\r\n\r\n')
    if not response.startswith(b'RTSP/1.0 200') or b'bplist00' not in response:
        raise RuntimeError(response[:128])
    pid = adb('shell', 'pidof', PACKAGE)
    if not args.airplay_only:
        buf = io.BytesIO()
        with wave.open(buf, 'wb') as wav:
            wav.setparams((1, 2, 44100, 0, 'NONE', 'NONE'))
            wav.writeframes(bytes(44100 * 2 * 60))
        audio = buf.getvalue()
        check_vlc()
    if pid != adb('shell', 'pidof', PACKAGE):
        raise RuntimeError('Receiver restarted during smoke test')
    print('Release smoke test passed')
