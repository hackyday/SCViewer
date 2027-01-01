package com.scviewer.fire.network

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * Failover automatico tra gli edge host `*.vix-content.net`.
 *
 * Alcuni titoli (es. Iron Man su `sc-u4-01.vix-content.net`) hanno segmenti
 * audio `ita` che rispondono HTTP 500 su uno specifico edge mentre gli altri
 * edge sibling (`sc-u1-01`, `sc-u2-01`, `sc-u3-01`, `sc-u5-01`, `sc-b1-01`,
 * `sc-b1-02`) servono lo stesso file + token con HTTP 200.
 *
 * La mappa di override è indicizzata per `(host, prefisso-traccia)` così da
 * non spostare tracce sane sullo stesso host (es. `video/720p` o `audio/eng`).
 */
object VixEdgeFallback {

    private const val TAG = "VixEdgeFallback"
    private const val DOMAIN_SUFFIX = ".vix-content.net"

    private val SIBLING_PREFIXES = listOf(
        "sc-u1-01",
        "sc-u2-01",
        "sc-u3-01",
        "sc-u5-01",
        "sc-b1-01",
        "sc-b1-02",
        "sc-u4-01"
    )

    /** `"host:/hls/.../audio/ita"` -> `"sc-u1-01.vix-content.net"`. */
    private val healthyHosts = ConcurrentHashMap<String, String>()

    fun isVixContentUrl(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host.endsWith(DOMAIN_SUFFIX)
    }

    private fun trackKey(url: String): String? {
        val u = runCatching { URI(url) }.getOrNull() ?: return null
        val host = u.host?.lowercase() ?: return null
        if (!host.endsWith(DOMAIN_SUFFIX)) return null
        val dir = u.path.orEmpty().substringBeforeLast('/', "")
        return "$host:$dir"
    }

    private fun replaceHost(url: String, newHost: String): String {
        val u = runCatching { URI(url) }.getOrNull() ?: return url
        val oldHost = u.host ?: return url
        val scheme = u.scheme ?: "https"
        val prefix = "$scheme://$oldHost"
        return if (url.startsWith(prefix, ignoreCase = true)) {
            "$scheme://$newHost" + url.substring(prefix.length)
        } else url
    }

    /** URL riscritto con l'edge sano già scoperto per questa traccia (se noto). */
    fun preferredUrl(url: String): String {
        val key = trackKey(url) ?: return url
        val override = healthyHosts[key] ?: return url
        return replaceHost(url, override)
    }

    /** Lista ordinata di URL candidati (prima quello preferito/originale, poi i sibling). */
    fun candidateUrls(url: String): List<String> {
        val u = runCatching { URI(url) }.getOrNull() ?: return listOf(url)
        val origHost = u.host?.lowercase() ?: return listOf(url)
        if (!origHost.endsWith(DOMAIN_SUFFIX)) return listOf(url)

        val out = LinkedHashSet<String>()
        out.add(preferredUrl(url))
        out.add(url)
        for (prefix in SIBLING_PREFIXES) {
            val host = prefix + DOMAIN_SUFFIX
            if (host != origHost) {
                out.add(replaceHost(url, host))
            }
        }
        return out.toList()
    }

    fun markHealthy(originalUrl: String, workingUrl: String) {
        val key = trackKey(originalUrl) ?: return
        val workingHost = runCatching { URI(workingUrl).host?.lowercase() }.getOrNull() ?: return
        val origHost = key.substringBefore(':')
        if (workingHost != origHost) {
            val prev = healthyHosts.put(key, workingHost)
            if (prev != workingHost) {
                Log.i(TAG, "edge failover: $key → $workingHost")
            }
        }
    }

    /**
     * Esegue la GET con failover automatico tra edge sibling se la risposta è
     * HTTP 5xx, HTTP 404 o un errore di rete. Il chiamante deve chiudere la
     * [Response] restituita.
     */
    fun executeWithFallback(
        client: OkHttpClient,
        url: String,
        buildRequest: (candidateUrl: String) -> Request
    ): Response {
        val candidates = candidateUrls(url)
        var lastCode = 0
        var lastError: IOException? = null
        for ((idx, candidate) in candidates.withIndex()) {
            try {
                val resp = client.newCall(buildRequest(candidate)).execute()
                if (resp.isSuccessful) {
                    if (idx > 0 || candidate != url) {
                        markHealthy(url, candidate)
                    }
                    return resp
                }
                lastCode = resp.code
                // Retryable: 5xx, 404, 429 (rate-limit per-edge — un altro edge
                // serve subito) e 403 (alcuni edge sono bloccati/CF per IP:
                // un sibling spesso risponde 200). 401 resta non-retryable
                // (credenziali davvero errate).
                val retryable = resp.code >= 500 || resp.code == 404 ||
                    resp.code == 429 || resp.code == 403
                if (!retryable || idx == candidates.lastIndex) {
                    return resp
                }
                Log.w(TAG, "HTTP ${resp.code} su ${runCatching { URI(candidate).host }.getOrNull()}, provo edge alternativo")
                resp.close()
            } catch (e: IOException) {
                lastError = e
                if (idx == candidates.lastIndex) throw e
                Log.w(TAG, "IO su ${runCatching { URI(candidate).host }.getOrNull()}: ${e.message}, provo edge alternativo")
            }
        }
        throw lastError ?: IOException("HTTP $lastCode su tutti gli edge")
    }

    /**
     * Controlla il primo segmento di una media playlist `vix-content.net` (e
     * opzionalmente uno intermedio se il primo risulta sano? No: un solo probe
     * veloce Range: bytes=0-0). Se l'edge originale risponde 5xx/404/errore,
     * trova un edge sano e riscrive tutti gli URL della playlist su quell'edge.
     */
    fun rewritePlaylistIfBroken(
        client: OkHttpClient,
        playlistBody: String,
        buildProbeRequest: (segmentUrl: String) -> Request
    ): String {
        val firstSeg = playlistBody.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") && isVixContentUrl(it) }
            ?: return playlistBody

        val origHost = runCatching { URI(firstSeg).host?.lowercase() }.getOrNull() ?: return playlistBody
        val workingHost = resolveWorkingHost(client, firstSeg, buildProbeRequest) ?: return playlistBody
        if (workingHost == origHost) return playlistBody

        val origPrefix = "://$origHost/"
        val newPrefix = "://$workingHost/"
        Log.i(TAG, "playlist riscritta: $origHost → $workingHost")
        return playlistBody.replace(origPrefix, newPrefix, ignoreCase = true)
    }

    private fun resolveWorkingHost(
        client: OkHttpClient,
        segmentUrl: String,
        buildProbeRequest: (segmentUrl: String) -> Request
    ): String? {
        for ((idx, candidate) in candidateUrls(segmentUrl).withIndex()) {
            try {
                client.newCall(buildProbeRequest(candidate)).execute().use { resp ->
                    if (resp.isSuccessful) {
                        if (idx > 0 || candidate != segmentUrl) {
                            markHealthy(segmentUrl, candidate)
                        }
                        return runCatching { URI(candidate).host?.lowercase() }.getOrNull()
                    }
                    if (resp.code != 429 && resp.code != 403 &&
                        resp.code < 500 && resp.code != 404
                    ) {
                        // 401 ecc.: credenziali errate ovunque — inutile
                        // provare altri edge (403/429 ora si provano).
                        return null
                    }
                }
            } catch (_: IOException) {
                // Prova il prossimo edge.
            }
        }
        return null
    }
}
