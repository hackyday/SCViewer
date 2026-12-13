# SC Viewer — Fire TV / Android TV / phone client for StreamingCommunity

**Official website:** [https://sites.google.com/view/scviewer/](https://sites.google.com/view/scviewer/)

Native Android (Kotlin) app, **v1.9.0**. Two interfaces in one package:

| Mode | Default | What you see |
|------|---------|--------------|
| **SCtv** | Yes | Custom Netflix-style UI (local HTML/CSS/JS) fed by real catalogue data from the site. Native player with D-pad controls. |
| **Site** | Optional | Classic WebView of streamingcommunity with desktop Chrome UA, virtual mouse cursor, ad-block, and HLS quality forcing. |

Switch anytime in **Impostazioni → Modalità interfaccia**. The launcher (`LauncherRouterActivity`) opens the chosen mode with no flash.

The app does **not** host or re-encode video. Playback uses the site’s own vixcloud player (direct embed in SCtv, or the full watch page in Site mode). All catalogue data is scraped from the public Inertia SSR pages the site already serves to browsers.

---

## Highlights (v1.9.0)

### SCtv interface (default)
- Full-screen local UI (`assets/sctv/`) — home rails, Series / Movies / New, search, categories/genres, title detail with seasons & episodes.
- Data from `SctvRepository` + `SiteCatalog`: fetches the same HTML pages a desktop browser would, extracts the Inertia `data-page` JSON, no private API.
- **Profiles** — multiple watch profiles (My List + Continue Watching scoped per profile; legacy data lands in the default profile).
- **RAM tiering** — `low` / `mid` / `high` quality of UI effects and rail length based on device RAM (1 GB sticks stay lean).
- **Player V2 (direct embed)** — SCtv resolves the one-shot vixcloud embed URL (≈10 s token, `nogui=1`) via OkHttp and opens `PlayerActivity` with that URL as the main frame. No intermediate watch-page flash.
- Native player chrome: Back, title/episode, scrubber, ±10 s, play/pause, mute, audio language (IT/EN), Skip Intro, Next Episode card with countdown. Full D-pad focus ring; media keys (Play/Pause, Rewind, Fast-forward) for seek and **scrub mode** (hold REW/FFWD → preview target, OK confirms, BACK cancels).
- Auto next episode chain: end of episode → result back to SCtv → fresh embed resolve for the next one.

### Site mode (classic WebView)
- Desktop Chrome UA so the site serves the full catalogue and standard player.
- Virtual mouse cursor (D-pad), long-press OK → Favorites, Menu bar, Skip Intro / Skip finale, auto next episode chip.
- Touch menu on phones/tablets (☰): Cast, Home, Favorites, History, Resume, Settings.

### Shared infrastructure
- **Domain sync** (VibraVid-style): startup + every 30 min via WorkManager from `AstraeLabs/Domains` (`domains_s.json`); local cache + hardcoded fallback.
- **Saved links survive domain changes**: history, favorites and resume store path-only URLs (`SiteUrl`); rebuilt on the current domain.
- **Always ≤1080p** (`HlsRewriter`): master playlist re-fetched with `h=1`, rewritten to keep only the best variant ≤ configured cap (Auto 1080p / 720p / 480p).
- Network **ad-block** (hosts list + runtime learning + periodic GitHub sync).
- Anti-popunder / anti-redirect in Site mode.
- **Auto-update**: checks GitHub releases every 12 h, shows a chip, downloads and launches the system installer (proposal persisted so Cancel doesn’t hide it for 12 h).
- Posters in Favorites / History / Continue Watching (Coil + disk cache).
- Crash breadcrumb written to `filesDir/last_crash.txt` for phone-side diagnosis.

### Chromecast (phone mode only)
- Enabled only when the device has a touchscreen and **no** Leanback profile **and** Google Play services are present (`DeviceProfile` + `GoogleApiAvailability`). Fire TV / leanback boxes never instantiate cast code.
- Media route button in SCtv; optional custom receiver App ID in settings (empty = Google Default Media Receiver).
- `RemoteActivity` — portrait remote control while casting; session survives BACK.
- Debug-only “fake cast” for testing the remote without hardware.

---

## Architecture overview

```
LauncherRouterActivity          ← MAIN / LEANBACK_LAUNCHER (Theme.NoDisplay)
        │
        ├─ SettingsStore.isSctvMode() == true  →  SctvActivity
        │         │
        │         ├─ WebView loads file:///android_asset/sctv/index.html
        │         ├─ AndroidJs bridge (SctvBridge)  JS → native
        │         ├─ push via window.__sctvReceive(ev)  native → JS
        │         ├─ SctvRepository / SiteCatalog     catalogue, search, detail
        │         ├─ onPlay → resolve embed → PlayerActivity (direct)
        │         └─ (phone) SctvCastController + RemoteActivity
        │
        └─ SettingsStore UI_MODE_SITE           →  MainActivity
                  │
                  ├─ WebView of live domain (desktop UA)
                  ├─ CursorController, overlays, page_inject.js, video_agent.js
                  └─ can open PlayerActivity in legacy (watch-page) mode

PlayerActivity
  • DIRECT (embedUrl extra)  — Player V2, player_bridge.js at document start
  • LEGACY (url only)        — two-stage home→watch, JsInterface queue

Shared data layer
  DomainRepository · FavoritesStore · HistoryStore · ProgressStore
  SettingsStore · PosterCache · SiteUrl · AdBlocker · HlsRewriter
  DomainRefreshWorker · UpdateManager
```

### Project layout (current)

```
SCViewer/
├── README.md
├── TUTORIAL.md                 # Sideload with Downloader (code 5157886)
├── PROMPT_INSTALLAZIONE.md     # AI prompt for guided install on any TV
├── settings.gradle.kts
├── build.gradle.kts            # AGP 8.5.2, Kotlin 1.9.x
├── app/
│   ├── build.gradle.kts        # versionName 1.9.0, minSdk 24, targetSdk 34
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/
│       │   ├── domains.json            # Hardcoded fallback domain
│       │   ├── adblock_hosts.txt
│       │   ├── page_inject.js          # Site mode: cosmetic + anti-popunder
│       │   ├── video_agent.js          # Site mode: video events in every frame
│       │   ├── player_bridge.js        # Player V2: JW bridge (document-start)
│       │   ├── early_hide.js
│       │   ├── receiver/               # Custom Cast receiver assets
│       │   └── sctv/                   # SCtv UI (index.html, sctv.css, fonts)
│       ├── java/com/scviewer/fire/
│       │   ├── App.kt
│       │   ├── LauncherRouterActivity.kt
│       │   ├── MainActivity.kt         # Site mode
│       │   ├── SctvActivity.kt         # SCtv mode
│       │   ├── PlayerActivity.kt       # Native player chrome + embed
│       │   ├── bridge/
│       │   │   ├── SctvBridge.kt       # JS → native contract
│       │   │   └── SctvRepository.kt   # Catalogue payloads for SCtv
│       │   ├── cast/
│       │   │   ├── CastOptionsProvider.kt
│       │   │   ├── DeviceProfile.kt
│       │   │   ├── RemoteActivity.kt
│       │   │   ├── SctvCastController.kt
│       │   │   └── StreamResolver.kt
│       │   ├── data/
│       │   │   ├── DomainConfig.kt · DomainRepository.kt
│       │   │   ├── FavoritesStore.kt · HistoryStore.kt · ProgressStore.kt
│       │   │   ├── SettingsStore.kt · SiteUrl.kt · SiteCatalog.kt
│       │   │   ├── PosterCache.kt · WatchData.kt
│       │   ├── network/
│       │   │   ├── AdBlocker.kt · DomainFetcher.kt · HlsRewriter.kt
│       │   ├── ui/
│       │   │   ├── CursorController.kt · OverlayDialog.kt · SettingsDialog.kt
│       │   │   ├── SkipIntroController.kt · TvSidebarController.kt
│       │   ├── web/
│       │   │   ├── JsInterface.kt · PageInjector.kt
│       │   │   ├── SCWebViewClient.kt · SCWebChromeClient.kt
│       │   └── work/
│       │       ├── DomainRefreshScheduler.kt · DomainRefreshWorker.kt
│       │       └── UpdateManager.kt
│       └── res/
```

---

## How the pieces work

### Domain sync
1. Startup: load `domains.json` from internal storage, else bundled asset.
2. Launch + `onResume` refresh via OkHttp (main then master branch of AstraeLabs/Domains).
3. WorkManager every 30 minutes.
4. On failure: keep cache; toast “uso cache locale”. Failed domains are marked; SCtv can promote a working mirror.

### “Sempre ≤1080p” (HlsRewriter)
`WebViewClient.shouldInterceptRequest` catches master playlists (`/playlist/…`). Re-fetch with `h=1`, keep only the best variant ≤ the user cap (Settings → Qualità massima: Auto 1080p / 720p / 480p). Media playlists and segments pass through. On any error the interceptor returns `null` (original behaviour).

### Path-only saved links (SiteUrl)
History, favorites and resume store relative paths. `SiteUrl.resolve()` rebuilds on the **current** domain. Legacy absolute URLs are migrated on read. Dedup is by path, so a domain switch does not create duplicates.

### SCtv data path
- `SiteCatalog.fetchProps` / `fetchEnvelope` / `fetchSeasonPartial` — desktop UA, parse Inertia `data-page` (and partial season reloads with `X-Inertia-*` headers).
- `SctvRepository` builds boot / tab / detail / search / categories / genre / My List / Continue Watching JSON for the local UI.
- Profiles: `setActiveProfile` from JS scopes My List and progress; `p-default` maps to the legacy default bucket.

### Player V2 (direct)
1. JS calls `AndroidJs.play(titleId, season, episode)`.
2. SCtv resolves episode id from detail cache, GETs the watch/wrapper page, extracts `https://vixcloud…` embed, appends `nogui=1`.
3. `PlayerActivity` loads that embed as main frame with correct Referer; `player_bridge.js` (document-start) talks to JW Player.
4. Progress, skip intro, next-episode card, resume seek, history and progress stores are driven from bridge events. Next episode returns `RESULT_OK` so SCtv resolves a **fresh** embed.

### Cast (phone only)
`DeviceProfile.isPhone` + Play services. Cast framework + MediaRouter; optional custom receiver App ID. Session UI opens `RemoteActivity`. No cast code path on Fire TV.

### Auto-update
`UpdateManager`: persisted “available tag” shows the chip every launch until installed; network check gated to 12 h. Download to cache, ZIP magic check, system installer via FileProvider.

---

## Remote / input map

### SCtv + Player (Fire TV / leanback)
| Key | Action |
|-----|--------|
| D-pad | Move focus in SCtv UI / player chrome |
| OK | Activate focused control |
| BACK | SCtv: JS back stack or exit; Player: leave player |
| Play/Pause | Toggle playback (direct player) |
| Rewind / Fast-forward | Seek ±10 s; **hold** = scrub mode (preview, OK commit, BACK cancel) |
| Menu | Native settings / site switch where exposed by UI |

### Site mode
| Key | Action |
|-----|--------|
| D-pad | Move virtual cursor (speed 1–10 in Settings); edge = scroll |
| OK short | Click at cursor |
| OK long | Favorites overlay |
| Menu | Bottom bar: Home / Favorites / History / Resume / Reload / Back / Settings |
| Play/Pause | Pause/resume video (via video agent in player iframe) |
| BACK | WebView history or close overlay |

### Phone / tablet
Floating ☰ menu: Cast (if available), Home, Preferiti, Cronologia, Riprendi, Impostazioni. Touch navigation; Cast button in SCtv when GMS is present.

---

## Build

### Prerequisites
- **JDK 21** (toolchain pinned; Debian Trixie: `openjdk-21-jdk-headless`)
- Android SDK platform 34 + build-tools 34.0.0
- Optional: Android Studio Iguana+

### APK from CLI

```bash
cd SCViewer

# One-time if gradle-wrapper.jar is missing
./bootstrap-gradle.sh

./gradlew assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk

./gradlew assembleRelease
# → app/build/outputs/apk/release/app-release.apk
# (minified, resource-shrunk, signed with the debug keystore for easy sideload)
```

`versionCode` / `versionName` live in `app/build.gradle.kts` (currently **20 / 1.9.0**).

---

## Install

### Guided install (any TV)
Use the AI prompt in **[PROMPT_INSTALLAZIONE.md](PROMPT_INSTALLAZIONE.md)** — paste it into ChatGPT / Gemini / etc.; it asks for your TV model and produces a tailored guide (and suggests a Stick/dongle if the TV cannot run Android APKs).

### Fire TV Stick without a computer
See **[TUTORIAL.md](TUTORIAL.md)**. Short code in Downloader: **`5157886`** → latest `app-release.apk` from GitHub Releases.

### ADB

```bash
# Developer Options → ADB Debugging ON, Install unknown apps ON
adb connect <fire-tv-ip>:5555
adb install -r app/build/outputs/apk/release/app-release.apk
```

App appears on the home row as **SC Viewer** (Leanback launcher).

### Requirements
- Android 7.0+ (minSdk 24)
- Fire TV Stick (any generation), Chromecast with Google TV, Android TV / Google TV boxes and TVs, Android phones/tablets
- **Not** supported: Tizen, webOS, Roku, Vidaa (no Android APK)

On some TVs (especially older TCL / Android TV), update **Android System WebView** (and if needed WebView Dev / Chrome) from the Play Store to avoid Cloudflare / black-screen issues.

---

## Settings (Impostazioni)

- **Modalità interfaccia** — SCtv (default) or Sito
- **Velocità cursore** (1–10) — Site mode virtual mouse
- **Qualità massima video** — Auto (1080p) / 720p / 480p (HlsRewriter)
- **Navigazione sito** — pointer vs spatial D-pad (Site mode)
- **UA alternativo** — Android Chrome UA instead of desktop (anti-Cloudflare fingerprint)
- **Lingua audio SCtv** — `it` / `en` (vixcloud `lang` parameter)
- **Cast App ID** (phone) — custom receiver; empty = Default Media Receiver
- Debug-only: fake cast session

---

## Updating the ad-block list

Edit `app/src/main/assets/adblock_hosts.txt` (hosts syntax). On first launch it is copied to internal storage; runtime-learned hosts are appended and kept. The 30‑minute worker also merges an upstream list from the repo. Rebuild to ship a new default list.

---

## Links

- **Official website:** [https://sites.google.com/view/scviewer/](https://sites.google.com/view/scviewer/)
- **Releases:** https://github.com/hackyday/SCViewer/releases
- **In-app update:** chip “Aggiorna” when a newer tag is available; download + system installer
- Sideload over the previous install keeps favorites, history, progress and settings

---

## License & disclaimer

Personal-use client. The app does not host, transmit, or store audiovisual content; it loads the public StreamingCommunity website (or its public page data) as a desktop browser would. Playback uses the site’s own player inside the on-device WebView. The ad-block list is a curated subset of known ad networks. Nothing in this app circumvents paywalls, DRM, or other access controls.

The author has no affiliation with StreamingCommunity, AstraeLabs, or VibraVid.
