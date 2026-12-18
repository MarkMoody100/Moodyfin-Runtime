# Playback negotiation

`Playback.resolve(library, id, restart, decoder)` and the five-argument overload with bitrate `0` request direct play only.
To start from the beginning with a 4 Mbps ceiling, pass `true` and `ProgressiveNegotiation.BITRATE` as the restart and bitrate arguments.
This option requires a 1080p H.264/AAC decoder and does not resume, seek, skip segments, remux or use playlists.
There is no automatic change of method when a request fails.

The [Jellyfin 12.4 API](https://repo.jellyfin.org/files/openapi/jellyfin-openapi-stable.json) defines `PlaybackInfoDto`, `TranscodingProfile`, `GET /Videos/{itemId}/stream.{container}` and `POST /Sessions/Playing/Stopped`.
The progressive profile requests `http` delivery of Matroska with both video and audio re-encoded, not plaintext transport.
The client accepts a matching item, source, session, internal audio index and bounded video/audio rates, then constructs a new relative request under the configured HTTPS origin.
Never log, persist or fetch the returned URL: it may contain a credential.
Authentication travels only in the existing header; redirects remain disabled.

`Selection.transcoded()` selects non-seekable `Transcode` reporting and the same Media3 progressive player.
Release the player and send one stop for the session even on failure before readiness, without a fabricated position.
Container delivery alone does not establish device decoding, hardware acceleration or encoder teardown.
