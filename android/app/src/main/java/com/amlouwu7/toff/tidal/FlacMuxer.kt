package com.amlouwu7.toff.tidal

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream

/**
 * Soporte FLAC puro (sin dependencias de Android, testeable en JVM):
 * validación de magic bytes "fLaC" y remux de FLAC-in-fMP4 (caja dfLa) a
 * .flac nativo.
 *
 * REGLA DURA: TOFF solo guarda .flac reales. Todo lo que no empiece por
 * "fLaC" o no supere la validación se rechaza (nunca se guarda .m4a/.mp4).
 */
object FlacMuxer {

    /** Magic bytes "fLaC" = 0x66 0x4C 0x61 0x43. */
    private val FLAC_MAGIC = byteArrayOf(0x66, 0x4C, 0x61, 0x43)

    /** ¿[data] desde [offset] empieza con el magic "fLaC"? */
    fun isFlacMagic(data: ByteArray, offset: Int = 0): Boolean {
        if (offset < 0 || offset + 4 > data.size) return false
        return data[offset] == FLAC_MAGIC[0] &&
            data[offset + 1] == FLAC_MAGIC[1] &&
            data[offset + 2] == FLAC_MAGIC[2] &&
            data[offset + 3] == FLAC_MAGIC[3]
    }

    /** Valida que [file] sea un .flac real y no trivial (magic + tamaño mínimo). */
    fun validateFlacFile(file: File): Boolean {
        return try {
            if (!file.exists() || file.length() < 4L) return false
            FileInputStream(file).use { input ->
                val head = ByteArray(4)
                var n = 0
                while (n < 4) {
                    val r = input.read(head, n, 4 - n)
                    if (r <= 0) break
                    n += r
                }
                isFlacMagic(head)
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Sync de frame FLAC (RFC 9639 / formato nativo): el sync code son 14 bits
     * con valor 0x3FFE = 11111111111110 (TRECE unos y un cero, NO catorce unos).
     * Tras el sync vienen reserved (1 bit = 0) y blocking strategy (1 bit = 0/1).
     * Por eso las únicas cabeceras de 2 bytes válidas son 0xFFF8 y 0xFFF9:
     *   0xFFF8 = 11111111 111110 00  (sync 0x3FFE, reserved 0, blocking 0)
     *   0xFFF9 = 11111111 111110 01  (sync 0x3FFE, reserved 0, blocking 1)
     * 0xFFFC/0xFFFD tendrían sync 0x3FFF (catorce unos) y son INVÁLIDOS.
     * Check: b0 == 0xFF && (b1 & 0xFE) == 0xF8  (el 0xFE enmascara el bit de
     * blocking-strategy, aceptando tanto 0xF8 como 0xF9).
     */
    fun hasFlacFrameSync(data: ByteArray, offset: Int): Boolean {
        if (offset < 0 || offset + 2 > data.size) return false
        val b0 = data[offset].toInt() and 0xFF
        val b1 = data[offset + 1].toInt() and 0xFF
        return b0 == 0xFF && (b1 and 0xFE) == 0xF8
    }

    /**
     * STREAMINFO de 34 bytes plausible: min/max blocksize en rango y sample
     * rate (20 bits en bytes[10..12]) dentro de 8000..384000. Descarta basura.
     */
    fun isPlausibleStreamInfo(si: ByteArray): Boolean {
        if (si.size != 34) return false
        val minBlock = ((si[0].toInt() and 0xFF) shl 8) or (si[1].toInt() and 0xFF)
        val maxBlock = ((si[2].toInt() and 0xFF) shl 8) or (si[3].toInt() and 0xFF)
        if (minBlock < 16 || minBlock > 65535) return false
        if (maxBlock < 16 || maxBlock > 65535) return false
        if (10 + 3 > si.size) return false
        val b0 = si[10].toInt() and 0xFF
        val b1 = si[11].toInt() and 0xFF
        val b2 = si[12].toInt() and 0xFF
        // sample rate = 20 bits más significativos de bytes[10..17]
        val sr = ((b0 shl 12) or (b1 shl 4) or (b2 ushr 4)) and 0xFFFFF
        return sr in 8000..384000
    }

    /**
     * Remux FLAC-in-fMP4 → .flac nativo. Extrae el STREAMINFO de la caja dfLa
     * (dentro de moov) y los frames FLAC de las cajas mdat, y escribe la
     * cabecera nativa "fLaC" + bloque STREAMINFO (marcado como último) + frames.
     *
     * Devuelve null si no es fiablemente remuxeable (sin dfLa, sin frames,
     * sync inválido, STREAMINFO implausible o resultado vacío/truncado): el
     * downloader entonces NO guarda nada .m4a y cae al siguiente paso.
     */
    fun remuxFlacFromFmp4(data: ByteArray): ByteArray? {
        val streamInfo = findDflaStreamInfo(data) ?: return null
        val frames = collectMdatPayloads(data) ?: return null
        if (frames.isEmpty()) return null
        if (!hasFlacFrameSync(frames, 0)) return null
        if (!isPlausibleStreamInfo(streamInfo)) return null

        val out = ByteArrayOutputStream()
        out.write(FLAC_MAGIC)
        // Bloque STREAMINFO marcado como último metadata block (0x80), tipo 0,
        // longitud 34 (0x000022 big-endian). Tras él vienen los frames.
        out.write(0x80)
        out.write(0x00); out.write(0x00); out.write(0x22)
        out.write(streamInfo)
        out.write(frames)

        val result = out.toByteArray()
        // Debe empezar por fLaC y tener datos de frame reales (no truncado).
        if (result.size <= 4 + 4 + 34) return null
        if (!isFlacMagic(result)) return null
        if (!hasFlacFrameSync(result, 4 + 4 + 34)) return null
        return result
    }

    // --- Recorrido de cajas MP4 (fMP4: init moov + segmentos moof/mdat) ---

    private val CONTAINERS = setOf(
        "moov", "trak", "mdia", "minf", "stbl", "udta", "edts", "moof", "traf", "dinf", "mvex"
    )

    private fun findDflaStreamInfo(data: ByteArray): ByteArray? {
        var result: ByteArray? = null
        walkBoxes(data, 0, data.size) { type, payloadStart, payloadEnd ->
            if (type == "dfLa" && result == null) {
                result = extractStreamInfo(data, payloadStart, payloadEnd)
            }
        }
        return result
    }

    private fun collectMdatPayloads(data: ByteArray): ByteArray? {
        val out = ByteArrayOutputStream()
        var found = false
        walkBoxes(data, 0, data.size) { type, payloadStart, payloadEnd ->
            if (type == "mdat") {
                val len = payloadEnd - payloadStart
                if (len > 0) {
                    out.write(data, payloadStart, len)
                    found = true
                }
            }
        }
        return if (found) out.toByteArray() else null
    }

    /** Busca un STREAMINFO de 34 bytes plausible dentro del payload de dfLa. */
    private fun extractStreamInfo(data: ByteArray, payloadStart: Int, payloadEnd: Int): ByteArray? {
        val maxStart = payloadEnd - 34
        var off = payloadStart
        while (off <= maxStart) {
            val cand = data.copyOfRange(off, off + 34)
            if (isPlausibleStreamInfo(cand)) return cand
            off++
        }
        return null
    }

    private fun walkBoxes(
        data: ByteArray,
        start: Int,
        end: Int,
        visit: (type: String, payloadStart: Int, payloadEnd: Int) -> Unit
    ) {
        var pos = start
        while (pos + 8 <= end) {
            val size = readInt32BE(data, pos)
            val type = readType(data, pos + 4)
            var headerSize = 8
            var payloadStart = pos + 8
            val boxEnd: Int
            if (size == 1) {
                if (pos + 16 > end) break
                val largesize = readInt64BE(data, pos + 8)
                if (largesize <= 0L || largesize > Int.MAX_VALUE.toLong()) break
                headerSize = 16
                payloadStart = pos + 16
                boxEnd = (pos + largesize).toInt()
            } else {
                boxEnd = pos + size
            }
            if (size < headerSize || boxEnd > end || boxEnd <= pos) break
            visit(type, payloadStart, boxEnd)
            when {
                type == "stsd" ->
                    // FullBox: version/flags(4) + entry_count(4) antes de las entradas
                    walkBoxes(data, payloadStart + 8, boxEnd, visit)
                CONTAINERS.contains(type) ->
                    walkBoxes(data, payloadStart, boxEnd, visit)
            }
            pos = boxEnd
        }
    }

    private fun readType(data: ByteArray, pos: Int): String {
        return try {
            String(data, pos, 4, Charsets.US_ASCII)
        } catch (_: Throwable) {
            ""
        }
    }

    private fun readInt32BE(data: ByteArray, pos: Int): Int {
        return ((data[pos].toInt() and 0xFF) shl 24) or
            ((data[pos + 1].toInt() and 0xFF) shl 16) or
            ((data[pos + 2].toInt() and 0xFF) shl 8) or
            (data[pos + 3].toInt() and 0xFF)
    }

    private fun readInt64BE(data: ByteArray, pos: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (data[pos + i].toLong() and 0xFF)
        return v
    }
}
