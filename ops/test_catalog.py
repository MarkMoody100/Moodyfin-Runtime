"""Offline CLI tests. Tests build a throwaway tree, never the public catalog."""
import hashlib
import json
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
import warnings
from zipfile import ZipFile, ZipInfo

ROOT = Path(__file__).resolve().parents[1]
ASSET = 'Moodyfin_0.1.0.0.zip'
URL = 'https://github.com/MarkMoody100/Moodyfin-Runtime/releases/download/v0.1.0-alpha.1/' + ASSET
DLLS = ('Moodyfin.Plugin.dll', 'Moodyfin.Application.dll', 'Moodyfin.JellyfinCompat.dll')


class CatalogTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.tool = self.root / 'ops/catalog.py'
        self.tool.parent.mkdir()
        self.assertTrue((ROOT / 'ops/catalog.py').is_file(), 'Candidate generator is missing')
        shutil.copyfile(ROOT / 'ops/catalog.py', self.tool)
        self.package = self.root / 'server/artifacts' / ASSET
        self.package.parent.mkdir(parents=True)
        self.metadata = self.root / 'server/build.yaml'
        shutil.copyfile(ROOT / 'server/build.yaml', self.metadata)
        self.sidecar = self.package.with_suffix('.zip.sha256')
        self.output = self.root / 'artifacts/alpha/manifest.json'
        self.public = self.root / 'catalog/alpha.json'
        self.public.parent.mkdir()
        self.public.write_text('[]\n')
        self.release = self.root / 'server/Moodyfin.Plugin/bin/Release/net10.0'
        self.release.mkdir(parents=True)
        self.pack()

    def pack(self, names=DLLS, version='0.1.0.0', link=False):
        with ZipFile(self.package, 'w') as archive, warnings.catch_warnings():
            warnings.filterwarnings('ignore', 'Duplicate name:')
            for name in names:
                entry = ZipInfo(name, (2026, 12, 18, 12, 0, 0))
                entry.external_attr = ((stat.S_IFLNK if link else stat.S_IFREG) | 0o644) << 16
                # Synthetic .NET markers; the generator never loads or executes a DLL.
                data = b'MZ' + b'\0' * 58 + (64).to_bytes(4, 'little') + b'PE\0\0BSJB'
                for key, value in [('OriginalFilename', name), ('Assembly Version', version)]:
                    data += (key + '\0').encode('utf-16le')
                    data += bytes(-len(data) % 4)  # Windows VERSIONINFO DWORD padding
                    data += (value + '\0').encode('utf-16le')
                archive.writestr(entry, data)
                if name in DLLS:
                    (self.release / name).write_bytes(data)
        self.sidecar.write_text(f'{hashlib.sha256(self.package.read_bytes()).hexdigest()}  {ASSET}\n')

    def run_tool(self, *args, reject=False):
        result = subprocess.run([sys.executable, '-I', str(self.tool), *args], capture_output=True, text=True, timeout=10)
        self.assertEqual('[]\n', self.public.read_text())
        if reject:
            self.assertNotEqual(0, result.returncode)
            self.assertFalse(self.output.exists())
        else:
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertTrue(self.output.is_file())

    def test_exact_candidate_and_repeatability(self):
        self.run_tool()
        text = self.output.read_text()
        package, = json.loads(text)
        self.assertEqual('Moodyfin', package['name'])
        self.assertEqual('5a56e5a2-1262-4007-95c7-2ca9cb95c097', package['guid'])
        self.assertIn('administrator-controlled', package['description'])
        version, = package['versions']
        self.assertEqual('0.1.0.0', version['version'])
        self.assertEqual('12.4.0.0', version['targetAbi'])
        self.assertEqual(URL, version['sourceUrl'])
        self.assertEqual(hashlib.md5(self.package.read_bytes(), usedforsecurity=False).hexdigest(), version['checksum'].lower())
        self.run_tool()
        self.assertEqual(text, self.output.read_text())

    def test_repository_catalog_stays_empty(self):
        self.assertEqual([], json.loads((ROOT / 'catalog/alpha.json').read_text()))

    def test_no_alternate_output_or_source(self):
        self.run_tool('--output', str(self.public), reject=True)
        self.run_tool('--url', 'https://example.invalid/other.zip', reject=True)

    def test_rejects_mismatched_or_ambiguous_sidecar(self):
        original = self.sidecar.read_text()
        for value in ('', '0' * 64 + '  ' + ASSET, original.replace(ASSET, 'other.zip'), original * 2):
            with self.subTest(value=value):
                self.sidecar.write_text(value)
                self.run_tool(reject=True)
        self.sidecar.unlink()
        self.run_tool(reject=True)

    def test_rejects_bad_metadata(self):
        original = self.metadata.read_text()
        for before, after in [('0.1.0.0', '0.1.0.1'), ('12.4.0.0', '12.5.0.0'), ('net10.0', 'net9.0'),
                              ('5a56e5a2', 'babababa'), ('Moodyfin.Plugin.dll', 'foreign.dll'),
                              ('name: "Moodyfin"', 'name: "Other"'), ('---', '---\nname: "Moodyfin"'),
                              ('---', '---\nsourceUrl: "https://example.invalid/"')]:
            with self.subTest(after=after):
                self.metadata.write_text(original.replace(before, after))
                self.run_tool(reject=True)

    def test_rejects_changed_package_even_with_valid_digest(self):
        for names in (DLLS[:-1], DLLS + DLLS[:1], DLLS + ('README',), ('../Moodyfin.Plugin.dll', *DLLS[1:])):
            with self.subTest(names=names):
                self.pack(names)
                self.run_tool(reject=True)
        self.pack(link=True)
        self.run_tool(reject=True)
        self.pack(version='0.2.0.0')
        self.run_tool(reject=True)
        self.pack()
        self.package.write_bytes(self.package.read_bytes().replace(b'MZ', b'xx', 1))
        self.sidecar.write_text(f'{hashlib.sha256(self.package.read_bytes()).hexdigest()}  {ASSET}\n')
        self.run_tool(reject=True)

    def test_zip_must_match_release_output(self):
        (self.release / DLLS[0]).write_bytes(b'other build')
        self.run_tool(reject=True)

    def test_output_cannot_redirect_to_public_catalog(self):
        self.output.parent.mkdir(parents=True)
        self.output.symlink_to(self.public)
        result = subprocess.run([sys.executable, '-I', str(self.tool)], capture_output=True, timeout=10)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual('[]\n', self.public.read_text())


if __name__ == '__main__':
    unittest.main()
