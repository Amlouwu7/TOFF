package com.amlouwu7.toff

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

data class Ac4OutputInfo(
    val sampleRate: Int,
    val channelCount: Int,
    val pcmEncoding: Int
)

class Ac4PcmDecoder(
    private val onFormatReady: ((Ac4OutputInfo) -> Unit)? = null
) {
    private val stopped = AtomicBoolean(false)

    fun stop() {
        stopped.set(true)
    }

    fun decodeFileToStream(filePath: String, out: OutputStream): Boolean {
        stopped.set(false)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null

        return try {
            extractor.setDataSource(filePath)
            var ac4TrackIndex = -1
            var format: MediaFormat? = null

            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.equals("audio/ac4", ignoreCase = true)) {
                    ac4TrackIndex = i
                    format = f
                    break
                }
            }

            if (ac4TrackIndex < 0 || format == null) {
                return false
            }

            extractor.selectTrack(ac4TrackIndex)

            val createdCodec = try {
                MediaCodec.createByCodecName("c2.dolby.ac4.decoder")
            } catch (_: Exception) {
                MediaCodec.createDecoderByType("audio/ac4")
            }
            codec = createdCodec

            createdCodec.configure(format, null, null, 0)
            createdCodec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var formatReported = false

            while (!stopped.get() && !outputDone) {
                if (!inputDone) {
                    val inIndex = createdCodec.dequeueInputBuffer(10_000L)
                    if (inIndex >= 0) {
                        val inputBuffer = createdCodec.getInputBuffer(inIndex)
                        if (inputBuffer != null) {
                            val sampleSize = extractor.readSampleData(inputBuffer, 0)
                            if (sampleSize < 0) {
                                createdCodec.queueInputBuffer(
                                    inIndex, 0, 0, 0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                val pts = extractor.sampleTime
                                createdCodec.queueInputBuffer(inIndex, 0, sampleSize, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIndex = createdCodec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIndex >= 0 -> {
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                        val outBuffer = createdCodec.getOutputBuffer(outIndex)
                        if (outBuffer != null && bufferInfo.size > 0) {
                            val chunk = ByteArray(bufferInfo.size)
                            outBuffer.position(bufferInfo.offset)
                            outBuffer.limit(bufferInfo.offset + bufferInfo.size)
                            outBuffer.get(chunk)
                            out.write(chunk)
                        }
                        createdCodec.releaseOutputBuffer(outIndex, false)
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!formatReported) {
                            val outFmt = createdCodec.outputFormat
                            val sr = if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                                outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48000
                            val ch = if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                                outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
                            val enc = if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING))
                                outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            else
                                AudioFormat.ENCODING_PCM_16BIT
                            onFormatReady?.invoke(Ac4OutputInfo(sr, ch, enc))
                            formatReported = true
                        }
                    }
                }
            }

            out.flush()
            !stopped.get()
        } catch (_: Exception) {
            false
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }
}
