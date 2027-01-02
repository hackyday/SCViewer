# SC Viewer v1.11.2

Player nativo su Fire TV (niente più lag, audio sempre presente e sincronizzato) e segnalazioni direttamente dall'app.

## Player Fire TV — nativo, sincronizzato, senza lag
- Su Fire TV / Android TV il player non usa più il WebView con due player separati: ora è **ExoPlayer nativo** con il video Movy 1080p e l'audio italiano di StreamingCommunity in **un unico clock**.
- Addio fuori sincrono: l'offset tra le due tracce (intro diverse) viene applicato tagliando l'inizio della traccia in anticipo, esattamente come nel player offline dei download.
- Quando l'offset non è ancora noto, la riproduzione parte subito con lo stream SC 720p (audio ITA già allineato) e in background viene misurato l'offset sui primi ~34 secondi: appena pronto si passa automaticamente a Movy 1080p mantenendo la posizione.
- Niente più audio muto o che sparisce: una sola traccia audio nel player, decodifica hardware del video.
- Restano tutti i controlli: D-pad con anello di fuoco, play/pausa, ±10s, scrub coi tasti media, skip intro, card prossimo episodio, lingua, muto, resume, segnalazione "audio fuori sincrono".
- Telefono e modalità Sito restano invariati.

## Segnalazioni — problema o idea direttamente dall'app
- Impostazioni SCtv (telefono): voce **"Segnala problema / Suggerisci funzione"** nella schermata "Altro e Impostazioni".
- Dialog Impostazioni nativo (TV/Fire TV e telefono): pulsante **"Segnala un problema o suggerisci una funzione"**.
- Dialog condiviso: scegli "Segnala un problema" o "Suggerisci una funzione", scrivi il testo e invia con conferma.
- La segnalazione arriva a PostHog come evento `feedback_report` con tipo (bug | feature), messaggio (max 4000 caratteri) e i campi automatici (device, versione app).
- Se la telemetria non è configurata nella build, il dialog lo dice e non invia nulla.

Installazione: scarica `app-release.apk` dalla release e installalo sopra la versione attuale (nessuna disinstallazione).
