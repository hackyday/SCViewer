package com.scviewer.fire.network

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Converte un segmento TS audio AAC (già decifrato) in un frammento fMP4
 * (moof+mdat) con init fMP4 generato a parte.
 *
 * Serve al cast misto: il video Movy è fMP4 e il Default Media Receiver
 * accetta la coppia video+audio solo se entrambe le tracce sono fMP4.
 * Il baseMediaDecodeTime viene traslato di [shiftSamples] per allineare
 * l'audio SC al video Movy (offset intro).
 */
object CastAudioFmp4 {

    private const val SAMPLE_RATE = 48000
    private const val CHANNELS = 2
    private const val FRAME_SAMPLES = 1024

    /** Init fMP4 (ftyp+moov) per AAC-LC 48 kHz stereo. */
    fun initSegment(sampleRate: Int = SAMPLE_RATE, channels: Int = CHANNELS): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(box("ftyp", "iso6".toByteArray(), u32(0x00000200), "iso6".toByteArray(), "mp41".toByteArray()))

        val mvhd = fullBox("mvhd", 0, 0, concat(
            u32(0), u32(0), u32(1000), u32(0),
            u32(0x00010000), u16(0x0100), ByteArray(10),
            identityMatrix(), ByteArray(24), u32(2)
        ))

        val tkhd = fullBox("tkhd", 0, 7, concat(
            u32(0), u32(0), u32(1), u32(0), u32(0), ByteArray(8),
            u16(0), u16(0), u16(0x0100), u16(0),
            identityMatrix(), u32(0), u32(0)
        ))

        val mdhd = fullBox("mdhd", 0, 0, concat(
            u32(0), u32(0), u32(sampleRate), u32(0),
            u16(0x55C4), u16(0)
        ))
        val hdlr = fullBox("hdlr", 0, 0, concat(
            u32(0), "soun".toByteArray(), ByteArray(12), "SoundHandler\u0000".toByteArray()
        ))
        val smhd = fullBox("smhd", 0, 0, concat(u16(0), u16(0)))
        val url = fullBox("url ", 0, 1, ByteArray(0))
        val dref = fullBox("dref", 0, 0, concat(u32(1), url))
        val dinf = box("dinf", dref)

        val esds = buildEsds(sampleRate, channels)
        val mp4a = box("mp4a", concat(
            ByteArray(6), u16(1), ByteArray(8),
            u16(channels), u16(16), u16(0), u16(0),
            u32(sampleRate shl 16), esds
        ))
        val stsd = fullBox("stsd", 0, 0, concat(u32(1), mp4a))
        val stts = fullBox("stts", 0, 0, u32(0))
        val stsc = fullBox("stsc", 0, 0, u32(0))
        val stsz = fullBox("stsz", 0, 0, concat(u32(0), u32(0)))
        val stco = fullBox("stco", 0, 0, u32(0))
        val stbl = box("stbl", concat(stsd, stts, stsc, stsz, stco))
        val minf = box("minf", concat(smhd, dinf, stbl))
        val mdia = box("mdia", concat(mdhd, hdlr, minf))
        val trak = box("trak", concat(tkhd, mdia))

        val trex = fullBox("trex", 0, 0, concat(
            u32(1), u32(1), u32(FRAME_SAMPLES), u32(0), u32(0)
        ))
        val mvex = box("mvex", trex)
        val moov = box("moov", concat(mvhd, trak, mvex))

