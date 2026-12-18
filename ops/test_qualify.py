"""Synthetic local builds only. Never open the developer's artifacts or run build tools."""
from contextlib import redirect_stderr, redirect_stdout
from hashlib import sha256
from io import StringIO
import json
import os
from pathlib import Path
import struct
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

if __package__:
    from . import qualify
else:
    import qualify


class QualificationTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name) / 'moodyfin-impl'
        self.spec = self.root.parent / 'moodyfin'
        self.output = self.root / 'artifacts/candidate.json'
        self.plugin = self.root / 'server/artifacts/Moodyfin_0.1.0.0.zip'
        self.apk = self.root / 'clients/tv/build/outputs/apk/debug/MoodyfinTV-debug.apk'
        self.metadata = self.apk.with_name('output-metadata.json')
        self.dlls = self.root / 'server/Moodyfin.Plugin/bin/Release/net10.0'
        self.files = ['contracts/openapi.yaml', 'contracts/examples.json']
        for name in self.files:
            self.write(self.root / name, b'snapshot')
            self.write(self.spec / name, b'snapshot')
        self.write(self.root / 'contracts/SHA256SUMS', ''.join(
            f'{sha256(b"snapshot").hexdigest()}  {name}\n' for name in self.files).encode())
        self.source = self.root / 'clients/tv/src/main/App.java'
        self.write(self.source, b'source')
        self.write(self.root / 'clients/tv/build.gradle', b"dependencies {\n    implementation 'demo:media:1.0'\n}\n")
        self.write(self.root / 'server/build.yaml', b'name: "Moodyfin"\nversion: "0.1.0.0"\ntargetAbi: "12.4.0.0"\n'
                   b'guid: "5a56e5a2-1262-4007-95c7-2ca9cb95c097"\nframework: "net10.0"\n')
        self.plugin_entries = {}
        for part in ('Application', 'JellyfinCompat', 'Plugin', 'tests'):
            project = 'tests' if part == 'tests' else 'Moodyfin.' + part
            directory = self.root / 'server' / project
            self.write(directory / 'App.cs', b'source')
            self.write(directory / 'packages.lock.json', json.dumps({'version': 1, 'dependencies': {
                'net10.0': {'Demo': {'type': 'Direct', 'resolved': '1.0'}, 'Local': {'type': 'Project'}}
            }}).encode())
            if part != 'tests':
                name = f'{project}.dll'
                self.plugin_entries[name] = b'MZ' + (name + '\0' + '0.1.0.0\0' +
                    '5a56e5a2-1262-4007-95c7-2ca9cb95c097').encode('utf-16le')
        for name, data in self.plugin_entries.items():
            self.write(self.dlls / name, data)
        self.package(self.plugin, self.plugin_entries)
        self.metadata_json = {'applicationId': 'org.moodyfin.tv.debug', 'variantName': 'debug',
                              'artifactType': {'type': 'APK'}, 'minSdkVersionForDexing': 26,
                              'elements': [{'type': 'SINGLE', 'versionCode': 1, 'versionName': '0.1.0',
                                            'outputFile': self.apk.name}]}
        self.write(self.metadata, json.dumps(self.metadata_json).encode())
        self.apk_entries = {'AndroidManifest.xml': manifest(), 'classes.dex': b'dex\n035\0'}
        self.package(self.apk, self.apk_entries)

    @staticmethod
    def write(path, data):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)

    def package(self, path, entries):
        path.parent.mkdir(parents=True, exist_ok=True)
        with ZipFile(path, 'w') as archive:
            for name, data in entries.items():
                archive.writestr(name, data)
        if path == self.plugin:
            self.sidecar = path.with_suffix('.zip.sha256')
            self.sidecar.write_text(f'{sha256(path.read_bytes()).hexdigest()}  {path.name}\n')

    def invoke(self, *args):
        stream = StringIO()
        with patch.object(qualify, 'ROOT', self.root), redirect_stdout(stream), redirect_stderr(stream):
            status = qualify.main(list(args))
        self.assertNotIn('SENSITIVE', stream.getvalue())
        self.assertNotIn(str(self.root), stream.getvalue())
        return status

    def assert_blocked(self, *args):
        self.write(self.output, b'old evidence')
        self.assertEqual(1, self.invoke(*args))
        self.assertFalse(self.output.exists())

    def test_stale_inputs_and_unbound_reports(self):
        report = self.root / 'clients/tv/build/test-results/testDebugUnitTest/TEST-demo.xml'
        self.write(report, b'<testsuite failures="0">SENSITIVE</testsuite>')
        os.utime(report, (100, 100))
        self.assertEqual(0, self.invoke())
        record = json.loads(self.output.read_text())
        self.assertEqual('not run', record['tests']['status'])
        self.assertIn('TEST-demo.xml', str(record['tests']))
        self.assertNotIn('SENSITIVE', self.output.read_text())
        for path in (self.plugin, self.apk, self.dlls / 'Moodyfin.Plugin.dll'):
            with self.subTest(path=path.name):
                old = path.stat().st_mtime_ns
                os.utime(path, (100, 100))
                self.assert_blocked()
                os.utime(path, ns=(old, old))

    def test_checksum_and_spec_substitutions(self):
        self.assertEqual(0, self.invoke('--apk-sha256', sha256(self.apk.read_bytes()).hexdigest().upper()))
        self.assertIn('matched', json.loads(self.output.read_text())['apk']['checksum'])
        self.assert_blocked('--apk-sha256', '0' * 64)
        self.assert_blocked('--apk-sha256', 'SENSITIVE')
        apk_sidecar = self.apk.with_suffix('.apk.sha256')
        apk_sidecar.write_text('0' * 64 + '  ' + self.apk.name + '\n')
        self.assert_blocked()
        apk_sidecar.unlink()
        for path in (self.sidecar, self.root / 'contracts/SHA256SUMS', self.spec / self.files[0], self.root / self.files[1]):
            with self.subTest(path=path.name):
                old = path.read_bytes()
                path.write_bytes(b'SENSITIVE')
                self.assert_blocked()
                path.write_bytes(old)

    def test_missing_or_linked_inputs_and_incomplete_inventory_are_blocked(self):
        saved = self.apk.with_suffix('.tmp')
        self.apk.rename(saved)
        self.assert_blocked()
        self.apk.symlink_to(saved)
        self.assert_blocked()
        self.apk.unlink()
        saved.rename(self.apk)
        self.source.unlink()
        self.assert_blocked()
        self.write(self.source, b'new')
        os.utime(self.source, (1, 1))
        lock = self.root / 'server/tests/packages.lock.json'
        lock.write_text('{"version": 1, "dependencies": {"net10.0": {"SENSITIVE": {"type": "Direct", "resolved": "https://some.secret"}}}}')
        self.assert_blocked()

    def test_package_identity_and_layout(self):
        for data in (manifest(debug=False), manifest(debug='false'), manifest(package='com.SENSITIVE.release'), b'invalid'):
            self.package(self.apk, {**self.apk_entries, 'AndroidManifest.xml': data})
            self.assert_blocked()
        self.package(self.apk, self.apk_entries)
        self.package(self.plugin, {**self.plugin_entries, 'test.dll': b'MZ'})
        self.assert_blocked()
        self.package(self.plugin, self.plugin_entries)
        (self.dlls / 'Moodyfin.Plugin.dll').write_bytes(b'MZ')
        self.assert_blocked()

    def test_changes_during_inspection_do_not_publish_mixed_evidence(self):
        def changed():
            self.source.write_bytes(b'changed while inspecting')
            return {}

        with patch.object(qualify, 'report_paths', side_effect=changed):
            self.assert_blocked()

    def test_refuses_metadata_mismatch(self):
        self.metadata_json['variantName'] = 'release'
        self.metadata.write_text(json.dumps(self.metadata_json))
        self.assert_blocked()

    def test_rejects_suspicious_entries_and_embedded_secrets(self):
        for name, value in [('classes.DEX', b'SENSITIVE'), ('../escape', b'x'), ('assets/private.jks', b'x'),
                            ('assets/release.apk', b'x'), ('assets/.env.local', b'x'),
                            ('assets/item', b'-----BEGIN RSA PRIVATE KEY-----'),
                            ('classes.dex', b'dex\n035\0api_key=SENSITIVEvalue'),
                            ('res/raw/foo.xml', 'password="SENSITIVE"'.encode('utf-16le'))]:
            with self.subTest(name=name):
                self.package(self.apk, {**self.apk_entries, name: value})
                self.assert_blocked()
        self.package(self.apk, self.apk_entries)
        name = 'Moodyfin.Plugin.dll'
        self.plugin_entries[name] += b'-----BEGIN PRIVATE KEY-----'
        self.write(self.dlls / name, self.plugin_entries[name])
        self.package(self.plugin, self.plugin_entries)
        self.assert_blocked()

    def test_refuses_symlinked_evidence_folder_without_deleting_target(self):
        outside = self.spec / 'candidate.json'
        outside.write_text('private')
        self.output.parent.symlink_to(self.spec, target_is_directory=True)
        self.assertEqual(1, self.invoke())
        self.assertEqual('private', outside.read_text())

    def test_local_evidence_is_not_release_authorization(self):
        self.assertEqual(0, self.invoke())
        record = json.loads(self.output.read_text())
        self.assertEqual('blocked', record['release']['status'])
        self.assertTrue({'T21', 'T26'} <= record['release']['blockers'].keys())
        self.assertEqual('not run', record['tests']['status'])
        self.assertEqual('measured only', record['apk']['checksum'])
        self.assertEqual(sha256(self.apk.read_bytes()).hexdigest(), record['apk']['sha256'])
        self.assertEqual('org.moodyfin.tv.debug', record['apk']['applicationId'])
        self.assertEqual('12.4.0.0', record['plugin']['targetAbi'])
        self.assertEqual(sha256(b'source').hexdigest(), record['sources']['clients/tv/src/main/App.java'])
        self.assertEqual(2, len(record['contracts']))
        inventory = record['inventory']
        self.assertFalse(inventory['isSbom'])
        self.assertIn('demo:media:1.0', str(inventory['gradle']))
        self.assertIn('Demo', str(inventory['nuget']))
        self.assertNotIn('Local', str(inventory['nuget']))
        self.assertEqual(1, self.invoke('--require-release'))
        self.assertEqual('blocked', json.loads(self.output.read_text())['release']['status'])


