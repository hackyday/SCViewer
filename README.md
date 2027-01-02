# SC Viewer (SCtv) — StreamingCommunity su Android, telefono e Fire TV

App Android nativa (Kotlin) per **StreamingCommunity** con due interfacce:

- **SCtv** — interfaccia nativa (WebView con asset locali + bridge JS): home,
  ricerca, categorie, dettagli, episodi, "Continua a guardare", preferiti,
  cronologia, profili, download offline e cast Chromecast.
- **Sito** — il sito classico in WebView con cursore virtuale/D-pad, per chi
  preferisce la UI originale.

Il player, i download e il cast usano lo stream **1080p/4K di Movy** con
l'**audio italiano di StreamingCommunity**, allineati sull'intro.

---

## Caratteristiche

### Player
- **Video 1080p/4K + audio ITA** — il video viene preso dalla variante
  migliore di Movy (fMP4) e l'audio italiano dalla traccia SC; il video Movy
  viene silenziato e l'audio ITA riprodotto in un secondo elemento `<audio>`
  (fMP4 + traccia audio alternata non è gestito da hls.js).
- **Allineamento sull'intro** — le due copie hanno intro di durata diversa:
  l'inviluppo RMS dei primi secondi viene confrontato in cross-correlazione
  (Web Audio) per ricavare l'offset, applicato e salvato per titolo/episodio.
  L'audio ITA è attivo da subito (offset 0 finché la misura non è pronta).
- **Catalogo offset condiviso** — `audio-offsets/offsets.json`, scaricato da
  GitHub all'avvio e aggiornato ogni 30 minuti; gli offset locali misurati sul
  device restano come fallback.
- **Skip intro / skip finale**, **prossimo episodio**, cambio lingua audio,
  sottotitoli (dove disponibili), velocità di riproduzione, resume.
- **Embed vixcloud via OkHttp** — il documento del player viene scaricato
  senza header `Sec-Fetch-*` (il server risponde 403 alle navigazioni
  top-level) e servito al WebView; la `masterPlaylist` è letta dall'HTML.
- **Failover edge** — i segmenti `*.vix-content.net` che rispondono 5xx/404
  vengono ritentati su edge alternativi (es. audio Iron Man su `sc-u4-01`).

### Download offline
- Scarica **video Movy (1080p/4K) + audio ITA SC** con lo stesso
  allineamento dell'intro (`AudioSyncMatcher`: MediaExtractor + MediaCodec),
  salva `sync.json` e riproduce i due flussi con Media3 (`MergingMediaSource`
  + `ClippingMediaSource`) perfettamente sincronizzati.
- Se l'offset non è verificabile il download ripiega sullo stream SC 720p.
- Coda persistente, progresso in notifica (foreground service), resume dei
  segmenti, annulla/elimina, riproduzione offline con gli stessi controlli
  del player.

### Cast Chromecast
- **Proxy HTTP locale sul telefono** (`CastMediaProxy`): il receiver non usa
  il DoH del telefono e alcuni edge rifiutano header/cookie; il proxy serve
  master, varianti, audio, chiavi e segmenti con DoH, cookie, Referer/Origin,
  CORS e failover edge. Se il proxy non è disponibile si usa l'URL diretto.
- Receiver di default o custom (App ID opzionale nelle Impostazioni),
  telecomando (`RemoteActivity`), notifica di riproduzione, cast fake per
  debug (solo build debug).

### Rete e sicurezza
- **LocalDohProxy** — DNS-over-HTTPS (`dns.google`, fallback Cloudflare) per
  tutti i client OkHttp + proxy locale per i WebView (bypass del blocco DNS
  del provider senza toccare le impostazioni del telefono).
- **Ad block** a livello di rete + anti-popunder/redirect.
- **UA alternativo** (Chrome Android) per aggirare blocchi Cloudflare.
- **Dominio catalogo** sincronizzato da GitHub con fallback locale e
  inserimento manuale dalle Impostazioni.

### Impostazioni
- Video 1080p/4K (Movy) + audio italiano: **attivo/disattivo**.
- Qualità massima streaming: Auto (1080p) / 720p / 480p.
- Lingua audio del player (IT/EN dove disponibile).
- Navigazione D-pad o puntatore (modalità sito), velocità cursore.
- Dominio catalogo, UA alternativo, Cast App ID.

