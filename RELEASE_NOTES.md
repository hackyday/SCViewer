# SC Viewer v1.11.3

Sistemato il player nativo su Fire TV: parte subito, non si blocca più e il tasto OK non chiude il film.

## Player Fire TV — fix
- **Avvio immediato**: il film parte subito con lo stream StreamingCommunity (audio ITA già allineato); la ricerca di Movy 1080p e dell'offset avviene in background e poi passa alla sorgente migliore senza interrompere (prima si aspettavano 20-35 s).
- **Niente più schermata nera dopo il passaggio a Movy**: il passaggio mantiene lo stato play/pausa scelto dall'utente.
- **Titoli che non partivano** (varianti video "1080p larghe" tipo 2160×1080, che il decoder hardware dello stick rifiuta): ora sono escluse dalla scelta, il video parte.
- **Errore in riproduzione**: se la sorgente fusa Movy+SC non è decodificabile o la rete cade, si torna automaticamente allo stream SC alla stessa posizione; se non parte nemmeno, si usa il player classico.
- **Il tasto OK non chiude più il player**: dopo che i controlli spariscono e ricompaiono, il fuoco resta sul controllo giusto (prima finiva su "Back to Browse").
- Comandi premuti durante l'avvio non vengono più persi; la WebView non copre più il video; il player in background non salva più posizioni sbagliate.

## Segnalazioni — problema o idea direttamente dall'app
- Impostazioni SCtv (telefono): voce **"Segnala problema / Suggerisci funzione"** nella schermata "Altro e Impostazioni".
- Dialog Impostazioni nativo (TV/Fire TV e telefono): pulsante **"Segnala un problema o suggerisci una funzione"**.
- Dialog condiviso: scegli "Segnala un problema" o "Suggerisci una funzione", scrivi il testo e invia con conferma.
- La segnalazione arriva a PostHog come evento `feedback_report` con tipo (bug | feature), messaggio (max 4000 caratteri) e i campi automatici (device, versione app).

Installazione: scarica `app-release.apk` dalla release e installalo sopra la versione attuale (nessuna disinstallazione).
