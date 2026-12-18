"""Check an already connected, authorized Shield (check-only by default)."""
import argparse
import hashlib
from pathlib import Path
import re
import subprocess
import sys
import tempfile

ACTIVITY = 'org.moodyfin.tv.debug/org.moodyfin.tv.MainActivity'
APK = Path(__file__).resolve().parents[1] / 'clients/tv/build/outputs/apk/debug/MoodyfinTV-debug.apk'


class Parser(argparse.ArgumentParser):
    def error(self, message):
        # argparse's default diagnostics can echo serials and unknown options verbatim.
        self.print_usage(sys.stderr)
        self.exit(2, 'Invalid arguments. Supply one serial and one 64-digit hex digest; --launch requires --install.\n')


def parse_args(argv):
    parser = Parser(prog='shield.py', description=__doc__, allow_abbrev=False)
    parser.add_argument('--serial', action='append', required=True, help='exact adb serial selected by the operator')
    parser.add_argument('--sha256', action='append', required=True, help='trusted build SHA-256 for MoodyfinTV-debug.apk')
    parser.add_argument('--install', action='store_true', help='install or replace while keeping app data')
    parser.add_argument('--launch', action='store_true', help='open the app after a successful --install')
    args = parser.parse_args(argv)
    if (len(args.serial) != 1 or not re.fullmatch(r'[A-Za-z0-9\[][A-Za-z0-9.:_\]-]*', args.serial[0])
            or len(args.sha256) != 1 or not re.fullmatch(r'[0-9a-fA-F]{64}', args.sha256[0])
            or (args.launch and not args.install)):
        parser.error('invalid arguments')
    args.serial = args.serial[0]
    args.sha256 = args.sha256[0].lower()
    return args


def verified_apk(expected):
    try:
        if not APK.is_file():
            raise OSError
        data = APK.read_bytes()
    except OSError:
        raise RuntimeError('Cannot read local debug APK.') from None
    if not data or hashlib.sha256(data).hexdigest() != expected:
        raise RuntimeError('Debug APK is empty or does not match the trusted SHA-256.')
    return data


def adb(serial, step, *command, timeout=10):
    try:
        result = subprocess.run(['adb', '-s', serial, *command], stdin=subprocess.DEVNULL,
                                capture_output=True, encoding='utf-8', errors='replace', timeout=timeout)
    except subprocess.TimeoutExpired:
        raise RuntimeError(f'adb {step} timed out.') from None
    except OSError:
        raise RuntimeError('Cannot run adb. Check Android platform-tools on PATH.') from None
    if result.returncode:
        raise RuntimeError(f'adb {step} failed.')
    return result.stdout.strip()


def check_ready(serial):
    if adb(serial, 'state check', 'get-state') != 'device':
        raise RuntimeError('Check the selected device state, connection and authorization.')
    api = adb(serial, 'API check', 'shell', 'getprop', 'ro.build.version.sdk')
    if not re.fullmatch(r'[1-9][0-9]{1,3}', api) or int(api) < 26:
        raise RuntimeError('Could not confirm Android API level 26 or higher.')
    features = adb(serial, 'features check', 'shell', 'pm', 'list', 'features').splitlines()
    if not {'feature:android.hardware.type.television', 'feature:android.software.leanback'}.issubset(features):
        raise RuntimeError('Could not confirm Android TV features (television and leanback).')


def install(serial, data):
    # Gradle may replace the build during readiness checks. Only install the bytes we hashed.
    try:
        with tempfile.TemporaryDirectory() as folder:
            snapshot = Path(folder) / APK.name
            snapshot.write_bytes(data)
            result = adb(serial, 'install', 'install', '-r', str(snapshot), timeout=120)
    except OSError:
        raise RuntimeError('Could not stage or clean up the verified APK for install.') from None
    if result.splitlines()[-1:] != ['Success']:
        raise RuntimeError('adb did not confirm installation.')
    print('PASS: verified debug APK installed.', flush=True)


def main(argv=None):
    args = parse_args(argv)
    try:
        data = verified_apk(args.sha256)
        check_ready(args.serial)
        if not args.install:
            print('PASS: verified APK and Android TV readiness (check-only).')
            return 0
        install(args.serial, data)
        if args.launch:
            result = adb(args.serial, 'launch', 'shell', 'am', 'start', '-W', '-n', ACTIVITY, timeout=30)
            if 'Status: ok' not in result.splitlines():
                raise RuntimeError('adb did not confirm activity launch.')
            print('PASS: debug activity launched.')
    except RuntimeError as error:
        print(f'FAIL: {error}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
