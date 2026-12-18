"""Inspect a local engineering candidate without executing it or authorizing release."""
import argparse
from datetime import datetime, timezone
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path
import re
import stat
import struct
import sys
import tempfile
from zipfile import BadZipFile, ZipFile
import zlib

ROOT = Path(__file__).resolve().parents[1]
TV = Path('clients/tv')
PLUGIN = Path('server/artifacts/Moodyfin_0.1.0.0.zip')
APK = TV / 'build/outputs/apk/debug/MoodyfinTV-debug.apk'
PROJECTS = ('Moodyfin.Plugin', 'Moodyfin.Application', 'Moodyfin.JellyfinCompat')
GUID = '5a56e5a2-1262-4007-95c7-2ca9cb95c097'
APP = 'org.moodyfin.tv.debug'
CONTRACTS = ('contracts/openapi.yaml', 'contracts/examples.json')
BLOCKERS = {
    'T21': 'No production backup, matched migration recovery or signed APK upgrade and rollback evidence.',
    'T26': 'Debug APK, no trusted release signatures, release SBOM, dependency/security, license or privacy review.',
    'qualification': 'No source-to-build provenance, digest-bound test results or physical TV qualification.',
}


class InvalidCandidate(Exception):
    """Only fixed diagnostics, never package content, local paths or raw exceptions."""


def require(condition, reason):
    if not condition:
        raise InvalidCandidate(reason)


def digest(data):
    return sha256(data).hexdigest()


def read(path):
    require(path.resolve() == path and path.is_file() and 0 < path.stat().st_size <= 64 << 20,
            'Missing, empty, linked or oversized input.')
    return path.read_bytes()


def checksums(path, expected):
    lines = read(path).decode('ascii').splitlines()
    require(sorted(lines) == sorted(f'{value}  {name}' for name, value in expected.items()),
            'Checksum or filename mismatch.')


def contracts():
    snapshot = {name: digest(read(ROOT / name)) for name in CONTRACTS}
    checksums(ROOT / 'contracts/SHA256SUMS', snapshot)
    for name, value in snapshot.items():
        require(digest(read(ROOT.parent / 'moodyfin' / name)) == value, 'Sibling specification differs.')
    return snapshot


def inventory():
    nuget = []
    for project in (*PROJECTS, 'tests'):
        lock = json.loads(read(ROOT / 'server' / project / 'packages.lock.json'))
        require(lock['version'] == 1 and set(lock['dependencies']) == {'net10.0'}, 'Unexpected lock format.')
        for name, entry in lock['dependencies']['net10.0'].items():
            if entry['type'] != 'Project':
                require(entry['type'] in {'Direct', 'Transitive'} and re.fullmatch(r'[\w.-]+', name)
                        and re.fullmatch(r'[0-9][\w.+-]*', entry['resolved']), 'Unexpected lock entry.')
                nuget.append({'project': project, 'framework': 'net10.0', 'name': name,
                              'version': entry['resolved'], 'type': entry['type']})
    gradle = read(ROOT / TV / 'build.gradle').decode()
    declarations = re.findall(r'''(?m)^\s*(\w+)\s+['"]([\w.-]+:[\w.-]+:[\w.-]+)['"]\s*$''', gradle)
    require(nuget and declarations, 'Missing component inventory.')
    return {'isSbom': False, 'nuget': nuget,
            'gradle': [{'scope': scope, 'coordinate': dep} for scope, dep in declarations]}


def source_digests():
    files = []
    for directory in ('server', 'clients/tv', 'ops', 'contracts'):
        for path in (ROOT / directory).rglob('*'):
            if set(path.parts) & {'build', 'bin', 'obj', '.gradle', 'artifacts', 'TestResults', '__pycache__'}:
                continue
            if path.is_file() and (path.suffix in {'.cs', '.csproj', '.java', '.kt', '.xml', '.html', '.gradle',
                                                   '.props', '.yaml', '.py', '.sh', '.json'}
                                   or path.name in {'gradle.properties', 'SHA256SUMS'}):
                files.append(path)
    return {str(path.relative_to(ROOT)): digest(read(path)) for path in sorted(files)}


