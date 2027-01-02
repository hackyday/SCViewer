package com.scviewer.fire.download

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Un titolo/episodio scaricato o in coda. Persistito da [DownloadStore] in
 * filesDir/downloads.json; i file multimediali stanno in filesDir/downloads/<id>.
 */
@Serializable
data class DownloadEntry(
    val id: String,
    val titleId: Int,
    val season: Int,
    val episode: Int,
    val episodeId: Int = 0,
    val title: String,
    val episodeTitle: String = "",
    val posterUrl: String = "",
    val type: String = "movie",
    /** Filesystem-safe slug per la watch url salvata nei record di progresso. */
    val slug: String = "",
    val status: String = STATUS_QUEUED,
    /** 0..100 */
    val progress: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val segmentsDone: Int = 0,
    val segmentsTotal: Int = 0,
    val quality: String = "",
    val error: String = "",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    /** Master HLS risolta (token ~60gg). Vuota finché non viene risolta. */
    val masterUrl: String = "",
    /** Referer originario della watch/embed, necessario per playlist e segmenti protetti. */
    val referer: String = "",
    /** Metadati per combinare video 1080p/4K Movy + audio ITA SC anche offline. */
    val tmdbId: Int = 0,
    val imdbId: String = "",
    val year: Int = 0,
    val useMovy: Boolean = true,
    /** "" (SC standard) oppure "movy_sc" (dual-stream sincronizzato). */
    val syncMode: String = "",
    val syncOffsetSec: Double = 0.0,
    val syncKey: String = ""
) {
    val isActive: Boolean get() = status == STATUS_QUEUED || status == STATUS_DOWNLOADING
    val isPlayable: Boolean get() = status == STATUS_COMPLETED

    fun seasonEpisodeTag(): String =
        if (type == "tv") "S${season}E$episode" else ""

    fun displayName(): String = buildString {
        append(title)
        val tag = seasonEpisodeTag()
        if (tag.isNotBlank()) append(" · ").append(tag)
        if (episodeTitle.isNotBlank()) append(" · ").append(episodeTitle)
    }

    companion object {
        const val STATUS_QUEUED = "queued"
        const val STATUS_DOWNLOADING = "downloading"
        const val STATUS_COMPLETED = "completed"
        const val STATUS_FAILED = "failed"
        const val STATUS_CANCELED = "canceled"

        fun idFor(titleId: Int, season: Int, episode: Int): String =
            "d_${titleId}_${if (season <= 0) 1 else season}_${if (episode <= 0) 1 else episode}"
    }
}

/**
 * Persistenza della coda/elenco download. File singolo (non per profilo): i
 * file scaricati sono condivisi, i record di avanzamento restano per profilo.
 */
class DownloadStore private constructor(context: Context) {

    private val file = File(context.filesDir, FILE_NAME)
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }
    private val serializer = ListSerializer(DownloadEntry.serializer())

    @Synchronized
    fun read(): List<DownloadEntry> = runCatching {
        if (!file.exists()) return emptyList()
        val text = file.readText()
        if (text.isBlank()) emptyList()
        else json.decodeFromString(serializer, text)
    }.getOrDefault(emptyList())

    @Synchronized
    fun write(entries: List<DownloadEntry>) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(json.encodeToString(serializer, entries))
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        }
    }

    /** Cartella dei file di un download (creata se assente). */
    fun dirFor(id: String): File =
        File(File(file.parentFile, DIR_NAME), id).also { it.mkdirs() }

    fun masterFile(id: String): File = File(dirFor(id), MASTER_NAME)

    fun deleteFiles(id: String) {
        runCatching { dirFor(id).deleteRecursively() }
    }

    companion object {
        private const val FILE_NAME = "downloads.json"
        private const val DIR_NAME = "downloads"
        private const val MASTER_NAME = "master.m3u8"

        @Volatile private var INSTANCE: DownloadStore? = null
        fun get(context: Context): DownloadStore =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: DownloadStore(context.applicationContext).also { INSTANCE = it }
            }
    }
}
