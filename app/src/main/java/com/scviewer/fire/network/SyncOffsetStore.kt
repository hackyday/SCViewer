package com.scviewer.fire.network

import android.content.Context
import android.util.Log
import kotlin.math.abs

/**
 * Persistenza condivisa degli offset audio (Movy video ↔ SC audio ITA).
 *
 * Condivisa tra streaming ([com.scviewer.fire.web.JsInterface] /
 * `player_bridge.js`) e download offline ([com.scviewer.fire.download.DownloadManager]
 * / [com.scviewer.fire.player.OfflinePlayerActivity]).
 */
object SyncOffsetStore {

    private const val TAG = "SyncOffsetStore"
    private const val PREFS = "scv_sync_offsets"
    private const val MAX_OFFSET_SEC = 15.0

    @Volatile private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun keyFor(tmdbId: Int, isTv: Boolean, season: Int, episode: Int): String {
        if (tmdbId <= 0) return ""
        return if (isTv) "$tmdbId:s${season.coerceAtLeast(1)}e${episode.coerceAtLeast(1)}"
        else "$tmdbId:movie"
    }

    fun get(key: String, context: Context? = appContext): Double? {
        if (key.isBlank()) return null
        val ctx = context?.applicationContext ?: return null
        // Published catalogue is authoritative; device-learned values are fallback.
        AudioOffsetCatalog.get(key)?.let { return it }
        return getLocal(key, ctx)
    }

    fun getLocal(key: String, context: Context? = appContext): Double? {
        if (key.isBlank()) return null
        val ctx = context?.applicationContext ?: return null
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key, null) ?: return null
        val v = raw.toDoubleOrNull() ?: return null
        return if (v.isFinite() && abs(v) <= MAX_OFFSET_SEC) v else null
    }

    fun sourceFor(key: String): String = when {
        AudioOffsetCatalog.has(key) -> "remote_catalog"
        getLocal(key) != null -> "device_cache"
        else -> "unknown"
    }

    fun put(key: String, offsetSec: Double, context: Context? = appContext) {
        if (key.isBlank() || !offsetSec.isFinite() || abs(offsetSec) > MAX_OFFSET_SEC) return
        val ctx = context?.applicationContext ?: return
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(key, offsetSec.toString())
            .apply()
        Log.i(TAG, "saved offset $key = ${"%.3f".format(offsetSec)}s")
    }
}
