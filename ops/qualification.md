# Local candidate inspection

Use Python 3.10+ from the implementation root after the [build and verification steps](../README.md#build-and-verify) have finished and source edits have stopped.
The inspector requires a matching checkout of the [Moodyfin specification](https://github.com/MarkMoody100/Moodyfin) at `../moodyfin`.
Check the contract digests against that checkout before running this step.
An older or missing specification snapshot blocks qualification, not the standalone client and plugin builds.
The inspector uses local files only; it never runs the packages, builds, tests, adb, network calls or signing tools.

```sh
python3 -B -W error -m unittest discover -s ops -p test_qualify.py -v
python3 -I ops/qualify.py
```

The first command runs synthetic inspector tests only.
The second records a local snapshot in ignored `artifacts/candidate.json`.
Exit 0 means the snapshot was produced, **not** that either product was tested, approved or released.
A missing, inconsistent, suspicious or obviously stale candidate exits nonzero and invalidates the previous local snapshot.
Inspect the cause privately, correct the inputs and rebuild as needed rather than adjusting timestamps or checksums to bypass a failure.
Treat the snapshot as private and rerun after any change.

To compare an APK against a digest supplied independently by a trusted build operator, run `python3 -I ops/qualify.py --apk-sha256 "$TRUSTED_SHA256"`.
Without that option the APK digest is measured only, or checked against a local `MoodyfinTV-debug.apk.sha256` if present.
The plugin needs its existing `.zip.sha256` file.
Both sidecars use the SHA-256 hex digest, two spaces and the artifact basename.
Local checksums detect changes but do not authenticate a publisher.
Never treat the digest of an unknown download as the trusted value for that download.

## What the snapshot establishes

- `server/artifacts/Moodyfin_0.1.0.0.zip`: exactly three expected assemblies matching the local Release outputs, with expected name, version and plugin GUID markers.
  The Jellyfin target ABI and framework are declarations from `server/build.yaml`, not a live compatibility test or a cryptographic verification of assembly identity.
- `clients/tv/build/outputs/apk/debug/MoodyfinTV-debug.apk`: package `org.moodyfin.tv.debug`, MainActivity, debug flag, version and SDK values from the pinned build's binary Android manifest, checked alongside `output-metadata.json` and a DEX header.
  This is a narrow format check, not a full Android verifier or proof of signer identity.
- Both archives: entry integrity, size and layout limits, risky filenames and common embedded credential or private-key patterns.
  This heuristic may miss encoded or unusual secrets and cannot replace a security review.
- `contracts/openapi.yaml` and `contracts/examples.json`: exact SHA-256 matches against `contracts/SHA256SUMS` and the sibling specification files, not a semantic contract test.
- `sources`: SHA-256 digests of selected implementation, build, test and contract files, including uncommitted edits.
  Build timestamps can expose obviously stale outputs but cannot prove provenance or detect every backdated change.
- `inventory`: NuGet lock entries per project and literal Gradle dependency coordinates with their scopes, including test dependencies.
  This **is not an SBOM** and does not resolve the Android dependency graph, identify every bundled component or assess vulnerabilities and licenses.
- `tests.unboundReports`: relative paths and digests for available Android unit-test and lint XML and server TRX files, not their contents or inferred outcomes.
  Missing reports and old results never count as passes.

## Runtime bill of materials

Run `python3 -I ops/sbom.py` after both packages are built and the Android dependency cache is populated.
This separate step reruns candidate inspection and asks the pinned Gradle wrapper for the resolved offline `debugRuntimeClasspath` graph.
It writes `artifacts/runtime.cdx.json` using CycloneDX 1.6 with SHA-256 for both packages and the ZIP's individual assemblies.
The graph excludes the platform, host-provided Jellyfin libraries, test dependencies and build tools.
Use the NuGet locks separately for the host compatibility review.
The local report is not signed, does not establish provenance and cannot clear the T26 license and security gate.

## Release remains blocked

Use `python3 -I ops/qualify.py --require-release` to explicitly exercise the closed gate.
This mode returns nonzero even when local evidence can be written.
There is no override to turn local inspection into release authorization.

Follow the [staging instructions](STAGING.md) and [delivery requirements](https://github.com/MarkMoody100/Moodyfin/blob/main/docs/05-delivery.md) separately.
Record each test subcase, revision, exact package digests, environment, expected and observed behavior and disposition privately.
Keep synthetic fixtures, installed-host, emulator and approved physical-device evidence separate.
T21 requires an approved backup, compatible restore drill and signed upgrade and rollback evidence.
T26 requires release signing and verification, a real SBOM, security and dependency checks, license notices and privacy review.
Do not deploy, publish or promote different bytes on the strength of this snapshot.
