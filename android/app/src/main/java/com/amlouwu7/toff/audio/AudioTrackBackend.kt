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
 *   ([AudioTrack.Builder.setPreferredDevice]) aunque el audio pase por el
 *   mixer del sistema (modo [OutputMode.STANDARD]).
 */
class AudioTrackBackend(private val context: Context) : AudioOutputBackend {

    override val mode: OutputMode = OutputMode.STANDARD

    override var detail: String = "AudioTrack → salida del sistema"
        private set

    private var track: AudioTrack? = null
    private var sourceEncoding: Int = AudioFormat.ENCODING_PCM_16BIT
    private var targetEncoding: Int? = null // no-null = conversión necesaria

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

            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val audioFormat = AudioFormat.Builder()
                .setEncoding(encoding)
                .setSampleRate(format.sampleRate)
                .setChannelMask(mask)
                .build()

            val builder = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)

            val built = builder.build()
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
                val w = t.write(data, off, data.size - off)
                if (w <= 0) return false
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
