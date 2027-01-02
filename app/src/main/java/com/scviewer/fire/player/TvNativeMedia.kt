package com.scviewer.fire.player

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.FilteringMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import com.scviewer.fire.cast.StreamResolver
import com.scviewer.fire.network.HlsRewriter
import com.scviewer.fire.network.LocalDohProxy
import com.scviewer.fire.network.MovyResolver
import com.scviewer.fire.network.SyncOffsetStore
import com.scviewer.fire.network.VixEdgeFallback
import com.scviewer.fire.network.WebViewCookieInterceptor
import com.scviewer.fire.web.SCWebViewClient
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit

/**
 * Sorgenti HLS per il player NATIVO delle TV (Media3/ExoPlayer).
 *
 * Il player WebView con due media element (video Movy + audio ITA SC in un
 * secondo <audio> con hls.js) regge male gli stick Fire TV: CPU alta, drift
 * continui da rincorrere con playbackRate, audio che sparisce quando la
 * traccia esterna non riesce a stare al passo. Qui le due tracce diventano
 * UN SOLO ExoPlayer (decoder hardware, un solo clock):
 *  - video: variante 1080p/4K di Movy, traccia video soltanto
 *    (FilteringMediaSource scarta l'audio inglese muxato nell'fMP4);
 *  - audio: playlist audio ITA di StreamingCommunity;
 *  - offset intro (catalogo/sync store): ClippingMediaSource sul lato in
 *    anticipo, esattamente come il player offline dei download.
 * Se l'offset non è verificato o Movy non batte SC si usa la master SC
 * standard (720p, audit/video già allineati): mai un offset a caso.
 */
@OptIn(UnstableApi::class)
object TvNativeMedia {

    private const val TAG = "TvNativeMedia"
    private const val MOVY_REFERER = "https://www.racz.to/"
    private const val MOVY_ORIGIN = "https://www.racz.to"
    private const val MOVY_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    /** Larghezza massima decodificabile in hardware sullo stick (1080p). */
    private const val MAX_DECODE_WIDTH = 1920

    data class Result(
        val source: MediaSource,
        val mode: String,
        val offsetSec: Double = 0.0,
        val height: Int = 0,
        /** Presente quando si è ripiegati su SC (offset non ancora noto) ma
         *  Movy avrebbe una variante migliore: il chiamante può misurare
         *  l'offset in background e passare a Movy. */
        val probe: Probe? = null
    )

    /** Materiale per la misura dell'offset (prime ~34s delle due tracce). */
    data class Probe(
        val videoUrl: String,
        val videoText: String,
        val audioUrl: String,
        val audioText: String,
        val movyHeight: Int
    )

    private val scClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(LocalDohProxy.dns)
            .addNetworkInterceptor(WebViewCookieInterceptor)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val videoClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(LocalDohProxy.dns)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** Sorgente master SC standard (720p, audio ITA già allineato): parte
     *  subito, senza risolvere Movy. */
    fun scSource(masterUrl: String, domain: String): Result {
        val src = HlsMediaSource.Factory(dataSourceFactory(scClient, scHeaders(domain)))
            .createMediaSource(MediaItem.fromUri(masterUrl))
        return Result(src, "sc")
    }

    /** Bloccante (rete): chiamare da un thread IO. */
    fun build(
        masterUrl: String,
        masterText: String,
        domain: String,
        movyRequest: MovyResolver.PlaybackRequest?,
        syncKey: String,
        cap: Int
    ): Result {
        val scSource = scSource(masterUrl, domain).source
        if (movyRequest == null || masterText.isBlank() || syncKey.isBlank()) {
            return Result(scSource, "sc")
        }

        val movy = runCatching { MovyResolver.resolve(movyRequest) }.getOrNull()
            ?: return Result(scSource, "sc")
        // Il decoder hardware dello stick arriva a 1920 di larghezza: le
        // varianti "1080p larghe" (es. 2160x1080) fanno fallire l'init del
        // decoder — filtra anche per larghezza.
        val best = movy.variants
            .filter { it.width in 1..MAX_DECODE_WIDTH && it.height in 1..cap }
            .maxByOrNull { it.height } ?: return Result(scSource, "sc")
        val scBest = bestHeight(masterText)
        if (best.height <= scBest) return Result(scSource, "sc")
        if (SyncOffsetStore.get(syncKey) != null) {
            return buildMerged(scSource, masterUrl, masterText, domain, best.url, best.height, syncKey)
        }

        // Offset non noto: si riproduce lo stream SC (sempre allineato) e si
        // consegna il probe al chiamante per misurare l'offset in background.
        val rawAudioUri = HlsRewriter.pickItalianAudioUri(masterText) ?: return Result(scSource, "sc")
        val audioUrl = runCatching { java.net.URI(masterUrl).resolve(rawAudioUri).toString() }
            .getOrDefault(rawAudioUri)
        val videoText = runCatching { fetchText(best.url, MOVY_REFERER) }.getOrNull()
            ?: return Result(scSource, "sc")
        if (videoText.contains("#EXT-X-STREAM-INF")) return Result(scSource, "sc")
        val rawAudioText = StreamResolver.fetchText(audioUrl, domain) ?: return Result(scSource, "sc")
        val audioText = edgeRewrite(rawAudioText, domain)
        return Result(
            scSource, "sc",
            probe = Probe(best.url, videoText, audioUrl, audioText, best.height)
        )
    }

