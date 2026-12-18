package com.amlouwu7.toff.engine

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.amlouwu7.toff.audio.PcmFormat
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Decodificador AC-4 (Dolby Atmos en .m4a) basado en MediaExtractor +
 * MediaCodec "audio/ac4".
 *
 * Núcleo extraído de Ac4StreamServer.kt (rama no-root, Fase 1) con estas
 * diferencias respecto al servidor HTTP original:
 *
 * - SIN root: la copia a cacheDir se hace vía ContentResolver (MediaStore/SAF
 *   ya conceden lectura); ya no se usa `su` ni `/data/media/0`.
 * - SIN servidor HTTP :6605 ni cabeceras WAV: el PCM se entrega directamente
 *   al motor de reproducción a través de [decodeNext].
 * - SIN claves vendor `dolby.*` ni bitmasks crudos de `active-device`
 *   (dolby.output-level / dax-state / profile-index / active-device /
 *   dialog-enhancement-gain eliminados). Se conservan las claves estándar
 *   AC-4 de presentation/program id y `csd-0`.
 * - Se conservan: recipes + probing (testRecipe/resolveWorkingRecipe),
 *   extracción dac4/csd-0, sync-wrap 0xAC40 y normalización PCM/downmix
 *   (incluidos los pcm-encoding vendor 21/22 que emite el decodificador).
 */
class Ac4Decoder : MediaCodecPcmDecoder() {

    override val targetMime: String = "audio/ac4"

    private data class DecoderRecipe(
        val name: String,
        val presId: Int?,
        val progId: Int?,
        val includeCsd0: Boolean,
        val stripPresInfo: Boolean,
        val wrapSync: Boolean
    )

    private var cacheFile: File? = null
    private var activeRecipe: DecoderRecipe? = null
    private var outChannels = 2
    private var outEncoding: Int = AudioFormat.ENCODING_PCM_16BIT

    // --- Ciclo de vida ---

