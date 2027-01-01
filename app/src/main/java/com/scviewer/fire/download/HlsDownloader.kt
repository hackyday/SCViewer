package com.scviewer.fire.download

import android.util.Log
import com.scviewer.fire.network.HlsRewriter
import com.scviewer.fire.network.MovyResolver
import com.scviewer.fire.network.SyncOffsetStore
import com.scviewer.fire.network.VixEdgeFallback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Downloader HLS per l'offline.
 *
 * - Quando Movy è abilitato e offre una risoluzione migliore di
 *   StreamingCommunity (stessa logica di [HlsRewriter]), scarica il video
 *   1080p/4K da Movy (`video/`) e la traccia audio ITA da SC (`audio/`),
 *   calcola/riusa l'offset intro ([SyncOffsetStore] / [AudioSyncMatcher]) e
 *   salva `sync.json` così [com.scviewer.fire.player.OfflinePlayerActivity]
 *   riproduce i due stream perfettamente sincronizzati.
 * - Altrimenti scarica lo stream SC standard (max 720p free), comunque
 *   protetto dal failover automatico degli edge `*.vix-content.net`
 *   ([VixEdgeFallback]) per evitare errori HTTP 500 come su Iron Man.
 */
class HlsDownloader(
    private val client: OkHttpClient,
    private val referer: String,
    private val cookieFor: (String) -> String?,
    private val onProgress: suspend (done: Int, total: Int, bytes: Long, quality: String) -> Unit,
    private val isCanceled: () -> Boolean
) {

    data class DownloadResult(
        val masterPath: String,
        val quality: String,
        val syncMode: String = "",
        val syncOffsetSec: Double = 0.0,
        val syncKey: String = ""
    )

    private data class Variant(val infLine: String, val uri: String, val height: Int, val bandwidth: Long)
    private data class AudioTrack(val attrs: Map<String, String>, val uri: String?)
    private data class Segment(val url: String, val fileName: String)
    private data class Extra(val url: String, val fileName: String)
    private data class MediaPlan(val lines: List<String>, val segments: List<Segment>, val extras: List<Extra>)

    /**
     * @return [DownloadResult] con il path del master locale e gli eventuali
     *         metadati di sincronizzazione Movy+SC. Lancia IOException in caso
     *         di errore.
     */
    suspend fun download(
        masterUrl: String,
        dir: File,
        maxHeight: Int,
        movyRequest: MovyResolver.PlaybackRequest? = null,
        syncKey: String = ""
    ): DownloadResult = withContext(Dispatchers.IO) {
        dir.mkdirs()
        val cap = if (maxHeight <= 0) 1080 else maxHeight
        val masterText = fetchText(masterUrl, "master", referer, useCookies = true)
        val scVariants = parseVariants(masterText)
        if (scVariants.isEmpty()) throw IOException("Master HLS senza varianti")

        val scBestHeight = scVariants.maxOfOrNull { it.height } ?: 0

        // Prova a combinare video 1080p/4K Movy + audio ITA StreamingCommunity.
        // FALLBACK (D3): se il percorso Movy fallisce DOPO l'inizio (CDN Movy
        // che rifiuta OkHttp, API che cambia, referer scaduto), PRIMA l'intero
        // download abortiva anche quando lo stream SC 720p funzionava — ora
        // l'errore degrada a "Movy non disponibile" e si prosegue con SC.
        if (movyRequest != null) {
            val combined = try {
                tryDownloadMovyCombined(
                    scMasterUrl = masterUrl,
                    scMasterText = masterText,
                    scBestHeight = scBestHeight,
                    movyRequest = movyRequest,
                    syncKey = syncKey,
                    dir = dir,
                    cap = cap
                )
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException || isCanceled() || t.message == "Annullato") throw t
                Log.w(TAG, "percorso Movy fallito a metà → fallback SC standard", t)
                null
            }
            if (combined != null) return@withContext combined
        }

        // Fallback/standard: scarica lo stream SC (con failover edge vix-content.net).
        downloadStandardSc(masterUrl, masterText, scVariants, dir, cap)
    }

    // ------------------------------------------------------------- Movy + SC

    private suspend fun tryDownloadMovyCombined(
        scMasterUrl: String,
        scMasterText: String,
        scBestHeight: Int,
        movyRequest: MovyResolver.PlaybackRequest,
        syncKey: String,
        dir: File,
        cap: Int
    ): DownloadResult? {
        val movy = runCatching { MovyResolver.resolve(movyRequest) }.getOrNull() ?: return null
        val bestMovy = movy.variants
            .filter { it.width > 0 && it.height in 1..cap }
            .maxByOrNull { it.height } ?: return null
        if (bestMovy.height <= scBestHeight) {
            Log.i(TAG, "Movy ${bestMovy.height}p non batte SC ${scBestHeight}p: uso SC")
            return null
        }

        val rawAudioUri = HlsRewriter.pickItalianAudioUri(scMasterText) ?: return null
        val audioPlaylistUrl = resolve(scMasterUrl, rawAudioUri)

        val videoText = runCatching {
            fetchText(bestMovy.url, "Movy video playlist", MOVY_REFERER, useCookies = false)
        }.onFailure {
            Log.w(TAG, "Movy video playlist fallita: ${it.message}")
        }.getOrNull() ?: return null
        if (videoText.contains("#EXT-X-STREAM-INF")) return null

        val rawAudioText = fetchText(audioPlaylistUrl, "audio playlist", referer, useCookies = true)
        val audioText = if (rawAudioText.contains("vix-content.net", ignoreCase = true)) {
            VixEdgeFallback.rewritePlaylistIfBroken(client, rawAudioText) { segUrl ->
                requestFor(segUrl, referer, useCookies = true).header("Range", "bytes=0-0").build()
            }
        } else rawAudioText

        val videoDir = File(dir, "video").also { it.mkdirs() }
        val audioDir = File(dir, "audio").also { it.mkdirs() }
        ensureSourceMarker(videoDir, "movy:${bestMovy.height}")
        ensureSourceMarker(audioDir, "sc:ita")

        val videoPlan = parseMedia(videoText, bestMovy.url, "seg")
        val audioPlan = parseMedia(audioText, audioPlaylistUrl, "aud")
        val total = videoPlan.segments.size + audioPlan.segments.size
        if (videoPlan.segments.isEmpty() || audioPlan.segments.isEmpty()) {
            throw IOException("Playlist Movy/SC senza segmenti")
        }

        val done = AtomicInteger(
            existingCount(videoDir, videoPlan.segments) + existingCount(audioDir, audioPlan.segments)
        )
        val bytes = AtomicLong(0L)
        val quality = "${bestMovy.height}p"
        val segmentErrors = AtomicInteger(0)
        onProgress(done.get(), total, 0L, quality)

        // Init segment / chiavi AES prima dei segmenti.
        videoPlan.extras.forEach { extra ->
            val n = downloadSegment(extra.url, File(videoDir, extra.fileName), MOVY_REFERER, useCookies = false, useEdgeFallback = false)
            if (n > 0) bytes.addAndGet(n)
        }
        audioPlan.extras.forEach { extra ->
            val n = downloadSegment(extra.url, File(audioDir, extra.fileName), referer, useCookies = true, useEdgeFallback = true)
            if (n > 0) bytes.addAndGet(n)
        }

        val semaphore = Semaphore(4)
        coroutineScope {
            videoPlan.segments.forEach { seg ->
                launch {
                    semaphore.withPermit {
                        if (isCanceled()) return@withPermit
                        val n = downloadSegment(seg.url, File(videoDir, seg.fileName), MOVY_REFERER, useCookies = false, useEdgeFallback = false, errorSink = segmentErrors, total = total)
                        if (n > 0) bytes.addAndGet(n)
                        onProgress(done.incrementAndGet(), total, bytes.get(), quality)
                    }
                }
            }
            audioPlan.segments.forEach { seg ->
                launch {
                    semaphore.withPermit {
                        if (isCanceled()) return@withPermit
                        val n = downloadSegment(seg.url, File(audioDir, seg.fileName), referer, useCookies = true, useEdgeFallback = true, errorSink = segmentErrors, total = total)
                        if (n > 0) bytes.addAndGet(n)
                        onProgress(done.incrementAndGet(), total, bytes.get(), quality)
                    }
                }
            }
        }
        if (isCanceled()) throw IOException("Annullato")
        checkSegmentErrors(segmentErrors.get(), total)

        writePlaylist(File(videoDir, "index.m3u8"), videoPlan.lines)
        writePlaylist(File(audioDir, "index.m3u8"), audioPlan.lines)

        // Riusa offset già salvato in streaming, altrimenti calcolalo offline
        // con MediaExtractor + MediaCodec sui primi ~30s scaricati.
        var offsetSec = SyncOffsetStore.get(syncKey)
        var score = if (offsetSec != null) 1.0 else 0.0
        if (offsetSec == null) {
            val matched = AudioSyncMatcher.computeOffset(videoDir, audioDir)
            if (matched != null) {
                offsetSec = matched.offsetSec
                score = matched.score
                if (syncKey.isNotBlank()) SyncOffsetStore.put(syncKey, offsetSec)
            }
        }
        val finalOffset = offsetSec ?: 0.0
        AudioSyncMatcher.writeSyncMeta(
            dir,
            AudioSyncMatcher.SyncMeta(
                mode = AudioSyncMatcher.MODE_MOVY_SC,
                offsetSec = finalOffset,
                score = score,
                syncKey = syncKey
            )
        )

        val localMaster = buildString {
            appendLine("#EXTM3U")
            append("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"Italian\",DEFAULT=YES,LANGUAGE=\"ita\",URI=\"audio/index.m3u8\"\n")
            val infLine = bestMovy.attrLine
                .replace(Regex(",?\\s*AUDIO=\"[^\"]*\""), "")
                .replace(Regex(",?\\s*SUBTITLES=\"[^\"]*\""), "")
            append(infLine).append(",AUDIO=\"audio\"").appendLine()
            appendLine("video/index.m3u8")
        }
        val masterFile = File(dir, "master.m3u8")
        tmpWrite(masterFile, localMaster)
        Log.i(
            TAG,
            "download Movy+SC completato: ${dir.name} ($quality, $total segmenti, offset=${"%.3f".format(finalOffset)}s)"
        )
        return DownloadResult(
            masterPath = masterFile.absolutePath,
            quality = quality,
            syncMode = AudioSyncMatcher.MODE_MOVY_SC,
            syncOffsetSec = finalOffset,
            syncKey = syncKey
        )
    }

    // ----------------------------------------------------------- SC standard

    private suspend fun downloadStandardSc(
        masterUrl: String,
        masterText: String,
        variants: List<Variant>,
        dir: File,
        cap: Int
    ): DownloadResult {
        val variant = pickVariant(variants, cap)
        val videoUrl = resolve(masterUrl, variant.uri)
        val rawVideoText = fetchText(videoUrl, "video playlist", referer, useCookies = true)
        if (rawVideoText.contains("#EXT-X-STREAM-INF")) throw IOException("Playlist annidata non supportata")
        val videoText = if (rawVideoText.contains("vix-content.net", ignoreCase = true)) {
            VixEdgeFallback.rewritePlaylistIfBroken(client, rawVideoText) { segUrl ->
                requestFor(segUrl, referer, useCookies = true).header("Range", "bytes=0-0").build()
            }
        } else rawVideoText

        val audio = pickAudio(masterText, variant.infLine)
        val audioPlaylistUrl = audio?.uri?.takeIf { it.isNotBlank() }?.let { resolve(masterUrl, it) }
        val rawAudioText = audioPlaylistUrl?.let { url ->
            fetchText(url, "audio playlist", referer, useCookies = true)
        }
        val audioText = rawAudioText?.let { txt ->
            if (txt.contains("vix-content.net", ignoreCase = true)) {
                VixEdgeFallback.rewritePlaylistIfBroken(client, txt) { segUrl ->
                    requestFor(segUrl, referer, useCookies = true).header("Range", "bytes=0-0").build()
                }
            } else txt
        }

        val videoDir = File(dir, "video").also { it.mkdirs() }
        val audioDir = File(dir, "audio").also { it.mkdirs() }
        ensureSourceMarker(videoDir, "sc:${variant.height}")
        ensureSourceMarker(audioDir, "sc:std")
        File(dir, AudioSyncMatcher.SYNC_FILE_NAME).delete()

        val videoPlan = parseMedia(videoText, videoUrl, "seg")
        val audioPlan = if (audioPlaylistUrl != null && audioText != null)
            parseMedia(audioText, audioPlaylistUrl, "aud") else null

        val total = videoPlan.segments.size + (audioPlan?.segments?.size ?: 0)
        if (total == 0) throw IOException("Playlist senza segmenti")

        val done = AtomicInteger(
            existingCount(videoDir, videoPlan.segments) +
                (audioPlan?.let { existingCount(audioDir, it.segments) } ?: 0)
        )
        val bytes = AtomicLong(0L)
        val quality = variant.height.takeIf { it > 0 }?.let { "${it}p" } ?: "auto"
        val segmentErrors = AtomicInteger(0)
        onProgress(done.get(), total, 0L, quality)

        videoPlan.extras.forEach { extra ->
            val n = downloadSegment(extra.url, File(videoDir, extra.fileName), referer, useCookies = true, useEdgeFallback = true)
            if (n > 0) bytes.addAndGet(n)
        }
        audioPlan?.extras?.forEach { extra ->
            val n = downloadSegment(extra.url, File(audioDir, extra.fileName), referer, useCookies = true, useEdgeFallback = true)
            if (n > 0) bytes.addAndGet(n)
        }

        val semaphore = Semaphore(4)
        coroutineScope {
            fun enqueue(targetDir: File, segments: List<Segment>) = segments.forEach { seg ->
                launch {
                    semaphore.withPermit {
                        if (isCanceled()) return@withPermit
                        val n = downloadSegment(seg.url, File(targetDir, seg.fileName), referer, useCookies = true, useEdgeFallback = true, errorSink = segmentErrors, total = total)
                        if (n > 0) bytes.addAndGet(n)
                        val d = done.incrementAndGet()
                        onProgress(d, total, bytes.get(), quality)
                    }
                }
            }
            enqueue(videoDir, videoPlan.segments)
            audioPlan?.let { enqueue(audioDir, it.segments) }
        }
        if (isCanceled()) throw IOException("Annullato")
        checkSegmentErrors(segmentErrors.get(), total)

        writePlaylist(File(videoDir, "index.m3u8"), videoPlan.lines)
        if (audioPlan != null) writePlaylist(File(audioDir, "index.m3u8"), audioPlan.lines)

        val localMaster = buildString {
            appendLine("#EXTM3U")
            if (audio != null && audioPlan != null) {
                val group = audio.attrs["GROUP-ID"] ?: "audio"
                val name = audio.attrs["NAME"] ?: group
                val lang = audio.attrs["LANGUAGE"]
                append("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"").append(group)
                    .append("\",NAME=\"").append(name).append("\",DEFAULT=YES")
                if (!lang.isNullOrBlank()) append(",LANGUAGE=\"").append(lang).append("\"")
                append(",URI=\"audio/index.m3u8\"\n")
            }
            var infLine = variant.infLine.replace(Regex(",SUBTITLES=\"[^\"]*\""), "")
            if (audio == null || audioPlan == null) {
                infLine = infLine.replace(Regex(",AUDIO=\"[^\"]*\""), "")
            }
            append(infLine)
            appendLine()
            appendLine("video/index.m3u8")
        }
        val masterFile = File(dir, "master.m3u8")
        tmpWrite(masterFile, localMaster)
        Log.i(TAG, "download SC completato: ${dir.name} ($quality, $total segmenti)")
        return DownloadResult(masterPath = masterFile.absolutePath, quality = quality)
    }

    // ------------------------------------------------------------------ parse

    private fun ensureSourceMarker(dir: File, marker: String) {
        val f = File(dir, ".source")
        val prev = if (f.exists()) runCatching { f.readText().trim() }.getOrNull() else null
        if (prev != null && prev != marker) {
            dir.listFiles()?.forEach { child ->
                if (child.name != ".source") child.deleteRecursively()
            }
        }
        runCatching { f.writeText(marker) }
    }

    private fun parseVariants(master: String): List<Variant> {
        val out = mutableListOf<Variant>()
        var inf: String? = null
        for (raw in master.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                inf = line
            } else if (line.isNotEmpty() && !line.startsWith("#") && inf != null) {
                val attrs = parseAttrs(inf)
                val height = Regex("(\\d{2,4})x(\\d{2,4})").find(attrs["RESOLUTION"].orEmpty())
                    ?.groupValues?.get(2)?.toIntOrNull() ?: 0
                out += Variant(inf, line, height, attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L)
                inf = null
            }
        }
        return out
    }

    private fun pickVariant(variants: List<Variant>, cap: Int): Variant {
        val under = variants.filter { it.height in 1..cap }
        return under.maxWithOrNull(compareBy<Variant> { it.height }.thenBy { it.bandwidth })
            ?: variants.minWithOrNull(compareBy<Variant> { it.height }.thenBy { it.bandwidth })
            ?: variants.first()
    }

    private fun pickAudio(master: String, variantInf: String): AudioTrack? {
        val group = parseAttrs(variantInf)["AUDIO"]
        val tracks = master.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("#EXT-X-MEDIA:") }
            .map { parseAttrs(it) }
            .filter { it["TYPE"] == "AUDIO" }
            .toList()
        if (tracks.isEmpty()) return null
        val inGroup = tracks.filter { group == null || it["GROUP-ID"] == group }
        val chosen = inGroup.firstOrNull {
            val lang = it["LANGUAGE"].orEmpty().lowercase()
            val name = it["NAME"].orEmpty().lowercase()
            lang == "ita" || lang == "it" || name == "italian" || name == "italiano"
        }
            ?: inGroup.firstOrNull { it["DEFAULT"] == "YES" && !it["URI"].isNullOrBlank() }
            ?: inGroup.firstOrNull { !it["URI"].isNullOrBlank() }
            ?: inGroup.firstOrNull()
            ?: return null
        return AudioTrack(chosen, chosen["URI"])
    }

    private fun parseMedia(text: String, playlistUrl: String, prefix: String): MediaPlan {
        val lines = mutableListOf<String>()
        val segments = mutableListOf<Segment>()
        val extras = mutableListOf<Extra>()
        var segIndex = 0
        var extraIndex = 0

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-KEY:") -> {
                    val attrs = parseAttrs(line)
                    val uri = attrs["URI"]
                    if (attrs["METHOD"] != "NONE" && !uri.isNullOrBlank()) {
                        val fileName = "key_${extraIndex++}.bin"
                        extras += Extra(resolve(playlistUrl, uri), fileName)
                        lines += line.replaceFirst(Regex("URI=\"[^\"]*\""), "URI=\"$fileName\"")
                    } else lines += line
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val attrs = parseAttrs(line)
                    val uri = attrs["URI"]
                    if (!uri.isNullOrBlank()) {
                        val fileName = "init_${extraIndex++}.mp4"
                        extras += Extra(resolve(playlistUrl, uri), fileName)
                        lines += line.replaceFirst(Regex("URI=\"[^\"]*\""), "URI=\"$fileName\"")
                    } else lines += line
                }
                line.isEmpty() || line.startsWith("#") -> lines += line
                else -> {
                    val url = resolve(playlistUrl, line)
                    val name = "${prefix}_%05d.%s".format(segIndex++, extOf(url))
                    segments += Segment(url, name)
                    lines += name
                }
            }
        }
        return MediaPlan(lines, segments, extras)
    }

    // ------------------------------------------------------------------- I/O

    private fun fetchText(url: String, what: String, reqReferer: String, useCookies: Boolean): String {
        val req = requestFor(url, reqReferer, useCookies).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("$what: HTTP ${resp.code}")
            return resp.body?.string() ?: throw IOException("$what: corpo vuoto")
        }
    }

    /** @return byte scaricati (0 se il file esiste già: resume). */
    private suspend fun downloadSegment(
        url: String,
        target: File,
        reqReferer: String,
        useCookies: Boolean,
        useEdgeFallback: Boolean,
        errorSink: AtomicInteger? = null,
        total: Int = 0
    ): Long {
        // RETRY con backoff (D2): un solo 403/429/timeout di un segmento prima
        // ABORTIVA l'intero download — i CDN limitano il traffico OkHttp in
        // raffica. 4 tentativi (0.6s/2s/5s): il resume mantiene i file già
        // scaricati, quindi un fallimento definitivo non perde lavoro.
        var last: Throwable? = null
        for (attempt in 1..SEGMENT_ATTEMPTS) {
            if (isCanceled()) throw IOException("Annullato")
            try {
                return downloadTo(url, target, reqReferer, useCookies, useEdgeFallback)
            } catch (t: Throwable) {
                if (t.message == "Annullato") throw t
                last = t
                Log.w(TAG, "download ${target.name} tent. $attempt/$SEGMENT_ATTEMPTS: ${t.message}")
                if (attempt < SEGMENT_ATTEMPTS) {
                    kotlinx.coroutines.delay(SEGMENT_BACKOFF_MS[attempt - 1])
                }
            }
        }
        if (errorSink != null) {
            // Tolleranza: si prosegue (resume mantiene i file ok) e si decide
            // alla fine con checkSegmentErrors.
            errorSink.incrementAndGet()
            Log.w(TAG, "segmento ${target.name} PERSO dopo $SEGMENT_ATTEMPTS tentativi (${last?.message})")
            return 0
        }
        throw last ?: IOException("download fallito (${target.name})")
    }

    /** Tolleranza segmenti persi: oltre la soglia il download FALLA (il
     *  resume mantiene comunque i segmenti scaricati). Una manciata di gap
     *  in un film da ~600 segmenti è preferibile a ripartire da zero. */
    private fun checkSegmentErrors(errors: Int, total: Int) {
        if (errors <= 0) return
        val tolerance = minOf(5, maxOf(1, total / 200))
        if (errors > tolerance) {
            throw IOException("$errors segmenti non scaricabili su $total — riprova (il download riprende dai file salvati)")
        }
        Log.w(TAG, "$errors/$total segmenti persi (entro tolleranza $tolerance)")
    }

    /** @return byte scaricati (0 se il file esiste già: resume). */
    private fun downloadTo(
        url: String,
        target: File,
        reqReferer: String,
        useCookies: Boolean,
        useEdgeFallback: Boolean
    ): Long {
        if (target.exists() && target.length() > 0) return 0
        val tmp = File(target.parentFile, target.name + ".part")
        val resp = if (useEdgeFallback && VixEdgeFallback.isVixContentUrl(url)) {
            VixEdgeFallback.executeWithFallback(client, url) { candidate ->
                requestFor(candidate, reqReferer, useCookies).build()
            }
        } else {
            client.newCall(requestFor(url, reqReferer, useCookies).build()).execute()
        }
        resp.use {
            if (!it.isSuccessful) throw IOException("HTTP ${it.code} (${target.name})")
            val body = it.body ?: throw IOException("corpo vuoto (${target.name})")
            var n = 0L
            body.byteStream().use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (isCanceled()) {
                            tmp.delete()
                            throw IOException("Annullato")
                        }
                        val r = input.read(buf)
                        if (r < 0) break
                        out.write(buf, 0, r)
                        n += r
                    }
                }
            }
            if (tmp.length() <= 0) throw IOException("file vuoto (${target.name})")
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) throw IOException("rename fallito (${target.name})")
            return n
        }
    }

    private fun requestFor(url: String, reqReferer: String, useCookies: Boolean): Request.Builder =
        Request.Builder().url(url).apply {
            header("User-Agent", UA)
            header("Accept", "*/*")
            header("Referer", reqReferer)
            header("Origin", reqReferer.trimEnd('/'))
            if (useCookies) {
                cookieFor(url)?.takeIf { it.isNotBlank() }?.let { header("Cookie", it) }
            }
        }

    private fun existingCount(dir: File, segments: List<Segment>): Int =
        segments.count { File(dir, it.fileName).let { f -> f.exists() && f.length() > 0 } }

    private fun writePlaylist(file: File, lines: List<String>) {
        tmpWrite(file, lines.joinToString("\n"))
    }

    private fun tmpWrite(file: File, content: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(content)
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) throw IOException("scrittura fallita (${file.name})")
    }

    private fun parseAttrs(line: String): Map<String, String> {
        val body = line.substringAfter(':', "")
        val out = mutableMapOf<String, String>()
        Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)").findAll(body).forEach { m ->
            out[m.groupValues[1]] = m.groupValues[2].trim('"')
        }
        return out
    }

    private fun resolve(base: String, ref: String): String =
        runCatching { URI(base).resolve(ref).toString() }.getOrDefault(ref)

    private fun extOf(url: String): String {
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        val ext = path.substringAfterLast('.', "")
        return when (ext.lowercase()) {
            "ts", "m4s", "mp4", "aac", "m4a", "cmfv", "cmfa" -> ext.lowercase()
            else -> "ts"
        }
    }

    companion object {
        private const val TAG = "HlsDownloader"
        private const val MOVY_REFERER = "https://www.racz.to/"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        /** Retry per segmento (vedi [downloadSegment]). */
        private const val SEGMENT_ATTEMPTS = 4
        private val SEGMENT_BACKOFF_MS = longArrayOf(600L, 2000L, 5000L)
    }
}