    /** Sorgente fusa Movy video + audio ITA SC con l'offset noto. */
    private fun buildMerged(
        scSource: MediaSource,
        masterUrl: String,
        masterText: String,
        domain: String,
        videoUrl: String,
        videoHeight: Int,
        syncKey: String
    ): Result {
        val offset = SyncOffsetStore.get(syncKey) ?: return Result(scSource, "sc")
        val rawAudioUri = HlsRewriter.pickItalianAudioUri(masterText) ?: return Result(scSource, "sc")
        val audioUrl = runCatching { java.net.URI(masterUrl).resolve(rawAudioUri).toString() }
            .getOrDefault(rawAudioUri)

        val videoText = runCatching { fetchText(videoUrl, MOVY_REFERER) }.getOrNull()
            ?: return Result(scSource, "sc")
        if (videoText.contains("#EXT-X-STREAM-INF")) return Result(scSource, "sc")

        val rawAudioText = StreamResolver.fetchText(audioUrl, domain) ?: return Result(scSource, "sc")
        val audioText = edgeRewrite(rawAudioText, domain)

        val videoSource: MediaSource = FilteringMediaSource(
            HlsMediaSource.Factory(dataSourceFactory(videoClient, movyHeaders()))
                .createMediaSource(MediaItem.fromUri(videoUrl)),
            C.TRACK_TYPE_VIDEO
        )
        val audioFactory = dataSourceFactory(
            scClient, scHeaders(domain),
            if (audioText != rawAudioText) mapOf(audioUrl to audioText.toByteArray()) else emptyMap()
        )
        val audioSource: MediaSource =
            HlsMediaSource.Factory(audioFactory).createMediaSource(MediaItem.fromUri(audioUrl))

        val offsetUs = (offset * 1_000_000.0).toLong()
        val alignedVideo: MediaSource
        val alignedAudio: MediaSource
        when {
            offsetUs > 10_000L -> {
                alignedVideo = videoSource
                alignedAudio = ClippingMediaSource(audioSource, offsetUs, C.TIME_END_OF_SOURCE)
            }
            offsetUs < -10_000L -> {
                alignedVideo = ClippingMediaSource(videoSource, -offsetUs, C.TIME_END_OF_SOURCE)
                alignedAudio = audioSource
            }
            else -> {
                alignedVideo = videoSource
                alignedAudio = audioSource
            }
        }
        Log.i(
            TAG,
            "TV player: Movy ${videoHeight}p + audio ITA SC, offset=${"%.3f".format(offset)}s"
        )
        return Result(
            MergingMediaSource(true, true, alignedVideo, alignedAudio),
            "movy+sc", offset, videoHeight
        )
    }

    /** Failover edge se la playlist audio punta a vix-content.net rotto. */
    private fun edgeRewrite(rawAudioText: String, domain: String): String {
        if (!rawAudioText.contains("vix-content.net", ignoreCase = true)) return rawAudioText
        return VixEdgeFallback.rewritePlaylistIfBroken(scClient, rawAudioText) { segUrl ->
            Request.Builder().url(segUrl)
                .header("Range", "bytes=0-0")
                .header("User-Agent", SCWebViewClient.DESKTOP_UA)
                .header("Referer", domain.trimEnd('/') + "/")
                .build()
        }
    }

    // -- Misura dell'offset in background (prime ~34s delle due tracce) --------

