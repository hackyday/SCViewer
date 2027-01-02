# SCViewer playback fixes

This source snapshot contains the following targeted fixes:

- Cast HLS loads now advertise the standard `application/x-mpegURL` content type used by Cast receivers.
- Download jobs persist and reuse the original watch/embed Referer instead of reconstructing it from the HLS CDN URL. Existing download records remain compatible because the new field has a default value.
- Movy video + StreamingCommunity Italian audio is only selected when a verified per-title/episode sync offset already exists. If an offset cannot be measured during an offline download, the downloader falls back to the single-source StreamingCommunity stream rather than publishing an unverified zero-offset merge. Correlation must score at least 0.55 to be accepted.
- Offline playback refuses to merge dual-source playlists when the stored sync score is missing/too low; it uses the Movy playlist's muxed audio instead, avoiding an unverified audio/video offset.
- The direct-player audio bridge keeps the muxed video audio active until the Italian track is aligned, routes back to the muxed audio during HLS stalls, retries HLS loading more robustly, and restores the video audio if the separate audio element fails. AudioContext setup now reconnects media sources on partial setup failure so it cannot leave the video silent.
- A valid zero-second sync offset is now accepted by the JS bridge.

## Checks performed

- `node --check app/src/main/assets/player_bridge.js` passed.
- Kotlin source parsing was checked with the installed Kotlin compiler; a full Android build could not be run in this environment because the Android SDK path in `local.properties` is machine-specific and the Gradle wrapper distribution could not be downloaded (network unavailable).

## Important behavior change

For a title/episode without a verified sync offset, playback/download prioritizes synchronized audio over the higher-resolution Movy video. The app will use the normal StreamingCommunity stream until an offset has been successfully calculated and saved (for example, by a successful combined download).

## Shared audio-offset catalogue and player reports

- Added `audio-offsets/offsets.json`, a versioned TMDB-keyed catalogue for
  movie and TV-episode offsets. Entries are accepted only when finite, within
  ±15 seconds, and scored at least 0.55 (plain numeric entries are treated as
  manually verified).
- The catalogue is loaded from the app's local cache at startup, fetched from
  the SCViewer GitHub repository on startup, and refreshed by the existing
  30-minute domain refresh worker. A failed/invalid fetch never wipes the last
  valid cache.
- Catalogue offsets take priority over device-local learned offsets. The
  matcher still measures every Movy/SC session, including when a catalogue
  value was used, and the active player receives the exact current offset.
- Added the player overflow (⋮) action **Segnala audio fuori sincrono**.
  It sends a user-initiated `audio_out_of_sync_report` PostHog event containing
  title/TMDB IDs, movie/episode metadata, sync key, `offset_used_sec`, and
  `offset_source`. If no offset was known, the event records a null offset.
- On first playback without a known offset, the Italian track is played muted
  at the current video timestamp for analysis while Movy's muxed audio remains
  audible. The app switches to Italian only after a verified correlation and
  timeline alignment. If the external audio stalls or drifts during playback,
  it temporarily returns to the muxed audio.
- The JSON starts empty: no film offsets were fabricated. Add only offsets
  confirmed from good matcher scores or manual A/V verification. PostHog
  reports are telemetry; publishing reviewed values into the JSON is a
  repository-maintenance step (the app does not ship a GitHub write token).

Validation for this change: JavaScript syntax check (`node --check`) passed;
Android XML and JSON parse checks passed; Kotlin parser reported no syntax
errors. A full Android Gradle build and playback test on a real device remain
unverified in this environment.
