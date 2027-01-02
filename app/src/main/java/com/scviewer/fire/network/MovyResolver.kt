package com.scviewer.fire.network

import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Risolve il video 1080p/4K da Movy (racz.to) per un titolo TMDB.
 *
 * Il video Movy è in inglese (audio muxato) ma la playlist viene combinata
 * da [HlsRewriter] con la traccia audio italiana di StreamingCommunity:
 * il player riceve un master HLS con video 1080p Movy e audio ITA vixcloud.
 *
 * Flusso (verificato 2026-12-31):
 *  1. GET /seed?mediaId=<tmdb>  → {seed}
 *  2. GET /miami/sources?title=..&mediaType=movie|tv&year=..&tmdbId=..
 *         [&seasonId=..&episodeId=..]&imdbId=..&enc=2&seed=<seed>
 *     risposta base64 cifrata (cifrario proprietario con seed+mediaId).
 *  3. Decifrata → {playlist, sources[]}; si usa `playlist` (master HLS).
 *  4. GET master → varianti (1920x1080 / 3840x2160 per il catalogo).
 *
 * Movy vuole Referer/Origin https://www.racz.to : le richieste del WebView
 * verso la sua CDN passano da [MovyProxy] che rimette gli header giusti.
 */
object MovyResolver {

    private const val TAG = "MovyResolver"
    private const val API = "https://api.wecollege.net"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    private const val SITE = "https://www.racz.to"
    private const val CACHE_TTL_MS = 120_000L

    data class PlaybackRequest(
        val tmdbId: Int,
        val title: String,
        val year: Int,
        val imdbId: String,
        val isTv: Boolean,
        val season: Int,
        val episode: Int
    )

    data class Variant(
        val width: Int,
        val height: Int,
        val bandwidth: Int,
        val attrLine: String,
        val url: String
    )

    data class Stream(val masterUrl: String, val variants: List<Variant>)

    private data class CacheEntry(val stream: Stream?, val at: Long)

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(LocalDohProxy.dns)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private fun headers(b: Request.Builder): Request.Builder = b
        .header("User-Agent", UA)
        .header("Accept", "*/*")
        .header("Accept-Language", "it-IT,it;q=0.9,en-US;q=0.8,en;q=0.7")
        .header("Origin", SITE)
        .header("Referer", "$SITE/")

    fun resolve(req: PlaybackRequest): Stream? {
        if (req.tmdbId <= 0 || req.title.isBlank()) return null
        val key = "${req.tmdbId}:${req.isTv}:${req.season}:${req.episode}:${req.title.hashCode()}"
        val now = System.currentTimeMillis()
        cache[key]?.let { if (now - it.at <= CACHE_TTL_MS) return it.stream }
        val stream = runCatching { fetchStream(req) }
            .onFailure { Log.w(TAG, "resolve failed: ${it.message}") }
            .getOrNull()
        cache.entries.removeAll { now - it.value.at > CACHE_TTL_MS }
        cache[key] = CacheEntry(stream, now)
        return stream
    }

    private fun fetchStream(req: PlaybackRequest): Stream? {
        val seed = fetchSeed(req.tmdbId) ?: return null
        val enc = fetchSources(req, seed) ?: return null
        val jsonText = runCatching { decrypt(enc, seed, req.tmdbId) }
            .onFailure { Log.w(TAG, "decrypt failed: ${it.message}") }
            .getOrNull() ?: return null
        val json = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val masterUrl = json.optString("playlist").takeIf { it.startsWith("http") }
            ?: json.optJSONArray("sources")?.let { arr ->
                (0 until arr.length())
                    .mapNotNull { arr.optJSONObject(it)?.optString("url") }
                    .firstOrNull { it.startsWith("http") }
            } ?: return null
        val master = fetchText(masterUrl) ?: return null
        val variants = parseVariants(masterUrl, master)
        if (variants.isEmpty()) return null
        Log.i(TAG, "video ${req.tmdbId}: varianti ${variants.joinToString { "${it.width}x${it.height}" }}")
        return Stream(masterUrl, variants)
    }

