package com.scviewer.fire.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Calcola l'offset audio (secondi) tra la traccia audio muxata nel video Movy
 * (`video/index.m3u8`) e la traccia audio ITA di StreamingCommunity
 * (`audio/index.m3u8`) direttamente dai primi ~30 secondi scaricati su disco.
 *
 * Stesso algoritmo RMS + cross-correlazione normalizzata di `player_bridge.js`,
 * eseguito offline via MediaExtractor + MediaCodec (zero dipendenze esterne).
 *
 * Convenzione del segno:
 *   `SC_time = Movy_time + offsetSec`
 *   - `offsetSec > 0` → l'audio SC è in anticipo/più lungo in testa: taglia l'inizio di SC.
 *   - `offsetSec < 0` → il video Movy ha un'intro più lunga: taglia l'inizio di Movy.
 */
object AudioSyncMatcher {

    private const val TAG = "AudioSyncMatcher"
    const val SYNC_FILE_NAME = "sync.json"
    const val MODE_MOVY_SC = "movy_sc"

    private const val BIN_SEC = 0.02
    private const val MAX_DECODE_SEC = 32.0
    private const val MAX_WINDOW_BINS = 1250 // 25s
    private const val MAX_LAG_BINS = 400     // ±8s
    private const val MIN_SCORE = 0.55

    data class SyncResult(val offsetSec: Double, val score: Double)

    data class SyncMeta(
        val mode: String,
        val offsetSec: Double,
        val score: Double = 0.0,
        val syncKey: String = ""
    )

    fun writeSyncMeta(dir: File, meta: SyncMeta) {
        runCatching {
            val json = JSONObject()
                .put("mode", meta.mode)
                .put("offsetSec", meta.offsetSec)
                .put("score", meta.score)
                .put("syncKey", meta.syncKey)
            val file = File(dir, SYNC_FILE_NAME)
            val tmp = File(dir, "$SYNC_FILE_NAME.tmp")
            tmp.writeText(json.toString())
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        }.onFailure { Log.w(TAG, "writeSyncMeta failed", it) }
    }

    fun readSyncMeta(dir: File): SyncMeta? = runCatching {
        val file = File(dir, SYNC_FILE_NAME)
        if (!file.exists()) return@runCatching null
        val json = JSONObject(file.readText())
        val mode = json.optString("mode")
        if (mode.isBlank()) return@runCatching null
        SyncMeta(
            mode = mode,
            offsetSec = json.optDouble("offsetSec", 0.0).takeIf { it.isFinite() } ?: 0.0,
            score = json.optDouble("score", 0.0).takeIf { it.isFinite() } ?: 0.0,
            syncKey = json.optString("syncKey")
        )
    }.getOrNull()

    fun computeOffset(videoDir: File, audioDir: File): SyncResult? {
        val workDir = File(videoDir.parentFile ?: videoDir, ".sync_tmp").apply { mkdirs() }
        return try {
            val videoProbe = File(workDir, "probe_video.mp4")
            val audioProbe = File(workDir, "probe_audio.ts")

            val okV = buildConcatProbe(videoDir, videoProbe, targetDurationSec = 34.0)
            val okA = buildConcatProbe(audioDir, audioProbe, targetDurationSec = 34.0)
            if (!okV || !okA) {
                Log.w(TAG, "probe files missing (v=$okV, a=$okA)")
                return null
            }

            val vEnv = extractRmsEnvelope(videoProbe)
            val aEnv = extractRmsEnvelope(audioProbe)
            if (vEnv == null || aEnv == null) {
                Log.w(TAG, "RMS extraction failed (v=${vEnv?.size}, a=${aEnv?.size})")
                return null
            }

            val res = crossCorrelate(vEnv, aEnv)
            if (res != null) {
                Log.i(TAG, "offset trovato: ${"%.3f".format(res.offsetSec)}s (score=${"%.3f".format(res.score)}, bins=${min(vEnv.size, aEnv.size)})")
            } else {
                Log.w(TAG, "correlazione insufficiente (vBins=${vEnv.size}, aBins=${aEnv.size})")
            }
            res
        } catch (t: Throwable) {
            Log.w(TAG, "computeOffset failed: ${t.message}", t)
            null
        } finally {
            runCatching { workDir.deleteRecursively() }
        }
    }

