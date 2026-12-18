# W0 evidence: upstream 3.2.0 candidates

Review date: 2026-12-18.
Both downloaded archive commit headers matched their pins, and the extracted entries were checked against the archives.
Neither project is vendored here and no upstream branding, deployment credentials or release keys are used.
The historical MF-001 prototype was not in the public baseline; do not treat its reported 11/11 as a current result.

## Companion plugin

[Moonbase](https://github.com/Moonfin-Client/Plugin/tree/6d9a6c4e862717b3e841cd34733ad40fd1d3c65a) archive SHA-256: `a854281874825f9dc5cae190441373817c006a3ebd8ee49f8310b8167ce6c396`.
The untouched `Jellyfin/backend/Moonfin.Server.csproj` built in Debug with SDK 8.0.428 using an unprivileged disposable container, a read-only source mount and a temporary output directory.
The initial container failed before restore on the NuGet migrations mutex; using the SDK's built-in non-root account with writable temporary state resolved startup.
The successful build produced zero errors and two warnings in unmodified code: CS8602 in `shared/SmartSearch/SmartSearchEngine.cs:244` and CS1998 in `shared/LiveTv/IncompleteRecordingService.cs:1449`.
No upstream release script, package installation or compatibility test was run for Moonbase.
The project references Jellyfin 10.10.0 and bundles a web loader, games and other services not wanted in this first-watch path.
Decision: use a separate plugin targeting the staging host rather than distribute or activate those surfaces.

## Android TV

[Moonfin Core](https://github.com/Moonfin-Client/Moonfin-Core/tree/d0eb05edd1cef0602fbb4483dc924f878547f00c) archive SHA-256: `882ad91d3022b0f9b3d5541c72be12dc375b590f13187cdfbefb770758875cb6`.
The upstream build is **blocked before compilation**.
No prequalified Flutter toolchain was available, and acquiring or using the upstream CI version would require accepting [additional terms](https://github.com/flutter/flutter/blob/3.47.9/README.md#terms-of-service).
No terms were accepted on behalf of the operator.
The upstream Android project targets SDK 36, NDK 28.2.13676358 and CMake 3.22.1 and includes multiple backends, platforms and providers.
`lib/di/modules/playback_module.dart` selects a backend separately from Jellyfin session reporting, which is a useful architectural distinction even without source reuse.
Decision: qualify an independent TV-only client, not a rebranded multi-service fork.
Retest the upstream candidate with `flutter build apk --flavor mobile --debug` only in an authorized environment.

## Distribution boundary

Both upstream license files contain GPL v3 text.
Before distributing any derivative, review the precise file grants, corresponding source, notices and dependency compatibility separately.
Do not assume rights to logos, fonts, codecs or embedded game content; the client includes additional terms such as `assets/licenses/cores/snes9x.txt`.
No public release, live server compatibility, upstream side-by-side qualification or licensing clearance is implied by this study.