    private fun fetchSeed(tmdbId: Int): String? = runCatching {
        val r = headers(Request.Builder().url("$API/seed?mediaId=$tmdbId")).build()
        client.newCall(r).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "seed HTTP ${resp.code}")
                return null
            }
            JSONObject(resp.body?.string().orEmpty()).optString("seed").takeIf { it.isNotBlank() }
        }
    }.onFailure { Log.w(TAG, "seed failed: ${it.message}") }.getOrNull()

    private fun fetchSources(req: PlaybackRequest, seed: String): String? = runCatching {
        val params = ArrayList<Pair<String, String>>().apply {
            add("title" to req.title)
            add("mediaType" to if (req.isTv) "tv" else "movie")
            add("year" to req.year.toString())
            add("tmdbId" to req.tmdbId.toString())
            add("imdbId" to req.imdbId)
            add("enc" to "2")
            add("seed" to seed)
            if (req.isTv) {
                add("seasonId" to req.season.toString())
                add("episodeId" to req.episode.toString())
            }
        }
        val query = params.joinToString("&") { (k, v) ->
            URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8")
        }
        val r = headers(Request.Builder().url("$API/miami/sources?$query")).build()
        client.newCall(r).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "sources HTTP ${resp.code}")
                return null
            }
            resp.body?.string()?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("{") }
        }
    }.onFailure { Log.w(TAG, "sources failed: ${it.message}") }.getOrNull()

    private fun fetchText(url: String): String? = runCatching {
        val r = headers(Request.Builder().url(url)).build()
        client.newCall(r).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "master HTTP ${resp.code} $url")
                return null
            }
            resp.body?.string()
        }
    }.getOrNull()

    private val RES_RE = Regex("RESOLUTION=(\\d+)x(\\d+)")
    private val BW_RE = Regex("BANDWIDTH=(\\d+)")

    private fun parseVariants(masterUrl: String, body: String): List<Variant> {
        val out = ArrayList<Variant>()
        val lines = body.lines()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                var j = i + 1
                while (j < lines.size && (lines[j].isBlank() || lines[j].startsWith("#"))) j++
                if (j < lines.size) {
                    val uri = lines[j].trim()
                    val res = RES_RE.find(line)
                    val w = res?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    val h = res?.groupValues?.get(2)?.toIntOrNull() ?: 0
                    val bw = BW_RE.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    out.add(Variant(w, h, bw, line, resolveUrl(masterUrl, uri)))
                    i = j
                }
            }
            i++
        }
        return out
    }

    private fun resolveUrl(base: String, uri: String): String {
        if (uri.startsWith("http://") || uri.startsWith("https://")) return uri
        val u = runCatching { java.net.URI(base) }.getOrNull() ?: return uri
        val origin = "${u.scheme}://${u.authority}"
        if (uri.startsWith("/")) return origin + uri
        val path = u.path.orEmpty()
        val dir = path.substringBeforeLast('/', "")
        return "$origin$dir/$uri"
    }

    // -- Cifrario Movy (porting fedele di movy.js: mvm1 + uHash/rotr) ----------

    private class CipherState {
        val S = IntArray(61)
        val isSet = BooleanArray(61)
        var acc: Int = 0
    }

    private fun uHash(eIn: Int): Int {
        var e = eIn
        e = e xor (e ushr 16)
        e *= 0x85ebca6b.toInt()
        e = e xor (e ushr 13)
        e *= 0xc2b2ae35.toInt()
        return e xor (e ushr 16)
    }

    private fun rotl(e: Int, tIn: Int): Int {
        val t = tIn and 31
        return if (t == 0) e else (e shl t) or (e ushr (32 - t))
    }

    private fun initKey(seed: String, mediaId: Int): CipherState {
        val st = CipherState()
        var h = 0x811c9dc5.toInt()
        for (ch in seed) {
            h = (h xor ch.code) * 0x1000193
        }
        var i = uHash(uHash(h) xor uHash(mediaId xor 0x9e3779b9.toInt()))
        for (e in 0 until 8) {
            val t = (i.toUInt() % 61u).toInt()
            i = rotl(i + 0x9e3779b9.toInt(), 7 + (7 and e))
            st.S[t] = i xor uHash(i)
            st.isSet[t] = true
            i = uHash(i + t)
        }
        st.acc = uHash(0xa5a5a5a5.toInt() xor i)
        return st
    }

    private fun nextWord(st: CipherState, t: Int): Int {
        val idx = (st.acc.toUInt() % 61u).toInt()
        val inBounds = if (st.isSet[idx]) -1 else 0
        val sv = st.S[idx] xor (0x9e3779b9.toInt() * (t + 1))
        val c = (st.acc xor sv) or (st.acc and sv and inBounds)
        val mixed = rotl(c + st.acc, idx) xor rotl(st.acc, idx * 7)
        val acc = uHash(mixed + 0x9e3779b9.toInt())
        st.S[idx] = acc
        st.isSet[idx] = true
        st.acc = acc
        return acc
    }

    fun decrypt(encB64: String, seed: String, mediaId: Int): String {
        val norm = encB64.trim()
            .replace('-', '+').replace('_', '/')
            .replace(Regex("[^A-Za-z0-9+/]"), "")
        val padded = norm + "=".repeat((4 - norm.length % 4) % 4)
        val raw = Base64.decode(padded, Base64.DEFAULT)
        val st = initKey(seed, mediaId)
        val out = ByteArray(raw.size)
        var i = 0
        var r = 0
        while (i < raw.size) {
            val w = nextWord(st, r++)
            for (b in 0 until 4) {
                if (i >= raw.size) break
                out[i] = (raw[i].toInt() xor ((w ushr (8 * b)) and 0xff)).toByte()
                i++
            }
        }
        if (out.size < 4 || out[0] != 109.toByte() || out[1] != 118.toByte() ||
            out[2] != 109.toByte() || out[3] != 49.toByte()
        ) throw IllegalStateException("Movy payload magic mismatch")
        return String(out, 4, out.size - 4, Charsets.UTF_8)
    }
}