    private fun buildConcatProbe(mediaDir: File, outFile: File, targetDurationSec: Double): Boolean {
        val playlist = File(mediaDir, "index.m3u8")
        if (!playlist.exists()) return false

        var mapFile: File? = null
        var keyFile: File? = null
        var keyIv: ByteArray? = null
        var aes128 = false
        var mediaSeq = 0L
        var accumSec = 0.0
        var lastExtInf = 4.0
        val segs = mutableListOf<File>()

        for (raw in playlist.readLines()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSeq = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val uri = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.get(1)
                    if (!uri.isNullOrBlank()) mapFile = File(mediaDir, uri)
                }
                line.startsWith("#EXT-X-KEY:") -> {
                    if (line.contains("METHOD=AES-128")) {
                        val uri = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.get(1)
                        if (!uri.isNullOrBlank()) {
                            keyFile = File(mediaDir, uri)
                            aes128 = true
                            val ivStr = Regex("IV=0[xX]([0-9A-Fa-f]+)").find(line)?.groupValues?.get(1)
                            keyIv = ivStr?.let { hexToBytes(it.padStart(32, '0').takeLast(32)) }
                        }
                    } else if (line.contains("METHOD=NONE")) {
                        aes128 = false
                        keyFile = null
                        keyIv = null
                    }
                }
                line.startsWith("#EXTINF:") -> {
                    lastExtInf = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 4.0
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    val f = File(mediaDir, line)
                    if (!f.exists() || f.length() <= 0) break
                    segs += f
                    accumSec += lastExtInf
                    if (accumSec >= targetDurationSec) break
                }
            }
        }
        if (segs.isEmpty()) return false

        val keyBytes = if (aes128 && keyFile?.exists() == true) keyFile.readBytes() else null
        if (aes128 && (keyBytes == null || keyBytes.size != 16)) {
            Log.w(TAG, "chiave AES-128 non valida in ${mediaDir.name}")
            return false
        }

        FileOutputStream(outFile).use { out ->
            mapFile?.takeIf { it.exists() && it.length() > 0 }?.inputStream()?.use { it.copyTo(out) }
            segs.forEachIndexed { idx, seg ->
                if (aes128 && keyBytes != null) {
                    val iv = keyIv ?: sequenceIv(mediaSeq + idx)
                    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
                    val decrypted = cipher.doFinal(seg.readBytes())
                    out.write(decrypted)
                } else {
                    seg.inputStream().use { it.copyTo(out) }
                }
            }
        }
        return outFile.exists() && outFile.length() > 0
    }

    private fun extractRmsEnvelope(file: File): FloatArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(file.absolutePath)
            var audioIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioIdx = i
                    format = fmt
                    break
                }
            }
            if (audioIdx < 0 || format == null) return null
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            extractor.selectTrack(audioIdx)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000) else 48000
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1) else 2
            var binFrames = (sampleRate * BIN_SEC).toInt().coerceAtLeast(1)
            val maxTotalBins = (MAX_DECODE_SEC / BIN_SEC).toInt()

            val env = ArrayList<Float>(maxTotalBins)
            var sumSq = 0.0
            var framesInBin = 0

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val timeoutUs = 10_000L

            while (!outputDone && env.size < maxTotalBins) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(timeoutUs)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val size = extractor.readSampleData(inBuf, 0)
                            val pts = extractor.sampleTime
                            if (size < 0 || pts > (MAX_DECODE_SEC * 1_000_000L).toLong()) {
                                codec.queueInputBuffer(
                                    inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, size, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, timeoutUs)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                            binFrames = (sampleRate * BIN_SEC).toInt().coerceAtLeast(1)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                    }
                    outIdx >= 0 -> {
                        if (info.size > 0) {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                outBuf.order(ByteOrder.LITTLE_ENDIAN)
                                val shorts = outBuf.asShortBuffer()
                                val totalShorts = shorts.remaining()
                                val frames = totalShorts / channels
                                for (f in 0 until frames) {
                                    var mono = 0.0
                                    for (c in 0 until channels) {
                                        mono += shorts.get(f * channels + c) / 32768.0
                                    }
                                    mono /= channels
                                    sumSq += mono * mono
                                    framesInBin++
                                    if (framesInBin >= binFrames) {
                                        env.add(sqrt(sumSq / framesInBin).toFloat())
                                        sumSq = 0.0
                                        framesInBin = 0
                                        if (env.size >= maxTotalBins) break
                                    }
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }
            if (env.size < 200) null else env.toFloatArray()
        } catch (t: Throwable) {
            Log.w(TAG, "extractRmsEnvelope(${file.name}) failed: ${t.message}")
            null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    internal fun crossCorrelate(videoEnv: FloatArray, audioEnv: FloatArray): SyncResult? {
        val n = min(min(videoEnv.size, audioEnv.size), MAX_WINDOW_BINS)
        if (n < 200) return null

        var sumV = 0.0
        var sumA = 0.0
        for (i in 0 until n) {
            sumV += videoEnv[i]
            sumA += audioEnv[i]
        }
        val meanV = sumV / n
        val meanA = sumA / n

        var varV = 0.0
        var varA = 0.0
        val v = DoubleArray(n)
        val a = DoubleArray(n)
        for (i in 0 until n) {
            val dv = videoEnv[i] - meanV
            val da = audioEnv[i] - meanA
            v[i] = dv
            a[i] = da
            varV += dv * dv
            varA += da * da
        }
        val sdV = sqrt(varV / n)
        val sdA = sqrt(varA / n)
        if (sdV < 1e-6 || sdA < 1e-6) return null
        for (i in 0 until n) {
            v[i] /= sdV
            a[i] /= sdA
        }

        val maxLag = min(MAX_LAG_BINS, n / 2)
        var bestScore = -2.0
        var bestLag = 0
        for (d in -maxLag..maxLag) {
            var dot = 0.0
            var sv = 0.0
            var sa = 0.0
            var cnt = 0
            for (i in 0 until n) {
                val j = i + d
                if (j < 0 || j >= n) continue
                dot += v[i] * a[j]
                sv += v[i] * v[i]
                sa += a[j] * a[j]
                cnt++
            }
            if (cnt < 150) continue
            val score = dot / sqrt(sv * sa + 1e-12)
            if (score > bestScore) {
                bestScore = score
                bestLag = d
            }
        }
        if (abs(bestLag) >= maxLag - 1) return null
        if (bestScore < MIN_SCORE) return null
        return SyncResult(offsetSec = bestLag * BIN_SEC, score = bestScore)
    }

    private fun sequenceIv(seq: Long): ByteArray {
        val iv = ByteArray(16)
        var s = seq
        for (i in 15 downTo 8) {
            iv[i] = (s and 0xff).toByte()
            s = s ushr 8
        }
        return iv
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }
}
