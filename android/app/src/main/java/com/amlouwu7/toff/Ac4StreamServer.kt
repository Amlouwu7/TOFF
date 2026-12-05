package com.amlouwu7.toff

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

object Ac4StreamServer {

    const val PORT = 6605

    data class M4aMeta(
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long
    )

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private val metaCache = ConcurrentHashMap<String, M4aMeta>()

    fun start(context: Context) {
        if (running) return
        running = true
        val appCtx = context.applicationContext
        Thread({
            try {
                val ss = ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1")).apply {
                    reuseAddress = true
                }
                serverSocket = ss
                while (running) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    Thread({ handleClient(appCtx, client) }, "TOFF-Ac4Client").start()
                }
            } catch (_: Exception) {
            } finally {
                running = false
            }
        }, "TOFF-Ac4Server").start()
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    fun getMetadata(context: Context, relPath: String): M4aMeta {
        metaCache[relPath]?.let { return it }
        val fallbackTitle = File(relPath).nameWithoutExtension.ifBlank { "Dolby Atmos" }
        var tempCopy: File? = null
        val file = resolveReadableFile(context, relPath) { tempCopy = it }
        val meta = if (file != null && file.exists()) {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(file.absolutePath)
                val t = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    ?.takeIf { it.isNotBlank() } ?: fallbackTitle
                val a = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?.takeIf { it.isNotBlank() } ?: "Dolby Atmos"
                val al = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                    ?.takeIf { it.isNotBlank() } ?: ""
                val d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                M4aMeta(t, a, al, d)
            } catch (_: Exception) {
                M4aMeta(fallbackTitle, "Dolby Atmos", "", 0L)
            } finally {
                try { mmr.release() } catch (_: Exception) {}
                tempCopy?.delete()
            }
        } else {
            M4aMeta(fallbackTitle, "Dolby Atmos", "", 0L)
        }
        metaCache[relPath] = meta
        return meta
    }

    fun extractEmbeddedArt(context: Context, relPath: String): ByteArray? {
        var tempCopy: File? = null
        val file = resolveReadableFile(context, relPath) { tempCopy = it } ?: return null
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            mmr.embeddedPicture
        } catch (_: Exception) {
            null
        } finally {
            try { mmr.release() } catch (_: Exception) {}
            tempCopy?.delete()
        }
    }

    private fun resolveReadableFile(
        context: Context,
        relPath: String,
        onTempCreated: (File) -> Unit
    ): File? {
        val cleanRel = relPath.trimStart('/')
        val direct = File("/sdcard/Music/Tidal", cleanRel)
        if (direct.exists() && direct.canRead() && direct.length() > 0L) {
            return direct
        }
        val su = findSu() ?: return null
        val tmp = File(context.cacheDir, "ac4_${System.nanoTime()}.m4a")
        val rootSrc = "/data/media/0/Music/Tidal/$cleanRel".replace("'", "'\\''")
        return try {
            Runtime.getRuntime().exec(
                arrayOf(su, "-c", "cp '$rootSrc' '${tmp.absolutePath}' && chmod 666 '${tmp.absolutePath}'")
            ).waitFor()
            if (tmp.exists() && tmp.length() > 0L) {
                onTempCreated(tmp)
                tmp
            } else {
                tmp.delete()
                null
            }
        } catch (_: Exception) {
            tmp.delete()
            null
        }
    }

    private fun readHttpLine(ins: InputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = ins.read()
            if (b == -1) return if (baos.size() > 0) baos.toString("UTF-8") else null
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString("UTF-8")
    }

    private fun toStereo16Pcm(raw: ByteArray, inChannels: Int): ByteArray {
        if (inChannels == 2) return raw
        val totalSamples = raw.size / 2
        if (totalSamples == 0) return ByteArray(0)
        val inBuf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        if (inChannels <= 1) {
            val outBuf = ByteBuffer.allocate(totalSamples * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until totalSamples) {
                val s = inBuf.getShort(i * 2)
                outBuf.putShort(s)
                outBuf.putShort(s)
            }
            return outBuf.array()
        }
        val frames = totalSamples / inChannels
        val outBuf = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (f in 0 until frames) {
            val base = f * inChannels * 2
            val l = inBuf.getShort(base).toFloat()
            val r = inBuf.getShort(base + 2).toFloat()
            val c = if (inChannels >= 3) inBuf.getShort(base + 4).toFloat() else 0f
            val ls = if (inChannels >= 5) inBuf.getShort(base + 8).toFloat() else 0f
            val rs = if (inChannels >= 6) inBuf.getShort(base + 10).toFloat() else 0f
            val lrs = if (inChannels >= 7) inBuf.getShort(base + 12).toFloat() else 0f
            val rrs = if (inChannels >= 8) inBuf.getShort(base + 14).toFloat() else 0f
            val outL = (l + 0.707f * c + 0.707f * ls + 0.5f * lrs).toInt().coerceIn(-32768, 32767).toShort()
            val outR = (r + 0.707f * c + 0.707f * rs + 0.5f * rrs).toInt().coerceIn(-32768, 32767).toShort()
            outBuf.putShort(outL)
            outBuf.putShort(outR)
        }
        return outBuf.array()
    }

    private fun handleClient(context: Context, socket: Socket) {
        var tempCopy: File? = null
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            socket.soTimeout = 10_000
            val ins = socket.getInputStream()
            val out = BufferedOutputStream(socket.getOutputStream(), 32768)

            val reqLine = readHttpLine(ins) ?: return
            var rangeStart = 0L
            while (true) {
                val hdr = readHttpLine(ins) ?: break
                if (hdr.isEmpty()) break
                if (hdr.startsWith("Range:", ignoreCase = true)) {
                    val m = Regex("bytes=(\\d+)-").find(hdr)
                    if (m != null) {
                        rangeStart = m.groupValues[1].toLongOrNull() ?: 0L
                    }
                }
            }

            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val uri = parts[1]
            val qIdx = uri.indexOf("?f=")
            if (qIdx < 0) {
                out.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }
            val encodedPath = uri.substring(qIdx + 3).substringBefore("&")
            val relPath = URLDecoder.decode(encodedPath, "UTF-8")
            val m4aFile = resolveReadableFile(context, relPath) { tempCopy = it }
            if (m4aFile == null || !m4aFile.exists()) {
                out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }

            extractor.setDataSource(m4aFile.absolutePath)
            var audioTrack = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.equals("audio/ac4", ignoreCase = true)) {
                    audioTrack = i
                    trackFormat = fmt
                    break
                }
            }
            if (audioTrack < 0 || trackFormat == null) {
                out.write("HTTP/1.1 415 Unsupported Media Type\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }

            extractor.selectTrack(audioTrack)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                trackFormat.setInteger(MediaFormat.KEY_MAX_OUTPUT_CHANNEL_COUNT, 2)
            }
            var sampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 48000
            var decoderChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else 2
            val outChannels = 2
            val durationUs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                trackFormat.getLong(MediaFormat.KEY_DURATION)
            } else 0L

            val bytesPerSec = sampleRate * outChannels * 2L
            val estPcmBytes = if (durationUs > 0L) {
                ((durationUs * sampleRate) / 1_000_000L) * outChannels * 2L
            } else {
                bytesPerSec * 300L
            }
            val totalWavBytes = 44L + estPcmBytes
            val safeRangeStart = rangeStart.coerceIn(0L, totalWavBytes)
            val contentLength = totalWavBytes - safeRangeStart

            val meta = getMetadata(context, relPath)
            val icyTitle = "${meta.artist} - ${meta.title}".replace("\r", " ").replace("\n", " ")

            val respHeaders = StringBuilder()
            if (safeRangeStart > 0L) {
                respHeaders.append("HTTP/1.1 206 Partial Content\r\n")
                respHeaders.append("Content-Range: bytes $safeRangeStart-${totalWavBytes - 1}/$totalWavBytes\r\n")
            } else {
                respHeaders.append("HTTP/1.1 200 OK\r\n")
            }
            respHeaders.append("Accept-Ranges: bytes\r\n")
            respHeaders.append("Content-Type: audio/wav\r\n")
            respHeaders.append("Content-Length: $contentLength\r\n")
            respHeaders.append("icy-name: $icyTitle\r\n")
            respHeaders.append("Connection: close\r\n\r\n")
            out.write(respHeaders.toString().toByteArray(Charsets.UTF_8))

            var bytesSent = 0L
            if (safeRangeStart < 44L) {
                val wavHdr = buildWavHeader(estPcmBytes, sampleRate, outChannels, 16)
                val off = safeRangeStart.toInt()
                val len = 44 - off
                out.write(wavHdr, off, len)
                bytesSent += len
            }

            val pcmSkipBytes = (safeRangeStart - 44L).coerceAtLeast(0L)
            if (pcmSkipBytes > 0L) {
                val seekUs = (pcmSkipBytes * 1_000_000L) / bytesPerSec
                extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }

            codec = MediaCodec.createDecoderByType("audio/ac4")
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false

            while (!sawOutputEos && running && bytesSent < contentLength) {
                if (!sawInputEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx) ?: continue
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEos = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val ofmt = codec.outputFormat
                        if (ofmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = ofmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (ofmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            decoderChannels = ofmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val rawChunk = ByteArray(info.size)
                            outBuf.get(rawChunk)
                            val stereoChunk = toStereo16Pcm(rawChunk, decoderChannels)
                            val remaining = (contentLength - bytesSent).toInt()
                            val toWrite = minOf(stereoChunk.size, remaining)
                            if (toWrite > 0) {
                                out.write(stereoChunk, 0, toWrite)
                                bytesSent += toWrite
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            sawOutputEos = true
                        }
                    }
                }
            }

            if (bytesSent < contentLength && running) {
                val pad = ByteArray(4096)
                while (bytesSent < contentLength) {
                    val step = minOf(pad.size.toLong(), contentLength - bytesSent).toInt()
                    out.write(pad, 0, step)
                    bytesSent += step
                }
            }
            out.flush()
        } catch (_: Exception) {
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
            try { socket.close() } catch (_: Exception) {}
            tempCopy?.delete()
        }
    }

    private fun buildWavHeader(pcmBytes: Long, sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = (channels * (bitsPerSample / 8)).toShort()
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
        hdr.putInt((36L + pcmBytes).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
        hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
        hdr.putInt(16)
        hdr.putShort(1.toShort())
        hdr.putShort(channels.toShort())
        hdr.putInt(sampleRate)
        hdr.putInt(byteRate)
        hdr.putShort(blockAlign)
        hdr.putShort(bitsPerSample.toShort())
        hdr.put("data".toByteArray(Charsets.US_ASCII))
        hdr.putInt(pcmBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        return hdr.array()
    }

    private fun findSu(): String? {
        val bins = listOf(
            "/debug_ramdisk/su",
            "/sbin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/ap/bin/su"
        )
        return bins.firstOrNull { File(it).canExecute() }
    }
}
