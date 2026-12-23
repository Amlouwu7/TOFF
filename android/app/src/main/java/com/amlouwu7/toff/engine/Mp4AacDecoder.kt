package com.amlouwu7.toff.engine

/**
 * Decodificador AAC en contenedor MP4/M4A (MediaExtractor + MediaCodec
 * "audio/mp4a-latm"). Para pistas .m4a NO Atmos; las que contienen una pista
 * "audio/ac4" se resuelven con [Ac4Decoder] vía [DecoderFactory].
 */
class Mp4AacDecoder : MediaCodecPcmDecoder() {
    override val targetMime: String = "audio/mp4a-latm"
}
