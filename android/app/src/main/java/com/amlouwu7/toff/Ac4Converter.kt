package com.amlouwu7.toff

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

object Ac4Converter {

    @Volatile
    private var busy = false

    fun convertLibraryAc4ToFlac(context: Context, onProgress: (String?) -> Unit) {
        if (busy) return
        busy = true
        try {
            val su = findSu() ?: return
            Runtime.getRuntime().exec(
                arrayOf(
                    su, "-c",
                    "mkdir -p /data/media/0/Music/Tidal && " +
                        "(grep -qxF '*.m4a' /data/media/0/Music/Tidal/.mpdignore 2>/dev/null || echo '*.m4a' >> /data/media/0/Music/Tidal/.mpdignore)"
                )
            ).waitFor()

            val findProc = Runtime.getRuntime().exec(
                arrayOf(su, "-c", "find /data/media/0/Music/Tidal -type f -iname '*.m4a' 2>/dev/null")
            )
            val m4aPaths = findProc.inputStream.bufferedReader().readLines().filter { it.isNotBlank() }
            findProc.waitFor()
            if (m4aPaths.isEmpty()) return

            val tmpIn = File(context.cacheDir, "ac4_in.m4a")
            val tmpWav = File(context.cacheDir, "ac4_out.wav")
            val tmpFlac = File(context.cacheDir, "ac4_out.flac")
            var convertedAny = false

            for (srcPath in m4aPaths) {
                val dstPath = srcPath.substringBeforeLast('.') + ".flac"
                val escDst = dstPath.replace("'", "'\\''")
                val existsCheck = Runtime.getRuntime().exec(
                    arrayOf(su, "-c", "[ -s '$escDst' ] && echo OK")
                )
                val alreadyDone = existsCheck.inputStream.bufferedReader().readText().trim() == "OK"
                existsCheck.waitFor()
                if (alreadyDone) continue

                try {
                    tmpIn.delete()
                    tmpWav.delete()
                    tmpFlac.delete()

                    val escSrc = srcPath.replace("'", "'\\''")
                    Runtime.getRuntime().exec(
                        arrayOf(su, "-c", "cp '$escSrc' '${tmpIn.absolutePath}' && chmod 666 '${tmpIn.absolutePath}'")
                    ).waitFor()
                    if (!tmpIn.exists() || tmpIn.length() == 0L) continue

                    val baseName = File(srcPath).nameWithoutExtension
                    onProgress("Dolby Atmos: $baseName")

                    if (!decodeAc4ToWav(tmpIn, tmpWav)) {
                        tmpIn.delete()
                        continue
                    }

                    val chrootTmp = "/data/local/alpine-tidal/tmp"
                    Runtime.getRuntime().exec(
                        arrayOf(
                            su, "-c",
                            "mkdir -p '$chrootTmp' && " +
                                "cp '${tmpIn.absolutePath}' '$chrootTmp/ac4_in.m4a' && " +
                                "cp '${tmpWav.absolutePath}' '$chrootTmp/ac4_out.wav' && " +
                                "(chroot /data/local/alpine-tidal /usr/bin/ffmpeg -y -i /tmp/ac4_out.wav -i /tmp/ac4_in.m4a -map 0:a -map 1:v? -map_metadata 1 -ac 2 -c:a flac -disposition:v:0 attached_pic -c:v copy /tmp/ac4_out.flac >/dev/null 2>&1 || " +
                                "chroot /data/local/alpine-tidal /usr/bin/ffmpeg -y -i /tmp/ac4_out.wav -i /tmp/ac4_in.m4a -map 0:a -map_metadata 1 -ac 2 -c:a flac /tmp/ac4_out.flac >/dev/null 2>&1) && " +
                                "cp '$chrootTmp/ac4_out.flac' '${tmpFlac.absolutePath}' && " +
                                "rm -f '$chrootTmp/ac4_in.m4a' '$chrootTmp/ac4_out.wav' '$chrootTmp/ac4_out.flac'"
                        )
                    ).waitFor()

                    if (tmpFlac.exists() && tmpFlac.length() > 1024L) {
                        Runtime.getRuntime().exec(
                            arrayOf(
                                su, "-c",
                                "cp '${tmpFlac.absolutePath}' '$escDst' && " +
                                    "chown media_rw:media_rw '$escDst' 2>/dev/null || true && " +
                                    "chmod 664 '$escDst'"
                            )
                        ).waitFor()
                        convertedAny = true
                    }
                } catch (_: Exception) {
                } finally {
                    tmpIn.delete()
                    tmpWav.delete()
                    tmpFlac.delete()
                }
            }

            onProgress(null)
            if (convertedAny) {
                refreshMpdLibrary()
            }
        } finally {
            onProgress(null)
            busy = false
        }
    }

