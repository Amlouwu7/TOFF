package com.amlouwu7.toff.audio

import android.content.Context
import android.media.AudioFormat
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * Modo de salida de audio real que está activo en tiempo de ejecución.
 *
 * El selector ([AudioBackendSelector]) elige el backend disponible de mayor
 * calidad cada vez que se abre una pista, y los backends pueden fallar en
 * [AudioOutputBackend.open], en cuyo caso el motor cae al siguiente nivel.
 */
enum class OutputMode {
    /** USB directo UAC1/UAC2 vía UsbManager + usbdevfs isócrono (NDK/JNI). */
    USB_BIT_PERFECT,

    /** Android 14+ (API 34): AudioMixerAttributes + MIXER_BEHAVIOR_BIT_PERFECT. */
    ANDROID14_BIT_PERFECT,

    /** AudioTrack estándar (rutea a USB si existe, mixer del sistema si no). */
    STANDARD
}

/**
 * Diagnóstico de salida compartido entre el selector / backends y la UI, para
 * poder mostrar en "Salida:" el porqué de no usar bit-perfect (dispositivo USB,
 * total de mixerAttributes, entradas MIXER_BEHAVIOR_BIT_PERFECT y resultado
 * exacto de setPreferredMixerAttributes) sin depender de logcat.
 */
object AudioOutputDiagnostics {
    @Volatile
    var bitPerfectReport: String? = null
        private set

    fun note(msg: String) {
        bitPerfectReport = msg
    }

    fun append(msg: String) {
        bitPerfectReport = (bitPerfectReport?.let { "$it · " } ?: "").plus(msg)
    }

    fun reset() {
        bitPerfectReport = null
    }

    /**
     * Resumen legible de [bitPerfectReport] para volcados (p.ej. «Info USB» de
     * [UsbDirectBackend], que lo imprime aunque el backend USB ya no esté
     * activo): lo último anotado por el selector / backend de salida, o "—"
     * si nada lo ha anotado todavía.
     */
    fun summary(): String = bitPerfectReport ?: "—"
}

/**
 * Formato PCM de salida de un decodificador.
 *
 * [pcmEncoding] usa las constantes [android.media.AudioFormat] estándar
 * (ENCODING_PCM_16BIT, ENCODING_PCM_24BIT_PACKED, ENCODING_PCM_FLOAT...),
 * de modo que sample rate y profundidad de bits se preservan de origen a
 * salida siempre que el backend lo permita.
 */
data class PcmFormat(
    val sampleRate: Int,
    val channelCount: Int,
    val pcmEncoding: Int
) {
    val bitsPerSample: Int
        get() = when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_8BIT -> 8
            AudioFormat.ENCODING_PCM_16BIT -> 16
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24
            AudioFormat.ENCODING_PCM_FLOAT -> 32
            AudioFormat.ENCODING_PCM_32BIT -> 32
            else -> 0
        }

    val bytesPerFrame: Int
        get() = channelCount * maxOf(1, bitsPerSample / 8)

    val framesPerSecond: Long
        get() = if (bytesPerFrame > 0) sampleRate.toLong() else 0L

    fun describe(): String {
        val bits = if (bitsPerSample > 0) "$bitsPerSample-bit" else "PCM?$pcmEncoding"
        val khz = sampleRate / 1000.0
        val rate = if (khz % 1.0 == 0.0) "${khz.toInt()} kHz" else "$khz kHz"
        val ch = if (channelCount == 1) "mono" else "${channelCount} ch"
        return "$bits • $rate • $ch"
    }
}

/**
 * Contrato de una salida de audio. El motor de reproducción abre un backend
 * con el formato PCM del decodificador y le vuelca chunks de PCM.
 */
interface AudioOutputBackend {
    /** Modo real de esta salida (para UI / notificación). */
    val mode: OutputMode

    /** Descripción legible de la ruta activa (dispositivo, etc.). */
    val detail: String

