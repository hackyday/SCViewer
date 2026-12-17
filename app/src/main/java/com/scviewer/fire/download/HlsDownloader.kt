package com.scviewer.fire.download

import android.util.Log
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
 * Scarica UNA variante video (la migliore entro il cap qualità) + la traccia
 * audio esterna se presente nel master, i segmenti e le chiavi AES-128, e
 * riscrive master/media playlist con URI locali relativi. Riproducibile con
 * Media3 direttamente da file:///…/master.m3u8.
 *
 * Non è un client HLS live: i flussi sono VOD (EXT-X-ENDLIST), niente DRM.
 */
class HlsDownloader(
    private val client: OkHttpClient,
    private val referer: String,
    private val cookieFor: (String) -> String?,
    private val onProgress: suspend (done: Int, total: Int, bytes: Long, quality: String) -> Unit,
    private val isCanceled: () -> Boolean
) {

    private data class Variant(val infLine: String, val uri: String, val height: Int, val bandwidth: Long)
    private data class AudioTrack(val attrs: Map<String, String>, val uri: String?)
    private data class Segment(val url: String, val fileName: String)
    private data class Extra(val url: String, val fileName: String)
    private data class MediaPlan(val lines: List<String>, val segments: List<Segment>, val extras: List<Extra>)

    /**
     * @return path assoluto del master locale. Lancia IOException con un
     *         messaggio mostrabile in UI in caso di errore.
     */
    suspend fun download(masterUrl: String, dir: File, maxHeight: Int): String =
        withContext(Dispatchers.IO) {
            dir.mkdirs()
            val masterText = fetchText(masterUrl, "master")
            val variants = parseVariants(masterText)
            if (variants.isEmpty()) throw IOException("Master HLS senza varianti")

            val cap = if (maxHeight <= 0) 1080 else maxHeight
            val variant = pickVariant(variants, cap)
            val videoUrl = resolve(masterUrl, variant.uri)
            val videoText = fetchText(videoUrl, "video playlist")
            if (videoText.contains("#EXT-X-STREAM-INF")) throw IOException("Playlist annidata non supportata")

            val audio = pickAudio(masterText, variant.infLine)
            val audioPlaylistUrl = audio?.uri?.takeIf { it.isNotBlank() }?.let { resolve(masterUrl, it) }
            // Audio esterno opzionale: se la playlist non si scarica si
            // continua video-only (meglio un download che niente).
            val audioText = audioPlaylistUrl?.let { url ->
                runCatching { fetchText(url, "audio playlist") }.getOrNull()
            }

            val videoDir = File(dir, "video").also { it.mkdirs() }
            val audioDir = File(dir, "audio").also { it.mkdirs() }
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
            onProgress(done.get(), total, 0L, quality)

            // Chiavi AES e init segment prima dei segmenti.
            videoPlan.extras.forEach { extra ->
                val n = downloadTo(extra.url, File(videoDir, extra.fileName))
                if (n > 0) bytes.addAndGet(n)
            }
            audioPlan?.extras?.forEach { extra ->
                val n = downloadTo(extra.url, File(audioDir, extra.fileName))
                if (n > 0) bytes.addAndGet(n)
            }

            val semaphore = Semaphore(4)
            coroutineScope {
                fun enqueue(dir: File, segments: List<Segment>) = segments.forEach { seg ->
                    launch {
                        semaphore.withPermit {
                            if (isCanceled()) return@withPermit
                            val n = downloadTo(seg.url, File(dir, seg.fileName))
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
            Log.i(TAG, "download completato: ${dir.name} ($quality, $total segmenti)")
            masterFile.absolutePath
        }

    // ------------------------------------------------------------------ parse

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
        val chosen = inGroup.firstOrNull { it["DEFAULT"] == "YES" }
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

    private fun fetchText(url: String, what: String): String {
        val req = requestFor(url).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("$what: HTTP ${resp.code}")
            return resp.body?.string() ?: throw IOException("$what: corpo vuoto")
        }
    }

    /** @return byte scaricati (0 se il file esiste già: resume). */
    private fun downloadTo(url: String, target: File): Long {
        if (target.exists() && target.length() > 0) return 0
        val tmp = File(target.parentFile, target.name + ".part")
        client.newCall(requestFor(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} (${target.name})")
            val body = resp.body ?: throw IOException("corpo vuoto (${target.name})")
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

    private fun requestFor(url: String): Request.Builder =
        Request.Builder().url(url).apply {
            header("User-Agent", UA)
            header("Accept", "*/*")
            header("Referer", referer)
            header("Origin", referer.trimEnd('/'))
            cookieFor(url)?.takeIf { it.isNotBlank() }?.let { header("Cookie", it) }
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
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    }
}
