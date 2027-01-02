package com.scviewer.fire.download

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import com.scviewer.fire.data.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Coda download offline, condivisa da telefono e TV.
 *
 * Un solo download attivo alla volta (i segmenti di un titolo usano già 4
 * connessioni); gli altri restano QUEUED. Lo stato è persistito da
 * [DownloadStore] e riemesso alla UI via [state]. Il lavoro gira nello scope
 * dell'oggetto, che sopravvive all'Activity; [DownloadService] lo tiene in
 * foreground quando l'app non è visibile.
 */
object DownloadManager {

    data class Request(
        val titleId: Int,
        val season: Int,
        val episode: Int,
        val episodeId: Int,
        val title: String,
        val episodeTitle: String,
        val posterUrl: String,
        val type: String,
        val slug: String,
        val masterUrl: String,
        val referer: String,
        val tmdbId: Int = 0,
        val imdbId: String = "",
        val year: Int = 0,
        val useMovy: Boolean = true
    )

    private const val TAG = "DownloadManager"

    private lateinit var appContext: Context
    private val store: DownloadStore get() = DownloadStore.get(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<List<DownloadEntry>>(emptyList())
    val state: StateFlow<List<DownloadEntry>> = _state.asStateFlow()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
        .dns(com.scviewer.fire.network.LocalDohProxy.dns)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .build()
    }

    private var worker: Job? = null
    private var currentJob: Job? = null
    @Volatile private var currentId: String? = null
    @Volatile private var lastEmit = 0L

    @Synchronized
    fun init(context: Context) {
        if (this::appContext.isInitialized) return
        appContext = context.applicationContext
        val loaded = store.read().map {
            // Un download interrotto dalla morte del processo torna in coda.
            if (it.status == DownloadEntry.STATUS_DOWNLOADING) it.copy(status = DownloadEntry.STATUS_QUEUED)
            else it
        }
        _state.value = loaded
        store.write(loaded)
    }

    fun snapshot(): List<DownloadEntry> = _state.value

    fun find(id: String): DownloadEntry? = _state.value.firstOrNull { it.id == id }

    fun localMaster(id: String): File? =
        store.masterFile(id).takeIf { it.exists() && it.length() > 0 }

    @Synchronized
    fun enqueue(request: Request): DownloadEntry {
        val id = DownloadEntry.idFor(request.titleId, request.season, request.episode)
        val now = System.currentTimeMillis()
        val existing = _state.value.firstOrNull { it.id == id }
        val entry = DownloadEntry(
            id = id,
            titleId = request.titleId,
            season = if (request.season <= 0) 1 else request.season,
            episode = if (request.episode <= 0) 1 else request.episode,
            episodeId = request.episodeId,
            title = request.title,
            episodeTitle = request.episodeTitle,
            posterUrl = request.posterUrl,
            type = request.type,
            slug = request.slug,
            status = DownloadEntry.STATUS_QUEUED,
            progress = if (existing != null && existing.status == DownloadEntry.STATUS_COMPLETED) 100 else 0,
            createdAt = existing?.createdAt ?: now,
            updatedAt = now,
            masterUrl = request.masterUrl,
            referer = request.referer,
            tmdbId = request.tmdbId,
            imdbId = request.imdbId,
            year = request.year,
            useMovy = request.useMovy
        )
        val list = (_state.value.filterNot { it.id == id } + entry)
            .sortedByDescending { it.createdAt }
        _state.value = list
        store.write(list)
        ensureWorker()
        Log.i(TAG, "in coda $id (${entry.displayName()})")
        return entry
    }

    @Synchronized
    fun cancel(id: String) {
        val e = find(id) ?: return
        if (currentId == id) currentJob?.cancel()
        update(id) {
            if (it.status == DownloadEntry.STATUS_COMPLETED) it
            else it.copy(status = DownloadEntry.STATUS_CANCELED, updatedAt = System.currentTimeMillis())
        }
        Log.i(TAG, "annullato $id")
    }

    @Synchronized
    fun delete(id: String) {
        if (currentId == id) {
            currentId = null
            currentJob?.cancel()
        }
        val list = _state.value.filterNot { it.id == id }
        _state.value = list
        store.write(list)
        store.deleteFiles(id)
        Log.i(TAG, "eliminato $id")
    }

    /** Rilancia la coda (chiamato dal service o all'avvio dell'app). */
    fun resume() {
        ensureWorker()
    }

    @Synchronized
    private fun ensureWorker() {
        if (worker?.isActive == true) return
        worker = scope.launch {
            while (true) {
                val next = _state.value
                    .filter { it.status == DownloadEntry.STATUS_QUEUED }
                    .minByOrNull { it.createdAt } ?: break
                runEntry(next.id)
            }
            worker = null
            // Un enqueue può essere arrivato mentre il worker stava uscendo.
            if (_state.value.any { it.status == DownloadEntry.STATUS_QUEUED }) ensureWorker()
        }
    }

