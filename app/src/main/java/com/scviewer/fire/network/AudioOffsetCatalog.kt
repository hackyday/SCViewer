package com.scviewer.fire.network

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Remote, versioned catalogue of verified Movy-video ↔ StreamingCommunity-audio
 * offsets. The raw JSON is hosted alongside the SCViewer repository and is
 * refreshed on startup + with the domain refresh worker (30 minute cadence).
 *
 * Keys use SyncOffsetStore's stable TMDB convention:
 *   <tmdbId>:movie
 *   <tmdbId>:s<season>e<episode>
 *
 * A catalogue value wins over a per-device learned value. The JS matcher still
 * runs during playback and reports its measured value to the active player;
 * the remote value remains authoritative for the next playback until the
 * catalogue is updated.
 */
object AudioOffsetCatalog {
    private const val TAG = "AudioOffsetCatalog"
    private const val PREFS = "scv_audio_offset_catalog"
    private const val KEY_JSON = "catalog_json"
    private const val KEY_FETCHED_AT = "fetched_at"
    private const val URL_MAIN =
        "https://raw.githubusercontent.com/hackyday/SCViewer/main/audio-offsets/offsets.json"
    private const val URL_MASTER =
        "https://raw.githubusercontent.com/hackyday/SCViewer/master/audio-offsets/offsets.json"
    private const val MAX_OFFSET_SEC = 15.0
    private const val MIN_SCORE = 0.55

    data class Entry(
        val offsetSec: Double,
        val score: Double,
        val updatedAt: String = ""
    )

    @Volatile private var appContext: Context? = null
    @Volatile private var entries: Map<String, Entry> = emptyMap()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client by lazy {
        OkHttpClient.Builder()
            .dns(LocalDohProxy.dns)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        val cached = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_JSON, null)
        if (!cached.isNullOrBlank()) {
            val parsed = parse(cached)
            if (parsed != null) entries = parsed
        }
        Log.i(TAG, "catalog ready: ${entries.size} verified offsets")
    }

    /** Launch a non-blocking startup refresh; cached entries remain available. */
    fun refreshOnStartup() {
        scope.launch { refreshOnline() }
    }

    suspend fun refreshOnline(): Boolean = withContext(Dispatchers.IO) {
        val ctx = appContext ?: return@withContext false
        for (url in listOf(URL_MAIN, URL_MASTER)) {
            val body = runCatching {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", "SCViewer/1.0 (audio-offset-catalog)")
                    .header("Cache-Control", "no-cache")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) null else response.body?.string()
                }
            }.getOrNull() ?: continue

            val parsed = parse(body) ?: continue
            // Persist only a fully parseable catalogue; a 404/HTML error page
            // or malformed JSON must never wipe the last known good copy.
            entries = parsed
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_JSON, body)
                .putLong(KEY_FETCHED_AT, System.currentTimeMillis())
                .apply()
            Log.i(TAG, "updated from GitHub: ${parsed.size} verified offsets")
            return@withContext true
        }
        Log.w(TAG, "remote refresh failed; retaining ${entries.size} cached offsets")
        false
    }

    fun get(key: String): Double? = entries[key]?.offsetSec

    fun has(key: String): Boolean = entries.containsKey(key)

    fun score(key: String): Double? = entries[key]?.score

    fun snapshot(): Map<String, Entry> = entries.toMap()

    fun fetchedAt(): Long = appContext
        ?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        ?.getLong(KEY_FETCHED_AT, 0L) ?: 0L

    private fun parse(raw: String): Map<String, Entry>? = runCatching {
        val root = JSONObject(raw)
        val version = root.optInt("schema_version", 1)
        require(version == 1) { "unsupported schema_version=$version" }
        val jsonEntries = root.optJSONObject("entries")
            ?: throw IllegalArgumentException("missing entries object")
        val result = LinkedHashMap<String, Entry>()
        val keys = jsonEntries.keys()
        while (keys.hasNext()) {
            val key = keys.next().trim()
            if (!key.matches(Regex("\\d+:(movie|s\\d+e\\d+)"))) continue
            val value = jsonEntries.opt(key) ?: continue
            val offset: Double
            val score: Double
            val updatedAt: String
            if (value is JSONObject) {
                offset = value.optDouble("offset_sec", Double.NaN)
                score = value.optDouble("score", 1.0)
                updatedAt = value.optString("updated_at", "")
            } else {
                // A plain number means a manually verified value.
                offset = value.toString().toDoubleOrNull() ?: Double.NaN
                score = 1.0
                updatedAt = ""
            }
            if (!offset.isFinite() || abs(offset) > MAX_OFFSET_SEC) continue
            if (!score.isFinite() || score < MIN_SCORE || score > 1.0) continue
            result[key] = Entry(offset, score, updatedAt)
        }
        result
    }.getOrNull()
}
