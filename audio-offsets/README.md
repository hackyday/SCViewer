# SCViewer audio-offset catalogue

`offsets.json` is downloaded by SCViewer when the app starts and refreshed
with the same 30-minute WorkManager cadence used for the StreamingCommunity
domain list. The last valid copy is cached on the device when GitHub is offline.

## Key format

The key must match the app's TMDB key exactly:

- Movie: `TMDB_ID:movie`
- TV episode: `TMDB_ID:sSEASONeEPISODE` (for example `1399:s1e2`)

## Entry format

```json
{
  "schema_version": 1,
  "updated_at": "2027-01-01T00:00:00Z",
  "entries": {
    "550:movie": {
      "offset_sec": 2.36,
      "score": 0.91,
      "updated_at": "2027-01-01T00:00:00Z"
    },
    "1399:s1e2": {
      "offset_sec": -1.14,
      "score": 0.84,
      "updated_at": "2027-01-01T00:00:00Z"
    }
  }
}
```

`offset_sec` is the value added to `video.currentTime` to seek the Italian
StreamingCommunity audio. Positive values select a later timestamp in the
Italian audio; negative values select an earlier timestamp. `score` is the
normalized correlation score from 0 to 1. The app accepts entries only when
the offset is finite, within ±15 seconds, and the score is at least 0.55.
A plain numeric entry is also accepted as a manually verified value (score 1).

The published catalogue takes priority over offsets learned on an individual
device. During playback SCViewer still runs the audio matcher, even when a
catalogue value exists, and reports the offset actually active in the player.
If no trusted offset exists, the Movy track's own muxed audio stays audible
until a correlation succeeds; the app never starts the Italian track at a
guessed zero offset.

## Adding an offset

Only add values confirmed by a good correlation or manual A/V verification.
The player's three-dot menu sends `audio_out_of_sync_report` to the configured
PostHog EU project, including title/TMDB IDs, season/episode, sync key,
`offset_used_sec`, and `offset_source`. Review those reports before publishing
an updated entry here. Do not copy raw user identifiers into this catalogue.
