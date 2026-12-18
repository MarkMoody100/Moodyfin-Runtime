# Moodyfin engineering candidate | isolated staging only

This is a debug Android TV app and an unsigned Jellyfin 12.4.0 plugin package, not a production update.
Development builds can share the same version, so use the exact package digests in `SHA256SUMS`.
Check the bundle digest against a trusted independent handoff before extraction.
After extraction run `sha256sum -c SHA256SUMS` in the bundle directory.
The local runtime SBOM describes the Android debug dependency graph and packaged DLLs; it does not cover host libraries, build tools or license clearance.

## Disposable test server

1. Use an isolated Jellyfin 12.4.0 test instance with synthetic media and separate test accounts.
   Set up a trusted HTTPS base URL for the TV and confirm ordinary Jellyfin playback first.
2. Stop only the test instance after confirming it is idle and snapshotting its configuration privately.
   Extract `Moodyfin_0.1.0.0.zip` into a new `Moodyfin_0.1.0.0` directory inside that instance's plugin directory.
   Do not mix assemblies from different builds or overwrite a live plugin directory.
3. Start the test instance and confirm Moodyfin is active and its Dashboard configuration page opens for an administrator.
   Change the first row, save and refresh the client.
   Verify that a normal viewer cannot change global settings and that account preferences stay isolated.
4. To remove the plugin, stop the disposable instance and move only that versioned plugin directory outside its plugin directory.
   Restart and confirm native playback and resume still work.
   Restore the matching stopped-state backup if testing an incompatible configuration.

## Authorized Android TV test device

- Use the Android TV debug APK only on a test device you control.
  This is not an application store release.
  The application ID is `org.moodyfin.tv.debug`; do not uninstall other clients to resolve a signature conflict.
- If using the source checkout, follow its `README.md` for the check-only `ops/shield.py` command before any separately approved install.
  The bundle itself never launches an installer.
- Enter a trusted HTTPS address including any required server prefix.
  Use password sign-in or Quick Connect, then test Browse, Search, Next Up, Discover and favorites.
  Test with and without the plugin, while switching accounts and after revoking access during a pause.
- Use an H.264 SDR/AAC test movie for direct playback.
  Confirm seek, captions where supported, stop, focus restoration and resume on another client.
  Test the separate 4 Mbps restart without seeking and, where authorized, a compatible H.264/AAC MPEG-TS test channel.
  Verify the session and any associated stream or encoder stop on the server.
- The supplied app clears its session on backgrounding.
  It does not provide a saved family PIN vault.
  Never paste real passwords, codes, media identifiers or raw logs into a public report.

## Limitations

Seerr production writes are disabled.
The discovery service interprets supported phrases locally; no AI model, embedding index or cloud service is activated.
Hardware playback, physical remote accessibility, real provider contracts, signed upgrades, release rollback, vulnerability and license reviews and load qualification remain open.
See the [support matrix](waves.md) for the milestone boundaries.
