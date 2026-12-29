package com.scviewer.fire.network

import com.scviewer.fire.data.DomainsConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Pulls domains_s.json from the AstraeLabs/Domains repo (VibraVid behaviour).
 *
 * The fetch is wrapped in a tight timeout (8 s) so the WebView never has
 * to wait too long for the initial load — if GitHub is unreachable the
 * caller falls back to the cached domains.json.
 *
 * Mirrors VibraVid/utils/config.py: only the `streamingcommunity` key is
 * actually consumed here, but the full payload is preserved so we can show
 * the updatedAt timestamp in the UI.
 */
object DomainFetcher {

    private const val GITHUB_RAW_URL =
        "https://raw.githubusercontent.com/AstraeLabs/Domains/main/domains_s.json"

    /** Alternative mirror in case main branch is renamed. */
    private const val GITHUB_RAW_URL_MASTER =
        "https://raw.githubusercontent.com/AstraeLabs/Domains/master/domains_s.json"

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
        .dns(com.scviewer.fire.network.LocalDohProxy.dns)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /**
     * Returns the freshly-fetched config, or null on any failure
     * (network / parse / both URLs 404'd). The caller is responsible for
     * falling back to the cached copy.
     */
    suspend fun fetchOnline(): DomainsConfig? = withContext(Dispatchers.IO) {
        // Try main first, then master, then give up.
        for (url in listOf(GITHUB_RAW_URL, GITHUB_RAW_URL_MASTER)) {
            val result = tryFetch(url)
            if (result != null) return@withContext result.copy(updatedAt = System.currentTimeMillis())
        }
        null
    }

    private fun tryFetch(url: String): DomainsConfig? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "SCViewer/1.0 (FireTV; domain-sync)")
            .header("Cache-Control", "no-cache")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val body = resp.body?.string().orEmpty()
            if (body.isBlank()) return@runCatching null
            extractStreamingcommunity(body)
        }
    }.getOrNull()

    /**
     * The upstream list has shipped two shapes over time:
     *   "streamingcommunity": "https://…"                        (legacy string)
     *   "streamingcommunity": { "full_url": "https://…" }        (current object)
     * Decode the JSON tree manually so both keep working — decoding straight
     * into [DomainsConfig] with the object shape throws and silently kills
     * every refresh.
     */
    private fun extractStreamingcommunity(body: String): DomainsConfig? {
        val sc = json.parseToJsonElement(body).jsonObject["streamingcommunity"] ?: return null
        val url = when (sc) {
            is JsonPrimitive -> sc.content
            is JsonObject -> (sc["full_url"] as? JsonPrimitive)?.content
            else -> null
        }?.takeIf { it.startsWith("http") } ?: return null
        return DomainsConfig(streamingcommunity = url)
    }

    /**
     * Last-resort discovery: scrape https://www.streaming-community.fly/ for an
     * <a> whose visible text contains "StreamingCommunity" and return its href.
     * Used only when GitHub domains_s.json and all known candidates already failed,
     * before prompting the user for a manual domain.
     */
    suspend fun discoverFromPortal(): String? = withContext(Dispatchers.IO) {
        val urls = listOf(
            "https://www.streaming-community.fly/",
            "https://www.streaming-community.fly"
        )
        for (pageUrl in urls) {
            val found = tryScrapePortal(pageUrl)
            if (found != null) return@withContext found
        }
        null
    }

    private fun tryScrapePortal(pageUrl: String): String? = runCatching {
        val req = Request.Builder()
            .url(pageUrl)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
            )
            .header("Accept", "text/html,application/xhtml+xml")
            .header("Cache-Control", "no-cache")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val html = resp.body?.string().orEmpty()
            if (html.isBlank()) return@runCatching null
            extractStreamingCommunityHref(html)
        }
    }.getOrNull()

    /**
     * Find <a href="...">…StreamingCommunity…</a> (case-insensitive on label).
     * Prefer absolute https links that look like a streamingcommunity* host.
     */
    internal fun extractStreamingCommunityHref(html: String): String? {
        val anchorRe = Regex(
            """<a\b[^>]*\bhref\s*=\s*["']([^"']+)["'][^>]*>(.*?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val candidates = mutableListOf<String>()
        for (m in anchorRe.findAll(html)) {
            val href = m.groupValues[1].trim()
            val text = m.groupValues[2]
                .replace(Regex("<[^>]+>"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (!text.contains("StreamingCommunity", ignoreCase = true) &&
                !href.contains("streamingcommunity", ignoreCase = true)
            ) continue
            if (!href.startsWith("http://") && !href.startsWith("https://")) continue
            // Skip the portal itself and social share links
            val host = runCatching { java.net.URI(href).host?.lowercase() }.getOrNull().orEmpty()
            if (host.contains("streaming-community.fly")) continue
            if (host.contains("telegram.") || host.contains("wa.me") ||
                host.contains("facebook.") || host.contains("twitter.") ||
                host.contains("x.com")
            ) continue
            candidates.add(href)
        }
        // Prefer hosts that look like streamingcommunity*
        val preferred = candidates.firstOrNull { href ->
            val host = runCatching { java.net.URI(href).host?.lowercase() }.getOrNull().orEmpty()
            host.contains("streamingcommunity")
        }
        return preferred ?: candidates.firstOrNull()
    }
}
