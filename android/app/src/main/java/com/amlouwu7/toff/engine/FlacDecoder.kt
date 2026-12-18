package com.amlouwu7.toff.engine

/**
 * Decodificador FLAC con APIs nativas de Android (MediaExtractor +
 * MediaCodec "audio/flac").
 *
 * Preserva sample rate y profundidad de bits de origen: el formato de salida
 * se reporta tal cual lo entrega el codec (16-bit, 24-bit packed o float)
 * para que el backend de audio lo respete.
 */
class FlacDecoder : MediaCodecPcmDecoder() {
    override val targetMime: String = "audio/flac"
}