    /**
     * Scarica i primi ~34 s di video Movy (con la sua traccia audio) e di
     * audio ITA SC in una cartella temporanea e calcola l'offset con
     * [AudioSyncMatcher] (stessa correlazione RMS usata dai download).
     * Bloccante: chiamare da un thread IO. Null se non misurabile.
     */
    fun measureOffset(probe: Probe, cacheRoot: java.io.File, domain: String): Double? {
        val work = java.io.File(cacheRoot, "tv_sync_probe_${System.nanoTime()}").apply {
            deleteRecursively(); mkdirs()
        }
        return try {
            val vDir = java.io.File(work, "video").apply { mkdirs() }
            val aDir = java.io.File(work, "audio").apply { mkdirs() }
            val vPlan = parsePlan(probe.videoText, probe.videoUrl, "v", 34.0) ?: return null
            val aPlan = parsePlan(probe.audioText, probe.audioUrl, "a", 34.0) ?: return null
            if (vPlan.segs.isEmpty() || aPlan.segs.isEmpty()) return null
            for ((url, name) in vPlan.extras) {
                if (!downloadSegment(videoClient, url, java.io.File(vDir, name), movyHeaders(), false)) return null
            }
            for ((url, name) in aPlan.extras) {
                if (!downloadSegment(scClient, url, java.io.File(aDir, name), scHeaders(domain), true)) return null
            }
            for ((url, name) in vPlan.segs) {
                if (!downloadSegment(videoClient, url, java.io.File(vDir, name), movyHeaders(), false)) return null
            }
            for ((url, name) in aPlan.segs) {
                if (!downloadSegment(scClient, url, java.io.File(aDir, name), scHeaders(domain), true)) return null
            }
            java.io.File(vDir, "index.m3u8").writeText(vPlan.playlist)
            java.io.File(aDir, "index.m3u8").writeText(aPlan.playlist)
            val res = com.scviewer.fire.download.AudioSyncMatcher.computeOffset(vDir, aDir) ?: return null
            Log.i(TAG, "probe offset: ${"%.3f".format(res.offsetSec)}s score=${"%.3f".format(res.score)}")
            if (res.score < 0.55 || !res.offsetSec.isFinite() || kotlin.math.abs(res.offsetSec) > 15.0) null
            else res.offsetSec
        } catch (t: Throwable) {
            Log.w(TAG, "measureOffset failed: ${t.message}")
            null
        } finally {
            runCatching { work.deleteRecursively() }
        }
    }

    private class LocalPlan(
        val playlist: String,
        val segs: List<Pair<String, String>>,
        val extras: List<Pair<String, String>>
    )

