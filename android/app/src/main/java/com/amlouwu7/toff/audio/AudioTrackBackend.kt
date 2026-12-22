package com.amlouwu7.toff.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

/**
 * Fallback funcional siempre disponible: AudioTrack estándar.
 *
 * - Preserva sample rate y profundidad de bits de origen cuando AudioTrack
 *   los soporta nativamente (16-bit, 24-bit packed, float); convierte solo
 *   como último recurso.
 * - Si hay un DAC USB conectado, lo usa como dispositivo preferido
 *   ([AudioTrack.setPreferredDevice]) aunque el audio pase por el mixer del
 *   sistema (modo [OutputMode.STANDARD]).
 *
 * Anti-cortes (Fase 1.1):
 * - Buffer grande: máx(6x getMinBufferSize, ~300 ms de PCM) para que el
 *   decodificador pueda ir por delante sin vaciar el buffer de hardware.
 * - [AudioTrack.PERFORMANCE_MODE_NONE] explícito (nunca LOW_LATENCY en música:
 *   reduce el buffer y provoca underruns).
 * - Escritura WRITE_BLOCKING en bucle hasta volcar todos los bytes del chunk.
 * - [diagnostics] expone underruns de hardware y buffer real para depuración.
 */
class AudioTrackBackend(private val context: Context) : AudioOutputBackend {

    override val mode: OutputMode = OutputMode.STANDARD

    override var detail: String = "AudioTrack → salida del sistema"
        private set

    private var track: AudioTrack? = null
    private var sourceEncoding: Int = AudioFormat.ENCODING_PCM_16BIT
    private var targetEncoding: Int? = null // no-null = conversión necesaria
    private var playedEncoding: Int = AudioFormat.ENCODING_PCM_16BIT

    // Guardados para diagnostics()
    private var bufferBytes: Int = 0
    private var bytesPerSecond: Long = 1
    private var diagChannels: Int = 0
    private var diagSampleRate: Int = 0

    override fun isAvailable(): Boolean = true

    override fun open(format: PcmFormat): Boolean {
        close()
        return try {
            val native = PcmFormats.nativeEncodingFor(format.pcmEncoding)
            val encoding: Int
            if (native != null) {
                // 8/16/24-packed/float: AudioTrack lo soporta nativo → sin conversión.
                encoding = native
                targetEncoding = null
            } else {
                // Alta precisión no nativa (p. ej. 32-bit int): convertir a FLOAT
                // (preserva >=24-bit de mantisa) en vez de truncar a 16-bit.
                encoding = AudioFormat.ENCODING_PCM_FLOAT
                targetEncoding = encoding
            }
            sourceEncoding = format.pcmEncoding
            playedEncoding = encoding

            val mask = PcmFormats.channelMaskFor(format.channelCount)
            val minBuf = AudioTrack.getMinBufferSize(format.sampleRate, mask, encoding)
            if (minBuf <= 0) return false

            // Buffer anti-underrun con el encoding que SUENA en AudioTrack.
            val frameBytes = maxOf(1, format.channelCount * PcmFormats.bytesPerSample(encoding))
            bytesPerSecond = format.sampleRate.toLong() * frameBytes
            val ms300 = (bytesPerSecond * 300L / 1000L).toInt()
            bufferBytes = maxOf(minBuf * 6, ms300)
            diagChannels = format.channelCount
            diagSampleRate = format.sampleRate

            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val audioFormat = AudioFormat.Builder()
                .setEncoding(encoding)
                .setSampleRate(format.sampleRate)
                .setChannelMask(mask)
                .build()

            val built = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                // NONE explícito: el modo por defecto para música. LOW_LATENCY
                // acorta el buffer y causa cortes; nunca usarlo aquí.
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                .build()

            val usb = UsbAudioDevices.findUsbOutput(context)
            if (usb != null) {
                built.setPreferredDevice(usb)
                detail = "AudioTrack → USB (${UsbAudioDevices.describeDevice(usb)})"
            } else {
                detail = "AudioTrack → salida del sistema"
            }

            track = built.apply { play() }
            true
        } catch (_: Throwable) {
            track = null
            false
        }
    }

    /**
     * WRITE_BLOCKING en bucle hasta volcar todos los bytes (el overload de 3
     * args es bloqueante por definición). No se descarta ningún byte parcial.
     */
    override fun write(pcm: ByteArray, size: Int): Boolean {
        val t = track ?: return false
        if (size <= 0) return true
        // Sin conversión se vuelca `pcm` TAL CUAL pero sólo `size` bytes: el
        // buffer puede ser más grande que el chunk real (p.ej. pool/ByteArray
        // reutilizado) y escribir data.size mandaría bytes de más al AudioTrack.
        val data: ByteArray
        val len: Int
        if (targetEncoding != null) {
            data = PcmConverter.convert(pcm, size, sourceEncoding, targetEncoding!!)
            len = data.size
        } else {
            data = pcm
            len = size
        }
        return try {
            var off = 0
            while (off < len) {
                val w = t.write(data, off, len - off) // WRITE_BLOCKING
                if (w <= 0) return false // ERROR_DEAD_OBJECT / invalid op
                off += w
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun onPausedChanged(paused: Boolean) {
        try {
            val t = track ?: return
            if (paused) t.pause() else t.play()
        } catch (_: Throwable) {
        }
    }

    /** Descarta el buffer de AudioTrack en pausa y reanuda (seek). */
    override fun flush() {
        val t = track ?: return
        try {
            t.pause()
            t.flush()
            t.play()
        } catch (_: Throwable) {
        }
    }

    override fun diagnostics(): String {
        val t = track ?: return "sin abrir"
        val bufMs = if (bytesPerSecond > 0) bufferBytes * 1000L / bytesPerSecond else 0L
        val underruns = try {
            t.underrunCount
        } catch (_: Throwable) {
            -1
        }
        val playedName = encodingName(playedEncoding)
        val convNote = if (targetEncoding != null) " conv<-${encodingName(sourceEncoding)}" else ""
        return "ch=$diagChannels ${diagSampleRate}Hz $playedName$convNote buf=${bufMs}ms underruns=$underruns"
    }

    private fun encodingName(enc: Int): String = when (enc) {
        AudioFormat.ENCODING_PCM_16BIT -> "16bit"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24bit"
        AudioFormat.ENCODING_PCM_FLOAT -> "float"
        AudioFormat.ENCODING_PCM_8BIT -> "8bit"
        AudioFormat.ENCODING_PCM_32BIT -> "32bit"
        else -> "enc$enc"
    }

    override fun close() {
        try {
            track?.stop()
        } catch (_: Throwable) {
        }
        try {
            track?.release()
        } catch (_: Throwable) {
        }
        track = null
    }
}
