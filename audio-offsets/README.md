# SCViewer audio-offset catalogue

SCViewer downloads `offsets.json` on app startup and refreshes it with the same 30-minute WorkManager cadence used for the StreamingCommunity domain list. The last valid copy is cached on the device when GitHub is offline.

## Key format

- Movie: `TMDB_ID:movie`
- TV episode: `TMDB_ID:sSEASONeEPISODE` (example: `1399:s1e2`)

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
    }
  }
}
```

`offset_sec` is added to `video.currentTime` to seek the Italian StreamingCommunity audio. Positive values select a later timestamp in the Italian audio; negative values select an earlier timestamp. The app accepts offsets within ±15 seconds and scores of at least 0.55. A plain numeric entry is accepted as a manually verified value (score 1).

The published catalogue takes priority over offsets learned on an individual device. SCViewer still runs the matcher during playback, even when a catalogue value exists, and reports the offset active in the player.

Use the player's three-dot menu to send `audio_out_of_sync_report` to the configured PostHog EU project. The event contains title/TMDB IDs, season/episode, sync key, `offset_used_sec`, and `offset_source`. Review reports before publishing an updated entry. No raw user identifier is placed in this file.
