"""Build only the local Jellyfin Alpha 1 candidate after the Release ZIP is built."""
import hashlib
import io
import json
from pathlib import Path
import re
import stat
import sys
import tempfile
from zipfile import BadZipFile, ZIP_DEFLATED, ZIP_STORED, ZipFile
import zlib

ROOT = Path(__file__).resolve().parents[1]
SERVER = ROOT / 'server'
VERSION = '0.1.0.0'
ASSET = f'Moodyfin_{VERSION}.zip'
URL = 'https://github.com/MarkMoody100/Moodyfin-Runtime/releases/download/v0.1.0-alpha.1/' + ASSET
DLLS = {'Moodyfin.Plugin.dll', 'Moodyfin.Application.dll', 'Moodyfin.JellyfinCompat.dll'}
IDENTITY = {'name': 'Moodyfin', 'guid': '5a56e5a2-1262-4007-95c7-2ca9cb95c097',
            'version': VERSION, 'targetAbi': '12.4.0.0', 'framework': 'net10.0'}
MAX_SIZE = 16 * 1024 * 1024


def require(condition, message):
    if not condition:
        raise ValueError(message)


def read(path, limit):
    require(path.is_file() and not path.is_symlink() and path.resolve() == path, f'Invalid input: {path.name}')
    with path.open('rb') as source:
        data = source.read(limit + 1)
    require(0 < len(data) <= limit, f'Unexpected size: {path.name}')
    return data


def metadata():
    # Only the checked-in build.yaml subset: quoted strings, a folded description
    # and a flat artifact list. Reject duplicate keys, aliases and unknown fields.
    lines = read(SERVER / 'build.yaml', 16384).decode('utf-8').splitlines()
    require(lines[0] == '---', 'Missing build metadata header')
    fields = {}
    artifacts = []
    current = None
    for line in lines[1:]:
        if line.startswith('  '):
            if current == 'description':
                require(line[2:].strip() == line[2:] and line[2:], 'Invalid description')
                fields[current] = (fields[current] + ' ' + line[2:]).strip()
            else:
                member = re.fullmatch(r'  - "([A-Za-z.]+)"', line)
                require(current == 'artifacts' and member, 'Invalid artifact entry')
                artifacts.append(member[1])
            continue
        key, sep, value = line.partition(':')
        require(sep and key not in fields, 'Invalid or repeated metadata key')
        current = None
        if (key, value) in (('description', ' >'), ('artifacts', '')):
            fields[key] = ''
            current = key
        else:
            require(re.fullmatch(r' "[^"\\]+"', value), f'Unsupported build field: {key}')
            fields[key] = value[2:-1]
    required = IDENTITY.keys() | {'description', 'overview', 'changelog', 'owner', 'category', 'artifacts'}
    require(fields.keys() == required and all(fields[k].strip() for k in required - {'artifacts'}), 'Unexpected build schema')
    require(all(fields[k] == v for k, v in IDENTITY.items()), 'Unexpected Alpha 1 identity or ABI')
    require(len(artifacts) == len(DLLS) and set(artifacts) == DLLS, 'Wrong build artifacts')
    return fields


def package_bytes():
    path = SERVER / 'artifacts' / ASSET
    data = read(path, MAX_SIZE)
    digest = hashlib.sha256(data).hexdigest()
    sidecar = read(path.with_suffix('.zip.sha256'), 256).decode('ascii')
    require(sidecar.removesuffix('\n') == f'{digest}  {ASSET}', 'Wrong SHA-256 or sidecar filename')
    with ZipFile(io.BytesIO(data)) as archive:
        members = archive.infolist()
        require(len(members) == len(DLLS) and {m.orig_filename for m in members} == DLLS, 'Unexpected ZIP layout')
        for member in members:
            name = member.filename
            kind = stat.S_IFMT(member.external_attr >> 16)
            require(kind in (0, stat.S_IFREG) and not member.flag_bits & 1 and 0 < member.file_size <= MAX_SIZE
                    and member.compress_type in (ZIP_STORED, ZIP_DEFLATED), f'Unsupported ZIP member: {name}')
            dll = archive.read(member)  # also checks local header and CRC
            require(dll == read(SERVER / 'Moodyfin.Plugin/bin/Release/net10.0' / name, MAX_SIZE), f'Release mismatch: {name}')
            # Sanity-check managed PE and compiler-generated version resources; never execute the DLL.
            offset = int.from_bytes(dll[60:64], 'little')
            require(dll.startswith(b'MZ') and dll[offset:offset + 4] == b'PE\0\0' and b'BSJB' in dll,
                    f'Not a managed assembly: {name}')
            for key, value in [('OriginalFilename', name), ('Assembly Version', VERSION)]:
                marker = (key + '\0').encode('utf-16le')
                start = dll.find(marker)
                require(start >= 0, f'Missing {key}: {name}')
                start = (start + len(marker) + 3) & ~3
                require(dll.startswith((value + '\0').encode('utf-16le'), start), f'Invalid {key}: {name}')
    return data


def generate():
    directory = ROOT / 'artifacts/alpha'
    output = directory / 'manifest.json'
    require(output.resolve() == output and not output.is_symlink(), 'Unsafe candidate location')
    # An unsuccessful regeneration must not leave a stale install candidate.
    output.unlink(missing_ok=True)
    fields = metadata()
    data = package_bytes()
    package = {k: fields[k] for k in ('name', 'guid', 'overview', 'description', 'owner', 'category')}
    # Jellyfin v12.4 InstallationManager.cs:586 compares MD5 of the raw ZIP, not
    # the SHA-256 sidecar. This field is installer compatibility, not authentication.
    package['versions'] = [{'version': VERSION, 'targetAbi': fields['targetAbi'], 'changelog': fields['changelog'],
                            'sourceUrl': URL, 'checksum': hashlib.md5(data, usedforsecurity=False).hexdigest().upper()}]
    directory.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile('w', dir=directory, encoding='utf-8', delete=False) as temp:
        name = Path(temp.name)
        try:
            json.dump([package], temp, indent=2)
            temp.write('\n')
            temp.close()
            name.replace(output)
        finally:
            name.unlink(missing_ok=True)
    print('Created local artifacts/alpha/manifest.json; ZIP SHA-256:', hashlib.sha256(data).hexdigest())


if __name__ == '__main__':
    if len(sys.argv) != 1:
        sys.exit('Usage: python3 -I ops/catalog.py')
    try:
        generate()
    except (ValueError, OSError, BadZipFile, zlib.error) as error:
        sys.exit(f'Catalog rejected: {error}')
