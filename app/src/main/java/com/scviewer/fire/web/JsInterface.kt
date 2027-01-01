package com.scviewer.fire.web

import android.webkit.JavascriptInterface
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * JavaScript bridge exposed to the page (all frames) by the WebView.
 *
 * Methods are public and annotated with @JavascriptInterface because that's
 * what the WebView's JS engine requires on Android M+. They are invoked on
 * the WebView's binder thread — anything that touches UI must hop to the
 * main thread via the callbacks supplied in the constructor.
 *
 * Native -> JS: the video agent (running inside the cross-origin player
 * iframe, unreachable by evaluateJavascript) polls [takeCommand]; requests
 * nobody consumes within their TTL simply expire.
 *
 * Proguard rules keep this class intact for release builds — see app/proguard-rules.pro.
 */
class JsInterface(
    private val onSkipIntro: (Boolean) -> Unit,
    private val onAdBlockHit: (String) -> Unit,
    private val onVideoState: (Boolean) -> Unit,
    private val onPageInfo: (String) -> Unit,
    private val onProgress: (Int, Int, Long) -> Unit,
    /** Poster recuperato dal JS per un titolo (dalla sua pagina titolo)
     *  quando la pagina corrente (watch) non lo espone. */
    private val onPosterFound: (Int, String) -> Unit,
    /** La pagina caricata è un blocco anti-bot (Cloudflare): il nativo
     *  recupera cambiando mirror (e UA dopo N blocchi). */
    private val onCloudflareBlock: () -> Unit,
    /** Called synchronously from the page when the user clicks a "Guarda"
     *  link. Returns "resume" when a playback position exists for the title
     *  (the page must block navigation while the native popup asks), or
     *  "none" to let it proceed. Runs on the JS bridge thread. */
    private val onPlayClicked: (Int) -> String,
    /** PLAYER V2 (direct-embed): evento JSON del player_bridge.js
     *  ({t:'ready'|'time'|'state'|'complete'|'error', ...}). Solo
     *  PlayerActivity in direct mode registra player_bridge.js — per gli
     *  altri chiamanti (MainActivity) resta il default no-op. */
    private val onPlayerEvent: (String) -> Unit = { _ -> },
    private val onSyncOffsetChanged: (String, Double, String) -> Unit = { _, _, _ -> }
) {

    private data class Cmd(val text: String, val atMs: Long, val ttlMs: Long)

    private val cmdQueue = ConcurrentLinkedQueue<Cmd>()

    /** Called by page_inject.js when a video element with currentTime<30s is found. */
    @JavascriptInterface
    fun onSkipIntroAvailable(available: Boolean) {
        onSkipIntro.invoke(available)
    }

    /** Called by page_inject.js whenever it observes an ad-like DOM node it
     *  couldn't fully hide — so the AdBlocker can learn the host. */
    @JavascriptInterface
    fun reportAdHost(host: String) {
        if (host.isNotBlank()) onAdBlockHit.invoke(host)
    }

    /** Called by the video agent in any frame: a long, large video is (or
     *  stopped) being watched — drives cursor auto-hide. */
    @JavascriptInterface
    fun onVideoState(active: Boolean) {
        onVideoState.invoke(active)
    }

    /** Called by page_inject.js after every (SPA) navigation with the
     *  Inertia page state — name, type, season/episode of the current page. */
    @JavascriptInterface
    fun onPageInfo(json: String) {
        if (json.isNotBlank()) onPageInfo.invoke(json)
    }

    /** Called by the video agent every ~10 s while a film plays (and once on
     *  pause): position and duration in seconds of the active video.
     *  [reportAtMs] = wall-clock della GENERAZIONE del report: il nativo
     *  scarta i report generati prima dell'ultimo seek (stale per lag). */
    @JavascriptInterface
    fun onProgress(positionSec: Int, durationSec: Int, reportAtMs: Long) {
        if (durationSec > 0 && positionSec >= 0) {
            onProgress.invoke(positionSec, durationSec, reportAtMs)
        }
    }

    /** Called by page_inject.js when the loaded main frame looks like an
     *  anti-bot block page (title/body fingerprints). */
    @JavascriptInterface
    fun onCloudflareBlock() {
        onCloudflareBlock.invoke()
    }

    /** Called by page_inject.js when it recovered the poster of the current
     *  title from the title page (watch pages often omit it). */
    @JavascriptInterface
    fun onPosterFound(titleId: String, posterUrl: String) {
        val tid = titleId.toIntOrNull() ?: return
        if (posterUrl.isNotBlank()) onPosterFound.invoke(tid, posterUrl)
    }

    /** PLAYER V2: chiamato da player_bridge.js (direct mode) a ogni evento
     *  del player JW: ready (con snapshot), time (pos/dur), state
     *  (playing/paused), complete, error. Il payload è JSON in stringa. */
    @JavascriptInterface
    fun onPlayerEvent(json: String) {
        if (json.isNotBlank()) onPlayerEvent.invoke(json)
    }

    /** PLAYER V2 (video Movy 1080p/4K): URL della media playlist audio ITA
     *  di StreamingCommunity da riprodurre in un <audio> separato e
     *  sincronizzato. Vuoto = audio normale dentro il video. */
    @JavascriptInterface
    fun getScAudioUrl(): String = com.scviewer.fire.network.HlsRewriter.scAudioUrl ?: ""

    /** Chiave titolo/episodio per memorizzare l'offset audio tra le sessioni. */
    @JavascriptInterface
    fun getSyncKey(): String = com.scviewer.fire.network.HlsRewriter.syncKey

    /** Offset audio salvato (condiviso tra streaming e download offline). */
    @JavascriptInterface
    fun getSyncOffset(key: String): String =
        com.scviewer.fire.network.SyncOffsetStore.get(key)?.toString() ?: ""

    /** Salva l'offset audio calcolato dal bridge così il download lo riusa. */
    @JavascriptInterface
    fun saveSyncOffset(key: String, offsetSec: Double) {
        com.scviewer.fire.network.SyncOffsetStore.put(key, offsetSec)
    }

    @JavascriptInterface
    fun getSyncOffsetSource(key: String): String =
        com.scviewer.fire.network.SyncOffsetStore.sourceFor(key)

    @JavascriptInterface
    fun setActiveSyncOffset(key: String, offsetSec: Double, source: String) {
        if (key.isNotBlank() && offsetSec.isFinite() && kotlin.math.abs(offsetSec) <= 15.0)
            onSyncOffsetChanged.invoke(key, offsetSec, source.take(40))
    }

    /** Called by page_inject.js on every "Guarda" click: the page blocks its
     *  navigation when this returns "resume" and the native popup asks the
     *  user whether to continue from the saved minute. */
    @JavascriptInterface
    fun onPlayClicked(titleId: String): String {
        val tid = titleId.toIntOrNull() ?: return "none"
        return onPlayClicked.invoke(tid)
    }

    /** Called by the video agent (80 ms poll). Returns and clears the next
     *  FRESH command ("toggle-play" / "seek-to:<sec>"), or "" when none. */
    @JavascriptInterface
    fun takeCommand(): String {
        val now = System.currentTimeMillis()
        while (true) {
            val head = cmdQueue.peek() ?: return ""
            if (now - head.atMs > head.ttlMs) {
                cmdQueue.poll()                       // stale — drop, keep looking
                continue
            }
            if (cmdQueue.remove(head)) return head.text
        }
    }

    /** Native side: remote play/pause key — toggle the active video. */
    fun requestPauseToggle() {
        enqueue("toggle-play", TOGGLE_TTL_MS)
    }

    /** Native side: put the local video in pause (used by the cast handoff —
     *  a plain toggle would RESUME a paused video). */
    fun requestPause() {
        enqueue("pause", TOGGLE_TTL_MS)
    }

    /** Native side: resume the local video. */
    fun requestPlay() {
        enqueue("play", TOGGLE_TTL_MS)
    }

    /** Native side: "Salta intro" — porta il video corrente a 30 s. */
    fun requestSkipIntro() {
        enqueue("skip-intro", TOGGLE_TTL_MS)
    }

    /** Native side: "Riprendi" — jump the active video to [sec]. Longer TTL
     *  than toggle: the player may still be starting when it's requested. */
    fun requestSeekTo(sec: Int) {
        enqueue("seek-to:$sec", SEEK_TTL_MS)
    }

    private fun enqueue(text: String, ttlMs: Long) {
        // Coalescing anti-desync: sotto lag del dispositivo l'agent consuma la
        // coda più lentamente e i comandi si accodano — DUE "toggle-play" in
        // fila si annullano a vicenda (net-zero: l'icona mostra un cambiamento
        // che il video non ha fatto) e due seek consecutivi eseguirebbero il
        // vecchio DOPO il nuovo. L'INTENZIONE PIÙ RECENTE vince: prima di
        // accodare si rimuove l'equivalente pendente dello stesso intento.
        cmdQueue.removeAll { sameIntent(it.text, text) }
        if (cmdQueue.size > 8) cmdQueue.clear()
        cmdQueue.add(Cmd(text, System.currentTimeMillis(), ttlMs))
    }

    /** TRUE quando due comandi portano lo stesso intento utente e il più
     *  nuovo deve sostituire il più vecchio (toggle/play/pause sono la
     *  stessa famiglia: l'ultimo comando di riproduzione vince). */
    private fun sameIntent(a: String, b: String): Boolean {
        val playbackCmds = setOf("toggle-play", "play", "pause")
        if (a in playbackCmds && b in playbackCmds) return true
        if (a.startsWith("seek-to:") && b.startsWith("seek-to:")) return true
        return a == b && a == "skip-intro"
    }

    companion object {
        // 3000ms: sotto lag del dispositivo (GC, WebView occupato) la pressione
        // del telecomando restava in coda oltre i 1500ms vecchi e veniva
        // SCARTATA dal TTL → il tasto sembrava "non funzionare" (e un ri-premere
        // produceva doppio toggle). 3s copre i picchi di lag tipici.
        private const val TOGGLE_TTL_MS = 3000L
        private const val SEEK_TTL_MS = 12_000L
    }
}
