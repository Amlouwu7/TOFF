package com.amlouwu7.toff.engine

/**
 * Decodificador MediaCodec genérico para cualquier pista de audio cuyo MIME
 * no tenga un decodificador especializado (MP3 "audio/mpeg", Opus
 * "audio/opus", ALAC, etc.).
 *
 * [MediaExtractor] entrega el MIME real de la pista y se crea el decodificador
 * con [android.media.MediaCodec.createDecoderByType]; el PCM de salida se
 * reporta con el sampleRate/channelCount/pcmEncoding reales que entregue el
 * codec (vía INFO_OUTPUT_FORMAT_CHANGED de la base), preservando profundidad
 * de bits cuando sea posible.
 */
class GenericAudioDecoder(private val mime: String) : MediaCodecPcmDecoder() {
    override val targetMime: String = mime
}