### Aggiornamenti
- Controllo release GitHub ogni 12 ore; chip "Aggiornamento disponibile" con
  download e installer di sistema; verifica firma/package dell'APK scaricato.
- Popup "novità" alla prima apertura di una nuova versione.

---

## Requisiti build
- Java 21 (toolchain Gradle)
- Android SDK platform 34, build-tools 34
- Gradle wrapper 8.7, AGP 8.5.2, Kotlin 1.9.24

`local.properties` nella root:
```properties
sdk.dir=/percorso/android-sdk
# opzionale: telemetria PostHog
POSTHOG_API_KEY=phc_...
```

## Build
```bash
# debug
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk

# release (firmata con il debug keystore, stessa firma degli update)
./gradlew assembleRelease
# APK: app/build/outputs/apk/release/app-release.apk
```

> Per gli aggiornamenti l'APK deve avere **stessa firma e stesso package**
> (`com.scviewer.fire`) della build installata. Se si usa un keystore
> esplicito, passarlo via `-PscKeystore=/percorso/debug.keystore`.

## Struttura del progetto
```
app/src/main/java/com/scviewer/fire/
├── App.kt, LauncherRouterActivity.kt, SctvActivity.kt, MainActivity.kt
├── PlayerActivity.kt                # player direct-embed (WebView + bridge JS)
├── cast/                            # CastContext, proxy, StreamResolver
├── data/                            # catalogo, dominio, preferiti, progressi, settings
├── download/                        # coda, downloader HLS, AudioSyncMatcher
├── network/                         # HlsRewriter, MovyResolver, CastMediaProxy,
│                                    # LocalDohProxy, VixEdgeFallback, SyncOffsetStore,
│                                    # AudioOffsetCatalog, CastAudioFmp4, CastVideoTsRemux
├── player/                          # OfflinePlayerActivity (Media3)
├── ui/                              # SettingsDialog, OverlayDialog, cursore
├── web/                             # JsInterface, WebViewClient/ChromeClient
└── work/                            # aggiornamenti, dominio, telemetria
app/src/main/assets/
├── sctv/                            # UI nativa (mobile.html, index.html, css)
├── player_bridge.js                 # bridge player JW ↔ nativo + sync audio ITA
├── hls.min.js                       # hls.js locale per la traccia audio
├── receiver/                        # custom Cast receiver
└── adblock_hosts.txt, domains.json
audio-offsets/offsets.json           # catalogo offset verificati (condiviso)
tests/                               # devtools_eval.py, frame_probe.py
tools/                               # script e patch
```

## Come funziona il flusso di riproduzione
1. `SctvActivity` / `PlayerActivity` risolvono l'embed: `/it/iframe/<id>` →
   `src` vixcloud → documento embed scaricato via OkHttp.
2. Dalla `masterPlaylist` (server-rendered nell'embed) si ottiene la master
   SC. `HlsRewriter` la riscrive: variante Movy migliore ≤ 1080p + URL audio
   ITA SC.
3. `player_bridge.js` riproduce il video Movy (muto) e l'audio SC in un
   secondo `<audio>` con hls.js, sincronizzandoli con l'offset intro.
4. L'offset viene misurato via Web Audio (cross-correlazione RMS) e salvato
   in `SyncOffsetStore` (catalogo/remoto + locale).

## Release
- Branch principale: `main` (unico branch attivo).
- Tag release `vX.Y.Z` con asset `app-release.apk`:
  ```bash
  gh release create vX.Y.Z app/build/outputs/apk/release/app-release.apk \
    --target main --title "SC Viewer vX.Y.Z" --notes-file RELEASE_NOTES.md
  ```
- L'app legge `/releases/latest` e propone solo versioni più nuove.

## Telemetria
Opzionale (PostHog EU): eventi anonimi di avvio/riproduzione e segnalazioni
"audio fuori sincrono" dal menu del player. La chiave è in `local.properties`
(`POSTHOG_API_KEY`, non committata) — se assente la telemetria è no-op.

## Licenza e disclaimer
Progetto personale a scopo dimostrativo. Il contenuto riprodotto appartiene
ai rispettivi titolari; l'app non ospita né distribuisce media.
