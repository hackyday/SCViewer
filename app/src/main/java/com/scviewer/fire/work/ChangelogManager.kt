package com.scviewer.fire.work

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.method.ScrollingMovementMethod
import android.util.TypedValue
import android.widget.ScrollView
import android.widget.TextView
import com.scviewer.fire.BuildConfig
import com.scviewer.fire.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Popup "Cosa c'è di nuovo" (whats-new) alla PRIMA apertura di ogni nuova
 * versione: dopo un aggiornamento, il primo avvio mostra la DESCRIZIONE
 * della release GitHub (il body è il changelog).
 *
 * Come funziona:
 *  - gate su prefs "scviewer_updates" / chiave "changelog_shown_version":
 *    se coincide con BuildConfig.VERSION_NAME il popup è già stato visto —
 *    uscita immediata, ZERO richieste di rete per tutta la vita di questa
 *    versione (il check qui sotto parte solo al primo avvio dopo l'update);
 *  - GET /releases/latest (stesso client/DoH di UpdateManager): la release
 *    latest DEVE coincidere con la versione INSTALLATA — se latest è più
 *    nuova l'utente deve ancora aggiornare (mostrare il changelog della
 *    versione futura sarebbe un spoiler), se è più vecchia è una build
 *    di sviluppo: in entrambi i casi silenzio e nessuna marcatura, così
 *    il popup riparte quando la versione installata torna ad essere l'ultima;
 *  - fetch riuscito e versione coincidente → dialog (stile SCOverlay come
 *    i dialog lingua, focus D-pad safe) e marcatura IMMEDIATA alla show
 *    (re-show in un ipotetico crash prima del dismiss è meglio di mai-show);
 *    fetch fallito → silenzio e retry al prossimo avvio (nessuna marcatura).
 *
 * Chiamato da SctvActivity (interfaccia TV) e MainActivity (modalità sito)
 * a onCreate, DOPO checkForUpdates: il gate evita doppi popup se il processo
 * passa da un'interfaccia all'altra nella stessa sessione.
 */
object ChangelogManager {

    private data class LatestRelease(val tag: String, val name: String?, val body: String?)

    /** Stesso file di UpdateManager: una sola area di stato per le release. */
    private const val PREFS = "scviewer_updates"
    private const val KEY_SHOWN = "changelog_shown_version"

    /** Scope proprio: la fetch sopravvive alla distruzione dell'activity. */
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val uiHandler = Handler(Looper.getMainLooper())

    /** Da chiamare a onCreate/onStart di ciascuna interfaccia (TV + sito). */
    fun maybeShow(activity: Activity) {
        val prefs = activity.getSharedPreferences(PREFS, Activity.MODE_PRIVATE)
        if (prefs.getString(KEY_SHOWN, null) == BuildConfig.VERSION_NAME) return
        ioScope.launch {
            val rel = fetchLatest() ?: return@launch
            // Il popup describe SOLO la versione appena installata: latest
            // deve coincidere con l'installata (vedi doc classe).
            if (numsOf(rel.tag) != numsOf("v" + BuildConfig.VERSION_NAME)) return@launch
            uiHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                show(activity, rel)
                prefs.edit()
                    .putString(KEY_SHOWN, BuildConfig.VERSION_NAME)
                    .apply()
            }
        }
    }

    /** GET /releases/latest → tag_name + name + body (null se la fetch
     *  fallisce; silent, come UpdateManager). */
    private fun fetchLatest(): LatestRelease? {
        return runCatching {
            val client = okhttp3.OkHttpClient.Builder()
                .dns(com.scviewer.fire.network.LocalDohProxy.dns)
                .callTimeout(10, java.util.concurrent.TimeUnit.SECONDS).build()
            client.newCall(
                okhttp3.Request.Builder()
                    .url("https://api.github.com/repos/hackyday/SCViewer/releases/latest")
                    .header("Accept", "application/vnd.github+json")
                    .build()
            ).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string() ?: return@use null
                val json = org.json.JSONObject(body)
                val tag = json.optString("tag_name").ifBlank { null } ?: return@use null
                LatestRelease(
                    tag = tag,
                    name = json.optString("name").ifBlank { null },
                    body = json.optString("body").ifBlank { null }
                )
            }
        }.getOrNull()
    }

    /** Dialog "Cosa c'è di nuovo": titolo = release (o versione), testo =
     *  body della release ripulito dal markdown, scrollabile, un solo OK. */
    private fun show(activity: Activity, rel: LatestRelease) {
        val density = activity.resources.displayMetrics.density
        val title = if (rel.name.isNullOrBlank()) {
            activity.getString(R.string.changelog_title, BuildConfig.VERSION_NAME)
        } else rel.name

        val text = TextView(activity).apply {
            text = stripMarkdown(rel.body ?: "")
            textSize = 15f
            setTextColor(0xFFF5F7FA.toInt())
            setLineSpacing(3f * density, 1f)
            movementMethod = ScrollingMovementMethod()
            val pad = (20 * density).toInt()
            setPadding(pad, (8 * density).toInt(), pad, (4 * density).toInt())
        }
        val scroll = ScrollView(activity).apply { addView(text) }

        AlertDialog.Builder(activity, R.style.SCOverlay)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton(R.string.changelog_ok, null)
            .show()
    }

    /** Markdown leggero → testo leggibile in TextView: heading # → maiuscolo,
     *  bold/italic/code inline → testo nudo, link [t](u) → t, bullet → •. */
    private fun stripMarkdown(md: String): String {
        val out = StringBuilder()
        md.lineSequence().forEach { raw ->
            var line = raw
                .replace(Regex("^\\s*#{1,6}\\s*"), "")
                .replace(Regex("\\[([^\\]]+)]\\(([^)]+)\\)"), "$1")
                .replace("**", "")
                .replace("__", "")
                .replace(Regex("`([^`]*)`"), "$1")
            if (line.trimStart().startsWith("- ")) {
                line = line.replaceFirst("- ", "• ")
            } else if (line.trimStart().startsWith("* ")) {
                line = line.replaceFirst("* ", "• ")
            }
            out.appendLine(line)
        }
        return out.toString().trim()
    }

    /** Peso numerico "vX.Y.Z" (estratto dopo l'ultimo "v", tollerante ai
     *  prefissi di canale): stessa semantica di UpdateManager.numsOf. */
    private fun numsOf(v: String): Long =
        v.substringAfterLast("v").split('.').let {
            (it.getOrNull(0)?.filter { c -> c.isDigit() }?.toLongOrNull() ?: 0L) * 1_000_000L +
                (it.getOrNull(1)?.filter { c -> c.isDigit() }?.toLongOrNull() ?: 0L) * 1_000L +
                (it.getOrNull(2)?.filter { c -> c.isDigit() }?.toLongOrNull() ?: 0L)
        }
}
