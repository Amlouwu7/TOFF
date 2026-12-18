package com.amlouwu7.toff.audio

/**
 * USB audio directo (UAC1/UAC2) bypassing de AudioFlinger mediante
 * UsbManager + transferencias bulk OUT por JNI (target: Moondrop FreeDSP y
 * otros DAC UAC; UAC2 requiere negotiate de alt-setting y feedback endpoint).
 *
 * STUB de la Fase 1: a propósito NO implementado (sin C++/NDK/libusb todavía,
 * se abordará en una fase dedicada). [isAvailable] devuelve siempre false para
 * que [AudioBackendSelector] caiga en [Android14BitPerfectBackend] o
 * [AudioTrackBackend], y el build compile sin errores.
 */
class UsbDirectBackend : AudioOutputBackend {

    override val mode: OutputMode = OutputMode.USB_BIT_PERFECT

    override val detail: String = "USB directo UAC1/UAC2 (no disponible todavía)"

    override fun isAvailable(): Boolean = false

    override fun open(format: PcmFormat): Boolean = false

    override fun write(pcm: ByteArray, size: Int): Boolean = false

    override fun close() {}
}