    private fun decodeAc4ToWav(inFile: File, outWav: File): Boolean {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(inFile.absolutePath)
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
            if (audioTrack < 0 || trackFormat == null) return false

            extractor.selectTrack(audioTrack)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                trackFormat.setInteger(MediaFormat.KEY_MAX_OUTPUT_CHANNEL_COUNT, 2)
            }
            var sampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 48000
            var channels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else 2

            codec = MediaCodec.createDecoderByType("audio/ac4")
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            FileOutputStream(outWav).use { fos ->
                fos.write(ByteArray(44))
                val info = MediaCodec.BufferInfo()
                var sawInputEos = false
                var sawOutputEos = false
                var totalPcmBytes = 0L

                while (!sawOutputEos) {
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
                                channels = ofmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            }
                        }
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size > 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val chunk = ByteArray(info.size)
                                outBuf.get(chunk)
                                fos.write(chunk)
                                totalPcmBytes += chunk.size
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                sawOutputEos = true
                            }
                        }
                    }
                }
                fos.flush()
                if (totalPcmBytes <= 0L) return false
                writeWavHeader(outWav, totalPcmBytes, sampleRate, channels, 16)
                true
            }
        } catch (_: Throwable) {
            false
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun writeWavHeader(file: File, pcmBytes: Long, sampleRate: Int, channels: Int, bitsPerSample: Int) {
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = (channels * (bitsPerSample / 8)).toShort()
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
        hdr.putInt((36L + pcmBytes).toInt())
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
        hdr.putInt(pcmBytes.toInt())
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0L)
            raf.write(hdr.array())
        }
    }

    private fun readLine(ins: InputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = ins.read()
            if (b == -1) return if (baos.size() > 0) baos.toString("UTF-8") else null
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString("UTF-8")
    }

    private fun mpdCmd(cmd: String): Map<String, String> {
        val map = HashMap<String, String>()
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", 6600), 1200)
                s.soTimeout = 1500
                val ins = s.getInputStream()
                val outs = s.getOutputStream()
                readLine(ins) ?: return map
                outs.write("$cmd\nclose\n".toByteArray())
                outs.flush()
                while (true) {
                    val ln = readLine(ins) ?: break
                    if (ln == "OK" || ln.startsWith("ACK")) break
                    val idx = ln.indexOf(": ")
                    if (idx > 0) map[ln.substring(0, idx)] = ln.substring(idx + 2)
                }
            }
        } catch (_: Exception) {}
        return map
    }

    private fun refreshMpdLibrary() {
        mpdCmd("update")
        for (i in 0 until 40) {
            Thread.sleep(150)
            val st = mpdCmd("status")
            if (!st.containsKey("updating_db")) break
        }
        val st = mpdCmd("status")
        val stats = mpdCmd("stats")
        val qlen = st["playlistlength"]?.toIntOrNull() ?: 0
        val songs = stats["songs"]?.toIntOrNull() ?: 0
        if (songs > 0 && qlen == 0) {
            mpdCmd("add \"\"")
        }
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
