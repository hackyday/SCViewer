package com.scviewer.fire.work

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.scviewer.fire.BuildConfig
import com.scviewer.fire.cast.DeviceProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Telemetria anonima via PostHog EU (/capture/).
 *
 * - Usa solo un UUID casuale locale (nessun dato personale, nessuna email,
 *   nessun seriale dispositivo).
 * - PostHog ricava automaticamente Paese e Regione dall'IP della richiesta
 *   lato server ($geoip_country_name / $geoip_subdivision_1_name).
 * - La API key è letta da BuildConfig.POSTHOG_API_KEY (iniettata da
 *   local.properties o variabile d'ambiente, mai committata nel repo).
 *   Se vuota, tutte le chiamate sono no-op.
 */
object TelemetryManager {

    private const val ENDPOINT = "https://eu.i.posthog.com/capture/"
    private const val PREFS_NAME = "scviewer_telemetry"
    private const val KEY_DISTINCT_ID = "distinct_id"
    private const val HEARTBEAT_INTERVAL_MS = 3 * 60_000L

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val startedActivities = AtomicInteger(0)

    private val client by lazy {
        OkHttpClient.Builder()
        .dns(com.scviewer.fire.network.LocalDohProxy.dns)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    @Volatile private var appContext: Context? = null
    @Volatile private var sessionOpenSent = false

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (startedActivities.get() > 0) {
                appContext?.let { sendEvent(it, "app_heartbeat") }
                mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    fun init(app: Application) {
        if (BuildConfig.POSTHOG_API_KEY.isBlank()) return
        appContext = app.applicationContext

        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                val count = startedActivities.incrementAndGet()
                if (count == 1) {
                    val ctx = activity.applicationContext
                    if (!sessionOpenSent) {
                        sessionOpenSent = true
                        sendEvent(ctx, "app_open")
                    } else {
                        sendEvent(ctx, "app_foreground")
                    }
                    mainHandler.removeCallbacks(heartbeatRunnable)
                    mainHandler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
                }
            }

            override fun onActivityStopped(activity: Activity) {
                val count = startedActivities.decrementAndGet().coerceAtLeast(0)
                if (count == 0) {
                    mainHandler.removeCallbacks(heartbeatRunnable)
                }
            }

            override fun onActivityCreated(a: Activity, b: Bundle?) = Unit
            override fun onActivityResumed(a: Activity) = Unit
            override fun onActivityPaused(a: Activity) = Unit
            override fun onActivitySaveInstanceState(a: Activity, out: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) = Unit
        })
    }

    private fun getOrCreateDistinctId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DISTINCT_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DISTINCT_ID, created).apply()
        return created
    }

    /**
     * User-initiated player report. The offset is the value active in the
     * player at click time (not merely the last value stored on disk).
     * Returns false only when PostHog is not configured; sending is async.
     */
    fun reportAudioOutOfSync(
        context: Context,
        titleId: Int,
        tmdbId: Int,
        title: String,
        mediaType: String,
        season: Int,
        episode: Int,
        syncKey: String,
        offsetUsedSec: Double?,
        offsetSource: String
    ): Boolean {
        if (BuildConfig.POSTHOG_API_KEY.isBlank()) return false
        val extra = JSONObject().apply {
            put("report_type", "audio_out_of_sync")
            put("title_id", titleId)
            put("tmdb_id", tmdbId)
            put("title", title)
            put("media_type", mediaType)
            put("season", season)
            put("episode", episode)
            put("sync_key", syncKey)
            put("offset_known", offsetUsedSec != null)
            put("offset_used_sec", offsetUsedSec ?: JSONObject.NULL)
            put("offset_source", offsetSource)
        }
        sendEvent(context.applicationContext, "audio_out_of_sync_report", extra)
        return true
    }

    /** Segnalazione utente (problema o richiesta funzionalità) → PostHog. */
    fun reportFeedback(context: Context, kind: String, message: String): Boolean {
        if (BuildConfig.POSTHOG_API_KEY.isBlank()) return false
        val text = message.trim().take(4000)
        if (text.isBlank()) return false
        val extra = JSONObject().apply {
            put("feedback_type", if (kind == "feature" || kind == "idea") "feature" else "bug")
            put("message", text)
        }
        sendEvent(context.applicationContext, "feedback_report", extra)
        return true
    }

    private fun sendEvent(
        context: Context,
        eventName: String,
        extraProperties: JSONObject? = null
    ) {
        val apiKey = BuildConfig.POSTHOG_API_KEY
        if (apiKey.isBlank()) return

        ioScope.launch {
            runCatching {
                val distinctId = getOrCreateDistinctId(context)
                val deviceType = if (DeviceProfile.isPhone(context)) "phone" else "tv"
                val props = JSONObject().apply {
                    put("device_profile", deviceType)
                    put("app_version", BuildConfig.VERSION_NAME)
                    put("version_code", BuildConfig.VERSION_CODE)
                    if (extraProperties != null) {
                        val keys = extraProperties.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            put(key, extraProperties.opt(key))
                        }
                    }
                }
                val payload = JSONObject().apply {
                    put("api_key", apiKey)
                    put("event", eventName)
                    put("distinct_id", distinctId)
                    put("properties", props)
                }
                val req = Request.Builder()
                    .url(ENDPOINT)
                    .post(payload.toString().toRequestBody(JSON_MEDIA))
                    .build()
                client.newCall(req).execute().close()
            }
        }
    }
}
