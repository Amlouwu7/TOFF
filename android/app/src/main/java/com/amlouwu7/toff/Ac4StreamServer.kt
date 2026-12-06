package com.amlouwu7.toff

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Bundle
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

object Ac4StreamServer {

    const val PORT = 6605

    private const val KEY_PRES_ID = "audio-presentation-id"
    private const val KEY_PRES_ID_ALT = "audio-presentation-presentation-id"
    private const val KEY_PROG_ID = "audio-presentation-program-id"

    data class M4aMeta(
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long
    )

    private data class DecoderRecipe(
        val name: String,
        val presId: Int?,
        val progId: Int?,
        val includeCsd0: Boolean,
        val stripPresInfo: Boolean,
        val daxMode: Int, // -1 = system default, 0 = dax off, 1 = dax on (no endpoint), 2 = dax on (ep 0), 3 = dax on (ep 1)
        val wrapSync: Boolean
    )

    private val BASE_RECIPES = listOf(
        DecoderRecipe("pres0_csd0_sysdax", 0, 0, includeCsd0 = true, stripPresInfo = false, daxMode = -1, wrapSync = false),
        DecoderRecipe("pres1_csd0_sysdax", 1, 0, includeCsd0 = true, stripPresInfo = false, daxMode = -1, wrapSync = false),
        DecoderRecipe("pres0_csd0_daxon", 0, 0, includeCsd0 = true, stripPresInfo = false, daxMode = 1, wrapSync = false),
        DecoderRecipe("pres1_csd0_daxon", 1, 0, includeCsd0 = true, stripPresInfo = false, daxMode = 1, wrapSync = false),
        DecoderRecipe("pres0_nocsd_sysdax", 0, 0, includeCsd0 = false, stripPresInfo = false, daxMode = -1, wrapSync = false),
        DecoderRecipe("pres1_nocsd_sysdax", 1, 0, includeCsd0 = false, stripPresInfo = false, daxMode = -1, wrapSync = false),
        DecoderRecipe("pres0_csd0_ep0", 0, 0, includeCsd0 = true, stripPresInfo = false, daxMode = 2, wrapSync = false),
        DecoderRecipe("pres0_csd0_ep1", 0, 0, includeCsd0 = true, stripPresInfo = false, daxMode = 3, wrapSync = false),
        DecoderRecipe("pres0_csd0_daxoff", 0, 0, includeCsd0 = true, stripPresInfo = false, daxMode = 0, wrapSync = false),
        DecoderRecipe("pres0_strip_sysdax", 0, 0, includeCsd0 = true, stripPresInfo = true, daxMode = -1, wrapSync = false),
        DecoderRecipe("pres0_sync_sysdax", 0, 0, includeCsd0 = true, stripPresInfo = false, daxMode = -1, wrapSync = true),
        DecoderRecipe("pres1_sync_sysdax", 1, 0, includeCsd0 = true, stripPresInfo = false, daxMode = -1, wrapSync = true)
    )

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private val metaCache = ConcurrentHashMap<String, M4aMeta>()
    private val cachedRecipe = AtomicReference<DecoderRecipe?>(null)

