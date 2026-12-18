# Moodyfin engineering support matrix

**Review date:** 2026-12-18 | **Specification:** 0.3.0 | **Wire contract:** 1.0

This is a local Android TV debug build and Jellyfin 12.4 engineering candidate, not a production release.
The [original specification](https://github.com/MarkMoody100/Moodyfin) covers the larger roadmap, not a list of verified features.
The accelerated waves below are implementation milestones, not renumberings of Deckard APP/INF or the MF-W work packages.
Do not treat a synthetic provider, an installed route or an unexecuted test procedure as evidence of a working external integration.

## What can be tried

| Wave | Implemented and exercised locally | Outstanding qualification or scope |
|---|---|---|
| 1. Foundation | In-process plugin, native Jellyfin fallback, authenticated Dashboard reorder, access revocation during save, replay and restart | Additional server ABI versions, mixed versions and physical devices |
| 2. Library | Remote navigation, paged movies/series, season and episode drill-down, favorites updates, Next Up entry, search, collection and playlist views | Large-library focus/scroll, complete collection/playlist and multi-version fixture coverage |
| 3. Presentation | Focus-driven hero, authenticated posters and backdrops, text fallback, scrollable details, community rating and certification labels, account first-row override | Physical readability, TalkBack and enlarged text, long-session memory, richer themes and additional home row types |
| 4. Playback | Direct play, resume and reporting, embedded text captions and audio selection, validated manual segment windows, explicit restart at 4 Mbps using progressive MKV | Real decoder, receiver and caption matrix, remux, adaptive quality, seekable transcodes, skip undo, external/bitmap subtitles, hardware acceleration and encoder cleanup |
| 5. Requests | Authenticated disabled endpoints plus synthetic proposal, season scope, confirmation, quota, replay, journal restart and uncertain-outcome reconciliation tests | Real Seerr mapping, protected transport, operator approval, acquisition/status UI, scoped approvals, import reconciliation and live write qualification |
| 6. Enrichment | Native favorites, collections, playlists, viewing progress, rating labels, grounded reasons, account and device preference revisions and precedence | Dedicated HSS, Reco+, SmartLists, Media Bar, CS Ratings, Enhanced, reporting, stats, SuggestArr and artwork provider qualification; no web injections |
| 7. Household and guide | Quick Connect and password flows, sign-out on background, reauthentication to switch accounts, scoped channel list, now/next, paged guide, synthetic M3U/XMLTV import, MPEG-TS tuning and close | No saved profile/PIN vault, physical tuner, real Tunarr, device reconnect or DVR qualification |
| 8. Discovery | Bounded local phrase interpretation, explicit filters, current-user ranking and repeated native visibility checks; synthetic ranker timeout/invalid-output tests | No deployed model, embeddings, semantic index, stored conversations, AI writes or active resource admission |
| 9. Qualification | Offline package inspection, digest checks, contract drift checks, test inventory, local CycloneDX runtime SBOM, synthetic upgrade-state recovery and loopback timing | Signed release SBOM and notices, vulnerability review, release signing, matched upgrade and rollback drills, load and soak testing, approved rollout |

## User journeys

- Open **Browse** to find movies, shows, collections, playlists and favorites.
  An eligible account also sees **Live TV** and can choose **Watch live** on a populated schedule.
  Tuning rechecks permission and the selected channel, accepts only bound H.264/AAC MPEG-TS sources and sends the close request to Jellyfin.
  The synthetic source tests verify protocol behavior, not playback on a physical TV or a real tuner.
- Use **Search** for literal title matches.
  Under **Discover**, the optional plugin adds suggestions, runtime filtering and **Find by description**.
  Try `unwatched movies under 2 hours`, `sci-fi films under 120 minutes` or `episodes after 2020`.
  Unrecognized phrases stay literal rather than silently dropping constraints.
- Open **Home settings** to set the account's first row or inherit the Dashboard order.
  Missing plugin capabilities leave native playback intact; an invalid session or denied item never grants fallback access.
- Direct playback is the default.
  The separate 4 Mbps choice starts at the beginning without seeking, and the app rebuilds its authenticated request rather than loading a credential-bearing URL from the server.
  Open player controls to cycle supported audio or text tracks and see valid segment actions.

## Evidence boundaries

The disposable host tests use synthetic media, disjoint accounts and a local administrator.
They test HTTP behavior separately from simulated Android UI, player and network tests.
A successful byte-range or Matroska response is not a measured first frame on a TV.
The candidate inspector records test report paths and hashes but does not execute those tests or attest their provenance.
The inspector's strict release mode must exit nonzero until T21, T26 and device qualification have independent evidence.

The [specification traceability index](https://github.com/MarkMoody100/Moodyfin/blob/main/verification/traceability.csv) is a requirements-to-procedure map, not a run log.
Keep detailed manifests, exact build hashes, hardware identities, raw logs and deployment data in private evidence only.