    /** ¿Este backend puede servir audio en este momento/dispositivo? */
    fun isAvailable(): Boolean

    /** Configura la salida con el formato PCM de origen. false = no soportado. */
    fun open(format: PcmFormat): Boolean

    /** Escribe hasta [size] bytes de [pcm]. false = error de salida. */
    fun write(pcm: ByteArray, size: Int): Boolean

    /**
     * Descarta el audio ya encolado (seek / cambio de pista). Por defecto no
     * hace nada; USB Direct lo implementa con flush atómico del ring nativo.
     */
    fun flush() {}

    /** Pausa/reanuda la entrega al hardware sin perder posición. */
    fun onPausedChanged(paused: Boolean) {}

    /**
     * Línea de diagnóstico para la UI: formato real, tamaño de buffer en ms y
     * conteo de underruns de hardware. Vacío si no aplica.
     */
    fun diagnostics(): String = ""

    /** Libera recursos (y preferencias de mixer si las hubo). */
    fun close()
}

/**
 * Utilidades compartidas para localizar salidas USB de audio.
 */
internal object UsbAudioDevices {

    /**
     * Devuelve el primer dispositivo de salida USB de audio conectado
     * (DAC tipo Moondrop FreeDSP, etc.) o null si no hay ninguno.
     *
     * TYPE_USB_DEVICE / TYPE_USB_HEADSET existen desde API 28; en equipos
     * más antiguos (minSdk 26) simplemente no se busca USB aquí.
     */
    fun findUsbOutput(context: Context): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return try {
            val am = context.getSystemService(AudioManager::class.java) ?: return null
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun describeDevice(device: AudioDeviceInfo?): String {
        if (device == null) return "salida del sistema"
        return try {
            device.productName?.toString()?.ifBlank { "USB audio" } ?: "USB audio"
        } catch (_: Throwable) {
            "USB audio"
        }
    }
}

/**
 * Selección de backend "normal" en tiempo de ejecución (por pista):
 *
 * 1. [Android14BitPerfectBackend] — Android 14+ con MIXER_BEHAVIOR_BIT_PERFECT.
 * 2. [AudioTrackBackend] — fallback funcional siempre disponible.
 *
 * [UsbDirectBackend] (USB directo UAC1/UAC2, int32 bit-perfect vía dr_flac) NO
 * se elige aquí: lo selecciona explícitamente [com.amlouwu7.toff.engine.PlaybackEngine]
 * sólo cuando la pista es FLAC y hay DAC USB con permiso, porque exige un
 * decodificador que entregue PCM int32 (FlacNativeDecoder), no MediaCodec.
 */
object AudioBackendSelector {

    /**
     * Selecciona el backend "normal" de salida.
     *
     * [allowBitPerfect] refleja el interruptor [BP] de la UI: en false se omite
     * [Android14BitPerfectBackend] (aunque el dispositivo lo soporte) y se
     * devuelve siempre [AudioTrackBackend]. El modo USB Direct
     * ([com.amlouwu7.toff.audio.UsbDirectBackend]) se filtra aparte en
     * [com.amlouwu7.toff.engine.PlaybackEngine].
     */
    fun select(context: Context, allowBitPerfect: Boolean = true): AudioOutputBackend {
        if (allowBitPerfect &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        ) {
            val bitPerfect = Android14BitPerfectBackend(context)
            if (bitPerfect.isAvailable()) return bitPerfect
        }

        return AudioTrackBackend(context)
    }

    /** Nombre corto del modo para badges de UI/notificación. */
    fun modeLabel(mode: OutputMode?): String = when (mode) {
        OutputMode.USB_BIT_PERFECT -> "USB bit-perfect"
        OutputMode.ANDROID14_BIT_PERFECT -> "Bit-Perfect (Android 14)"
        OutputMode.STANDARD -> "AudioTrack"
        null -> "—"
    }
}
