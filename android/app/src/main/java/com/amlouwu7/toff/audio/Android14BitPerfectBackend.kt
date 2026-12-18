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
 * Flujo (el mismo que documenta Google en "Improve audio playback"):
 * 1. [AudioManager.getSupportedMixerAttributes] sobre el DAC USB para conocer
 *    las combinaciones formato/behavior que expone el HAL.
 * 2. Si alguna tiene [AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT], el
 *    backend está disponible.
 * 3. Al abrir una pista se busca el atributo soportado cuyo [AudioFormat]
 *    coincida EXACTAMENTE con el formato PCM del decodificador
 *    (sample rate + encoding + channel mask). `AudioMixerAttributes` no tiene
 *    constructor público, así que no se puede inventar una combinación: o el
 *    DAC la declara, o esta ruta no es bit-perfect para esa pista.
 * 4. [AudioManager.setPreferredMixerAttributes] (requiere
 *    Manifest.permission.MODIFY_AUDIO_SETTINGS) + AudioTrack con el mismo
 *    formato y `setPreferredDevice(dac)`.
 *
 * Si el HAL devuelve vacío, no hay DAC, o el formato de la pista no está
 * declarado, [isAvailable]/[open] devuelven false limpiamente y el motor cae
 * a [AudioTrackBackend] (fallback).
 *
 * Nota: la ruta BIT_PERFECT es opt-in del OEM (el resto de preferred mixer
 * attributes es obligatorio en Android 14, BIT_PERFECT no).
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

    override fun isAvailable(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        return try {
            val dev = UsbAudioDevices.findUsbOutput(context) ?: return false
            val am = audioManager ?: return false
            val list = am.getSupportedMixerAttributes(dev)
            val hasBitPerfect = list.any {
                it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
            }
            if (!hasBitPerfect) return false // HAL sin puerto bit-perfect → fallback limpio
            usbDevice = dev
            supported = list
            detail = "Bit-Perfect (Android 14) → ${UsbAudioDevices.describeDevice(dev)}"
            true
        } catch (_: Throwable) {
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
            val wanted = AudioFormat.Builder()
                .setEncoding(format.pcmEncoding)
                .setSampleRate(format.sampleRate)
                .setChannelMask(mask)
                .build()

            // Coincidencia exacta entre el formato del decodificador y lo que
            // declara el DAC como bit-perfect. Sin coincidencia no hay ruta
            // bit-perfect honesta para esta pista.
            val match = supported.firstOrNull {
                it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
                    it.format == wanted
            } ?: return false

            val mediaAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            if (!am.setPreferredMixerAttributes(mediaAttrs, dev, match)) return false
            usedAttrs = mediaAttrs
            usedDevice = dev

            val minBuf = AudioTrack.getMinBufferSize(format.sampleRate, mask, format.pcmEncoding)
            if (minBuf <= 0) return false

            // El formato de reproducción debe ser idéntico al del atributo de
            // mixer (requisito de la API). setPreferredDevice es método de
            // instancia de AudioTrack (no del Builder).
            val built = AudioTrack.Builder()
                .setAudioAttributes(mediaAttrs)
                .setAudioFormat(match.format)
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            built.setPreferredDevice(dev)
            track = built.apply { play() }

            detail = "Bit-Perfect (Android 14) → ${UsbAudioDevices.describeDevice(dev)} • ${format.describe()}"
            true
        } catch (_: Throwable) {
            track = null
            false
        }
    }

    /**
     * En la ruta bit-perfect no se convierte nada: el PCM llega del
     * decodificador tal cual (open() ya garantizó formato exacto).
     */
    override fun write(pcm: ByteArray, size: Int): Boolean {
        val t = track ?: return false
        if (size <= 0) return true
        return try {
            var off = 0
            while (off < size) {
                val w = t.write(pcm, off, size - off)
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
    }
}
