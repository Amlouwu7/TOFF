package com.amlouwu7.toff.engine

/**
 * Parser puro del bloque STREAMINFO de un archivo FLAC nativo (sin
 * dependencias de Android, testeable en JVM).
 *
 * Estructura del fichero:
 *  - "fLaC" (4 bytes magic)
 *  - bloque metadata STREAMINFO (siempre el primero): cabecera de 4 bytes
 *    [last_flag<<7 | block_type(=0)] [length(24 bits BE, =34)] + 34 bytes de
 *    datos STREAMINFO.
 *
 * Layout de los 34 bytes de STREAMINFO:
 *  - [0..1]  min blocksize (BE)
 *  - [2..3]  max blocksize (BE)
 *  - [4..6]  min framesize (24 bits BE)
 *  - [7..9]  max framesize (24 bits BE)
 *  - [10..17] campo de 64 bits:
 *       sampleRate  = 20 bits (más significativos)
 *       channels-1  = 3 bits
 *       bitDepth-1  = 5 bits
 *       totalSamples= 36 bits (menos significativos)
 *  - [18..33] MD5 (16 bytes)
 */
object FlacStreamInfo {

    data class Info(
        val sampleRate: Int,
        val channels: Int,
        val bitDepth: Int
    )

    /**
     * Parsea desde la cabecera del fichero (debe contener al menos magic +
     * cabecera de bloque + 34 bytes = 42 bytes). null si no es un FLAC válido
     * con STREAMINFO (tipo 0, longitud 34).
     */
    fun parseFromHead(head: ByteArray): Info? {
        if (head.size < 42) return null
        // magic "fLaC" = 0x66 0x4C 0x61 0x43
        if (head[0] != 'f'.code.toByte() || head[1] != 'L'.code.toByte() ||
            head[2] != 'a'.code.toByte() || head[3] != 'C'.code.toByte()
        ) return null
        // cabecera del bloque metadata: byte0 = last_flag<<7 | block_type
        val blockType = head[4].toInt() and 0x7F
        if (blockType != 0) return null // 0 = STREAMINFO
        val length = ((head[5].toInt() and 0xFF) shl 16) or
            ((head[6].toInt() and 0xFF) shl 8) or
            (head[7].toInt() and 0xFF)
        if (length != 34) return null
        return parseStreamInfo(head.copyOfRange(8, 42))
    }

    /** Parsea los 34 bytes de STREAMINFO (sin magic ni cabecera de bloque). */
    fun parseStreamInfo(si: ByteArray): Info? {
        if (si.size != 34) return null
        // sampleRate: 20 bits más significativos de bytes[10..17]
        val sampleRate = ((si[10].toInt() and 0xFF) shl 12) or
            ((si[11].toInt() and 0xFF) shl 4) or
            ((si[12].toInt() and 0xF0) shr 4)
        // channels-1: 3 bits siguientes (bits 1..3 de byte[12])
        val channels = ((si[12].toInt() and 0x0E) shr 1) + 1
        // bitDepth-1: 5 bits (bit 0 de byte[12] + bits 4..7 de byte[13])
        val bitDepth = (((si[12].toInt() and 0x01) shl 4) or
            ((si[13].toInt() and 0xF0) shr 4)) + 1

        if (sampleRate < 1 || sampleRate > 384000) return null
        if (channels < 1 || channels > 8) return null
        if (bitDepth < 1 || bitDepth > 32) return null
        return Info(sampleRate, channels, bitDepth)
    }
}