def manifest_values(data):
    """Decode the pinned build's UTF-16 Android binary XML, not arbitrary XML or string matches."""
    error = 'Unsupported APK manifest.'
    require(struct.unpack_from('<HHI', data) == (3, 8, len(data)), error)
    strings, tags = [], {}
    pos = 8
    while pos < len(data):
        kind, header, length = struct.unpack_from('<HHI', data, pos)
        require(8 <= header <= length <= len(data) - pos, error)
        chunk = data[pos:pos + length]
        pos += length
        if kind == 1:  # ResStringPool_header
            count, _, flags, base = struct.unpack_from('<IIII', chunk, 8)
            require(not strings and not flags & 0x100 and header + count * 4 <= base <= length, error)
            for i in range(count):
                offset = base + struct.unpack_from('<I', chunk, header + i * 4)[0]
                size = struct.unpack_from('<H', chunk, offset)[0]
                end = offset + 2 + size * 2
                require(size < 32768 and chunk[end:end + 2] == b'\0\0', error)
                strings.append(chunk[offset + 2:end].decode('utf-16le'))
        elif kind == 0x102:  # ResXMLTree_attrExt followed by typed attributes
            name, start, stride, count = struct.unpack_from('<IHHH', chunk, header + 4)
            require(start >= 20 and stride == 20 and header + start + stride * count <= length, error)
            attrs = {}
            for i in range(count):
                offset = header + start + i * stride
                key, value_type, value = struct.unpack_from('<I7xBI', chunk, offset + 4)
                require(strings[key] not in attrs, error)
                if value_type == 18:  # TYPE_INT_BOOLEAN
                    attrs[strings[key]] = bool(value)
                else:
                    attrs[strings[key]] = strings[value] if value_type == 3 else value
            tags.setdefault(strings[name], []).append(attrs)
    return tags


def android(entries):
    tags = manifest_values(entries['AndroidManifest.xml'])
    app, = tags['application']
    root, = tags['manifest']
    sdk, = tags['uses-sdk']
    require(entries['classes.dex'].startswith(b'dex\n') and root['package'] == APP and app['debuggable'] is True
            and root['versionCode'] == 1 and root['versionName'] == '0.1.0'
            and sdk['minSdkVersion'] == 26 and sdk['targetSdkVersion'] == 35
            and any(a.get('name') == 'org.moodyfin.tv.MainActivity' for a in tags['activity']),
            'Unexpected packaged Android identity or variant.')
    path = APK.with_name('output-metadata.json')
    data = read(ROOT / path)
    metadata = json.loads(data)
    element, = metadata['elements']
    require(metadata['applicationId'] == APP and metadata['variantName'] == 'debug'
            and metadata['artifactType']['type'] == 'APK' and metadata['minSdkVersionForDexing'] == 26
            and element['outputFile'] == APK.name and element['type'] == 'SINGLE'
            and element['versionCode'] == 1 and element['versionName'] == '0.1.0',
            'Unexpected Android build metadata.')
    return {'applicationId': APP, 'variant': 'debug', 'minSdk': 26, 'targetSdk': 35,
            'versionCode': 1, 'versionName': '0.1.0', 'metadata': str(path), 'metadataSha256': digest(data)}


def plugin(entries):
    info = {'name': 'Moodyfin', 'guid': GUID, 'version': '0.1.0.0', 'targetAbi': '12.4.0.0', 'framework': 'net10.0'}
    lines = read(ROOT / 'server/build.yaml').decode().splitlines()
    for key, value in info.items():
        require([line for line in lines if line.startswith(key + ':')] == [f'{key}: "{value}"'],
                'Unexpected plugin build metadata.')
    require(set(entries) == {f'{name}.dll' for name in PROJECTS}, 'Unexpected plugin ZIP layout.')
    for name, data in entries.items():
        markers = [name, info['version']]
        if name == 'Moodyfin.Plugin.dll':
            markers.append(GUID)
        require(data.startswith(b'MZ') and all(marker.encode('utf-16le') in data for marker in markers),
                'Missing assembly identity markers.')
        require(read(ROOT / 'server/Moodyfin.Plugin/bin/Release/net10.0' / name) == data,
                'Packaged assembly differs from local build output.')
    return {**info, 'assemblies': {name: digest(data) for name, data in entries.items()}}


SUSPICIOUS_NAME = re.compile(
    r'(^|/)(?:\.env|local\.properties|google-services\.json|(?:private|signing|release|secrets?|credentials?)(?:[./_-]|$))'
    r'|\.(?:jks|keystore|key|pem|pfx|p12|pk8|aab|apk|apks|zip|jar|idsig|db|sqlite|log|pdb|der|cer|crt|rsa|dsa|ec)$', re.I)
SECRET = re.compile(
    rb'-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----|(?:AKIA|ASIA)[A-Z0-9]{16}|gh[pousr]_[a-zA-Z0-9]{30,}'
    rb'''|(?:password|api[_-]?key|client[_-]?secret|access[_-]?token|storePassword|keyPassword)["']?\s*[:=]\s*["']?[a-z0-9_./+~-]{6,}'''
    rb'|Bearer [a-z0-9_.~-]{16,}', re.I)


