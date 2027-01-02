package com.scviewer.fire.network

import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap

/**
 * Forza la qualità massima consentita (fino al 1080p) sul player vixcloud.
 *
 * COME FUNZIONA:
 *  - La master playlist (`/playlist/<id>?token=…&expires=…`) contiene la
 *    variante 1920x1080 solo se il token è abilitato al FHD: l'embed vixcloud
 *    dichiara il permesso con `window.canPlayFHD = true|false` e il suo bundle
 *    aggiunge `h=1` alla richiesta master SOLO quando è true.
 *  - Il permesso è deciso lato server (token emesso da vixcloud): su
 *    StreamingCommunity free l'embed ha `canPlayFHD=false` e qualunque
 *    richiesta con `h=1` risponde 403. In quel caso [embedCanPlayFhd] è false
 *    e il tentativo `h=1` viene saltato del tutto (resta la master 720p/480p).
 *  - Con embed `canPlayFHD=true` (account Premium, embed partner) il player
 *    chiede già la master con `h=1`; questo interceptor tiene SOLO la variante
 *    migliore <= [maxHeightOverride] (1920x1080 quando presente): avendo una
 *    sola variante il player DEVE riprodurre quella.
 *  - Le media playlist e i segmenti passano INVARIATI (return null).
 *
 * SICUREZZA DI FUNZIONAMENTO: qualunque errore (timeout, 4xx/5xx, formato
 * inatteso) => return null e la WebView carica l'URL originale senza
 * modifiche. Il worst case è la riproduzione com'era prima, mai bloccata.
 */
object HlsRewriter {

    private const val TAG = "HlsRewriter"
    private const val MAX_HEIGHT = 1080

    /** Altezza scelta dall'utente nelle Impostazioni (1080 = comportamento
     *  di default). Impostata da MainActivity all'avvio e al cambio. */
    @Volatile var maxHeightOverride: Int = MAX_HEIGHT

    /** Permesso FHD dichiarato dall'embed corrente (`window.canPlayFHD`).
     *  true  → il player aggiunge già h=1 alla master, si tiene la variante FHD.
     *  false → il CDN rifiuta h=1 (403): nessun tentativo, master originale.
     *  null  → sconosciuto (modalità sito): comportamento storico, prova h=1. */
    @Volatile var embedCanPlayFhd: Boolean? = null

    /** Titolo in riproduzione per il video 1080p/4K di Movy (null = non usare).
     *  Impostato da PlayerActivity in modalità direct. */
    @Volatile var movyRequest: MovyResolver.PlaybackRequest? = null

    /** URL della media playlist audio ITALIANA di StreamingCommunity quando
     *  il video è preso da Movy (fMP4): hls.js non gestisce l'audio alternato
     *  su un video fMP4 (lo tratterebbe come audiovideo e l'audio non parte),
     *  quindi player_bridge.js riproduce questa traccia in un secondo <audio>
     *  sincronizzato col video (che viene silenziato). Null = audio normale. */
    @Volatile var scAudioUrl: String? = null

    /** Chiave stabile del titolo/episodio per salvare l'offset audio
     *  (allineamento intro Movy ↔ audio SC) tra una riproduzione e l'altra. */
    @Volatile var syncKey: String = ""

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
        .dns(com.scviewer.fire.network.LocalDohProxy.dns)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** Cache brevissima dei manifest riscritti: hls.js richiede la master
     *  più volte di seguito; evitiamo rifetch inutili. url -> (body, ts). */
    private val cache = ConcurrentHashMap<String, Pair<String, Long>>()
    private val audioCache = ConcurrentHashMap<String, Pair<String, Long>>()
    private const val CACHE_TTL_MS = 60_000L

    fun clearCache() {
        cache.clear()
        audioCache.clear()
    }

    /** True per le richieste di playlist HLS (master o media). */
    fun isPlaylistUrl(url: String): Boolean {
        val u = url.substringBefore('#').lowercase()
        return u.contains(".m3u8") || u.contains("/playlist/")
    }

