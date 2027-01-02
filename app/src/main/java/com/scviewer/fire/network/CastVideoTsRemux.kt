package com.scviewer.fire.network

import android.media.MediaExtractor
import android.util.Log
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

/**
 * Remux al volo di un segmento video fMP4 (Movy) in MPEG-TS (H.264).
 *
 * Il Default Media Receiver del Chromecast accetta la traccia audio esterna
 * solo con una variante video in MPEG-TS; il video Movy è fMP4. Qui il
 * segmento (init + m4s) viene letto con MediaExtractor e riscritto in TS
 * (PAT/PMT/PES + NAL Annex-B) mantenendo i timestamp PTS/DTS.
 */
object CastVideoTsRemux {

    private const val PID_VIDEO = 0x100
    private const val PID_PMT = 0x1000

    fun remux(cacheDir: File, init: ByteArray, segment: ByteArray, durationSec: Double, baseSec: Double = 0.0): ByteArray? {
        val dir = File(cacheDir, "cast_tmp").apply { mkdirs() }
        val tmp = File(dir, "v_${System.nanoTime()}.mp4")
        var extractor: MediaExtractor? = null
        return try {
            tmp.writeBytes(init + segment)
            val ex = MediaExtractor()
            extractor = ex
            ex.setDataSource(tmp.absolutePath)
            var vIdx = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    vIdx = i
                    fmt = f
                    break
                }
            }
            if (vIdx < 0 || fmt == null) return null
            ex.selectTrack(vIdx)

            val csd0 = readBuffer(fmt, "csd-0")
            val csd1 = readBuffer(fmt, "csd-1")
            val nalLenSize = runCatching {
                if (fmt.containsKey("nal-length-size")) fmt.getInteger("nal-length-size") else 4
            }.getOrDefault(4)

