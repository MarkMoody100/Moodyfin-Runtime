"""Build a local CycloneDX runtime graph for the engineering artifacts, not a release attestation."""
from hashlib import sha256
import json
from pathlib import Path
import re
import subprocess
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
EDGE = re.compile(r'([ |]*)(?:\+|\\)--- ([\w.-]+:[\w.-]+):([\w.-]+)(?: -> ([\w.-]+))?(?: \(([*c])\))?')


def runtime(report):
    """Parse the pinned Gradle version's plain-text debugRuntimeClasspath report only."""
    if 'BUILD SUCCESSFUL' not in report or 'FAILED' in report or report.count('debugRuntimeClasspath - ') != 1:
        raise ValueError('Missing or unresolved debug runtime graph')
    graph = {'tv': set()}
    stack = ['tv']
    for line in report.split('debugRuntimeClasspath - ', 1)[1].splitlines()[1:]:
        if not line.strip():
            break
        match = EDGE.fullmatch(line)
        if match is None:
            raise ValueError('Unknown Gradle dependency notation')
        prefix, module, version, selected, tag = match.groups()
        if tag == 'c':
            continue
        depth, remainder = divmod(len(prefix), 5)
        if remainder or depth >= len(stack):
            raise ValueError('Missing parent dependency')
        coordinate = f'{module}:{selected or version}'
        graph[stack[depth]].add(coordinate)
        graph.setdefault(coordinate, set())
        stack[depth + 1:] = [coordinate]
    if not graph['tv']:
        raise ValueError('Empty debug runtime')
    return graph


def hashes(data):
    return [{'alg': 'SHA-256', 'content': sha256(data).hexdigest()}]


def build(report):
    graph = runtime(report)
    candidate = json.loads((ROOT / 'artifacts/candidate.json').read_text())
    components = []
    packages = {'tv': ROOT / 'clients/tv/build/outputs/apk/debug/MoodyfinTV-debug.apk',
                'plugin': ROOT / 'server/artifacts/Moodyfin_0.1.0.0.zip'}
    for ref, path in packages.items():
        entry = candidate['apk' if ref == 'tv' else 'plugin']
        digest = hashes(path.read_bytes())
        if digest[0]['content'] != entry['sha256']:
            raise ValueError('Candidate changed since qualification')
        components.append({'type': 'application', 'name': path.name, 'bom-ref': ref, 'hashes': digest})
    for ref in sorted(set(graph) - {'tv'}):
        group, module, version = ref.split(':')
        components.append({'type': 'library', 'group': group, 'name': module, 'version': version,
                           'bom-ref': ref, 'purl': f'pkg:maven/{group}/{module}@{version}'})
    deps = ROOT / 'server/Moodyfin.Plugin/bin/Release/net10.0/Moodyfin.Plugin.deps.json'
    server = json.loads(deps.read_text())['targets']['.NETCoreApp,Version=v10.0']
    graph['plugin'] = {'Moodyfin.Plugin'}
    with ZipFile(packages['plugin']) as archive:
        for coordinate, entry in server.items():
            name, version = coordinate.split('/')
            dll = name + '.dll'
            if dll not in entry['runtime']:
                raise ValueError('Unknown plugin runtime layout')
            components.append({'type': 'library', 'bom-ref': name, 'name': name, 'version': version,
                               'hashes': hashes(archive.read(dll))})
            graph[name] = set(entry.get('dependencies', {}))
        if set(archive.namelist()) != {key.split('/')[0] + '.dll' for key in server}:
            raise ValueError('Unexpected assembly in plugin')
    if any(not children.issubset(graph) for children in graph.values()):
        raise ValueError('Unresolved reference in graph')
    return {'bomFormat': 'CycloneDX', 'specVersion': '1.6', 'version': 1,
            'metadata': {'component': {'type': 'application', 'name': 'Moodyfin engineering candidate',
                                       'bom-ref': 'candidate', 'description': 'Debug runtime graph and packaged assemblies only; excludes platform and host-provided libraries.'}},
            'components': components, 'dependencies': [{'ref': 'candidate', 'dependsOn': ['tv', 'plugin']}] + [
                {'ref': ref, 'dependsOn': sorted(children)} for ref, children in sorted(graph.items())]}


if __name__ == '__main__':
    output = ROOT / 'artifacts/runtime.cdx.json'
    output.unlink(missing_ok=True)
    subprocess.run(['python3', '-I', str(ROOT / 'ops/qualify.py')], check=True)
    report = subprocess.check_output([str(ROOT / 'clients/tv/build-tv.sh'), '--offline', 'dependencies',
                                      '--configuration', 'debugRuntimeClasspath', '--console=plain'], text=True, timeout=180)
    bom = build(report)
    output.write_text(json.dumps(bom, indent=2, sort_keys=True) + '\n')
    print(f'Wrote {len(bom["components"])} components to artifacts/runtime.cdx.json')
