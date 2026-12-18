# Moodyfin server plugin

This local staging build targets **Jellyfin 12.4.0** only (`net10.0`, ABI `12.4.0.0`).
The plugin GUID is `5a56e5a2-1262-4007-95c7-2ca9cb95c097` and the assembly version is `0.1.0.0`.
It adds Home rows and an embedded Dashboard form inside Jellyfin, not a listener, media proxy, replacement sign-in flow or web bundle patch.

## Build and test

Use the official Linux x64 .NET SDK **10.0.405**, POSIX `sh`, `zip`, `unzip` and `sha256sum`.
The first restore requires the public NuGet feed and approval to obtain and build the referenced dependencies.
No local Jellyfin install is needed for the tests.
The test project references the plugin and builds all three assemblies.

From `server/`, the isolated build expects `../../.tools/server/dotnet/dotnet` and keeps temporary files and package caches under `../../.tools/server/`.
To prepare that SDK on Linux x64, verify the [official release metadata](https://dotnetcli.blob.core.windows.net/dotnet/release-metadata/10.0/releases.json) and use separate new directories for the archive and its contents.
Skip this step if the pinned SDK is already present.

```sh
set -eu
tools=../../.tools/server
mkdir -p "$tools"
mkdir "$tools/sdk-download" "$tools/dotnet"
archive="$tools/sdk-download/sdk.tar.gz"
curl -fsSL https://builds.dotnet.microsoft.com/dotnet/Sdk/10.0.405/dotnet-sdk-10.0.405-linux-x64.tar.gz -o "$archive"
printf '%s  %s\n' 04194d97c08e371b9a91fa0617ad23dc6b228d3f7c776201c01af1433d569f95f3f30c88c6617c3bbc70f54eb8b4c4333a8b02bdb3ec80fb684dce54e2a37da5 "$archive" | sha512sum -c -
tar -xzf "$archive" -C "$tools/dotnet" --no-same-owner
```

```sh
set -eu
sh isolated-dotnet.sh restore tests/Moodyfin.Tests.csproj --locked-mode
sh isolated-dotnet.sh test tests/Moodyfin.Tests.csproj --no-restore -c Release
sh package.sh
(cd artifacts && sha256sum -c Moodyfin_0.1.0.0.zip.sha256 && unzip -l Moodyfin_0.1.0.0.zip)
```

With an existing clean SDK environment, substitute `dotnet` for `sh isolated-dotnet.sh` from this directory.
`global.json` pins the SDK and the NuGet lock files cover the dependency graph.
The initial restore generated the lock files without `--locked-mode`.
The HTTP tests use ASP.NET Core TestHost with a synthetic authenticated principal and a scoped library fixture, not a real Jellyfin instance.
The discovery tests also exercise the plugin metadata that Jellyfin reads immediately on construction.
Use the [separate staging harness](../ops/stage.py) for actual host integration.

`build.yaml` describes the local package and `package.sh` writes `artifacts/Moodyfin_0.1.0.0.zip` and its `.sha256` sidecar.
The archive contains only `Moodyfin.Plugin.dll`, `Moodyfin.Application.dll` and `Moodyfin.JellyfinCompat.dll` at the root.
The host supplies its own dependencies.
The ZIP is a staging artifact, not a signed or published release.

### Verification, 2026-12-18

The expanded Release build passed **143/143 tests** using SDK 10.0.405 and runtime 10.0.16.
The request workflow uses synthetic providers in tests only.
The production registration has no external provider, credentials or write capability.
Two HTTP regressions verify that administrator demotion prevents both new writes and replay of an earlier successful PATCH.
The disposable Jellyfin 12.4.0 staging run also passed with administrator access revoked during an in-flight PATCH.
The ZIP's SHA-256 sidecar and the [local candidate manifest](../ops/qualification.md) identify the actual tested package, not the shared development version.
A disposable Jellyfin 12.4.0 instance reported the rebuilt plugin active and exercised scoped rows, viewer denial, foreign cursor rejection, replay, stale writes and order persistence after restart.
Native resume worked before installation, while installed and after removal.
Jellyfin Web on the isolated host listed the page; the browser test selected Latest Movies, saved, reloaded and verified the preview and disabled save button.
Retry and stale-state handling were exercised separately with synthetic requests.

## Supported requests

All paths are relative to the configured Jellyfin base URL, including any proxy prefix.
Use a Jellyfin user session, not a service API key.
The host authenticates the session before the controller resolves its current Jellyfin user.
No request parameter selects the user.
Host middleware can issue 401 or 403 before the plugin can supply its JSON error envelope.

| Route | Behavior |
| --- | --- |
| `GET /Moodyfin/v1/bootstrap` | Contract 1.0, server identity, policy fingerprint, current row descriptors and preferences. |
| `GET /Moodyfin/v1/rows/jellyfin.continue` | Resumable movies and episodes with position in milliseconds. |
| `GET /Moodyfin/v1/rows/jellyfin.latest` | Latest movies by creation date. |
| `GET /Moodyfin/v1/admin/settings` | Administrator-only settings with a strong quoted `ETag`. |
| `PATCH /Moodyfin/v1/admin/settings` | Administrator-only atomic reorder with `If-Match` and `Idempotency-Key`. |
| `GET` and `PATCH /Moodyfin/v1/preferences` | Current viewer's effective preferences, revision and allowed scopes. |
| `POST /Moodyfin/v1/discovery/query` | Authorized movie and episode discovery with deterministic ranking and optional filters. |
| `GET /Moodyfin/v1/requests`, `GET /Moodyfin/v1/requests/{id}`, `POST /Moodyfin/v1/actions` | Authentication enforced, then 503 `requests_disabled` without a qualified provider. |

### Preferences and discovery

Preferences are keyed by host-derived server and subject, with optional overrides keyed by the authenticated device claim.
Read a fresh quoted ETag before changing a user or device preference and pass a unique `Idempotency-Key` for each logical write.
For example, `{"scope":"user","values":{"homeFirst":"jellyfin.latest"}}` selects Latest Movies for this account.
Set `homeFirst` to `default` to inherit the parent scope.
`reduceMotion` is a boolean and a device can send null to remove its override.
All devices share the account revision; the file stores at most 64 device overrides and 128 replay receipts per account.
Back up the `Moodyfin.preferences` directory alongside `Moodyfin.json` while writes are quiesced.

Send `{"query":"unwatched movies under 2 hours","filters":{"limit":8}}` to discovery to query visible candidates.
Simple supported English phrases turn into constraints only if every word is recognized; otherwise the entire input is searched as a literal title.
The service examines up to 100 candidates, rechecks visibility after ranking, and returns at most 50.
An exact phrase such as `episodes after 2020` adds media type and date constraints and returns labels in `refinements`.
Literal searches are preserved if the whole phrase cannot be interpreted.
An injectable, time-bounded ranker can only return a permutation of authorized candidates; no model is enabled here.

### Request boundary

The local workflow tests exercise proposals, season scopes, confirmation, retries, restart reconciliation and damaged-state handling using synthetic identities and providers.
The Seerr history reader is not registered for live use.
No real submission transport is configured.
A real deployment needs identity and provider verification, a secure transport, durable storage qualification, a reviewed approval policy and operator consent.
Never use an administrator fallback for a failed mapping.

Rows use a bounded window of 200 native candidates, not an exhaustive catalog search.
Jellyfin applies library scope and parental controls; the adapter also checks visibility and playback access before projection.
Final ordering uses the row date and canonical ID, with no cached cards or per-user results.
`limit` defaults to 20 and accepts 1 through 100.
Use `nextCursor` as the next `cursor`; its absence marks the end of the window.
A signed cursor expires after five minutes or a change in policy, configuration or ordered candidate IDs (`409 cursor_expired`).
Malformed, modified, foreign-user, foreign-row or pre-restart cursors return `400 invalid_cursor` because signing material is process-local.
Restart from page one in either case.
Jellyfin still determines whether playback can start.

The Dashboard form uses Jellyfin's configuration page lifecycle and authenticated API client.
To reorder manually, GET the current settings, then PATCH with `Content-Type: application/json`, the quoted `ETag` as `If-Match` and a fresh `Idempotency-Key` for that change.
A complete example body is:

```json
{"values":{"rowOrder":["jellyfin.latest","jellyfin.continue"]}}
```

Both row IDs must appear once and no other properties are accepted.
Use the same key, precondition and payload after an uncertain result.
Authorization runs at admission and again after body parsing, inside the serialized settings change.
If the current host account is missing, disabled, different or no longer an administrator, the plugin returns 403 before reading a receipt or changing settings.
A conflicting reuse returns 409 and stale writes with fresh keys return 412.
The last 256 successful requests are replayable across restarts, scoped to administrator and server.

## Design and persistence

```text
Jellyfin authentication + MVC
  -> Moodyfin.Plugin (registration, Dashboard, HTTP and settings file)
       -> Moodyfin.Application (home queries, contracts and cursors)
       -> Moodyfin.JellyfinCompat (Jellyfin v12 projection) -> Application ports
```

The application has no Jellyfin or MVC dependency.
`IViewerLibrary` isolates the version-specific projection and `IHomeSettings` owns row order and concurrency.
### Decision: independent host plugin (accepted for staging)

**Context:** Native user visibility, two rows and transactional configuration do not require Moonbase's web injection or provider stack.
**Decision:** Use the [official template conventions](https://github.com/jellyfin/jellyfin-plugin-template) with a non-generic `BasePlugin`, one embedded page and a single writer for settings.
The constructor initializes assembly metadata explicitly because Jellyfin reads the version before any settings calls.
**Alternatives:** A fork adds unrelated behavior, while `BasePlugin<T>` introduces a second XML configuration surface alongside the atomic JSON state.
**Consequences:** No changes to Jellyfin Web or other plugins are needed, but each supported host ABI needs its own compatibility check.
Host signatures were checked against [the packaged 12.4.0 revision](https://github.com/jellyfin/jellyfin/tree/83d0d0e7f76e23e2e085c8ff67d28b772d35967d).

Design judgment for this slice, from 1 (poor fit) to 5 (good fit):

| Option | Extend 30% | Maintain 25% | Test 20% | Performance 15% | Simplicity 10% | Weighted |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Independent plugin, one settings store | 4 | 5 | 5 | 4 | 5 | 4.55 |
| Generic plugin plus separate JSON store | 4 | 3 | 4 | 4 | 3 | 3.65 |
| Fork with extra providers and injection | 5 | 2 | 2 | 3 | 1 | 2.95 |

### Storage

The schema-1 `Moodyfin.json` lives under Jellyfin's `IApplicationPaths.PluginConfigurationsPath` and is created on the first successful change.
Back it up with the rest of the host configuration.
A single in-process writer flushes a same-directory temporary file and atomically replaces the target before changing memory.
Use one Jellyfin process per configuration directory on storage supporting atomic rename.
Unknown schemas and malformed state fail closed rather than being overwritten.
There is no cross-process coordination, hot reload of external edits, background job, analytics provider or manual database update.