    fun start(context: Context) {
        if (running) return
        running = true
        val appCtx = context.applicationContext
        Thread({
            try {
                val ss = ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1")).apply {
                    reuseAddress = true
                }
                serverSocket = ss
                while (running) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    Thread({ handleClient(appCtx, client) }, "TOFF-Ac4Client").start()
                }
            } catch (_: Exception) {
            } finally {
                running = false
            }
        }, "TOFF-Ac4Server").start()
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    fun getMetadata(context: Context, relPath: String): M4aMeta {
        metaCache[relPath]?.let { return it }
        val fallbackTitle = File(relPath).nameWithoutExtension.ifBlank { "Dolby Atmos" }
        var tempCopy: File? = null
        val file = resolveReadableFile(context, relPath) { tempCopy = it }
        val meta = if (file != null && file.exists()) {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(file.absolutePath)
                val t = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    ?.takeIf { it.isNotBlank() } ?: fallbackTitle
                val a = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?.takeIf { it.isNotBlank() } ?: "Dolby Atmos"
                val al = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                    ?.takeIf { it.isNotBlank() } ?: ""
                val d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                M4aMeta(t, a, al, d)
            } catch (_: Exception) {
                M4aMeta(fallbackTitle, "Dolby Atmos", "", 0L)
            } finally {
                try { mmr.release() } catch (_: Exception) {}
                tempCopy?.delete()
            }
        } else {
            M4aMeta(fallbackTitle, "Dolby Atmos", "", 0L)
        }
        metaCache[relPath] = meta
        return meta
    }

    fun extractEmbeddedArt(context: Context, relPath: String): ByteArray? {
        var tempCopy: File? = null
        val file = resolveReadableFile(context, relPath) { tempCopy = it } ?: return null
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            mmr.embeddedPicture
        } catch (_: Exception) {
            null
        } finally {
            try { mmr.release() } catch (_: Exception) {}
            tempCopy?.delete()
        }
    }

    private fun resolveReadableFile(
        context: Context,
        relPath: String,
        onTempCreated: (File) -> Unit
    ): File? {
        val cleanRel = relPath.trimStart('/')
        val direct = File("/sdcard/Music/Tidal", cleanRel)
        if (direct.exists() && direct.canRead() && direct.length() > 0L) {
            return direct
        }
        val su = findSu() ?: return null
        val tmp = File(context.cacheDir, "ac4_${System.nanoTime()}.m4a")
        val rootSrc = "/data/media/0/Music/Tidal/$cleanRel".replace("'", "'\\''")
        return try {
            Runtime.getRuntime().exec(
                arrayOf(su, "-c", "cp '$rootSrc' '${tmp.absolutePath}' && chmod 666 '${tmp.absolutePath}'")
            ).waitFor()
            if (tmp.exists() && tmp.length() > 0L) {
                onTempCreated(tmp)
                tmp
            } else {
                tmp.delete()
                null
            }
        } catch (_: Exception) {
            tmp.delete()
            null
        }
    }

    private fun extractDac4Payload(m4aFile: File): ByteArray? {
        return try {
            RandomAccessFile(m4aFile, "r").use { raf ->
                val len = raf.length()
                val moov = findBox(raf, 0L, len, "moov") ?: return null
                val trak = findBox(raf, moov.first + 8L, moov.second, "trak") ?: return null
                val mdia = findBox(raf, trak.first + 8L, trak.second, "mdia") ?: return null
                val minf = findBox(raf, mdia.first + 8L, mdia.second, "minf") ?: return null
                val stbl = findBox(raf, minf.first + 8L, minf.second, "stbl") ?: return null
                val stsd = findBox(raf, stbl.first + 8L, stbl.second, "stsd") ?: return null
                val ac4 = findBox(raf, stsd.first + 16L, stsd.second, "ac-4") ?: return null
                val dac4 = findBox(raf, ac4.first + 36L, ac4.second, "dac4") ?: return null
                val payloadLen = (dac4.second - dac4.first - 8L).toInt()
                if (payloadLen <= 0 || payloadLen > 1024) return null
                val buf = ByteArray(payloadLen)
                raf.seek(dac4.first + 8L)
                raf.readFully(buf)
                buf
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun findBox(raf: RandomAccessFile, start: Long, end: Long, target: String): Pair<Long, Long>? {
        var pos = start
        val hdr = ByteArray(8)
        while (pos + 8L <= end) {
            raf.seek(pos)
            if (raf.read(hdr) < 8) return null
            val sz = ((hdr[0].toLong() and 0xFF) shl 24) or
                ((hdr[1].toLong() and 0xFF) shl 16) or
                ((hdr[2].toLong() and 0xFF) shl 8) or
                (hdr[3].toLong() and 0xFF)
            if (sz < 8L || pos + sz > end) return null
            val tag = String(hdr, 4, 4, Charsets.US_ASCII)
            if (tag == target) return Pair(pos, pos + sz)
            pos += sz
        }
        return null
    }

    private fun buildCandidateRecipes(extractor: MediaExtractor, trackIndex: Int): List<DecoderRecipe> {
        val list = mutableListOf<DecoderRecipe>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val presentations = extractor.getAudioPresentations(trackIndex)
                for (p in presentations) {
                    list.add(
                        DecoderRecipe(
                            name = "ext_pres${p.presentationId}_prog${p.programId}_csd0",
                            presId = p.presentationId,
                            progId = p.programId,
                            includeCsd0 = true,
                            stripPresInfo = false,
                            daxMode = -1,
                            wrapSync = false
                        )
                    )
                    list.add(
                        DecoderRecipe(
                            name = "ext_pres${p.presentationId}_prog${p.programId}_daxon",
                            presId = p.presentationId,
                            progId = p.programId,
                            includeCsd0 = true,
                            stripPresInfo = false,
                            daxMode = 1,
                            wrapSync = false
                        )
                    )
                }
            } catch (_: Throwable) {}
        }
        list.addAll(BASE_RECIPES)
        return list
    }

    private fun readHttpLine(ins: InputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = ins.read()
            if (b == -1) return if (baos.size() > 0) baos.toString("UTF-8") else null
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString("UTF-8")
    }

    private fun normalizeTo16BitPcm(raw: ByteArray, pcmEncoding: Int): ByteArray {
        return when (pcmEncoding) {
            4 -> {
                val samples = raw.size / 4
                val inBuf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                val outBuf = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until samples) {
                    val f = inBuf.getFloat(i * 4).coerceIn(-1.0f, 1.0f)
                    outBuf.putShort((f * 32767.0f).toInt().toShort())
                }
                outBuf.array()
            }
            22 -> {
                val samples = raw.size / 4
                val inBuf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                val outBuf = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until samples) {
                    val v = inBuf.getInt(i * 4) shr 16
                    outBuf.putShort(v.coerceIn(-32768, 32767).toShort())
                }
                outBuf.array()
            }
            21 -> {
                val samples = raw.size / 3
                val outBuf = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until samples) {
                    val b1 = raw[i * 3 + 1].toInt() and 0xFF
                    val b2 = raw[i * 3 + 2].toInt()
                    outBuf.putShort(((b2 shl 8) or b1).toShort())
                }
                outBuf.array()
            }
            else -> raw
        }
    }

    private fun toStereo16Pcm(raw: ByteArray, inChannels: Int, pcmEncoding: Int): ByteArray {
        val pcm16 = normalizeTo16BitPcm(raw, pcmEncoding)
        if (inChannels == 2) return pcm16
        val totalSamples = pcm16.size / 2
        if (totalSamples == 0) return ByteArray(0)
        val inBuf = ByteBuffer.wrap(pcm16).order(ByteOrder.LITTLE_ENDIAN)
        if (inChannels <= 1) {
            val outBuf = ByteBuffer.allocate(totalSamples * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until totalSamples) {
                val s = inBuf.getShort(i * 2)
                outBuf.putShort(s)
                outBuf.putShort(s)
            }
            return outBuf.array()
        }
        val frames = totalSamples / inChannels
        val outBuf = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (f in 0 until frames) {
            val base = f * inChannels * 2
            val l = inBuf.getShort(base).toFloat()
            val r = inBuf.getShort(base + 2).toFloat()
            val c = if (inChannels >= 3) inBuf.getShort(base + 4).toFloat() else 0f
            val ls = if (inChannels >= 5) inBuf.getShort(base + 8).toFloat() else 0f
            val rs = if (inChannels >= 6) inBuf.getShort(base + 10).toFloat() else 0f
            val lrs = if (inChannels >= 7) inBuf.getShort(base + 12).toFloat() else 0f
            val rrs = if (inChannels >= 8) inBuf.getShort(base + 14).toFloat() else 0f
            val outL = (l + 0.707f * c + 0.707f * ls + 0.5f * lrs).toInt().coerceIn(-32768, 32767).toShort()
            val outR = (r + 0.707f * c + 0.707f * rs + 0.5f * rrs).toInt().coerceIn(-32768, 32767).toShort()
            outBuf.putShort(outL)
            outBuf.putShort(outR)
        }
        return outBuf.array()
    }

    private fun buildConfiguredFormat(
        base: MediaFormat,
        dac4: ByteArray?,
        recipe: DecoderRecipe
    ): MediaFormat {
        val sr = if (base.containsKey(MediaFormat.KEY_SAMPLE_RATE)) base.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48000
        val ch = if (base.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) base.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
        val fmt = MediaFormat.createAudioFormat("audio/ac4", sr, ch)

        for (intKey in listOf(MediaFormat.KEY_MAX_INPUT_SIZE, "encoder-delay", "encoder-padding", "track-id")) {
            if (base.containsKey(intKey)) fmt.setInteger(intKey, base.getInteger(intKey))
        }
        if (base.containsKey(MediaFormat.KEY_LANGUAGE)) {
            base.getString(MediaFormat.KEY_LANGUAGE)?.let { fmt.setString(MediaFormat.KEY_LANGUAGE, it) }
        }
        if (base.containsKey(MediaFormat.KEY_DURATION)) {
            fmt.setLong(MediaFormat.KEY_DURATION, base.getLong(MediaFormat.KEY_DURATION))
        }
        if (!recipe.stripPresInfo && base.containsKey("audio-presentation-info")) {
            val bb = base.getByteBuffer("audio-presentation-info")
            if (bb != null) {
                val dup = bb.duplicate()
                val arr = ByteArray(dup.remaining())
                dup.get(arr)
                fmt.setByteBuffer("audio-presentation-info", ByteBuffer.wrap(arr))
            }
        }
        if (recipe.includeCsd0 && dac4 != null && dac4.isNotEmpty()) {
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(dac4))
        }
        if (recipe.presId != null) {
            fmt.setInteger(KEY_PRES_ID, recipe.presId)
            fmt.setInteger(KEY_PRES_ID_ALT, recipe.presId)
            fmt.setInteger("algo.audio-presentation-id", recipe.presId)
        }
        if (recipe.progId != null) {
            fmt.setInteger(KEY_PROG_ID, recipe.progId)
        }
        fmt.setInteger("dolby.output-level", -16)
        fmt.setInteger("dolby.dialog-enhancement-gain", 0)
        when (recipe.daxMode) {
            0 -> {
                fmt.setInteger("dolby.dax-state", 0)
                fmt.setInteger("dolby.active-device", 8)
            }
            1 -> {
                fmt.setInteger("dolby.dax-state", 1)
                fmt.setInteger("dolby.profile-index", 2)
                fmt.setInteger("dolby.active-device", 8)
            }
            2 -> {
                fmt.setInteger("dolby.dax-state", 1)
                fmt.setInteger("dolby.profile-index", 2)
                fmt.setInteger("dolby.active-device", 1024)
            }
            3 -> {
                fmt.setInteger("dolby.dax-state", 1)
                fmt.setInteger("dolby.profile-index", 0)
                fmt.setInteger("dolby.active-device", 8)
            }
        }
        return fmt
    }

    private fun openAc4Decoder(
        baseFormat: MediaFormat,
        dac4: ByteArray?,
        recipe: DecoderRecipe
    ): MediaCodec {
        val fmt = buildConfiguredFormat(baseFormat, dac4, recipe)
        val codec = MediaCodec.createDecoderByType("audio/ac4")
        codec.configure(fmt, null, null, 0)
        codec.start()
        val params = Bundle()
        if (recipe.presId != null) {
            params.putInt(KEY_PRES_ID, recipe.presId)
            params.putInt(KEY_PRES_ID_ALT, recipe.presId)
            params.putInt("algo.audio-presentation-id", recipe.presId)
        }
        if (recipe.progId != null) {
            params.putInt(KEY_PROG_ID, recipe.progId)
        }
        params.putInt("dolby.output-level", -16)
        params.putInt("dolby.dialog-enhancement-gain", 0)
        when (recipe.daxMode) {
            0 -> {
                params.putInt("dolby.dax-state", 0)
                params.putInt("dolby.active-device", 8)
            }
            1 -> {
                params.putInt("dolby.dax-state", 1)
                params.putInt("dolby.profile-index", 2)
                params.putInt("dolby.active-device", 8)
            }
            2 -> {
                params.putInt("dolby.dax-state", 1)
                params.putInt("dolby.profile-index", 2)
                params.putInt("dolby.active-device", 1024)
            }
            3 -> {
                params.putInt("dolby.dax-state", 1)
                params.putInt("dolby.profile-index", 0)
                params.putInt("dolby.active-device", 8)
            }
        }
        if (!params.isEmpty) {
            try { codec.setParameters(params) } catch (_: Exception) {}
        }
        return codec
    }

    private fun queueSample(
        codec: MediaCodec,
        inIdx: Int,
        extractor: MediaExtractor,
        wrapSyncHeader: Boolean
    ): Int {
        val inBuf = codec.getInputBuffer(inIdx) ?: return -1
        inBuf.clear()
        val pts = extractor.sampleTime
        if (!wrapSyncHeader) {
            val sampleSize = extractor.readSampleData(inBuf, 0)
            if (sampleSize < 0) {
                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                return -1
            }
            codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
            extractor.advance()
            return sampleSize
        } else {
            val sampleSize = extractor.readSampleData(inBuf, 7)
            if (sampleSize < 0) {
                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                return -1
            }
            if (sampleSize < 0xFFFF) {
                inBuf.position(3)
                inBuf.put(0xAC.toByte())
                inBuf.put(0x40.toByte())
                inBuf.put(((sampleSize shr 8) and 0xFF).toByte())
                inBuf.put((sampleSize and 0xFF).toByte())
                codec.queueInputBuffer(inIdx, 3, sampleSize + 4, pts, 0)
            } else {
                inBuf.position(0)
                inBuf.put(0xAC.toByte())
                inBuf.put(0x40.toByte())
                inBuf.put(0xFF.toByte())
                inBuf.put(0xFF.toByte())
                inBuf.put(((sampleSize shr 16) and 0xFF).toByte())
                inBuf.put(((sampleSize shr 8) and 0xFF).toByte())
                inBuf.put((sampleSize and 0xFF).toByte())
                codec.queueInputBuffer(inIdx, 0, sampleSize + 7, pts, 0)
            }
            extractor.advance()
            return sampleSize
        }
    }

    private data class ProbeMetrics(
        val fed: Int,
        val outBytes: Int,
        val nonZero: Int,
        val peakSample: Int,
        val outInfo: String
    )

    private fun testRecipe(
        m4aFile: File,
        trackIndex: Int,
        baseFormat: MediaFormat,
        dac4: ByteArray?,
        recipe: DecoderRecipe,
        maxPackets: Int = 16
    ): ProbeMetrics {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var fed = 0
        var outBytes = 0
        var nonZero = 0
        var peakSample = 0
        var outInfo = "default"
        try {
            extractor.setDataSource(m4aFile.absolutePath)
            extractor.selectTrack(trackIndex)
            val dur = if (baseFormat.containsKey(MediaFormat.KEY_DURATION)) baseFormat.getLong(MediaFormat.KEY_DURATION) else 0L
            if (dur > 20_000_000L) {
                extractor.seekTo(15_000_000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            } else if (dur > 6_000_000L) {
                extractor.seekTo(3_000_000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }
            val activeCodec = openAc4Decoder(baseFormat, dac4, recipe)
            codec = activeCodec
            val info = MediaCodec.BufferInfo()
            var eos = false
            val deadline = System.currentTimeMillis() + 900L
            while (!eos && fed < maxPackets && System.currentTimeMillis() < deadline) {
                val inIdx = activeCodec.dequeueInputBuffer(5_000)
                if (inIdx >= 0) {
                    val sz = queueSample(activeCodec, inIdx, extractor, recipe.wrapSync)
                    if (sz < 0) eos = true else fed++
                }
                val outIdx = activeCodec.dequeueOutputBuffer(info, 5_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = activeCodec.outputFormat
                        val sr = if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) of.getInteger(MediaFormat.KEY_SAMPLE_RATE) else -1
                        val ch = if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) of.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else -1
                        val enc = if (of.containsKey("pcm-encoding")) of.getInteger("pcm-encoding") else -1
                        outInfo = "sr=$sr,ch=$ch,enc=$enc"
                    }
                    outIdx >= 0 -> {
                        val ob = activeCodec.getOutputBuffer(outIdx)
                        if (ob != null && info.size > 0) {
                            ob.position(info.offset)
                            ob.limit(info.offset + info.size)
                            val arr = ByteArray(info.size)
                            ob.get(arr)
                            outBytes += arr.size
                            for (b in arr) {
                                if (b.toInt() != 0) nonZero++
                            }
                            val sb = ByteBuffer.wrap(arr).order(ByteOrder.LITTLE_ENDIAN)
                            for (i in 0 until arr.size / 2) {
                                val v = abs(sb.getShort(i * 2).toInt())
                                if (v > peakSample) peakSample = v
                            }
                        }
                        activeCodec.releaseOutputBuffer(outIdx, false)
                        if (nonZero > 32) break
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eos = true
                    }
                }
            }
        } catch (t: Throwable) {
            outInfo = "err=${t.javaClass.simpleName}"
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
        return ProbeMetrics(fed, outBytes, nonZero, peakSample, outInfo)
    }

    private fun resolveWorkingRecipe(
        m4aFile: File,
        trackIndex: Int,
        baseFormat: MediaFormat,
        dac4: ByteArray?,
        candidates: List<DecoderRecipe>
    ): DecoderRecipe {
        cachedRecipe.get()?.let { return it }
        for (recipe in candidates) {
            val m = testRecipe(m4aFile, trackIndex, baseFormat, dac4, recipe, 16)
            if (m.nonZero > 32) {
                cachedRecipe.set(recipe)
                return recipe
            }
        }
        return candidates.firstOrNull() ?: BASE_RECIPES[0]
    }

    private fun runDebugProbe(context: Context, relPath: String): String {
        val sb = StringBuilder()
        var tempCopy: File? = null
        val m4aFile = resolveReadableFile(context, relPath) { tempCopy = it }
        if (m4aFile == null || !m4aFile.exists()) {
            return "File not found: $relPath\n"
        }
        try {
            val dac4 = extractDac4Payload(m4aFile)
            sb.append("dac4_bytes=${dac4?.size ?: -1}\n")
            val extractor = MediaExtractor()
            var track = -1
            var fmt: MediaFormat? = null
            var candidates: List<DecoderRecipe> = BASE_RECIPES
            try {
                extractor.setDataSource(m4aFile.absolutePath)
                for (i in 0 until extractor.trackCount) {
                    val f = extractor.getTrackFormat(i)
                    if ((f.getString(MediaFormat.KEY_MIME) ?: "").equals("audio/ac4", true)) {
                        track = i
                        fmt = f
                        candidates = buildCandidateRecipes(extractor, i)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            val presList = extractor.getAudioPresentations(i)
                            sb.append("extractor_presentations=${presList.map { "id=${it.presentationId}/prog=${it.programId}" }}\n")
                        }
                        break
                    }
                }
            } finally {
                try { extractor.release() } catch (_: Exception) {}
            }
            if (track < 0 || fmt == null) {
                return sb.append("No audio/ac4 track\n").toString()
            }
            for (recipe in candidates) {
                val m = testRecipe(m4aFile, track, fmt, dac4, recipe, 18)
                sb.append("${recipe.name}: fed=${m.fed} out=${m.outBytes} nonZero=${m.nonZero} peak=${m.peakSample} (${m.outInfo})\n")
                if (m.nonZero > 32) {
                    cachedRecipe.set(recipe)
                    break
                }
            }
        } finally {
            tempCopy?.delete()
        }
        return sb.toString()
    }

    private fun handleClient(context: Context, socket: Socket) {
        var tempCopy: File? = null
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            socket.soTimeout = 10_000
            val ins = socket.getInputStream()
            val out = BufferedOutputStream(socket.getOutputStream(), 32768)

            val reqLine = readHttpLine(ins) ?: return
            var rangeStart = 0L
            while (true) {
                val hdr = readHttpLine(ins) ?: break
                if (hdr.isEmpty()) break
                if (hdr.startsWith("Range:", ignoreCase = true)) {
                    val m = Regex("bytes=(\\d+)-").find(hdr)
                    if (m != null) {
                        rangeStart = m.groupValues[1].toLongOrNull() ?: 0L
                    }
                }
            }

            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val uri = parts[1]
            val qIdx = uri.indexOf("?f=")
            if (qIdx < 0) {
                out.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }
            val encodedPath = uri.substring(qIdx + 3).substringBefore("&")
            val relPath = URLDecoder.decode(encodedPath, "UTF-8")

            if (uri.startsWith("/debug")) {
                val report = runDebugProbe(context, relPath).toByteArray(Charsets.UTF_8)
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${report.size}\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(report)
                out.flush()
                return
            }

            val m4aFile = resolveReadableFile(context, relPath) { tempCopy = it }
            if (m4aFile == null || !m4aFile.exists()) {
                out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }

            val dac4 = extractDac4Payload(m4aFile)
            extractor.setDataSource(m4aFile.absolutePath)
            var audioTrack = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.equals("audio/ac4", ignoreCase = true)) {
                    audioTrack = i
                    trackFormat = fmt
                    break
                }
            }
            if (audioTrack < 0 || trackFormat == null) {
                out.write("HTTP/1.1 415 Unsupported Media Type\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }

            val candidates = buildCandidateRecipes(extractor, audioTrack)
            val recipe = resolveWorkingRecipe(m4aFile, audioTrack, trackFormat, dac4, candidates)

            extractor.selectTrack(audioTrack)
            var sampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 48000
            var decoderChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else 2
            var pcmEncoding = 2
            val outChannels = 2
            val durationUs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                trackFormat.getLong(MediaFormat.KEY_DURATION)
            } else 0L

            val bytesPerSec = sampleRate * outChannels * 2L
            val estPcmBytes = if (durationUs > 0L) {
                ((durationUs * sampleRate) / 1_000_000L) * outChannels * 2L
            } else {
                bytesPerSec * 300L
            }
            val totalWavBytes = 44L + estPcmBytes
            val safeRangeStart = rangeStart.coerceIn(0L, totalWavBytes)
            val contentLength = totalWavBytes - safeRangeStart

            val meta = getMetadata(context, relPath)
            val icyTitle = "${meta.artist} - ${meta.title}".replace("\r", " ").replace("\n", " ")

            val respHeaders = StringBuilder()
            if (safeRangeStart > 0L) {
                respHeaders.append("HTTP/1.1 206 Partial Content\r\n")
                respHeaders.append("Content-Range: bytes $safeRangeStart-${totalWavBytes - 1}/$totalWavBytes\r\n")
            } else {
                respHeaders.append("HTTP/1.1 200 OK\r\n")
            }
            respHeaders.append("Accept-Ranges: bytes\r\n")
            respHeaders.append("Content-Type: audio/wav\r\n")
            respHeaders.append("Content-Length: $contentLength\r\n")
            respHeaders.append("icy-name: $icyTitle\r\n")
            respHeaders.append("Connection: close\r\n\r\n")
            out.write(respHeaders.toString().toByteArray(Charsets.UTF_8))

            var bytesSent = 0L
            var decodedPcmBytes = 0L
            if (safeRangeStart < 44L) {
                val wavHdr = buildWavHeader(estPcmBytes, sampleRate, outChannels, 16)
                val off = safeRangeStart.toInt()
                val len = 44 - off
                out.write(wavHdr, off, len)
                bytesSent += len
            }

            val pcmSkipBytes = (safeRangeStart - 44L).coerceAtLeast(0L)
            val seekUs = if (pcmSkipBytes > 0L) (pcmSkipBytes * 1_000_000L) / bytesPerSec else 0L
            if (seekUs > 0L) {
                extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }

            val activeCodec = openAc4Decoder(trackFormat, dac4, recipe)
            codec = activeCodec
            val info = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false

            while (!sawOutputEos && running && bytesSent < contentLength) {
                if (!sawInputEos) {
                    val inIdx = activeCodec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val sz = queueSample(activeCodec, inIdx, extractor, recipe.wrapSync)
                        if (sz < 0) sawInputEos = true
                    }
                }

                val outIdx = activeCodec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val ofmt = activeCodec.outputFormat
                        if (ofmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = ofmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (ofmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            decoderChannels = ofmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        if (ofmt.containsKey("pcm-encoding")) {
                            pcmEncoding = ofmt.getInteger("pcm-encoding")
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = activeCodec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val rawChunk = ByteArray(info.size)
                            outBuf.get(rawChunk)
                            val stereoChunk = toStereo16Pcm(rawChunk, decoderChannels, pcmEncoding)
                            val remaining = (contentLength - bytesSent).toInt()
                            val toWrite = minOf(stereoChunk.size, remaining)
                            if (toWrite > 0) {
                                out.write(stereoChunk, 0, toWrite)
                                bytesSent += toWrite
                                decodedPcmBytes += toWrite
                            }
                        }
                        activeCodec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            sawOutputEos = true
                        }
                    }
                }
            }

            if (decodedPcmBytes > 0L && bytesSent < contentLength && running) {
                val pad = ByteArray(4096)
                while (bytesSent < contentLength) {
                    val step = minOf(pad.size.toLong(), contentLength - bytesSent).toInt()
                    out.write(pad, 0, step)
                    bytesSent += step
                }
            }
            out.flush()
        } catch (_: Exception) {
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
            try { socket.close() } catch (_: Exception) {}
            tempCopy?.delete()
        }
    }

    private fun buildWavHeader(pcmBytes: Long, sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = (channels * (bitsPerSample / 8)).toShort()
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
        hdr.putInt((36L + pcmBytes).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
        hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
        hdr.putInt(16)
        hdr.putShort(1.toShort())
        hdr.putShort(channels.toShort())
        hdr.putInt(sampleRate)
        hdr.putInt(byteRate)
        hdr.putShort(blockAlign)
        hdr.putShort(bitsPerSample.toShort())
        hdr.put("data".toByteArray(Charsets.US_ASCII))
        hdr.putInt(pcmBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        return hdr.array()
    }

    private fun findSu(): String? {
        val bins = listOf(
            "/debug_ramdisk/su",
            "/sbin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/ap/bin/su"
        )
        return bins.firstOrNull { File(it).canExecute() }
    }
}