    override fun prepare(context: Context, uri: Uri): Boolean {
        releaseInternal()
        cacheFile = null
        activeRecipe = null
        return try {
            // 1) Copia a cache: el parseo de dac4 necesita acceso aleatorio.
            //    Sin su: el ContentResolver respeta el permiso MediaStore/SAF.
            val cache = copyToCache(context, uri)
            cacheFile = cache

            // 2) Extractor sobre el archivo de cache.
            val ext = MediaExtractor()
            ext.setDataSource(cache.absolutePath)
            var track = -1
            var base: MediaFormat? = null
            for (i in 0 until ext.trackCount) {
                val f = ext.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.equals("audio/ac4", ignoreCase = true)) {
                    track = i
                    base = f
                    break
                }
            }
            if (track < 0 || base == null) {
                ext.release()
                return false
            }
            ext.selectTrack(track)
            extractor = ext

            // 3) dac4 (csd-0) + recipe ganadora (probing con cache global).
            val dac4 = extractDac4Payload(cache)
            val candidates = buildCandidateRecipes(ext, track)
            val recipe = resolveWorkingRecipe(cache, track, base, dac4, candidates)
            activeRecipe = recipe

            // 4) Codec con el formato configurado.
            startCodec(buildConfiguredFormat(base, dac4, recipe))
        } catch (_: Throwable) {
            releaseInternal()
            false
        }
    }

    override fun release() {
        releaseInternal()
        try {
            cacheFile?.delete()
        } catch (_: Throwable) {
        }
        cacheFile = null
    }

    // --- Hooks de la base ---

    override fun createCodec(): MediaCodec = MediaCodec.createDecoderByType("audio/ac4")

    override fun afterCodecStarted(codec: MediaCodec) {
        applyPresentationParams(codec, activeRecipe)
    }

    override fun queueInputBuffer(codec: MediaCodec, inIdx: Int): Boolean {
        val ext = extractor ?: return false
        return queueSampleFor(codec, inIdx, ext, activeRecipe?.wrapSync ?: false) >= 0
    }

    override fun onOutputFormatChanged(of: MediaFormat) {
        val sr = if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
            of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        } else 48000
        val ch = if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
            of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        } else 2
        val enc = if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            of.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else AudioFormat.ENCODING_PCM_16BIT

        outChannels = ch
        outEncoding = enc

        // Formato efectivo tras la transformación que aplicará transformChunk:
        // - multicanal (>2) → downmix estéreo 16-bit (como el servidor original)
        // - pcm-encoding vendor 21/22 → normalizado a 16-bit
        // - 16/24-packed/float estándar → pasan tal cual (preservan bit depth)
        val effCh = if (ch > 2) 2 else ch
        val effEnc = when {
            ch > 2 -> AudioFormat.ENCODING_PCM_16BIT
            enc == PCM_ENC_VENDOR_24A || enc == PCM_ENC_VENDOR_24B -> AudioFormat.ENCODING_PCM_16BIT
            else -> enc
        }
        setFormat(PcmFormat(sr, effCh, effEnc))
    }

    override fun transformChunk(raw: ByteArray): ByteArray {
        if (outChannels > 2) return toStereo16Pcm(raw, outChannels, outEncoding)
        if (outEncoding == PCM_ENC_VENDOR_24A || outEncoding == PCM_ENC_VENDOR_24B) {
            return normalizeTo16BitPcm(raw, outEncoding)
        }
        return raw
    }

    // --- Copia a cache (sin root) ---

    private fun copyToCache(context: Context, uri: Uri): File {
        val out = File(context.cacheDir, "toff_ac4_${System.nanoTime()}.m4a")
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("No se pudo abrir $uri")
        input.use { ins ->
            out.outputStream().use { os -> ins.copyTo(os) }
        }
        if (out.length() <= 0L) {
            out.delete()
            throw IllegalStateException("Copia vacía: $uri")
        }
        return out
    }

    // --- dac4 / cajas MP4 (port de Ac4StreamServer) ---

    private fun extractDac4Payload(m4aFile: File): ByteArray? {
        return try {
            java.io.RandomAccessFile(m4aFile, "r").use { raf ->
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

    private fun findBox(
        raf: java.io.RandomAccessFile, start: Long, end: Long, target: String
    ): Pair<Long, Long>? {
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

    // --- Recipes + probing (port de Ac4StreamServer, sin claves dolby.*) ---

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
                            wrapSync = false
                        )
                    )
                    list.add(
                        DecoderRecipe(
                            name = "ext_pres${p.presentationId}_prog${p.programId}_sync",
                            presId = p.presentationId,
                            progId = p.programId,
                            includeCsd0 = true,
                            stripPresInfo = false,
                            wrapSync = true
                        )
                    )
                }
            } catch (_: Throwable) {
            }
        }
        list.addAll(BASE_RECIPES)
        return list
    }

    private fun buildConfiguredFormat(
        base: MediaFormat,
        dac4: ByteArray?,
        recipe: DecoderRecipe
    ): MediaFormat {
        val sr = if (base.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
            base.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        } else 48000
        val ch = if (base.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
            base.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        } else 2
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
        recipe.presId?.let {
            fmt.setInteger(KEY_PRES_ID, it)
            fmt.setInteger(KEY_PRES_ID_ALT, it)
            fmt.setInteger("algo.audio-presentation-id", it)
        }
        recipe.progId?.let { fmt.setInteger(KEY_PROG_ID, it) }
        return fmt
    }

    private fun applyPresentationParams(codec: MediaCodec, recipe: DecoderRecipe?) {
        if (recipe == null) return
        val params = Bundle()
        recipe.presId?.let {
            params.putInt(KEY_PRES_ID, it)
            params.putInt(KEY_PRES_ID_ALT, it)
            params.putInt("algo.audio-presentation-id", it)
        }
        recipe.progId?.let { params.putInt(KEY_PROG_ID, it) }
        if (!params.isEmpty) {
            try {
                codec.setParameters(params)
            } catch (_: Exception) {
            }
        }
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
        applyPresentationParams(codec, recipe)
        return codec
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
            val dur = if (baseFormat.containsKey(MediaFormat.KEY_DURATION)) {
                baseFormat.getLong(MediaFormat.KEY_DURATION)
            } else 0L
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
                    val sz = queueSampleFor(activeCodec, inIdx, extractor, recipe.wrapSync)
                    if (sz < 0) eos = true else fed++
                }
                val outIdx = activeCodec.dequeueOutputBuffer(info, 5_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = activeCodec.outputFormat
                        val sr = if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) of.getInteger(MediaFormat.KEY_SAMPLE_RATE) else -1
                        val ch = if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) of.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else -1
                        val enc = if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) of.getInteger(MediaFormat.KEY_PCM_ENCODING) else -1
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
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
            try {
                extractor.release()
            } catch (_: Exception) {
            }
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

    // --- Alimentación del codec (sync-wrap 0xAC40, port de queueSample) ---

    private fun queueSampleFor(
        codec: MediaCodec,
        inIdx: Int,
        ext: MediaExtractor,
        wrap: Boolean
    ): Int {
        val buf = codec.getInputBuffer(inIdx) ?: return -1
        val sampleSize = ext.readSampleData(buf, if (wrap) 7 else 0)
        if (sampleSize < 0) {
            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            return -1
        }
        if (!wrap) {
            codec.queueInputBuffer(inIdx, 0, sampleSize, ext.sampleTime, 0)
        } else if (sampleSize < 0xFFFF) {
            buf.position(3)
            buf.put(0xAC.toByte())
            buf.put(0x40.toByte())
            buf.put(((sampleSize shr 8) and 0xFF).toByte())
            buf.put((sampleSize and 0xFF).toByte())
            codec.queueInputBuffer(inIdx, 3, sampleSize + 4, ext.sampleTime, 0)
        } else {
            buf.position(0)
            buf.put(0xAC.toByte())
            buf.put(0x40.toByte())
            buf.put(0xFF.toByte())
            buf.put(0xFF.toByte())
            buf.put(((sampleSize shr 16) and 0xFF).toByte())
            buf.put(((sampleSize shr 8) and 0xFF).toByte())
            buf.put((sampleSize and 0xFF).toByte())
            codec.queueInputBuffer(inIdx, 0, sampleSize + 7, ext.sampleTime, 0)
        }
        ext.advance()
        return sampleSize
    }

    // --- Normalización PCM / downmix (port literal de Ac4StreamServer) ---

    private fun normalizeTo16BitPcm(raw: ByteArray, pcmEncoding: Int): ByteArray {
        return when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val samples = raw.size / 4
                val inBuf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                val outBuf = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until samples) {
                    val f = inBuf.getFloat(i * 4).coerceIn(-1.0f, 1.0f)
                    outBuf.putShort((f * 32767.0f).toInt().toShort())
                }
                outBuf.array()
            }
            PCM_ENC_VENDOR_24B -> {
                val samples = raw.size / 4
                val inBuf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                val outBuf = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until samples) {
                    val v = inBuf.getInt(i * 4) shr 16
                    outBuf.putShort(v.coerceIn(-32768, 32767).toShort())
                }
                outBuf.array()
            }
            PCM_ENC_VENDOR_24A -> {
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

    companion object {
        private const val KEY_PRES_ID = "audio-presentation-id"
        private const val KEY_PRES_ID_ALT = "audio-presentation-presentation-id"
        private const val KEY_PROG_ID = "audio-presentation-program-id"

        /**
         * Valores de "pcm-encoding" observados en la salida de decodificadores
         * AC-4 vendor (21 = 24-bit packed-like de 3 bytes; 22 = 24-bit dentro
         * de int32). Se normalizan a 16-bit; los estándar (16/24-packed/float)
         * pasan intactos.
         */
        private const val PCM_ENC_VENDOR_24A = 21
        private const val PCM_ENC_VENDOR_24B = 22

        private val BASE_RECIPES = listOf(
            DecoderRecipe("pres0_csd0", 0, 0, includeCsd0 = true, stripPresInfo = false, wrapSync = false),
            DecoderRecipe("pres1_csd0", 1, 0, includeCsd0 = true, stripPresInfo = false, wrapSync = false),
            DecoderRecipe("pres0_nocsd", 0, 0, includeCsd0 = false, stripPresInfo = false, wrapSync = false),
            DecoderRecipe("pres1_nocsd", 1, 0, includeCsd0 = false, stripPresInfo = false, wrapSync = false),
            DecoderRecipe("pres0_sync", 0, 0, includeCsd0 = true, stripPresInfo = false, wrapSync = true),
            DecoderRecipe("pres1_sync", 1, 0, includeCsd0 = true, stripPresInfo = false, wrapSync = true),
            DecoderRecipe("pres0_strip", 0, 0, includeCsd0 = true, stripPresInfo = true, wrapSync = false)
        )

        /** Recipe ganadora cacheada entre pistas (mismo comportamiento que el original). */
        private val cachedRecipe = AtomicReference<DecoderRecipe?>(null)
    }
}
