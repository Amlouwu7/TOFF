package com.amlouwu7.toff.metadata

import android.content.Context
import android.net.Uri
import java.io.InputStream

/**
 * Lector mínimo de metadatos FLAC nativo (sin root ni librerías externas):
 * - bloque VORBIS_COMMENT (tipo 4): tags como TITLE, ARTIST, ALBUM, LYRICS,
 *   UNSYNCEDLYRICS, SYNCEDLYRICS.
 * - bloque PICTURE (tipo 6): carátula incrustada (respaldo de
 *   MediaMetadataRetriever.embeddedPicture).
 *
 * Se lee en streaming desde ContentResolver (MediaStore o SAF), por lo que
 * funciona con content:// y document:// sin permisos de ruta.
 */
object FlacTags {

    data class Info(
        val comments: Map<String, String> = emptyMap(),
        val picture: ByteArray? = null
    ) {
        fun comment(vararg keys: String): String {
            for (k in keys) {
                val v = comments[k.uppercase()]?.trim()
                if (!v.isNullOrEmpty()) return v
            }
            return ""
        }
    }

    fun read(context: Context, uri: Uri, maxBlockBytes: Int = 12 * 1024 * 1024): Info? {
        return try {
            context.contentResolver.openInputStream(uri)?.buffered()?.use { read(it, maxBlockBytes) }
        } catch (_: Throwable) {
            null
        }
    }

    fun read(input: InputStream, maxBlockBytes: Int = 12 * 1024 * 1024): Info? {
        val magic = ByteArray(4)
        if (!readFully(input, magic) || magic[0] != 'f'.code.toByte() ||
            magic[1] != 'L'.code.toByte() || magic[2] != 'a'.code.toByte() ||
            magic[3] != 'C'.code.toByte()
        ) return null
        val comments = LinkedHashMap<String, String>()
        var picture: ByteArray? = null
        val hdr = ByteArray(4)
        var last = false
        while (!last) {
            if (!readFully(input, hdr)) break
            last = (hdr[0].toInt() and 0x80) != 0
            val type = hdr[0].toInt() and 0x7F
            val len = ((hdr[1].toInt() and 0xFF) shl 16) or
                ((hdr[2].toInt() and 0xFF) shl 8) or
                (hdr[3].toInt() and 0xFF)
            when {
                type == 4 && len in 1..maxBlockBytes -> {
                    val data = ByteArray(len)
                    if (!readFully(input, data)) break
                    parseVorbis(data, comments)
                }
                type == 6 && len in 1..maxBlockBytes -> {
                    val data = ByteArray(len)
                    if (!readFully(input, data)) break
                    if (picture == null) picture = parsePicture(data)
                }
                else -> if (!skipFully(input, len.toLong())) break
            }
        }
        return Info(comments, picture)
    }

    private fun parseVorbis(data: ByteArray, out: MutableMap<String, String>) {
        try {
            var pos = 0
            fun u32le(): Int {
                val v = (data[pos].toInt() and 0xFF) or
                    ((data[pos + 1].toInt() and 0xFF) shl 8) or
                    ((data[pos + 2].toInt() and 0xFF) shl 16) or
                    ((data[pos + 3].toInt() and 0xFF) shl 24)
                pos += 4
                return v
            }
            val vendorLen = u32le()
            if (vendorLen < 0 || pos + vendorLen > data.size) return
            pos += vendorLen
            if (pos + 4 > data.size) return
            val count = u32le()
            if (count < 0 || count > 100000) return
            for (i in 0 until count) {
                if (pos + 4 > data.size) break
                val clen = u32le()
                if (clen < 0 || pos + clen > data.size) break
                val c = String(data, pos, clen, Charsets.UTF_8)
                pos += clen
                val eq = c.indexOf('=')
                if (eq > 0) {
                    val k = c.substring(0, eq).trim().uppercase()
                    val v = c.substring(eq + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty() && !out.containsKey(k)) out[k] = v
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun parsePicture(data: ByteArray): ByteArray? {
        return try {
            var pos = 0
            fun u32be(): Int {
                val v = ((data[pos].toInt() and 0xFF) shl 24) or
                    ((data[pos + 1].toInt() and 0xFF) shl 16) or
                    ((data[pos + 2].toInt() and 0xFF) shl 8) or
                    (data[pos + 3].toInt() and 0xFF)
                pos += 4
                return v
            }
            if (pos + 4 > data.size) return null
            u32be() // picture type (3 = portada frontal); se acepta cualquiera
            if (pos + 4 > data.size) return null
            val mimeLen = u32be()
            if (mimeLen < 0 || pos + mimeLen > data.size) return null
            pos += mimeLen
            if (pos + 4 > data.size) return null
            val descLen = u32be()
            if (descLen < 0 || pos + descLen > data.size) return null
            pos += descLen
            if (pos + 20 > data.size) return null
            pos += 16 // width, height, depth, colors
            val dataLen = u32be()
            if (dataLen <= 0 || pos + dataLen > data.size) return null
            data.copyOfRange(pos, pos + dataLen)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = try {
                input.read(buf, off, buf.size - off)
            } catch (_: Throwable) {
                return false
            }
            if (n < 0) return false
            if (n == 0) continue
            off += n
        }
        return true
    }

    private fun skipFully(input: InputStream, amount: Long): Boolean {
        var left = amount
        val scratch = ByteArray(8192)
        while (left > 0) {
            val want = minOf(left, scratch.size.toLong()).toInt()
            val n = try {
                input.read(scratch, 0, want)
            } catch (_: Throwable) {
                return false
            }
            if (n < 0) return false
            left -= n.toLong()
        }
        return true
    }
}
