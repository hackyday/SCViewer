#!/usr/bin/env bash
# scviewer-publish.sh — pubblicazione release v1.11.0 (da eseguire SUL TUO PC)
#
# Uso (dalla ROOT della tua copia del repo SCViewer):
#   bash scviewer-publish.sh [/percorso/app-release.apk]
#
# Cosa fa:
#   1. crea il branch release/1.11.0 dal branch corrente (se non esiste);
#   2. applica i commit dell'aggiornamento (patches.mbox — AM=git am);
#   3. pusha il branch su origin;
#   4. crea la release GitHub v1.11.0 (NON prerelease → /releases/latest la
#      propone a TV e telefono, così funziona anche il popup whats-new)
#      con asset app-release.apk e notes-file RELEASE_NOTES.md (il popup
#      changelog mostra ESATTAMENTE questo testo).
#
# Requisiti: git, gh (autenticato: gh auth status), repo origin hackyday/SCViewer.
set -euo pipefail

TAG="v1.11.0"
BRANCH="release/1.11.0"
APK="${1:-app/build/outputs/apk/release/app-release.apk}"
NOTES="${NOTES_FILE:-RELEASE_NOTES.md}"
MBOX="${MBOX_FILE:-patches.mbox}"

echo "==> 0. Controlli"
command -v gh >/dev/null || { echo "ERRORE: gh non installato (https://cli.github.com)"; exit 1; }
gh auth status >/dev/null 2>&1 || { echo "ERRORE: gh non autenticato — lancia 'gh auth login'"; exit 1; }
[ -f "$APK" ] || { echo "ERRORE: APK non trovato: $APK"; exit 1; }
[ -f "$MBOX" ] || { echo "ERRORE: mbox non trovato: $MBOX (mettilo accanto a questo script)"; exit 1; }
[ -f "$NOTES" ] || { echo "ERRORE: notes non trovato: $NOTES"; exit 1; }
git rev-parse --is-inside-work-tree >/dev/null 2>&1 || { echo "ERRORE: esegui dalla root del repo"; exit 1; }

echo "==> 1. Branch $BRANCH"
if git show-ref --verify --quiet "refs/heads/$BRANCH"; then
  git checkout "$BRANCH"
else
  git checkout -b "$BRANCH"
fi

echo "==> 2. Applico i commit (git am < $MBOX)"
# Idempotente: se sono già applicati (stesso changelog) git am fallisce ma è ok.
if git am --keep-cr "$MBOX" 2>/dev/null; then
  echo "    commit applicati."
else
  git am --abort 2>/dev/null || true
  if git log --oneline -1 | grep -q "release: v1.11.0"; then
    echo "    commit già presenti nel branch — proseguo."
  else
    echo "ERRORE: git am fallito (conflitti?). Vedi 'git am --show-current-patch'"; exit 1
  fi
fi

echo "==> 3. Push $BRANCH"
git push -u origin "$BRANCH"

echo "==> 4. Verifica firma APK (informativa)"
if command -v apksigner >/dev/null 2>&1; then
  apksigner verify --print-certs "$APK" | head -5 || true
else
  echo "    (apksigner non trovato — skip verifica firma)"
fi

echo "==> 5. Release GitHub $TAG (non-prerelease)"
if gh release view "$TAG" >/dev/null 2>&1; then
  echo "    release esistente: aggiorno asset e notes"
  gh release upload "$TAG" "$APK" --clobber
  gh release edit "$TAG" --notes-file "$NOTES" --title "SC Viewer $TAG"
else
  gh release create "$TAG" "$APK" \
    --target "$BRANCH" \
    --title "SC Viewer $TAG" \
    --notes-file "$NOTES"
fi

echo ""
echo "==> FATTO. $TAG pubblicata con asset app-release.apk."
echo "    TV/telefono la proporranno entro il prossimo check (gate 12h)."
echo "    Il popup whats-new comparirà alla PRIMA apertura della nuova versione."