def package(path, inspect):
    data = read(ROOT / path)
    entries, seen = {}, set()
    with ZipFile(BytesIO(data)) as archive:
        files = archive.infolist()
        require(len(files) <= 4096 and sum(f.file_size for f in files) <= 64 << 20, 'Oversized archive.')
        for entry in files:
            name = entry.filename
            require(name.casefold() not in seen and entry.orig_filename == name and '\\' not in name
                    and ':' not in name and not {'', '.', '..'}.intersection(name.split('/'))
                    and not stat.S_ISLNK(entry.external_attr >> 16) and not SUSPICIOUS_NAME.search(name),
                    'Unsafe, duplicate or unexpected package entry.')
            seen.add(name.casefold())
            content = archive.read(entry)
            require(not SECRET.search(content.replace(b'\x00', b'')), 'Possible embedded secret; inspect privately.')
            entries[name] = content
    return {'path': str(path), 'sha256': digest(data), 'size': len(data), **inspect(entries)}


def check_freshness(sources):
    def newest(prefixes):
        return max((ROOT / name).stat().st_mtime_ns for name in sources if name.startswith(prefixes))

    require(any(name.startswith('clients/tv/src/main/') for name in sources), 'Missing client source.')
    require((ROOT / APK).stat().st_mtime_ns >= newest(('clients/tv/src/main/', 'clients/tv/build.gradle',
            'clients/tv/settings.gradle', 'clients/tv/gradle.properties')), 'APK predates client source.')
    require((ROOT / PLUGIN).stat().st_mtime_ns >= newest(('server/Moodyfin.', 'server/Directory.',
            'server/build.yaml', 'server/global.json')), 'ZIP predates server source.')
    for project in PROJECTS:
        assembly = ROOT / 'server/Moodyfin.Plugin/bin/Release/net10.0' / f'{project}.dll'
        require(assembly.stat().st_mtime_ns >= newest((f'server/{project}/', 'server/Directory.', 'server/global.json')),
                'Assembly predates its source.')


def report_paths():
    # Reports are pointers only: timestamps and XML totals cannot bind them to the inspected bytes.
    paths = [ROOT / TV / 'build/reports/lint-results-debug.xml']
    paths.extend((ROOT / TV / 'build/test-results/testDebugUnitTest').glob('TEST-*.xml'))
    paths.extend((ROOT / 'server/tests/TestResults').glob('*.trx'))
    return {str(path.relative_to(ROOT)): digest(read(path)) for path in sorted(paths) if path.is_file()}


def candidate(expected):
    sources = source_digests()
    check_freshness(sources)
    server = package(PLUGIN, plugin)
    checksums(ROOT / PLUGIN.with_suffix('.zip.sha256'), {PLUGIN.name: server['sha256']})
    server['checksum'] = 'matched local sidecar'
    tv = package(APK, android)
    tv['checksum'] = 'measured only'
    sidecar = ROOT / APK.with_suffix('.apk.sha256')
    if sidecar.exists() or sidecar.is_symlink():
        checksums(sidecar, {APK.name: tv['sha256']})
        tv['checksum'] = 'matched local sidecar'
    if expected is not None:
        require(expected.lower() == tv['sha256'], 'APK does not match supplied SHA-256.')
        tv['checksum'] = 'matched operator digest'
    record = {'createdUtc': datetime.now(timezone.utc).isoformat(), 'plugin': server, 'apk': tv,
              'contracts': contracts(), 'sources': sources, 'inventory': inventory(),
              'tests': {'status': 'not run', 'unboundReports': report_paths()},
              'release': {'status': 'blocked', 'blockers': BLOCKERS}}
    require(source_digests() == sources and digest(read(ROOT / PLUGIN)) == server['sha256']
            and digest(read(ROOT / APK)) == tv['sha256'], 'Sources or packages changed during inspection.')
    return record


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument('--apk-sha256', help='check an independently trusted digest of this debug APK')
    parser.add_argument('--require-release', action='store_true', help='fail on any release blocker (always blocked)')
    args = parser.parse_args(argv)
    output = ROOT / 'artifacts/candidate.json'
    try:
        output.parent.mkdir(mode=0o700, exist_ok=True)
        require(not output.parent.is_symlink(), 'Refusing linked evidence directory.')
        output.unlink(missing_ok=True)
        record = candidate(args.apk_sha256)
        with tempfile.NamedTemporaryFile(dir=output.parent, mode='w', delete=False) as temp:
            json.dump(record, temp, indent=2, sort_keys=True)
            temp.write('\n')
        Path(temp.name).replace(output)
    except InvalidCandidate as error:
        print(f'Candidate blocked: {error}', file=sys.stderr)
        return 1
    except (OSError, ValueError, BadZipFile, zlib.error, struct.error, KeyError, TypeError, IndexError, AttributeError,
            RuntimeError):
        print('Candidate blocked: missing, corrupt or unsupported local input or output.', file=sys.stderr)
        return 1
    print('Local evidence: artifacts/candidate.json. Tests not run. Release BLOCKED (T21, T26, qualification).')
    return int(args.require_release)


if __name__ == '__main__':
    raise SystemExit(main())