    private suspend fun runEntry(id: String) {
        val entry = find(id) ?: return
        if (entry.status != DownloadEntry.STATUS_QUEUED) return
        if (entry.masterUrl.isBlank()) {
            update(id) {
                it.copy(
                    status = DownloadEntry.STATUS_FAILED,
                    error = "Dominio non risolto: riprova dall'app",
                    updatedAt = System.currentTimeMillis()
                )
            }
            return
        }
        currentId = id
        update(id) {
            it.copy(
                status = DownloadEntry.STATUS_DOWNLOADING,
                progress = 0,
                error = "",
                updatedAt = System.currentTimeMillis()
            )
        }
        val job = scope.launch {
            try {
                val referer = entry.referer.takeIf { it.isNotBlank() }
                    ?: entry.masterUrl.let {
                        runCatching { java.net.URI(it).let { u -> "${u.scheme}://${u.host}/" } }
                            .getOrDefault("")
                    }
                val downloader = HlsDownloader(
                    client = client,
                    referer = referer.ifBlank { "https://vixcloud.cc/" },
                    cookieFor = { url -> runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull() },
                    onProgress = { done, total, bytes, quality ->
                        val pct = if (total > 0) (done * 100 / total).coerceIn(0, 99) else 0
                        update(id, throttled = true) {
                            it.copy(
                                status = DownloadEntry.STATUS_DOWNLOADING,
                                progress = pct,
                                segmentsDone = done,
                                segmentsTotal = total,
                                downloadedBytes = bytes,
                                quality = quality,
                                updatedAt = System.currentTimeMillis()
                            )
                        }
                    },
                    isCanceled = {
                        currentId != id ||
                            find(id)?.status == DownloadEntry.STATUS_CANCELED
                    }
                )
                val dir = store.dirFor(id)
                val movyFhd = entry.useMovy && SettingsStore.getMovyFhdEnabled(appContext)
                val movyReq = if (movyFhd && entry.tmdbId > 0) {
                    com.scviewer.fire.network.MovyResolver.PlaybackRequest(
                        tmdbId = entry.tmdbId,
                        title = entry.title,
                        year = entry.year,
                        imdbId = entry.imdbId,
                        isTv = entry.type == "tv",
                        season = entry.season,
                        episode = entry.episode
                    )
                } else null
                val syncKey = com.scviewer.fire.network.SyncOffsetStore.keyFor(
                    entry.tmdbId,
                    entry.type == "tv",
                    entry.season,
                    entry.episode
                )
                val result = downloader.download(
                    masterUrl = entry.masterUrl,
                    dir = dir,
                    maxHeight = SettingsStore.qualityCapHeight(appContext),
                    movyRequest = movyReq,
                    syncKey = syncKey
                )
                val size = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                update(id) {
                    it.copy(
                        status = DownloadEntry.STATUS_COMPLETED,
                        progress = 100,
                        downloadedBytes = size,
                        totalBytes = size,
                        segmentsDone = it.segmentsTotal,
                        quality = result.quality,
                        syncMode = result.syncMode,
                        syncOffsetSec = result.syncOffsetSec,
                        syncKey = result.syncKey,
                        error = "",
                        updatedAt = System.currentTimeMillis()
                    )
                }
                Log.i(
                    TAG,
                    "completato $id → ${result.masterPath} (${result.quality}, mode=${result.syncMode.ifBlank { "sc" }}, offset=${"%.3f".format(result.syncOffsetSec)}s, $size byte)"
                )
            } catch (t: Throwable) {
                val canceled = find(id)?.status == DownloadEntry.STATUS_CANCELED ||
                    (t is kotlinx.coroutines.CancellationException)
                update(id) {
                    if (it.status == DownloadEntry.STATUS_COMPLETED) it
                    else it.copy(
                        status = if (canceled) DownloadEntry.STATUS_CANCELED else DownloadEntry.STATUS_FAILED,
                        error = if (canceled) "" else (t.message ?: "Errore download"),
                        updatedAt = System.currentTimeMillis()
                    )
                }
                if (!canceled) Log.w(TAG, "download $id fallito", t)
            } finally {
                currentId = null
            }
        }
        currentJob = job
        job.join()
    }

    /**
     * Aggiorna una entry ed emette lo stato. Con [throttled] limita le
     * emissioni a ~2/s e i salvataggi su disco a ~5s per non stressare
     * WebView/JSON durante i segmenti.
     */
    @Synchronized
    private fun update(
        id: String,
        throttled: Boolean = false,
        transform: (DownloadEntry) -> DownloadEntry
    ) {
        val now = System.currentTimeMillis()
        val old = _state.value.firstOrNull { it.id == id } ?: return
        val new = transform(old)
        if (new == old) return
        val list = _state.value.map { if (it.id == id) new else it }
        if (!throttled || now - lastEmit >= 500L) {
            _state.value = list
            lastEmit = now
        }
        // Il file su disco va aggiornato meno spesso (ma sempre su stato
        // terminale o cambio di stato).
        if (!throttled || new.status != old.status || now - lastPersist >= 5_000L) {
            store.write(list)
            lastPersist = now
        }
    }

    @Volatile private var lastPersist = 0L
}
