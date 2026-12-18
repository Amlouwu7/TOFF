package com.amlouwu7.toff.engine

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.amlouwu7.toff.audio.PcmFormat
import java.util.ArrayDeque

/**
 * Base común para decodificadores MediaExtractor + MediaCodec: alimenta
 * muestras al codec y encola el PCM de salida para que [decodeNext] lo
 * consuma.
 *
 * Las subclases declaran el MIME de pista a decodificar ([targetMime]) y
 * pueden ajustar el formato de entrada ([configureFormat]), el buffering de
 * entrada ([queueInputBuffer]), el formato de salida reportado
 * ([onOutputFormatChanged]) y la transformación de cada chunk
 * ([transformChunk]).
 *
 * La fuente se abre vía FileDescriptor (compatible con todos los niveles de
 * API y con URIs content:// de MediaStore y document:// de SAF, sin root).
 */
abstract class MediaCodecPcmDecoder : AudioDecoder {

    protected var extractor: MediaExtractor? = null
    protected var codec: MediaCodec? = null

    private var _format: PcmFormat? = null
    override val format: PcmFormat? get() = _format

    private val outQueue = ArrayDeque<ByteArray>()
    private var inputEos = false
    private var outputEos = false

    /** MIME de la pista de audio a decodificar (p. ej. "audio/flac"). */
    protected abstract val targetMime: String

    // --- AudioDecoder ---

    override fun prepare(context: Context, uri: Uri): Boolean {
        releaseInternal()
        return try {
            val ext = MediaExtractor()
            openExtractor(ext, context, uri)
            var track = -1
            for (i in 0 until ext.trackCount) {
                val f = ext.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.equals(targetMime, ignoreCase = true)) {
                    track = i
                    break
                }
            }
            if (track < 0) {
                ext.release()
                return false
            }
            ext.selectTrack(track)
            extractor = ext
            startCodec(configureFormat(ext.getTrackFormat(track)))
        } catch (_: Throwable) {
            releaseInternal()
            false
        }
    }

    override fun awaitFormat(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (_format == null && !outputEos && System.currentTimeMillis() < deadline) {
            if (!drainOnce()) break
            if (outQueue.isEmpty() && _format == null) sleepQuiet(2)
        }
        return _format != null
    }

    override fun decodeNext(dst: ByteArray): Int {
        if (outQueue.isNotEmpty()) {
            val chunk = outQueue.removeFirst()
            val n = minOf(chunk.size, dst.size)
            chunk.copyInto(dst, 0, 0, n)
            if (n < chunk.size) outQueue.addFirst(chunk.copyOfRange(n, chunk.size))
            return n
        }
        if (outputEos) return -1
        val deadline = System.currentTimeMillis() + 2000L
        while (outQueue.isEmpty() && !outputEos && System.currentTimeMillis() < deadline) {
            if (!drainOnce()) return -2
            if (outQueue.isEmpty()) sleepQuiet(2)
        }
        if (outQueue.isNotEmpty()) return decodeNext(dst)
        return if (outputEos) -1 else 0
    }

    override fun seekToMs(ms: Long): Boolean {
        val ext = extractor ?: return false
        val c = codec ?: return false
        return try {
            outQueue.clear()
            inputEos = false
            outputEos = false
            c.flush()
            ext.seekTo(ms.coerceAtLeast(0L) * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            c.start()
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun release() {
        releaseInternal()
    }

    // --- Hooks para subclases ---

    /** Ajusta el MediaFormat de entrada antes de configure (p. ej. AC-4). */
    protected open fun configureFormat(base: MediaFormat): MediaFormat = base

    /** Encola una muestra del extractor al codec. false = fin de stream. */
    protected open fun queueInputBuffer(codec: MediaCodec, inIdx: Int): Boolean {
        val buf = codec.getInputBuffer(inIdx) ?: return false
        val ext = extractor ?: return false
        val sampleSize = ext.readSampleData(buf, 0)
        if (sampleSize < 0) {
            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            return false
        }
        codec.queueInputBuffer(inIdx, 0, sampleSize, ext.sampleTime, 0)
        ext.advance()
        return true
    }

    /** El codec reportó su formato de salida; establece [format]. */
    protected open fun onOutputFormatChanged(of: MediaFormat) {
        val sr = if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
            of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        } else 44100
        val ch = if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
            of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        } else 2
        val enc = if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            of.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else AudioFormat.ENCODING_PCM_16BIT
        setFormat(PcmFormat(sr, ch, enc))
    }

    /** Transforma un chunk PCM decodificado antes de encolarlo. */
    protected open fun transformChunk(raw: ByteArray): ByteArray = raw

    /** Codec instance; las subclases pueden forzar un decodificador concreto. */
    protected open fun createCodec(): MediaCodec = MediaCodec.createDecoderByType(targetMime)

    // --- Internos compartidos ---

    /** Abre el extractor sobre el URI vía FileDescriptor (sin root). */
    protected fun openExtractor(ext: MediaExtractor, context: Context, uri: Uri) {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("No se pudo abrir la fuente: $uri")
        pfd.use { ext.setDataSource(it.fileDescriptor) }
    }

    /** Configura e inicia el codec con el formato dado. */
    protected fun startCodec(fmt: MediaFormat): Boolean {
        return try {
            val c = createCodec()
            c.configure(fmt, null, null, 0)
            c.start()
            afterCodecStarted(c)
            codec = c
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Llamado justo después de codec.start() (p. ej. setParameters AC-4). */
    protected open fun afterCodecStarted(codec: MediaCodec) {}

    protected fun setFormat(f: PcmFormat?) {
        _format = f
    }

    /**
     * Una ronda de feed/drain del codec.
     * @return false si el codec ya no es utilizable.
     */
    private fun drainOnce(): Boolean {
        val c = codec ?: return false
        val info = MediaCodec.BufferInfo()
        return try {
            if (!inputEos) {
                val inIdx = c.dequeueInputBuffer(0)
                if (inIdx >= 0) {
                    if (!queueInputBuffer(c, inIdx)) inputEos = true
                }
            }
            val outIdx = c.dequeueOutputBuffer(info, 0)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    onOutputFormatChanged(c.outputFormat)
                }
                outIdx >= 0 -> {
                    val ob = c.getOutputBuffer(outIdx)
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        val arr = ByteArray(info.size)
                        ob.get(arr)
                        outQueue.addLast(transformChunk(arr))
                    }
                    c.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEos = true
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    protected fun releaseInternal() {
        outQueue.clear()
        inputEos = false
        outputEos = false
        _format = null
        try {
            codec?.stop()
        } catch (_: Throwable) {
        }
        try {
            codec?.release()
        } catch (_: Throwable) {
        }
        codec = null
        try {
            extractor?.release()
        } catch (_: Throwable) {
        }
        extractor = null
    }

    private fun sleepQuiet(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }
}
