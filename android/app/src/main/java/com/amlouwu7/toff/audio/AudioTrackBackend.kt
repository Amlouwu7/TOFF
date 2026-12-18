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
            val encoding = native ?: AudioFormat.ENCODING_PCM_16BIT
            targetEncoding = if (native == null) encoding else null
            sourceEncoding = format.pcmEncoding

            val mask = PcmFormats.channelMaskFor(format.channelCount)
            val minBuf = AudioTrack.getMinBufferSize(format.sampleRate, mask, encoding)
            if (minBuf <= 0) return false

            // Buffer anti-underrun: al menos 6x el mínimo y ~300 ms de PCM.
            val frameBytes = maxOf(1, format.bytesPerFrame)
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
        val data = if (targetEncoding != null) {
            PcmConverter.convert(pcm, size, sourceEncoding, targetEncoding!!)
        } else {
            pcm
        }
        return try {
            var off = 0
            while (off < data.size) {
                val w = t.write(data, off, data.size - off) // WRITE_BLOCKING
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

    override fun diagnostics(): String {
        val t = track ?: return "sin abrir"
        val bufMs = if (bytesPerSecond > 0) bufferBytes * 1000L / bytesPerSecond else 0L
        val underruns = try {
            t.underrunCount
        } catch (_: Throwable) {
            -1
        }
        val encName = when (sourceEncoding) {
            AudioFormat.ENCODING_PCM_16BIT -> "16bit"
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24bit"
            AudioFormat.ENCODING_PCM_FLOAT -> "float"
            AudioFormat.ENCODING_PCM_8BIT -> "8bit"
            AudioFormat.ENCODING_PCM_32BIT -> "32bit"
            else -> "enc$sourceEncoding"
        }
        val conv = if (targetEncoding != null) "+conv" else ""
        return "ch=$diagChannels ${diagSampleRate}Hz $encName$conv buf=${bufMs}ms underruns=$underruns"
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