    /** Prima ~[maxSec] secondi di una media playlist, con nomi file locali
     * (stesso schema di HlsDownloader → leggibile da AudioSyncMatcher). */
    private fun parsePlan(text: String, base: String, prefix: String, maxSec: Double): LocalPlan? {
        // Byte-range: i segmenti sono porzioni dello stesso file, i nomi
        // locali non li rappresenterebbero → misura non supportata.
        if (text.contains("#EXT-X-BYTERANGE")) return null
        val out = StringBuilder()
        val segs = ArrayList<Pair<String, String>>()
        val extras = ArrayList<Pair<String, String>>()
        var segIdx = 0
        var extraIdx = 0
        var acc = 0.0
        var lastInf = 4.0
        var pendingInf: String? = null
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-KEY:") -> {
                    val uri = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.get(1)
                    if (line.contains("METHOD=NONE") || uri == null) {
                        out.appendLine(line)
                    } else {
                        val name = "key_${extraIdx++}.bin"
                        extras += resolveUrl(base, uri) to name
                        out.appendLine(line.replaceFirst(Regex("URI=\"[^\"]*\""), "URI=\"$name\""))
                    }
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val uri = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.get(1)
                    if (uri != null) {
                        val name = "init_${extraIdx++}.mp4"
                        extras += resolveUrl(base, uri) to name
                        out.appendLine(line.replaceFirst(Regex("URI=\"[^\"]*\""), "URI=\"$name\""))
                    } else out.appendLine(line)
                }
                line.startsWith("#EXTINF:") -> {
                    lastInf = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 4.0
                    pendingInf = line
                }
                line.isEmpty() || line.startsWith("#") -> out.appendLine(line)
                else -> {
                    if (acc >= maxSec && segs.isNotEmpty()) break
                    pendingInf?.let { out.appendLine(it); pendingInf = null }
                    val url = resolveUrl(base, line)
                    val ext = url.substringBefore('?').substringAfterLast('.', "ts").lowercase()
                        .let { if (it.length in 1..4) it else "ts" }
                    val name = "${prefix}_%05d.%s".format(segIdx++, ext)
                    segs += url to name
                    out.appendLine(name)
                    acc += lastInf
                }
            }
        }
        if (segs.isEmpty()) return null
        return LocalPlan(out.toString(), segs, extras)
    }

    private fun resolveUrl(base: String, ref: String): String =
        runCatching { java.net.URI(base).resolve(ref).toString() }.getOrDefault(ref)

    private fun downloadSegment(
        client: OkHttpClient,
        url: String,
        dest: java.io.File,
        headers: Map<String, String>,
        useEdge: Boolean
    ): Boolean {
        if (dest.exists() && dest.length() > 0) return true
        val tmp = java.io.File(dest.parentFile, dest.name + ".part")
        return try {
            val resp = if (useEdge && VixEdgeFallback.isVixContentUrl(url)) {
                VixEdgeFallback.executeWithFallback(client, url) { cand ->
                    Request.Builder().url(cand).apply {
                        headers.forEach { (k, v) -> header(k, v) }
                    }.build()
                }
            } else {
                client.newCall(Request.Builder().url(url).apply {
                    headers.forEach { (k, v) -> header(k, v) }
                }.build()).execute()
            }
            resp.use { r ->
                if (!r.isSuccessful) return false
                val body = r.body ?: return false
                tmp.outputStream().use { o -> body.byteStream().copyTo(o) }
            }
            if (tmp.length() <= 0) { tmp.delete(); return false }
            if (dest.exists()) dest.delete()
            tmp.renameTo(dest)
            dest.exists() && dest.length() > 0
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            Log.w(TAG, "segment download failed: ${t.message}")
            false
        }
    }

    private fun bestHeight(master: String): Int {
        val re = Regex("RESOLUTION=(\\d+)x(\\d+)")
        return master.lines()
            .filter { it.startsWith("#EXT-X-STREAM-INF:") }
            .mapNotNull { re.find(it)?.groupValues?.get(2)?.toIntOrNull() }
            .maxOrNull() ?: 0
    }

    private fun fetchText(url: String, referer: String): String? {
        val req = Request.Builder().url(url)
            .header("User-Agent", MOVY_UA)
            .header("Accept", "*/*")
            .header("Referer", referer)
            .header("Origin", MOVY_ORIGIN)
            .build()
        return videoClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) null else resp.body?.string()
        }
    }

    private fun movyHeaders(): Map<String, String> = mapOf(
        "User-Agent" to MOVY_UA,
        "Accept" to "*/*",
        "Origin" to MOVY_ORIGIN,
        "Referer" to MOVY_REFERER
    )

    private fun scHeaders(domain: String): Map<String, String> = mapOf(
        "User-Agent" to SCWebViewClient.DESKTOP_UA,
        "Referer" to domain.trimEnd('/') + "/"
    )

    private fun dataSourceFactory(
        client: OkHttpClient,
        headers: Map<String, String>,
        patches: Map<String, ByteArray> = emptyMap()
    ): DataSource.Factory {
        val factory = OkHttpDataSource.Factory(client).setDefaultRequestProperties(headers)
        if (patches.isEmpty()) return factory
        return object : DataSource.Factory {
            override fun createDataSource(): DataSource =
                PatchedDataSource(factory.createDataSource(), patches)
        }
    }

    /** Serve una playlist già riscritta (failover edge) al posto di quella
     *  originale: tutto il resto passa al DataSource OkHttp. */
    private class PatchedDataSource(
        private val upstream: DataSource,
        private val patches: Map<String, ByteArray>
    ) : DataSource {
        private var patch: ByteArrayInputStream? = null
        private var patchUri: Uri? = null

        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val bytes = patches[dataSpec.uri.toString()]
            if (bytes != null) {
                val start = dataSpec.position.coerceIn(0, bytes.size.toLong()).toInt()
                patch = ByteArrayInputStream(bytes, start, bytes.size - start)
                patchUri = dataSpec.uri
                return (bytes.size - start).toLong()
            }
            patch = null
            patchUri = null
            return upstream.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val p = patch
            if (p != null) return p.read(buffer, offset, length)
            return upstream.read(buffer, offset, length)
        }

        override fun getUri(): Uri? = patchUri ?: upstream.uri

        override fun close() {
            if (patch != null) {
                runCatching { patch?.close() }
                patch = null
                patchUri = null
            } else {
                upstream.close()
            }
        }
    }
}