    /** Le media playlist vixcloud portano `type=video|audio|subtitle`: per
     *  video/subtitle non si toccano. Per `type=audio` si verifica solo che
     *  l'edge `vix-content.net` non risponda 5xx (bug Iron Man su sc-u4-01). */
    fun isMediaPlaylistUrl(url: String): Boolean {
        val u = url.substringBefore('#').lowercase()
        return u.contains("type=video") || u.contains("type=audio") || u.contains("type=subtitle")
    }

    private fun isAudioPlaylistUrl(url: String): Boolean =
        url.substringBefore('#').lowercase().contains("type=audio")

    /**
     * Punto d'ingresso da WebViewClient.shouldInterceptRequest.
     * Restituisce la risposta riscritta, oppure null per "lascia passare".
     */
    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        val url = request.url.toString()
        if (!isPlaylistUrl(url)) return null
        if (isMediaPlaylistUrl(url)) {
            if (isAudioPlaylistUrl(url)) return interceptAudioPlaylist(url, request)
            return null
        }
        return try {
            val body = rewrittenMaster(url, request) ?: return null
            playlistResponse(body, request)
        } catch (t: Throwable) {
            Log.w(TAG, "rewrite skipped for $url: ${t.message}")
            null
        }
    }

    private fun playlistResponse(body: String, request: WebResourceRequest): WebResourceResponse {
        val resp = WebResourceResponse(
            "application/vnd.apple.mpegurl", "utf-8", body.byteInputStream()
        )
        // CORS: l'iframe del player può fare fetch/XHR verso la playlist;
        // quando serviamo noi il body siamo noi a dover autorizzare.
        resp.responseHeaders = mapOf(
            "Access-Control-Allow-Origin" to
                    (request.requestHeaders["Origin"]?.takeIf { it.isNotBlank() } ?: "*"),
            "Access-Control-Allow-Methods" to "GET, HEAD, OPTIONS",
            "Access-Control-Allow-Headers" to "*",
            "Cache-Control" to "no-store"
        )
        return resp
    }

    /**
     * Controlla la media playlist audio (`type=audio`): se il primo segmento
     * `*.vix-content.net` restituisce HTTP 5xx/404/IOException, riscrive
     * tutti i segmenti su un edge sibling sano (es. sc-u4-01 → sc-u1-01).
     * Se l'edge originale è sano restituisce null (nessun overhead extra).
     */
    private fun interceptAudioPlaylist(url: String, request: WebResourceRequest): WebResourceResponse? {
        val now = System.currentTimeMillis()
        audioCache.entries.removeAll { now - it.value.second > CACHE_TTL_MS }
        audioCache[url]?.let { (cachedBody, ts) ->
            if (now - ts <= CACHE_TTL_MS) {
                return if (cachedBody.isEmpty()) null else playlistResponse(cachedBody, request)
            }
        }
        return try {
            val original = fetch(url, request) ?: return null
            if (!original.contains("vix-content.net", ignoreCase = true)) {
                audioCache[url] = "" to now
                return null
            }
            val rewritten = VixEdgeFallback.rewritePlaylistIfBroken(client, original) { segUrl ->
                buildRequest(segUrl, request).header("Range", "bytes=0-0").build()
            }
            if (rewritten == original) {
                audioCache[url] = "" to now
                null
            } else {
                audioCache[url] = rewritten to now
                playlistResponse(rewritten, request)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "audio playlist edge check skipped for $url: ${t.message}")
            null
        }
    }

    /** Fattoriale puro (anche per test): scarica, sblocca h=1, scegli variante. */
    fun rewrittenMaster(url: String, request: WebResourceRequest?): String? {
        val now = System.currentTimeMillis()
        cache.entries.removeAll { now - it.value.second > CACHE_TTL_MS }
        val cached = cache[url]
        if (cached != null && now - cached.second <= CACHE_TTL_MS) {
            scAudioUrl = Regex("#SCV-AUDIO:(\\S+)").find(cached.first)
                ?.groupValues?.get(1)
            return cached.first
        }

        val original = fetch(url, request) ?: return null
        if (!original.contains("#EXT-X-STREAM-INF")) return null   // media playlist: passa oltre
        scAudioUrl = null

        // Video 1080p/4K da Movy + audio della master StreamingCommunity.
        // Si combina solo se Movy offre una risoluzione MIGLIORE di quella SC:
        // con un solo 720p Movy (es. rip TS) resta la master SC 720p.
        movyRequest?.let { req ->
            combineWithMovy(original, url, req)?.let { combined ->
                cache[url] = combined to now
                return combined
            }
        }

        val unlocked = unlockedVariantUrl(url)?.let { fetch(it, request) }
        val source = if (unlocked != null && hasStreamInf(unlocked)) unlocked else original

        val rewritten = keepBestVariant(source, maxHeight = maxHeightOverride) ?: return null
        cache[url] = rewritten to now
        Log.i(TAG, "master playlist riscritta: 1 variante (<= ${maxHeightOverride}p, fhd=${embedCanPlayFhd ?: "?"}) su ${url.substringBefore('?')}")
        return rewritten
    }

    private val RES_RE = Regex("RESOLUTION=(\\d+)x(\\d+)")

    /** Altezza massima delle varianti video di una master HLS (0 se assente). */
    private fun bestVariantHeight(manifest: String): Int =
        manifest.lines()
            .filter { it.startsWith("#EXT-X-STREAM-INF:") }
            .mapNotNull { RES_RE.find(it)?.groupValues?.get(2)?.toIntOrNull() }
            .maxOrNull() ?: 0

    /**
     * Master "video Movy" (variante migliore <= cap qualità, SENZA gruppo
     * audio alternato) + URL dell'audio italiano SC marcato in un commento
     * (letto da player_bridge.js). Il video Movy è fMP4 muxato con audio
     * inglese: hls.js non gestisce audio alternato su un fMP4 (tratterebbe
     * il main come "audiovideo" e l'audio non partirebbe), quindi il bridge
     * riproduce l'audio ITA in un secondo <audio> sincronizzato e silenzia
     * il video. Null se Movy non risolve o non batte la master SC.
     */
    private fun combineWithMovy(scMaster: String, scMasterUrl: String, req: MovyResolver.PlaybackRequest): String? {
        // The player bridge now keeps Movy's muxed audio audible until the
        // Italian SC track has a verified offset. This makes first-play
        // correlation possible without ever forcing an unverified zero offset.
        // A catalogue/device value is applied immediately when available;
        // otherwise the bridge measures the offset while Movy's own audio is
        // the safe fallback.
        if (syncKey.isBlank()) {
            Log.i(TAG, "Movy skipped: TMDB sync key missing; use standard SC master")
            return null
        }
        val knownOffset = SyncOffsetStore.get(syncKey)
        Log.i(TAG, if (knownOffset == null) {
            "Movy enabled for live offset detection: key='$syncKey'"
        } else {
            "Movy enabled with offset ${"%.3f".format(knownOffset)}s from ${SyncOffsetStore.sourceFor(syncKey)}"
        })
        val movy = MovyResolver.resolve(req) ?: return null
        val best = movy.variants
            .filter { it.width > 0 && it.height in 1..maxHeightOverride }
            .maxByOrNull { it.height } ?: return null
        if (best.height <= bestVariantHeight(scMaster)) return null
        val rawAudioUri = pickItalianAudioUri(scMaster) ?: return null
        val audioUri = runCatching { java.net.URI(scMasterUrl).resolve(rawAudioUri).toString() }
            .getOrDefault(rawAudioUri)
        val attr = best.attrLine.replace(Regex(",?\\s*AUDIO=\"[^\"]*\""), "")
        val out = StringBuilder()
        out.append("#EXTM3U\n")
        out.append("#SCV-AUDIO:").append(audioUri).append('\n')
        out.append(attr).append('\n').append(best.url).append('\n')
        MovyProxy.registerUrl(movy.masterUrl)
        movy.variants.forEach { MovyProxy.registerUrl(it.url) }
        scAudioUrl = audioUri
        Log.i(TAG, "video ${best.width}x${best.height} da Movy + audio ITA SC (offset verificato=${"%.3f".format(knownOffset)}s)")
        return out.toString()
    }

    /** Seleziona l'URI della traccia audio italiana (fallback: DEFAULT=YES, poi prima con URI). */
    fun pickItalianAudioUri(scMaster: String): String? {
        val audioLines = scMaster.lines()
            .filter { it.startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=AUDIO") }
        val itaLine = audioLines.firstOrNull { line ->
            val l = line.lowercase()
            l.contains("language=\"ita\"") || l.contains("language=\"it\"") ||
                l.contains("name=\"italian\"") || l.contains("name=\"italiano\"")
        } ?: audioLines.firstOrNull { it.contains("DEFAULT=YES", ignoreCase = true) && it.contains("URI=\"") }
            ?: audioLines.firstOrNull { it.contains("URI=\"") }
        return itaLine?.let {
            Regex("URI=\"([^\"]+)\"").find(it)?.groupValues?.get(1)
        }
    }

    /** URL "sbloccato": aggiunge h=1 se c'è un token e h non è già presente.
     *  Senza token, o con embed che dichiara canPlayFHD=false (il CDN
     *  risponderebbe 403), non si tenta nulla. */
    private fun unlockedVariantUrl(url: String): String? {
        if (embedCanPlayFhd == false) return null
        if (!url.contains("token=")) return null
        if (url.contains("h=1")) return null
        val sep = if (url.contains('?')) '&' else '?'
        return "$url${sep}h=1"
    }

    private fun hasStreamInf(text: String) = text.contains("#EXT-X-STREAM-INF")

    private data class Variant(val height: Int, val attrLine: String, val uri: String)

    /**
     * Tengo SOLO la variante con l'altezza massima <= [maxHeight]; se nessuna
     * rispetta il vincolo (solo 4K? unlikely) tengo la più bassa per sicurezza.
     * Mantiene intatti gli #EXT-X-MEDIA (audio/sottotitoli referenziati).
     */
    fun keepBestVariant(manifest: String, maxHeight: Int): String? {
        val lines = manifest.lines()

        val variants = ArrayList<Variant>()
        val header = StringBuilder()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    // la URI è la riga successiva non-commento
                    var j = i + 1
                    while (j < lines.size && (lines[j].isBlank() || lines[j].startsWith("#"))) j++
                    if (j < lines.size) {
                        val h = Regex("RESOLUTION=(\\d+)x(\\d+)").find(line)
                            ?.groupValues?.get(2)?.toIntOrNull() ?: 0
                        variants.add(Variant(h, line, lines[j].trim()))
                        i = j   // salta la URI (ri-aggiunta sotto solo per la best)
                    }
                }
                line.startsWith("#EXT-X-I-FRAME-STREAM-INF") ||
                        line.startsWith("#EXT-X-SESSION") -> { /* scartate */ }
                line.startsWith("#") -> header.append(line).append('\n')   // #EXTM3U, #EXT-X-MEDIA, …
                // righe bare (URI) fuori posto: scartate
            }
            i++
        }
        if (variants.isEmpty()) return null

        val eligible = variants.filter { it.height in 1..maxHeight }
        val best = eligible.maxByOrNull { it.height }
            ?: variants.minByOrNull { it.height }   // solo varianti > maxHeight: la più leggera
            ?: return null

        return header.append(best.attrLine).append('\n').append(best.uri).append('\n').toString()
    }

    private fun buildRequest(url: String, request: WebResourceRequest?): Request.Builder {
        val b = Request.Builder().url(url)
            .header("Accept", "*/*")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")

        val reqHeaders = request?.requestHeaders ?: emptyMap()
        reqHeaders["User-Agent"]?.let { b.header("User-Agent", it) }
        reqHeaders["Referer"]?.let { b.header("Referer", it) }
        reqHeaders["Origin"]?.let { b.header("Origin", it) }
        // Cookie della WebView per questo dominio (alcuni edge li vogliono)
        runCatching {
            CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }?.let {
                b.header("Cookie", it)
            }
        }
        return b
    }

    /** GET con gli header giusti (UA desktop, Referer/Origin, cookie WebView). */
    private fun fetch(url: String, request: WebResourceRequest?): String? {
        client.newCall(buildRequest(url, request).build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.i(TAG, "playlist fetch HTTP ${resp.code}")
                return null
            }
            return resp.body?.string()
        }
    }
}
