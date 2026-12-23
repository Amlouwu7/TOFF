package com.amlouwu7.toff.engine

import android.content.Context
import android.net.Uri
import com.amlouwu7.toff.audio.PcmFormat

/**
 * Decodificador de audio que convierte una fuente comprimida (FLAC,
 * AAC/M4A, AC-4) a PCM usando APIs nativas de Android
 * (MediaExtractor + MediaCodec). Sin NDK ni dependencias nativas.
 *
 * Ciclo de vida: [prepare] → [awaitFormat] → [decodeNext]* → [seekToMs] →
 * [decodeNext]* → [release].
 */
interface AudioDecoder {

    /** Formato PCM de salida. Válido tras [prepare] + [awaitFormat]. */
    val format: PcmFormat?

    /**
     * Formato REAL de origen leído de la cabecera del archivo (p. ej. el
     * STREAMINFO de un FLAC: bitDepth/sampleRate/canales verdaderos). null si
     * el decodificador no lo conoce. Sirve para diagnosticar si el PCM salió
     * truncado respecto al archivo.
     */
    val sourceFormat: PcmFormat? get() = null

    /** Prepara el decodificador para el content URI dado. true = listo. */
    fun prepare(context: Context, uri: Uri): Boolean

    /** Espera (drenando el codec) hasta conocer el formato de salida. */
    fun awaitFormat(timeoutMs: Long = 3000L): Boolean

    /**
     * Decodifica PCM hacia [dst].
     *
     * @return bytes copiados (>0); 0 = sin datos aún (reintentar);
     *         -1 = fin de pista; -2 = error del codec.
     */
    fun decodeNext(dst: ByteArray): Int

    /** Busca a la posición indicada (ms), aproximada (sample sync más cercano). */
    fun seekToMs(ms: Long): Boolean

    /** Libera codec/extractor y cualquier recurso temporal. */
    fun release()
}