        out.write(moov)
        return out.toByteArray()
    }

    private fun buildEsds(sampleRate: Int, channels: Int): ByteArray {
        val srIdx = when (sampleRate) {
            96000 -> 0; 88200 -> 1; 64000 -> 2; 48000 -> 3; 44100 -> 4
            32000 -> 5; 24000 -> 6; 22050 -> 7; 16000 -> 8; 12000 -> 9
            11025 -> 10; 8000 -> 11
            else -> 3
        }
        val asc0 = ((2 shl 3) or (srIdx shr 1)) and 0xFF
        val asc1 = (((srIdx and 1) shl 7) or (channels shl 3)) and 0xFF
        val dsi = desc(0x05, byteArrayOf(asc0.toByte(), asc1.toByte()))
        val dcd = desc(0x04, concat(
            byteArrayOf(0x40, 0x15), byteArrayOf(0, 0, 0),
            u32(128000), u32(128000), dsi
        ))
        val sl = desc(0x06, byteArrayOf(0x02))
        val es = desc(0x03, concat(byteArrayOf(0, 1, 0), dcd, sl))
        return fullBox("esds", 0, 0, es)
    }

    /**
     * Costruisce moof+mdat dal TS audio decifrato. Null se non ci sono
     * frame AAC. [shiftSamples] è lo shift in campioni (positivo = audio
     * più tardi). [seq] è il numero di sequenza del frammento.
     */
    fun toFragment(ts: ByteArray, shiftSamples: Long, seq: Int): ByteArray? {
        val frames = ArrayList<ByteArray>()
        var firstPts90: Long? = null
        var pes = ByteArrayOutputStream()
        var i = 0
        while (i + 188 <= ts.size) {
            if ((ts[i].toInt() and 0xff) != 0x47) { i++; continue }
            val pusi = (ts[i + 1].toInt() and 0x40) != 0
            val adapt = (ts[i + 3].toInt() and 0x20) != 0
            val payload = (ts[i + 3].toInt() and 0x10) != 0
            var off = i + 4
            if (adapt) off += 1 + (ts[off].toInt() and 0xff)
            val end = i + 188
            if (payload && off < end) {
                if (pusi && off + 9 <= end && ts[off].toInt() == 0 &&
                    ts[off + 1].toInt() == 0 && ts[off + 2].toInt() == 1
                ) {
                    val flags = ts[off + 7].toInt() and 0xff
                    if (firstPts90 == null && ((flags shr 6) == 2 || (flags shr 6) == 3)) {
                        firstPts90 = readPesTs(ts, off + 9)
                    }
                    val hdrLen = 9 + (ts[off + 8].toInt() and 0xff)
                    if (off + hdrLen < end) pes.write(ts, off + hdrLen, end - off - hdrLen)
                } else if (!pusi) {
                    pes.write(ts, off, end - off)
                }
            }
            i += 188
        }
        val es = pes.toByteArray()
        var p = 0
        while (p + 7 <= es.size) {
            if ((es[p].toInt() and 0xff) != 0xFF || (es[p + 1].toInt() and 0xf0) != 0xF0) {
                p++
                continue
            }
            val protectionAbsent = es[p + 1].toInt() and 1
            val frameLen = ((es[p + 3].toInt() and 0x03) shl 11) or
                ((es[p + 4].toInt() and 0xff) shl 3) or
                ((es[p + 5].toInt() and 0xff) shr 5)
            if (frameLen <= 7 || p + frameLen > es.size) break
            val hdr = if (protectionAbsent == 1) 7 else 9
            frames.add(es.copyOfRange(p + hdr, p + frameLen))
            p += frameLen
        }
        if (frames.isEmpty()) return null

        val timescale = SAMPLE_RATE.toLong()
        val base = firstPts90?.let { it * timescale / 90000L } ?: 0L
        val decodeTime = (base + shiftSamples).coerceAtLeast(0L)
        return buildFragment(frames, decodeTime, seq)
    }

    /** Fragment fMP4 da frame AAC grezzi (usato per il silenzio iniziale). */
    fun fragmentFromFrames(frames: List<ByteArray>, decodeTime: Long, seq: Int): ByteArray? {
        if (frames.isEmpty()) return null
        return buildFragment(frames, decodeTime.coerceAtLeast(0L), seq)
    }

    /** Frame AAC di silenzio (PCM zero → encoder AAC). */
    fun silenceFrames(count: Int, sampleRate: Int = SAMPLE_RATE, channels: Int = CHANNELS): List<ByteArray>? {
        if (count <= 0) return emptyList()
        var codec: android.media.MediaCodec? = null
        return try {
            val fmt = android.media.MediaFormat.createAudioFormat(
                android.media.MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels
            )
            fmt.setInteger(
                android.media.MediaFormat.KEY_AAC_PROFILE,
                android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC
            )
            fmt.setInteger(android.media.MediaFormat.KEY_BIT_RATE, 64000)
            fmt.setInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            val c = android.media.MediaCodec.createEncoderByType(android.media.MediaFormat.MIMETYPE_AUDIO_AAC)
            codec = c
            c.configure(fmt, null, null, android.media.MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
            val frames = ArrayList<ByteArray>()
            val info = android.media.MediaCodec.BufferInfo()
            val frameBytes = 1024 * channels * 2
            val zeros = ByteArray(frameBytes)
            var fed = 0
            var eos = false
            var guard = 0
            while (frames.size < count && guard++ < count * 6 + 100) {
                if (!eos) {
                    val inIdx = c.dequeueInputBuffer(5000)
                    if (inIdx >= 0) {
                        if (fed < count) {
                            val buf = c.getInputBuffer(inIdx)
                            if (buf != null) {
                                buf.clear()
                                val n = minOf(frameBytes, buf.capacity())
                                buf.put(zeros, 0, n)
                                val ptsUs = fed * 1024L * 1_000_000L / sampleRate
                                c.queueInputBuffer(inIdx, 0, n, ptsUs, 0)
                            } else c.queueInputBuffer(inIdx, 0, 0, 0, 0)
                            fed++
                        } else {
                            c.queueInputBuffer(inIdx, 0, 0, 0, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eos = true
                        }
                    }
                }
                val outIdx = c.dequeueOutputBuffer(info, 5000)
                if (outIdx >= 0) {
                    if (info.size > 0 && (info.flags and android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        val out = c.getOutputBuffer(outIdx)
                        if (out != null) {
                            out.position(info.offset)
                            out.limit(info.offset + info.size)
                            val f = ByteArray(info.size)
                            out.get(f)
                            frames.add(f)
                        }
                    }
                    c.releaseOutputBuffer(outIdx, false)
                }
            }
            frames
        } catch (t: Throwable) {
            android.util.Log.w("CastAudioFmp4", "silenceFrames failed: ${t.message}")
            null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }

    private fun buildFragment(frames: List<ByteArray>, decodeTime: Long, seq: Int): ByteArray {
        val tfhd = fullBox("tfhd", 0, 0x020000, u32(1))
        val tfdt = fullBox("tfdt", 1, 0, u64(decodeTime))
        val trunBody = ByteArrayOutputStream()
        trunBody.write(u32(frames.size))
        trunBody.write(u32(0)) // data_offset placeholder
        for (f in frames) {
            trunBody.write(u32(FRAME_SAMPLES))
            trunBody.write(u32(f.size))
        }
        val trunSize = 12 + trunBody.size()
        val mfhd0 = fullBox("mfhd", 0, 0, u32(seq))
        val trafHeaderSize = 8
        val moofHeaderSize = 8
        val dataOffset = moofHeaderSize + mfhd0.size + trafHeaderSize +
            tfhd.size + tfdt.size + trunSize + 8
        val trunBodyFixed = ByteArrayOutputStream()
        trunBodyFixed.write(u32(frames.size))
        trunBodyFixed.write(u32(dataOffset))
        for (f in frames) {
            trunBodyFixed.write(u32(FRAME_SAMPLES))
            trunBodyFixed.write(u32(f.size))
        }
        val trun = fullBox("trun", 0, 0x000001 or 0x000100 or 0x000200, trunBodyFixed.toByteArray())
        val mfhd = fullBox("mfhd", 0, 0, u32(seq))
        val traf = box("traf", concat(tfhd, tfdt, trun))
        val moof = box("moof", concat(mfhd, traf))
        val mdatPayload = ByteArrayOutputStream()
        for (f in frames) mdatPayload.write(f)
        val mdat = box("mdat", mdatPayload.toByteArray())
        return concat(moof, mdat)
    }

    private fun readPesTs(d: ByteArray, o: Int): Long =
        (((d[o].toLong() and 0x0e) shl 29) or
            ((d[o + 1].toLong() and 0xff) shl 22) or
            ((d[o + 2].toLong() and 0xfe) shl 14) or
            ((d[o + 3].toLong() and 0xff) shl 7) or
            ((d[o + 4].toLong() and 0xfe) shr 1))

    // ------------------------------------------------------------ boxing

    private fun box(type: String, vararg payload: ByteArray): ByteArray {
        val body = concat(*payload)
        return concat(u32(body.size + 8), type.toByteArray(), body)
    }

    private fun fullBox(type: String, version: Int, flags: Int, vararg payload: ByteArray): ByteArray {
        val body = concat(byteArrayOf(version.toByte(), (flags shr 16).toByte(), (flags shr 8).toByte(), flags.toByte()), *payload)
        return concat(u32(body.size + 8), type.toByteArray(), body)
    }

    private fun desc(tag: Int, payload: ByteArray): ByteArray =
        concat(byteArrayOf(tag.toByte(), payload.size.toByte()), payload)

    private fun identityMatrix(): ByteArray = concat(
        u32(0x00010000), u32(0), u32(0),
        u32(0), u32(0x00010000), u32(0),
        u32(0), u32(0), u32(0x40000000)
    )

    private fun concat(vararg arrays: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (a in arrays) out.write(a)
        return out.toByteArray()
    }

    private fun u16(v: Int): ByteArray = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun u32(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(v).array()
    private fun u64(v: Long): ByteArray = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(v).array()
}
