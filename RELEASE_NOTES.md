# SC Viewer v1.11.0

Cast e download funzionanti di nuovo, sincronizzazione a prova di lag, e popup "cosa c'è di nuovo" a ogni aggiornamento.

## Cast Chromecast — di nuovo funzionante
- Il Chromecast ora scarica lo stream **attraverso il telefono**: niente più blocchi DNS (es. blocco AGCOM sul router), niente cookie mancanti, niente problemi CORS col receiver di default. Se prima il cast restava in "caricamento" o finiva in errore silenzioso, questa è la causa risolta.
- Errori di connessione al receiver ora **visibili con un messaggio** (prima erano solo nei log).
- Il receiver custom, se usi l'App ID, non resta più bloccato su "Attendo dati dal telefono": retry automatici e payload inviato proattivamente.
- Doppio tocco su ±10s non annulla più il primo salto (la posizione del receiver è presa dal suo stato reale).
- Fix loop infinito di retry quando il load falliva sul receiver.

## Download offline — di nuovo funzionanti
- Token scaduto: la cache non resta più appiccicata a un master morto — viene **ri-risolta automaticamente** e il download riparte (anche da background, senza riaprire la pagina).
- Un segmento che dà errore (403/429/timeout) non abortisce più tutto il download: **retry automatico con backoff** e cambio edge (anche per 403/429).
- Se il percorso qualità superiore (Movy) fallisce a metà, si ripiega **automaticamente** sullo stream standard invece di fallire.
- Su Android 13+ ora arriva la **notifica di progresso** (prima il permesso non veniva chiesto e le notifiche erano invisibili).
- Bottone download "muto" dopo pulizia dei file: risolto, si può riscaricare.
- Lo stato di avanzamento non si perde più tra memoria e disco.

## Player — mai più desincronizzato (anche con il dispositivo in lag)
- "Riprendi da X" non ti **riporta più indietro** a metà film se hai già cercato tu una posizione: ogni seek manuale cancella il resume pendente (vale anche per lo scrub e per il passaggio all'episodio successivo).
- Telecomando sotto lag: pause/play non si annullano più a vicenda, i comandi non scadono dopo 1,5s (ora 3s), l'icona play/pausa non diverge più dal video, e i click del cursore non vengono più sparati due volte.
- I report di posizione arrivano con il loro orario: quelli "vecchi" (generati prima di un seek) vengono scartati — il progresso salvato non torna più indietro.
- Audio Movy: correzioni di drift più robuste quando il dispositivo rallenta.

## Novità
- **Popup "cosa c'è di nuovo"**: alla prima apertura di ogni nuova versione compare la descrizione della release (questo testo). Una sola volta per versione.
- Compatibilità firmatura: release firmate con lo stesso keystore → gli update continuano a installarsi sopra le vecchie versioni.

Installazione: scarica `app-release.apk` dalla release e installalo sopra la versione attuale (nessuna disinstallazione).
