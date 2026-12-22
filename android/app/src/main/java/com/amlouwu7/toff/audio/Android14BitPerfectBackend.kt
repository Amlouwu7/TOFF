package com.amlouwu7.toff.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTrack
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * Bit-perfect nativo de Android 14+ (API 34): "preferred mixer attributes".
 *
 * Flujo:
 * 1. [AudioManager.getSupportedMixerAttributes] sobre el DAC USB. Se guarda un
 *    RESUMEN corto (dispositivo, total de atributos y entradas
 *    MIXER_BEHAVIOR_BIT_PERFECT con encoding@sampleRate) en
 *    [AudioOutputDiagnostics], visible en "Salida:" aunque se caiga a
 *    [AudioTrackBackend] — sin depender de logcat.
 * 2. [isAvailable]: true solo si hay DAC USB y al menos una entrada BP.
 * 3. [open]: se busca una entrada BP que coincida EXACTO (encoding+rate+mask)
 *    con el PCM del decodificador; si no, una que coincida por
 *    sampleRate+channelMask y se ADAPTA el PCM a ese AudioFormat exacto del DAC
 *    (vía [PcmConverter]) — `AudioMixerAttributes` no tiene constructor público,
 *    así que no se puede inventar una combinación. Se llama a
 *    [AudioManager.setPreferredMixerAttributes] (USAGE_MEDIA + CONTENT_TYPE_MUSIC)
 *    y se registra el resultado exacto (true/false o excepción).
 * 4. [close]/cambio de pista: [AudioManager.clearPreferredMixerAttributes].
 *
 * Si no hay DAC, el HAL no expone BP, o ninguna entrada BP casa con la pista,
 * se devuelve false limpiamente y el motor cae a [AudioTrackBackend] (fallback),
 * dejando el motivo exacto en [AudioOutputDiagnostics].
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class Android14BitPerfectBackend(private val context: Context) : AudioOutputBackend {

    override val mode: OutputMode = OutputMode.ANDROID14_BIT_PERFECT

    override var detail: String = "Bit-Perfect (Android 14)"
        private set

    private val audioManager: AudioManager?
        get() = context.getSystemService(AudioManager::class.java)

    private var usbDevice: AudioDeviceInfo? = null
    private var supported: List<AudioMixerAttributes> = emptyList()
    private var track: AudioTrack? = null
    private var usedAttrs: AudioAttributes? = null
    private var usedDevice: AudioDeviceInfo? = null

    // Conversión del PCM al encoding exacto que declara el DAC (si difiere).
    private var convSource: Int = AudioFormat.ENCODING_PCM_16BIT
    private var convTarget: Int? = null

    // Guardados para diagnostics()
    private var bufferBytes: Int = 0
    private var bytesPerSecond: Long = 1
    private var diagChannels: Int = 0
    private var diagSampleRate: Int = 0
    private var diagEncoding: Int = 0

    override fun isAvailable(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            AudioOutputDiagnostics.note("API<34 (requiere Android 14)")
            return false
        }
        return try {
            val dev = UsbAudioDevices.findUsbOutput(context)
            if (dev == null) {
                AudioOutputDiagnostics.note("USB=ninguno")
                return false
            }
            val am = audioManager ?: run {
                AudioOutputDiagnostics.note("AudioManager nulo")
                return false
            }
            val list = am.getSupportedMixerAttributes(dev)
            val bpEntries = list.filter {
                it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
            }
            val bpSummary = bpEntries.joinToString(",") { shortFmt(it.format) }
            val base = "USB=${UsbAudioDevices.describeDevice(dev)} " +
                "total=${list.size} BP=[${bpSummary.ifBlank { "ninguno" }}]"
            AudioOutputDiagnostics.note(base)
            if (bpEntries.isEmpty()) {
                AudioOutputDiagnostics.append("sin BP → fallback AudioTrack")
                return false
            }
            usbDevice = dev
            supported = list
            detail = "Bit-Perfect (Android 14) → ${UsbAudioDevices.describeDevice(dev)}"
            true
        } catch (t: Throwable) {
            AudioOutputDiagnostics.note("isAvailable excepción ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    override fun open(format: PcmFormat): Boolean {
        close()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val dev = usbDevice ?: return false
        val am = audioManager ?: return false
        return try {
            val mask = PcmFormats.channelMaskFor(format.channelCount)
            val bpEntries = supported.filter {
                it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
            }
            val wanted = AudioFormat.Builder()
                .setEncoding(format.pcmEncoding)
                .setSampleRate(format.sampleRate)
                .setChannelMask(mask)
                .build()

            // 1) Coincidencia EXACTA (encoding+rate+mask) → bit-perfect sin convertir.
            // 2) Si no, match por rate+mask y se adapta el PCM al AudioFormat del DAC.
            val match = bpEntries.firstOrNull { it.format == wanted }
                ?: bpEntries.firstOrNull {
                    it.format.sampleRate == format.sampleRate &&
                        it.format.channelMask == mask
                }
            if (match == null) {
                AudioOutputDiagnostics.append(
                    "sin BP para ${format.sampleRate}Hz/mask=$mask " +
                        "(BP=[${bpEntries.joinToString(",") { shortFmt(it.format) }}])"
                )
                return false
            }

            val targetFormat = match.format
            val targetEncoding = targetFormat.encoding
            val targetRate = targetFormat.sampleRate
            val targetMask = targetFormat.channelMask

            val mediaAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val setOk = try {
                am.setPreferredMixerAttributes(mediaAttrs, dev, match)
            } catch (t: Throwable) {
                AudioOutputDiagnostics.append(
                    "setPreferredMixerAttributes excepción ${t.javaClass.simpleName}: ${t.message}"
                )
                false
            }
            if (!setOk) {
                AudioOutputDiagnostics.append("setPreferredMixerAttributes=false")
                return false
            }
            usedAttrs = mediaAttrs
            usedDevice = dev
            AudioOutputDiagnostics.append("setPref=true → ${shortFmt(targetFormat)}")

            // Adaptar el PCM al encoding exacto del DAC si difiere del del decoder.
            convSource = format.pcmEncoding
            convTarget = if (targetEncoding != format.pcmEncoding) targetEncoding else null

            val minBuf = AudioTrack.getMinBufferSize(targetRate, targetMask, targetEncoding)
            if (minBuf <= 0) {
                AudioOutputDiagnostics.append("minBuf<=0 para ${shortFmt(targetFormat)}")
                return false
            }
            val frameBytes = maxOf(1, format.channelCount * PcmFormats.bytesPerSample(targetEncoding))
            bytesPerSecond = targetRate.toLong() * frameBytes
            val ms300 = (bytesPerSecond * 300L / 1000L).toInt()
            bufferBytes = maxOf(minBuf * 6, ms300)
            diagChannels = format.channelCount
            diagSampleRate = targetRate
            diagEncoding = targetEncoding

            val built = AudioTrack.Builder()
                .setAudioAttributes(mediaAttrs)
                .setAudioFormat(targetFormat)
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                .build()
            built.setPreferredDevice(dev)
            track = built.apply { play() }

            val convNote = if (convTarget != null) " conv<-${encodingName(convSource)}" else ""
            detail = "Bit-Perfect (Android 14) → ${UsbAudioDevices.describeDevice(dev)} • " +
                "${encodingName(targetEncoding)}@${targetRate}$convNote"
            true
        } catch (t: Throwable) {
            AudioOutputDiagnostics.append("open excepción ${t.javaClass.simpleName}: ${t.message}")
            track = null
            false
        }
    }

    /** Convierte el PCM al encoding exacto del DAC si hiciera falta; luego vuelca. */
    override fun write(pcm: ByteArray, size: Int): Boolean {
        val t = track ?: return false
        if (size <= 0) return true
        // Sin conversión se vuelca `pcm` TAL CUAL: lo útil es `size` bytes, no
        // `pcm.size` (el buffer puede ser una pool más grande que el frame real
        // y volcar data.size mandaría basura al final de cada write).
        val data: ByteArray
        val len: Int
        if (convTarget != null) {
            data = PcmConverter.convert(pcm, size, convSource, convTarget!!)
            len = data.size
        } else {
            data = pcm
            len = size
        }
        return try {
            var off = 0
            while (off < len) {
                val w = t.write(data, off, len - off)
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
        return "ch=$diagChannels ${diagSampleRate}Hz ${encodingName(diagEncoding)} " +
            "bit-perfect buf=${bufMs}ms underruns=$underruns"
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
        // Limpia/resetea las mixer attributes al detener o cambiar de pista.
        try {
            val a = usedAttrs
            val d = usedDevice
            if (a != null && d != null) {
                audioManager?.clearPreferredMixerAttributes(a, d)
            }
        } catch (_: Throwable) {
        }
        usedAttrs = null
        usedDevice = null
        convTarget = null
    }

    /** Formato corto para el resumen BP: "24p@96000", "float@44100", "32@96000". */
    private fun shortFmt(f: AudioFormat): String =
        "${encodingName(f.encoding)}@${f.sampleRate}"

    private fun encodingName(enc: Int): String = when (enc) {
        AudioFormat.ENCODING_PCM_16BIT -> "16"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24p"
        AudioFormat.ENCODING_PCM_FLOAT -> "float"
        AudioFormat.ENCODING_PCM_8BIT -> "8"
        AudioFormat.ENCODING_PCM_32BIT -> "32"
        else -> "enc$enc"
    }
}
