package com.scviewer.fire.network

import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Proxy locale per la CDN video di Movy (goldenkite.top / warmsquare.top /
 * host dei segmenti).
 *
 * Movy accetta richieste solo con Referer/Origin https://www.racz.to/: dal
 * WebView (origine vixcloud.cc) la CDN risponde 403. Qui le richieste verso
 * gli host Movy noti vengono rifatte via OkHttp con gli header giusti e
 * restituite al WebView con CORS `*` (hls.js le accetta cross-origin).
 *
 * Gli host sono registrati dinamicamente: master/varianti da [HlsRewriter],
 * host dei segmenti dal body delle media playlist intercettate.
 */
object MovyProxy {

    private const val TAG = "MovyProxy"
    private const val MOVY_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val hosts = ConcurrentHashMap.newKeySet<String>()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(LocalDohProxy.dns)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun registerUrl(url: String?) {
        val host = runCatching { URI(url ?: return).host?.lowercase() }.getOrNull() ?: return
        if (host.isNotBlank()) hosts.add(host)
    }

    fun isMovyHost(host: String?): Boolean = host != null && hosts.contains(host.lowercase())

    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        val url = request.url
        if (!isMovyHost(url.host)) return null
        val cors = HashMap<String, String>().apply {
            put("Access-Control-Allow-Origin", "*")
            put("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
            put("Access-Control-Allow-Headers", "Range, Origin, Accept, Content-Type")
            put("Access-Control-Expose-Headers", "Content-Length, Content-Range, Accept-Ranges, Content-Type")
        }
        if (request.method?.equals("OPTIONS", ignoreCase = true) == true) {
            return WebResourceResponse(
                "text/plain", "utf-8", 200, "OK", cors,
                ByteArrayInputStream(ByteArray(0))
            )
        }
        return try {
            val b = Request.Builder().url(url.toString())
                .header("User-Agent", MOVY_UA)
                .header("Accept", "*/*")
                .header("Accept-Language", "it-IT,it;q=0.9,en-US;q=0.8,en;q=0.7")
                .header("Origin", "https://www.racz.to")
                .header("Referer", "https://www.racz.to/")
            request.requestHeaders?.entries
                ?.firstOrNull { it.key.equals("Range", ignoreCase = true) }?.value
                ?.takeIf { it.isNotBlank() }?.let { b.header("Range", it) }
            client.newCall(b.build()).execute().use { resp ->
                val body = resp.body?.bytes() ?: return null
                val ct = resp.header("Content-Type") ?: "application/octet-stream"
                val mime = ct.substringBefore(';').trim().ifBlank { "application/octet-stream" }
                if (mime.contains("mpegurl") || url.toString().contains(".m3u8")) {
                    val text = String(body, Charsets.UTF_8)
                    Regex("https?://[^\\s\"']+").findAll(text).forEach { registerUrl(it.value) }
                }
                val headers = HashMap<String, String>(cors)
                resp.header("Content-Range")?.let { headers["Content-Range"] = it }
                resp.header("Accept-Ranges")?.let { headers["Accept-Ranges"] = it }
                WebResourceResponse(
                    mime,
                    "utf-8",
                    resp.code,
                    resp.message.ifBlank { if (resp.isSuccessful) "OK" else "Error" },
                    headers,
                    ByteArrayInputStream(body)
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "proxy failed for $url: ${t.message}")
            null
        }
    }
}
