package com.amlouwu7.toff.tidal

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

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

    /** Cabecera fija: magic(4) + metadata block(4) + STREAMINFO(34). */
    private const val STREAMINFO_HEADER_BYTES = 4 + 4 + 34

    /** Límite de seguridad para evitar overflow / OOM en remux. */
    private const val MAX_REMUX_BYTES = 1024L * 1024L * 1024L

    /** Tags Vorbis mínimos para un FLAC descargado. */
    data class VorbisTags(
        val title: String = "",
        val artist: String = "",
        val album: String = ""
    )

    private data class MetaBlock(
        val type: Int,
        val length: Int,
        val dataOffset: Long
    )

    /** Cabecera de 4 bytes de un metadata block FLAC (last | type | length 24-bit BE). */
    private fun metadataHeader(last: Boolean, type: Int, length: Int): ByteArray {
        val b0 = (if (last) 0x80 else 0) or (type and 0x7F)
        return byteArrayOf(
            b0.toByte(),
            ((length ushr 16) and 0xFF).toByte(),
            ((length ushr 8) and 0xFF).toByte(),
            (length and 0xFF).toByte()
        )
    }

    /**
     * Construye el payload de un bloque VORBIS_COMMENT (tipo 4) válido:
     * vendor string little-endian + lista de comentarios KEY=VALUE UTF-8.
     */
    fun buildVorbisComment(tags: VorbisTags, vendor: String = "TOFF"): ByteArray {
        val vendorBytes = vendor.toByteArray(Charsets.UTF_8)
        val comments = ArrayList<ByteArray>()
        fun add(key: String, value: String) {
            val v = value.trim()
            if (v.isNotEmpty()) comments.add("$key=$v".toByteArray(Charsets.UTF_8))
        }
        add("TITLE", tags.title)
        add("ARTIST", tags.artist)
        add("ALBUM", tags.album)

        var total = 4 + vendorBytes.size + 4
        for (c in comments) total += 4 + c.size
        val out = ByteArray(total)
        var pos = 0
        fun writeU32LE(v: Int) {
            out[pos] = (v and 0xFF).toByte()
            out[pos + 1] = ((v ushr 8) and 0xFF).toByte()
            out[pos + 2] = ((v ushr 16) and 0xFF).toByte()
            out[pos + 3] = ((v ushr 24) and 0xFF).toByte()
            pos += 4
        }
        writeU32LE(vendorBytes.size)
        vendorBytes.copyInto(out, pos)
        pos += vendorBytes.size
        writeU32LE(comments.size)
        for (c in comments) {
            writeU32LE(c.size)
            c.copyInto(out, pos)
            pos += c.size
        }
        return out
    }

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

    /** Resultado del remux con el motivo exacto si falla (para diagnóstico). */
    data class RemuxOutcome(val flac: ByteArray?, val reason: String?) {
        val ok: Boolean get() = flac != null
    }

    /** Resultado del remux basado en archivos (sin cargar todo en RAM). */
    data class FileRemuxOutcome(val ok: Boolean, val reason: String?) {
        companion object {
            fun success() = FileRemuxOutcome(true, null)
            fun failure(reason: String) = FileRemuxOutcome(false, reason)
        }
    }

    fun remuxFlacFromFmp4(data: ByteArray, tags: VorbisTags = VorbisTags()): ByteArray? =
        remuxDetailed(data, tags).flac

    /**
     * Remux FLAC-in-fMP4/MP4 → .flac nativo, con motivo exacto de fallo.
     *
     * El STREAMINFO se localiza por SCAN del patrón de bloque metadata
     * (blockType==0, length==34) en TODO el fichero, por lo que es inmune al
     * anidamiento exacto (stsd→dfLa, o stsd→fLaC(28B)→dfLa(4B)→STREAMINFO).
     * Los frames se colectan de TODAS las cajas mdat en orden (size 0/1/normal).
     *
     * Optimizado para no duplicar los frames en memoria: primero se mide el
     * total de payload mdat, se reserva UNA sola salida del tamaño exacto y se
     * copian los mdat directamente sobre ella (sin ByteArrayOutputStream ni
     * buffer intermedio de frames).
     */
    fun remuxDetailed(data: ByteArray, tags: VorbisTags = VorbisTags()): RemuxOutcome {
        if (data.isEmpty()) return RemuxOutcome(null, "entrada vacía")
        val streamInfo = findStreamInfo(data)
            ?: return RemuxOutcome(null, "no se halló STREAMINFO (bloque metadata tipo 0 len 34)")
        if (!isPlausibleStreamInfo(streamInfo)) {
            return RemuxOutcome(null, "STREAMINFO hallado pero implausible")
        }
        val commentData = buildVorbisComment(tags)
        val headerBytes = STREAMINFO_HEADER_BYTES + 4 + commentData.size

        var totalFrames = 0L
        var firstPayload = -1
        var foundMdat = false
        var tooLarge = false
        walkBoxes(data, 0, data.size) { type, payloadStart, payloadEnd ->
            if (type == "mdat") {
                val len = payloadEnd - payloadStart
                if (len > 0) {
                    foundMdat = true
                    if (firstPayload < 0) firstPayload = payloadStart
                    totalFrames += len
                    if (totalFrames > MAX_REMUX_BYTES) tooLarge = true
                }
            }
        }
        if (!foundMdat) return RemuxOutcome(null, "no se halló ninguna caja mdat")
        if (totalFrames <= 0L) return RemuxOutcome(null, "mdat(s) sin frames")
        if (tooLarge || totalFrames > (Int.MAX_VALUE - headerBytes).toLong()) {
            return RemuxOutcome(null, "frames demasiado grandes para remux en memoria ($totalFrames B)")
        }
        if (firstPayload < 0 || !hasFlacFrameSync(data, firstPayload)) {
            val b0 = if (firstPayload in data.indices) data[firstPayload].toInt() and 0xFF else 0
            val b1 = if (firstPayload >= 0 && firstPayload + 1 < data.size) {
                data[firstPayload + 1].toInt() and 0xFF
            } else 0
            return RemuxOutcome(
                null,
                "sync de frame inválido: %02X %02X (esperado FFF8/FFF9, sync 0x3FFE)".format(b0, b1)
            )
        }

        val result = ByteArray(headerBytes + totalFrames.toInt())
        var outPos = 0
        FLAC_MAGIC.copyInto(result, outPos)
        outPos += 4
        // STREAMINFO (tipo 0, NO último: bit 0x80 apagado).
        metadataHeader(last = false, type = 0, length = 34).copyInto(result, outPos)
        outPos += 4
        streamInfo.copyInto(result, outPos)
        outPos += streamInfo.size
        // VORBIS_COMMENT (tipo 4, último: bit 0x80 encendido) con TITLE/ARTIST/ALBUM.
        metadataHeader(last = true, type = 4, length = commentData.size).copyInto(result, outPos)
        outPos += 4
        commentData.copyInto(result, outPos)
        outPos += commentData.size

        var copied = 0L
        walkBoxes(data, 0, data.size) { type, payloadStart, payloadEnd ->
            if (type == "mdat") {
                val len = payloadEnd - payloadStart
                if (len > 0 && outPos + len <= result.size) {
                    System.arraycopy(data, payloadStart, result, outPos, len)
                    outPos += len
                    copied += len
                }
            }
        }
        if (copied != totalFrames) return RemuxOutcome(null, "mdat inconsistente durante copia")
        if (result.size <= headerBytes) return RemuxOutcome(null, "salida truncada (sin frames)")
        if (!isFlacMagic(result)) return RemuxOutcome(null, "salida sin magic fLaC")
        if (!hasFlacFrameSync(result, headerBytes)) {
            return RemuxOutcome(null, "sección de frames sin sync tras cabecera")
        }
        return RemuxOutcome(result, null)
    }

    /**
     * Remux FLAC-in-fMP4 → .flac leyendo/escribiendo por bloques desde disco.
     * Evita cargar el fMP4 completo (cientos de MB) y el FLAC completo en RAM.
     */
    fun remuxDetailedToFile(
        input: File,
        output: File,
        tags: VorbisTags = VorbisTags()
    ): FileRemuxOutcome {
        if (!input.exists() || input.length() <= 0L) {
            return FileRemuxOutcome.failure("entrada vacía")
        }
        if (input.length() > MAX_REMUX_BYTES) {
            return FileRemuxOutcome.failure("entrada demasiado grande (${input.length()} B)")
        }
        return try {
            val streamInfo = findStreamInfoFile(input)
                ?: return FileRemuxOutcome.failure("no se halló STREAMINFO (bloque metadata tipo 0 len 34)")
            if (!isPlausibleStreamInfo(streamInfo)) {
                return FileRemuxOutcome.failure("STREAMINFO hallado pero implausible")
            }
            val commentData = buildVorbisComment(tags)
            val headerBytes = STREAMINFO_HEADER_BYTES + 4 + commentData.size
            RandomAccessFile(input, "r").use { raf ->
                val length = raf.length()
                val mdats = ArrayList<LongArray>()
                var totalFrames = 0L
                var firstPayload = -1L
                walkBoxesFile(raf, 0L, length, 0) { type, payloadStart, payloadEnd ->
                    if (type == "mdat") {
                        val len = payloadEnd - payloadStart
                        if (len > 0L) {
                            mdats.add(longArrayOf(payloadStart, len))
                            if (firstPayload < 0L) firstPayload = payloadStart
                            totalFrames += len
                        }
                    }
                }
                if (mdats.isEmpty()) return FileRemuxOutcome.failure("no se halló ninguna caja mdat")
                if (firstPayload < 0L || totalFrames <= 0L) {
                    return FileRemuxOutcome.failure("mdat(s) sin frames")
                }
                if (totalFrames > MAX_REMUX_BYTES) {
                    return FileRemuxOutcome.failure("frames demasiado grandes ($totalFrames B)")
                }

                val sync = ByteArray(2)
                raf.seek(firstPayload)
                val syncRead = readUpTo(raf, sync, 0, 2)
                if (syncRead < 2 || !hasFlacFrameSync(sync, 0)) {
                    val b0 = if (syncRead >= 1) sync[0].toInt() and 0xFF else 0
                    val b1 = if (syncRead >= 2) sync[1].toInt() and 0xFF else 0
                    return FileRemuxOutcome.failure(
                        "sync de frame inválido: %02X %02X (esperado FFF8/FFF9, sync 0x3FFE)".format(b0, b1)
                    )
                }

                if (output.exists()) output.delete()
                BufferedOutputStream(FileOutputStream(output), 64 * 1024).use { out ->
                    out.write(FLAC_MAGIC)
                    // STREAMINFO (tipo 0, bit 0x80 apagado).
                    out.write(metadataHeader(last = false, type = 0, length = 34))
                    out.write(streamInfo)
                    // VORBIS_COMMENT (tipo 4, último metadata block: bit 0x80 encendido).
                    out.write(metadataHeader(last = true, type = 4, length = commentData.size))
                    out.write(commentData)
                    val buf = ByteArray(64 * 1024)
                    for (range in mdats) {
                        var remaining = range[1]
                        raf.seek(range[0])
                        while (remaining > 0L) {
                            val want = minOf(remaining, buf.size.toLong()).toInt()
                            val r = raf.read(buf, 0, want)
                            if (r <= 0) throw IOException("lectura fMP4 truncada")
                            out.write(buf, 0, r)
                            remaining -= r.toLong()
                        }
                    }
                }

                if (!validateFlacFile(output)) {
                    output.delete()
                    return FileRemuxOutcome.failure("salida sin magic fLaC")
                }
                if (output.length() <= headerBytes) {
                    output.delete()
                    return FileRemuxOutcome.failure("salida truncada (sin frames)")
                }
                RandomAccessFile(output, "r").use { outRaf ->
                    val syncOut = ByteArray(2)
                    outRaf.seek(headerBytes.toLong())
                    val r = readUpTo(outRaf, syncOut, 0, 2)
                    if (r < 2 || !hasFlacFrameSync(syncOut, 0)) {
                        output.delete()
                        return FileRemuxOutcome.failure("sección de frames sin sync tras cabecera")
                    }
                }
                FileRemuxOutcome.success()
            }
        } catch (t: Throwable) {
            try {
                if (output.exists()) output.delete()
            } catch (_: Throwable) {
            }
            FileRemuxOutcome.failure("${t.javaClass.simpleName}: ${t.message ?: "error remux"}")
        }
    }

    /**
     * Reemplaza/añade un VORBIS_COMMENT con [tags] en un FLAC nativo existente,
     * preservando el resto de bloques metadata (p. ej. PICTURE) y copiando los
     * frames de audio en streaming (sin cargar el FLAC en RAM).
     */
    fun rewriteNativeFlacWithTags(
        input: File,
        output: File,
        tags: VorbisTags
    ): FileRemuxOutcome {
        if (!input.exists() || input.length() < 4L) {
            return FileRemuxOutcome.failure("entrada vacía")
        }
        return try {
            val commentData = buildVorbisComment(tags)
            RandomAccessFile(input, "r").use { raf ->
                val totalLen = raf.length()
                val head = ByteArray(4)
                raf.seek(0L)
                if (readUpTo(raf, head, 0, 4) < 4 || !isFlacMagic(head)) {
                    return FileRemuxOutcome.failure("no es FLAC (magic inválido)")
                }
                val blocks = ArrayList<MetaBlock>()
                var pos = 4L
                var last = false
                var guard = 0
                while (!last) {
                    if (guard++ > 512) {
                        return FileRemuxOutcome.failure("demasiados bloques metadata")
                    }
                    if (pos + 4L > totalLen) {
                        return FileRemuxOutcome.failure("cabecera metadata truncada")
                    }
                    raf.seek(pos)
                    val hdr = ByteArray(4)
                    if (readUpTo(raf, hdr, 0, 4) < 4) {
                        return FileRemuxOutcome.failure("cabecera metadata truncada")
                    }
                    last = (hdr[0].toInt() and 0x80) != 0
                    val type = hdr[0].toInt() and 0x7F
                    val len = ((hdr[1].toInt() and 0xFF) shl 16) or
                        ((hdr[2].toInt() and 0xFF) shl 8) or
                        (hdr[3].toInt() and 0xFF)
                    val dataOffset = pos + 4L
                    if (dataOffset + len.toLong() > totalLen) {
                        return FileRemuxOutcome.failure("bloque metadata truncado")
                    }
                    blocks.add(MetaBlock(type, len, dataOffset))
                    pos = dataOffset + len.toLong()
                }
                val audioOffset = pos
                val streamInfoBlock = blocks.firstOrNull { it.type == 0 }
                    ?: return FileRemuxOutcome.failure("sin STREAMINFO")
                if (streamInfoBlock.length != 34) {
                    return FileRemuxOutcome.failure("STREAMINFO inválido")
                }
                val streamInfo = ByteArray(34)
                raf.seek(streamInfoBlock.dataOffset)
                if (readUpTo(raf, streamInfo, 0, 34) < 34 ||
                    !isPlausibleStreamInfo(streamInfo)
                ) {
                    return FileRemuxOutcome.failure("STREAMINFO hallado pero implausible")
                }
                // Conserva PICTURE/SEEKTABLE/etc.; reemplaza VORBIS_COMMENT y omite PADDING.
                val others = blocks.filter { it.type != 0 && it.type != 1 && it.type != 4 }

                if (output.exists()) output.delete()
                BufferedOutputStream(FileOutputStream(output), 64 * 1024).use { out ->
                    out.write(FLAC_MAGIC)
                    out.write(metadataHeader(last = false, type = 0, length = 34))
                    out.write(streamInfo)
                    out.write(
                        metadataHeader(last = others.isEmpty(), type = 4, length = commentData.size)
                    )
                    out.write(commentData)
                    val buf = ByteArray(64 * 1024)
                    for ((idx, b) in others.withIndex()) {
                        out.write(metadataHeader(idx == others.lastIndex, b.type, b.length))
                        raf.seek(b.dataOffset)
                        var remaining = b.length.toLong()
                        while (remaining > 0L) {
                            val want = minOf(remaining, buf.size.toLong()).toInt()
                            val r = raf.read(buf, 0, want)
                            if (r <= 0) throw IOException("bloque metadata truncado")
                            out.write(buf, 0, r)
                            remaining -= r.toLong()
                        }
                    }
                    raf.seek(audioOffset)
                    var remaining = totalLen - audioOffset
                    while (remaining > 0L) {
                        val want = minOf(remaining, buf.size.toLong()).toInt()
                        val r = raf.read(buf, 0, want)
                        if (r <= 0) break
                        out.write(buf, 0, r)
                        remaining -= r.toLong()
                    }
                }
                if (!validateFlacFile(output)) {
                    output.delete()
                    return FileRemuxOutcome.failure("salida sin magic fLaC")
                }
                FileRemuxOutcome.success()
            }
        } catch (t: Throwable) {
            try {
                if (output.exists()) output.delete()
            } catch (_: Throwable) {
            }
            FileRemuxOutcome.failure("${t.javaClass.simpleName}: ${t.message ?: "error tags FLAC"}")
        }
    }

    // --- Localización del STREAMINFO por scan (robusto al anidamiento) ---

    /**
     * Busca el bloque metadata STREAMINFO en todo [data]: cabecera de 4 bytes
     * con blockType==0 (byte0 & 0x7F == 0; el bit 7 es el last-flag) y length
     * == 34 (0x00 0x00 0x22 big-endian), seguida de 34 bytes plausibles.
     * Cubre dfLa con o sin FullBox(4B) delante y cualquier contenedor
     * (stsd→dfLa o stsd→fLaC→dfLa). Devuelve los 34 bytes de STREAMINFO.
     */
    private fun findStreamInfo(data: ByteArray): ByteArray? {
        val need = 4 + 34
        var i = 0
        val limit = data.size - need
        while (i <= limit) {
            val b0 = data[i].toInt() and 0xFF
            if ((b0 and 0x7F) == 0 &&
                data[i + 1] == 0.toByte() &&
                data[i + 2] == 0.toByte() &&
                data[i + 3] == 0x22.toByte()
            ) {
                val cand = data.copyOfRange(i + 4, i + need)
                if (isPlausibleStreamInfo(cand)) return cand
            }
            i++
        }
        return null
    }

    /** Variante de [findStreamInfo] que escanea el archivo por bloques. */
    private fun findStreamInfoFile(input: File): ByteArray? {
        val need = 4 + 34
        val chunkSize = 64 * 1024
        val keepBytes = need - 1
        FileInputStream(input).buffered(chunkSize).use { stream ->
            var carry = ByteArray(0)
            val buf = ByteArray(chunkSize)
            while (true) {
                val r = stream.read(buf)
                if (r <= 0) break
                val combined = ByteArray(carry.size + r)
                System.arraycopy(carry, 0, combined, 0, carry.size)
                System.arraycopy(buf, 0, combined, carry.size, r)
                val found = findStreamInfo(combined)
                if (found != null) return found
                val keep = minOf(combined.size, keepBytes)
                carry = combined.copyOfRange(combined.size - keep, combined.size)
            }
        }
        return null
    }

    // --- Recorrido de cajas MP4 (para mdat; fMP4: init moov + moof/mdat) ---

    private val CONTAINERS = setOf(
        "moov", "trak", "mdia", "minf", "stbl", "udta", "edts", "moof", "traf", "dinf", "mvex"
    )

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
                // largesize de 64 bits
                if (pos + 16 > end) break
                val largesize = readInt64BE(data, pos + 8)
                if (largesize <= 0L || largesize > Int.MAX_VALUE.toLong()) break
                headerSize = 16
                payloadStart = pos + 16
                boxEnd = (pos + largesize).toInt()
            } else if (size == 0) {
                // size==0: la caja se extiende hasta el fin del fichero/contenedor
                boxEnd = end
            } else {
                boxEnd = pos + size
            }
            if (boxEnd > end || boxEnd <= pos) break
            if (size != 0 && size < headerSize) break // tamaño inválido
            visit(type, payloadStart, boxEnd)
            when {
                type == "stsd" ->
                    // FullBox: version/flags(4) + entry_count(4) antes de las sample entries
                    walkBoxes(data, payloadStart + 8, boxEnd, visit)
                CONTAINERS.contains(type) ->
                    walkBoxes(data, payloadStart, boxEnd, visit)
            }
            pos = boxEnd
        }
    }

    private fun walkBoxesFile(
        raf: RandomAccessFile,
        start: Long,
        end: Long,
        depth: Int,
        visit: (type: String, payloadStart: Long, payloadEnd: Long) -> Unit
    ) {
        if (depth > 32) return
        var pos = start
        val hdr = ByteArray(16)
        while (pos + 8L <= end) {
            raf.seek(pos)
            if (readUpTo(raf, hdr, 0, 8) < 8) break
            val size32 = readInt32BE(hdr, 0)
            val type = readType(hdr, 4)
            var headerSize = 8L
            var payloadStart = pos + 8L
            val boxEnd: Long
            if (size32 == 1) {
                if (pos + 16L > end) break
                raf.seek(pos)
                if (readUpTo(raf, hdr, 0, 16) < 16) break
                val largesize = readInt64BE(hdr, 8)
                if (largesize < 16L || largesize > end - pos) break
                headerSize = 16L
                payloadStart = pos + 16L
                boxEnd = pos + largesize
            } else if (size32 == 0) {
                boxEnd = end
            } else {
                val size = size32.toLong() and 0xFFFFFFFFL
                if (size < headerSize || size > end - pos) break
                boxEnd = pos + size
            }
            if (boxEnd > end || boxEnd <= pos) break
            if (size32 != 0 && boxEnd - pos < headerSize) break
            visit(type, payloadStart, boxEnd)
            when {
                type == "stsd" -> {
                    val childStart = payloadStart + 8L
                    if (childStart < boxEnd) {
                        walkBoxesFile(raf, childStart, boxEnd, depth + 1, visit)
                    }
                }
                CONTAINERS.contains(type) ->
                    walkBoxesFile(raf, payloadStart, boxEnd, depth + 1, visit)
            }
            pos = boxEnd
        }
    }

    private fun readUpTo(raf: RandomAccessFile, buf: ByteArray, off: Int, len: Int): Int {
        var total = 0
        while (total < len) {
            val r = raf.read(buf, off + total, len - total)
            if (r <= 0) break
            total += r
        }
        return total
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