def manifest(package='org.moodyfin.tv.debug', debug=True):
    """Construct the subset of Android binary XML used by the fixture."""
    strings = []

    def index(name):
        if name not in strings:
            strings.append(name)
        return strings.index(name)

    def element(tag, **attributes):
        node = struct.pack('<II', 1, 0xffffffff)
        attrs = bytearray()
        for key, value in attributes.items():
            kind = {str: 3, int: 16, bool: 18}[type(value)]
            data = index(value) if kind == 3 else int(value)
            attrs.extend(struct.pack('<IIIHBBI', 0xffffffff, index(key), 0xffffffff, 8, 0, kind, data))
        ext = struct.pack('<IIHHHHHH', 0xffffffff, index(tag), 20, 20, len(attributes), 0, 0, 0)
        return (struct.pack('<HHI', 0x102, 16, 36 + len(attrs)) + node + ext + attrs,
                struct.pack('<HHI', 0x103, 16, 24) + node + ext[:8])

    start, end = element('manifest', package=package, versionCode=1, versionName='0.1.0')
    sdk = element('uses-sdk', minSdkVersion=26, targetSdkVersion=35)
    app, close = element('application', debuggable=debug)
    activity = element('activity', name='org.moodyfin.tv.MainActivity')
    nodes = start + b''.join(sdk) + app + b''.join(activity) + close + end
    offsets, data = bytearray(), bytearray()
    for word in strings:
        offsets.extend(struct.pack('<I', len(data)))
        data.extend(struct.pack('<H', len(word)) + word.encode('utf-16le') + b'\0\0')
    data.extend(b'\0' * (-len(data) % 4))
    base = 28 + len(offsets)
    pool = struct.pack('<HHIIIIII', 1, 28, base + len(data), len(strings), 0, 0, base, 0) + offsets + data
    return struct.pack('<HHI', 3, 8, 8 + len(pool) + len(nodes)) + pool + nodes


if __name__ == '__main__':
    unittest.main()
