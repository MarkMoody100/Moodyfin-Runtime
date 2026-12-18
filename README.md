# Moodyfin Runtime

A native Android TV client and optional in-process Jellyfin plugin.
This repository contains the implementation of the [Moodyfin specification](https://github.com/MarkMoody100/Moodyfin).
It is an engineering preview, not a production release.
The APK and ZIP keep development version numbers; identify an exact build by digest, not just by version.
The Android TV client talks directly to Jellyfin for sign-in, library visibility, streaming and progress.
The optional plugin provides authenticated row order, synchronized preferences and grounded library discovery.
Account and device preferences can override the administrator's default first row.
The [feature matrix](ops/waves.md) distinguishes the implemented subset from the roadmap.
No provider credentials, separate database or companion service are required for the core experience.

| Directory | Contents |
|---|---|
| [clients/tv](clients/tv) | Native Android TV client and simulated remote tests |
| [server](server/README.md) | In-process plugin, Dashboard settings, host adapter and tests |
| [contracts](contracts) | Versioned API snapshot and checksums |
| [ops](ops/qualification.md) | Disposable test server, device checks and candidate inspection |

## Build and verify

Run from this repository root on Linux with Docker, Python 3.10+, `zip`, `unzip` and `sha256sum`.
The [server instructions](server/README.md) cover isolated .NET SDK preparation and the [upstream notes](ops/upstream.md) record reuse decisions.
The TV build uses a pinned Android SDK container and checksum-verified Gradle distribution, with its cache outside the checkout.
Use only an authorized toolchain and configured trusted roots; never turn off TLS validation.

```sh
sha256sum -c contracts/SHA256SUMS
sh server/isolated-dotnet.sh restore tests/Moodyfin.Tests.csproj --locked-mode
sh server/isolated-dotnet.sh test tests/Moodyfin.Tests.csproj --no-restore -c Release
sh server/package.sh
python3 -I ops/stage.py
python3 -I clients/tv/tests/check_boundary.py -v
python3 -B -W error -m unittest discover -s ops -p 'test_*.py' -v
clients/tv/build-tv.sh testDebugUnitTest lintDebug assembleDebug
```

For a subsequent build with all dependencies cached, pass `--offline` before the Gradle tasks.
These builds use the included [API snapshot](contracts/openapi.yaml) and do not require another checkout.

### Cross-repository qualification

The implementation includes the v0.3.0 contract snapshot, which is newer than the original published specification at `6e0db02`.
For [candidate inspection and SBOM generation](ops/qualification.md), put a matching specification checkout at `../moodyfin` and install its verification dependencies in an isolated environment.
An older checkout will fail the digest check; do not replace the checksums to make it pass.

```sh
set -eu
snapshot="$PWD/contracts/SHA256SUMS"
(cd ../moodyfin && sha256sum -c "$snapshot" && python3 -B verification/test_spec.py -v)
python3 -I ops/qualify.py
python3 -I ops/sbom.py
```

Update the authoritative specification first, run its tests, then refresh both snapshot files and the reviewed checksums together.

`ops/stage.py` creates only temporary, loopback-published Jellyfin 12.4.0 instances with synthetic media and randomized account credentials.
It checks native authorization, byte-range delivery and a 95-second resume point before, during and after plugin installation.
It also tests a real settings upload interrupted by administrator demotion, foreign cursors, replay, stale writes and restart persistence.
The expanded fixture creates a two-episode series, checks Quick Connect and discovery isolation, and imports one M3U channel with two XMLTV programs.
See [staging instructions](ops/STAGING.md) for the engineering handoff and independent device checks.
A generated loopback source supplies MPEG-TS packets to the isolated tuner and the harness checks explicit close.
The recovery drill temporarily replaces the disposable plugin settings with a future schema, confirms native playback and restores the stopped-state backup.
Loopback timings are for this small fixture only, not production performance estimates.
Use `--native-only` to isolate native server issues from plugin behavior.
The fixture is not an HTTPS endpoint for the TV app and does not simulate a physical decoder.

## Shield qualification

Use an explicitly approved test device, an already authorized platform-tools connection, and a separately trusted HTTPS staging server with two disjoint viewer libraries.
Do not embed a server address, credentials, serial or signing material in the source tree.

1. Obtain the trusted APK digest for this exact build from the build operator, not from an untrusted download.
2. Set `SERIAL` to the authorized device and `TRUSTED_SHA256` to that digest locally.
3. Run the check-only command first:

```sh
python3 -I ops/shield.py --serial "$SERIAL" --sha256 "$TRUSTED_SHA256"
```

4. Only after explicit approval for that device, add `--install --launch` to install the verified debug bytes and start the TV application.
   Never remove an existing installation automatically to resolve a signer conflict.
5. Record the tested APK and plugin digests, device and OS, network class, media profile, first-frame time, resume position and exit cleanup privately.
   Use pass, fail, blocked or not run for each subcase.

| Test | Pass condition |
|---|---|
| Remote-only login | Enter an HTTPS address with its subpath, username and password using a remote; TLS failure must not become a cleartext retry. |
| Home | Reorder rows in Dashboard, refresh, then test with the plugin absent; the same authorized native library remains usable. |
| Direct playback | Open a nonfirst movie, play, seek, pause and resume using both the Play key and on-screen controls; verify Jellyfin progress and no abandoned session. |
| Return | Back dismisses controls before exiting; Stop returns to the originating card or nearest remaining item. |
| Revocation | Remove playback permission or item visibility during pause; the next Play must not resume buffered content. |
| Privacy | Background the app, return and sign in as a restricted user; no previous titles, audio or focus may reappear. |
| Recovery | Lose the network during playback, cancel a retry, reconnect and verify no abandoned playback restarts. |

## Candidate and limits

- Plugin: `server/artifacts/Moodyfin_0.1.0.0.zip`, targeting the tested Jellyfin 12.4.0 ABI, not a signed public repository release.
- APK: `clients/tv/build/outputs/apk/debug/MoodyfinTV-debug.apk`, debug signer, `org.moodyfin.tv.debug`, API 26 minimum, 35 target.
- Password or Quick Connect sign-in, memory-only session and sign-out on backgrounding.
  Use Sign out and authenticate as another Jellyfin account to switch identities.
- Browse movies, series, seasons, episodes, collections, playlists and favorites; use native search, Next Up, or the permission-gated guide.
  Open a channel's populated program guide and select **Watch live** for qualified Jellyfin H.264/AAC MPEG-TS sources.
  The player checks current permission, opens only a matching source via Jellyfin and explicitly closes it on exit.
  This path is non-seekable; the fixture is synthetic, not a real household tuner.
- Home shows authenticated posters and a focus-driven backdrop.
  Account Home order and the optional discovery lists require the matching plugin.
  Try **Discover > Find by description** with `unwatched movies under 2 hours` or `episodes after 2020`.
  This is a bounded local grammar over authorized items, not a language model.
- Default direct playback supports H.264 8-bit SDR up to 1080p and 20 Mbps, AAC mono or stereo, MP4 or MKV, subject to decoder support.
  The details screen offers a separate [4 Mbps progressive restart](clients/tv/negotiation.md) without seeking.
  Direct playback includes available audio and embedded text tracks and manual skip for validated Jellyfin segments.
- No physical TV qualification, release signing, adaptive quality switching, remux, live requests, external provider or AI certification is implied by these checks.

Before real deployment, establish a compatible backup and approved idle window, verify the ZIP and application identity, and rehearse the [staging recovery steps](ops/STAGING.md#disposable-test-server).
No host mutation, production signing or release publication is part of the local test workflow.