            val ptsList = ArrayList<Long>()
            val annexList = ArrayList<ByteArray>()
            val buf = ByteBuffer.allocate(4 * 1024 * 1024)
            while (true) {
                buf.clear()
                val size = ex.readSampleData(buf, 0)
                if (size < 0) break
                val ptsUs = ex.sampleTime
                val flags = ex.sampleFlags
                val isSync = (flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                buf.position(0)
                buf.limit(size)
                val annex = if (size >= 4 && buf.get(0).toInt() == 0 && buf.get(1).toInt() == 0 &&
                    (buf.get(2).toInt() == 1 || (buf.get(2).toInt() == 0 && buf.get(3).toInt() == 1))
                ) {
                    val o = ByteArrayOutputStream()
                    if (isSync) {
                        csd0?.let { o.write(normalizeAnnexB(it)) }
                        csd1?.let { o.write(normalizeAnnexB(it)) }
                    }
                    o.write(buf.array(), buf.arrayOffset() + buf.position(), size)
                    o.toByteArray()
                } else {
                    avccToAnnexB(buf, size, nalLenSize, csd0, csd1, isSync)
                }
                if (annex.isNotEmpty()) {
                    ptsList.add(ptsUs)
                    annexList.add(annex)
                }
                ex.advance()
            }
            if (annexList.isEmpty()) return null
            Log.i("CastVideoTsRemux", "samples=${annexList.size} bytes=${annexList.sumOf { it.size }}")

            val minPts = ptsList.minOrNull() ?: 0L
            val maxPts = ptsList.maxOrNull() ?: 0L
            val n = ptsList.size
            val durUs = if (durationSec > 0) (durationSec * 1_000_000.0 / n).toLong()
                else if (n > 1) ((maxPts - minPts) / (n - 1)).coerceAtLeast(1000L) else 33_333L

            val out = ByteArrayOutputStream()
            writePat(out)
            writePmt(out)
            var cc = 0
            val baseTicks = (baseSec * 90_000.0).toLong()
            for (i in 0 until n) {
                val ptsTicks = (baseTicks + ptsList[i] * 9 / 100).coerceAtLeast(0L)
                val estDts = baseTicks + (minPts + i * durUs) * 9 / 100
                val dtsTicks = minOf(estDts, ptsTicks).coerceAtLeast(0L)
                val pes = buildPes(annexList[i], ptsTicks, dtsTicks, false)
                cc = writePesPackets(out, pes, PID_VIDEO, cc, if (i == 0) dtsTicks else null)
            }
            out.toByteArray()
        } catch (t: Throwable) {
            Log.w("CastVideoTsRemux", "remux failed: ${t.message}", t)
            null
        } finally {
            runCatching { extractor?.release() }
            runCatching { tmp.delete() }
        }
    }

    private fun readBuffer(fmt: MediaFormat, key: String): ByteArray? {
        if (!fmt.containsKey(key)) return null
        val bb = fmt.getByteBuffer(key) ?: return null
        val dup = bb.duplicate()
        dup.position(0)
        val out = ByteArray(dup.remaining())
        dup.get(out)
        return out.takeIf { it.isNotEmpty() }
    }

    /** AVCC (length-prefixed NAL) → Annex-B; prepende SPS/PPS sui keyframe. */
    private fun avccToAnnexB(
        buf: ByteBuffer, size: Int, nalLenSize: Int,
        csd0: ByteArray?, csd1: ByteArray?, isSync: Boolean
    ): ByteArray {
        val out = ByteArrayOutputStream()
        if (isSync) {
            csd0?.let { out.write(normalizeAnnexB(it)) }
            csd1?.let { out.write(normalizeAnnexB(it)) }
        }
        var p = 0
        while (p + nalLenSize <= size) {
            var len = 0
            for (i in 0 until nalLenSize) len = (len shl 8) or (buf.get(p + i).toInt() and 0xff)
            p += nalLenSize
            if (len <= 0 || p + len > size) break
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(buf.array(), buf.arrayOffset() + p, len)
            p += len
        }
        return out.toByteArray()
    }

    private fun normalizeAnnexB(data: ByteArray): ByteArray {
        if (data.size >= 4 && data[0].toInt() == 0 && data[1].toInt() == 0 &&
            (data[2].toInt() == 1 || (data[2].toInt() == 0 && data[3].toInt() == 1))
        ) return data
        // csd in formato length-prefixed
        val out = ByteArrayOutputStream()
        var p = 0
        while (p + 4 <= data.size) {
            val len = ((data[p].toInt() and 0xff) shl 24) or
                ((data[p + 1].toInt() and 0xff) shl 16) or
                ((data[p + 2].toInt() and 0xff) shl 8) or (data[p + 3].toInt() and 0xff)
            p += 4
            if (len <= 0 || p + len > data.size) break
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(data, p, len)
            p += len
        }
        return if (out.size() > 0) out.toByteArray() else data
    }

    private fun buildPes(annex: ByteArray, pts: Long, dts: Long, withDts: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0); out.write(0); out.write(1); out.write(0xE0)
        val hdrLen = if (withDts) 10 else 5
        val pesLen = if (annex.size + 3 + hdrLen > 0xFFFF) 0 else annex.size + 3 + hdrLen
        out.write((pesLen shr 8) and 0xFF)
        out.write(pesLen and 0xFF)
        out.write(0x80) // '10' + marker flags
        out.write(if (withDts) 0xC0 else 0x80)
        out.write(hdrLen)
        writePts(out, pts, 0x20)
        if (withDts) writePts(out, dts, 0x10)
        out.write(annex)
        return out.toByteArray()
    }

    private fun writePts(out: ByteArrayOutputStream, v: Long, prefix: Int) {
        val p = v and 0x1FFFFFFFFL
        out.write(prefix or (((p shr 29) and 0x0E)).toInt() or 1)
        out.write(((p shr 22) and 0xFF).toInt())
        out.write(((((p shr 14) and 0xFE) or 1)).toInt())
        out.write(((p shr 7) and 0xFF).toInt())
        out.write(((((p shl 1) and 0xFE) or 1)).toInt())
    }

    private fun writePesPackets(
        out: ByteArrayOutputStream, pes: ByteArray, pid: Int, ccStart: Int, pcrTick: Long?
    ): Int {
        var cc = ccStart
        var pos = 0
        var first = true
        while (pos < pes.size) {
            val remaining = pes.size - pos
            val pkt = ByteArray(188)
            pkt[0] = 0x47
            pkt[1] = ((if (first) 0x40 else 0x00) or ((pid shr 8) and 0x1F)).toByte()
            pkt[2] = (pid and 0xFF).toByte()
            val wantPcr = first && pcrTick != null
            var payloadLen = if (wantPcr) minOf(remaining, 184 - 8) else minOf(remaining, 184)
            val afLen = if (wantPcr || payloadLen < 184) 184 - payloadLen - 1 else -1
            pkt[3] = (((if (afLen >= 0) 0x20 else 0) or 0x10 or cc) and 0xFF).toByte()
            var o = 4
            if (afLen >= 0) {
                pkt[o++] = afLen.toByte()
                if (afLen >= 1) {
                    pkt[o++] = (if (wantPcr) 0x10 else 0x00).toByte()
                    if (wantPcr) {
                        val base = (pcrTick ?: 0L) and 0x1FFFFFFFFL
                        pkt[o++] = ((base shr 25) and 0xFF).toByte()
                        pkt[o++] = ((base shr 17) and 0xFF).toByte()
                        pkt[o++] = ((base shr 9) and 0xFF).toByte()
                        pkt[o++] = ((base shr 1) and 0xFF).toByte()
                        pkt[o++] = ((((base and 1) shl 7) or 0x7E)).toByte()
                        pkt[o++] = 0
                    }
                    while (o < 4 + 1 + afLen) pkt[o++] = 0xFF.toByte()
                }
            }
            System.arraycopy(pes, pos, pkt, o, payloadLen)
            pos += payloadLen
            first = false
            cc = (cc + 1) and 0x0F
            out.write(pkt)
        }
        return cc
    }

    private fun writePat(out: ByteArrayOutputStream) {
        val body = ByteArrayOutputStream()
        body.write(0x00) // table id
        body.write(0xB0) // section syntax + length high
        body.write(13)   // section length
        body.write(0); body.write(1) // tsid
        body.write(0xC1) // version 0, current
        body.write(0); body.write(0) // section numbers
        body.write(0); body.write(1) // program 1
        body.write(0xE0 or ((PID_PMT shr 8) and 0x1F)); body.write(PID_PMT and 0xFF)
        val crc = crc32(body.toByteArray())
        body.write((crc shr 24) and 0xFF); body.write((crc shr 16) and 0xFF)
        body.write((crc shr 8) and 0xFF); body.write(crc and 0xFF)
        writeSectionPacket(out, 0, body.toByteArray())
    }

    private fun writePmt(out: ByteArrayOutputStream) {
        val body = ByteArrayOutputStream()
        body.write(0x02)
        body.write(0xB0)
        body.write(18) // section length
        body.write(0); body.write(1) // program
        body.write(0xC1)
        body.write(0); body.write(0)
        body.write(0xE0 or ((PID_VIDEO shr 8) and 0x1F)); body.write(PID_VIDEO and 0xFF)
        body.write(0xF0); body.write(0) // program info length
        body.write(0x1B) // H.264
        body.write(0xE0 or ((PID_VIDEO shr 8) and 0x1F)); body.write(PID_VIDEO and 0xFF)
        body.write(0xF0); body.write(0) // es info length
        val crc = crc32(body.toByteArray())
        body.write((crc shr 24) and 0xFF); body.write((crc shr 16) and 0xFF)
        body.write((crc shr 8) and 0xFF); body.write(crc and 0xFF)
        writeSectionPacket(out, PID_PMT, body.toByteArray())
    }

    private fun writeSectionPacket(out: ByteArrayOutputStream, pid: Int, section: ByteArray) {
        val pkt = ByteArray(188)
        pkt[0] = 0x47
        pkt[1] = ((0x40 or ((pid shr 8) and 0x1F))).toByte()
        pkt[2] = (pid and 0xFF).toByte()
        pkt[3] = (0x10 or 0x00).toByte()
        pkt[4] = 0 // pointer
        System.arraycopy(section, 0, pkt, 5, minOf(section.size, 183))
        for (i in 5 + section.size until 188) pkt[i] = 0xFF.toByte()
        out.write(pkt)
    }

    private fun crc32(data: ByteArray): Int {
        var crc = -1
        for (b in data) {
            crc = crc xor ((b.toInt() and 0xFF) shl 24)
            for (i in 0 until 8) {
                crc = if ((crc and 0x80000000.toInt()) != 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1
            }
        }
        return crc
    }
}
