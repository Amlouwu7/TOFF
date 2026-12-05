package com.amlouwu7.toff

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.*
import android.os.*
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale

class ToffPlaybackService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var mediaSession: MediaSessionCompat
    private val channelId = "toff_playback"
    private val notifId = 1301

    private val musicRootPath = "/storage/emulated/0/Music/Tidal"
    private val ac4FifoPath = "/data/local/tmp/toff_ac4.fifo"

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    @Volatile private var activeAc4Track = ""
    private var ac4Decoder: Ac4PcmDecoder? = null
    private var ac4Thread: Thread? = null

    @Volatile private var lastKey = ""
    private var cachedFile = ""
    private var cachedArt: Bitmap? = null
    @Volatile private var lastDurationMs = 0L
    @Volatile private var lastStateStr = "stop"
    @Volatile private var lastSyncElapsedMs = -1L
    @Volatile private var lastSyncWallMs = 0L

    override fun onCreate() {
        super.onCreate()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TOFF::AlsaPlaybackLock").apply {
            setReferenceCounted(false)
            acquire()
        }
        mediaSession = MediaSessionCompat(this, "TOFF").apply {
            val sessionRef = this
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = sendMpdCmd("pause 0")
                override fun onPause() = sendMpdCmd("pause 1")
                override fun onSkipToNext() = sendMpdCmd("next")
                override fun onSkipToPrevious() = sendMpdCmd("previous")
                override fun onStop() {
                    stopAc4Stream()
                    sendMpdCmd("stop")
                }
                override fun onSeekTo(pos: Long) {
                    val targetMs = pos.coerceAtLeast(0L)
                    val sec = targetMs / 1000.0
                    lastSyncElapsedMs = targetMs
                    lastSyncWallMs = SystemClock.elapsedRealtime()
                    lastKey = ""
                    sendMpdCmd(String.format(Locale.US, "seekcur %.3f", sec))
                    val durMs = lastDurationMs
                    val isPlaying = (lastStateStr == "play")
                    if (durMs > 0L) {
                        val actions = PlaybackStateCompat.ACTION_PLAY or
                            PlaybackStateCompat.ACTION_PAUSE or
                            PlaybackStateCompat.ACTION_PLAY_PAUSE or
                            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                            PlaybackStateCompat.ACTION_STOP or
                            PlaybackStateCompat.ACTION_SEEK_TO
                        mainHandler.post {
                            if (!running) return@post
                            sessionRef.setPlaybackState(
                                PlaybackStateCompat.Builder()
                                    .setActions(actions)
                                    .setState(
                                        if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                                        targetMs.coerceIn(0L, durMs),
                                        if (isPlaying) 1.0f else 0f,
                                        SystemClock.elapsedRealtime()
                                    )
                                    .build()
                            )
                        }
                    }
                }
            })
            isActive = true
        }
        createChannel()
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else 0
        ServiceCompat.startForeground(
            this,
            notifId,
            buildNotification("TOFF Bit-Perfect", "Iniciando motor ALSA...", "", "stop", 0L, 0L, null),
            fgType
        )
        running = true
        Thread({ pollLoop() }, "TOFF-MpdPoller").start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    private fun findSuBin(): String? {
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

    private fun ensureFifoExists(fifoPath: String): Boolean {
        return try {
            val f = File(fifoPath)
            val su = findSuBin()
            if (su != null) {
                val cmd = "if [ ! -p '$fifoPath' ]; then rm -rf '$fifoPath'; mkfifo -m 666 '$fifoPath'; fi; chmod 666 '$fifoPath'; chmod 666 /data/local/tmp/toff_ac4.fmt 2>/dev/null || true"
                val proc: java.lang.Process = Runtime.getRuntime().exec(arrayOf(su, "-c", cmd))
                proc.waitFor()
            } else if (!f.exists()) {
                val proc: java.lang.Process = Runtime.getRuntime().exec(arrayOf("mkfifo", fifoPath))
                proc.waitFor()
            }
            f.exists()
        } catch (_: Exception) {
            false
        }
    }

    private fun stopAc4Stream() {
        activeAc4Track = ""
        ac4Decoder?.stop()
        ac4Decoder = null
        ac4Thread = null
    }

    private fun startAc4Stream(relFile: String) {
        if (activeAc4Track == relFile && ac4Thread?.isAlive == true) return
        stopAc4Stream()
        activeAc4Track = relFile

        val fullPath = if (relFile.startsWith("/")) relFile else "$musicRootPath/$relFile"
        val decoder = Ac4PcmDecoder { info ->
            val infoFile = File("/data/local/tmp/toff_ac4.fmt")
            try {
                infoFile.writeText("rate=${info.sampleRate}\nchannels=${info.channelCount}\nencoding=${info.pcmEncoding}\n")
            } catch (_: Exception) {}
        }
        ac4Decoder = decoder

        val t = Thread({
            try {
                if (!ensureFifoExists(ac4FifoPath)) return@Thread
                sendMpdCmd("pause 1")
                FileOutputStream(ac4FifoPath).use { fos ->
                    decoder.decodeFileToStream(fullPath, fos)
                }
            } catch (_: Exception) {
            } finally {
                val finishedCurrent = (activeAc4Track == relFile)
                if (finishedCurrent) {
                    activeAc4Track = ""
                    sendMpdCmd("pause 0")
                }
            }
        }, "TOFF-Ac4ToFifo")
        ac4Thread = t
        t.start()
    }

    private fun handleTrackFormatRouting(relFile: String, state: String) {
        if (state == "stop" || relFile.isEmpty()) {
            if (activeAc4Track.isNotEmpty()) {
                stopAc4Stream()
            }
            return
        }

        val isM4a = relFile.endsWith(".m4a", ignoreCase = true)
        if (isM4a && state == "play") {
            startAc4Stream(relFile)
        } else if (!isM4a && activeAc4Track.isNotEmpty()) {
            stopAc4Stream()
            if (state == "play") {
                sendMpdCmd("pause 0")
            }
        }
    }

    private fun sendMpdCmd(cmd: String) {
        Thread {
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress("127.0.0.1", 6600), 1200)
                    s.soTimeout = 1500
                    s.getInputStream().read(ByteArray(128))
                    s.getOutputStream().write("$cmd\nclose\n".toByteArray())
                    s.getOutputStream().flush()
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId,
                "TOFF Reproducción Bit-Perfect",
                NotificationManager.IMPORTANCE_LOW
            ).apply { setShowBadge(false) }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun readLine(ins: InputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = ins.read()
            if (b == -1) return if (baos.size() > 0) baos.toString("UTF-8") else null
            if (b == 10) break
            if (b != 13) baos.write(b)
        }
        return baos.toString("UTF-8")
    }

    private fun queryMpdInfo(): Map<String, String>? {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", 6600), 800)
                s.soTimeout = 1500
                val ins = s.getInputStream()
                val outs = s.getOutputStream()
                readLine(ins) ?: return null
                outs.write("command_list_begin\nstatus\ncurrentsong\ncommand_list_end\nclose\n".toByteArray())
                outs.flush()
                val map = HashMap<String, String>()
                while (true) {
                    val ln = readLine(ins) ?: break
                    if (ln == "OK" || ln.startsWith("ACK")) break
                    val idx = ln.indexOf(": ")
                    if (idx > 0) map[ln.substring(0, idx)] = ln.substring(idx + 2)
                }
                map
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchMpdArtBytes(cmd: String, relFile: String): ByteArray? {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", 6600), 800)
                s.soTimeout = 2000
                val ins = s.getInputStream()
                val outs = s.getOutputStream()
                readLine(ins) ?: return null
                val outBuf = ByteArrayOutputStream()
                var offset = 0
                val escaped = relFile.replace("\"", "\\\"")
                while (true) {
                    outs.write("$cmd \"$escaped\" $offset\n".toByteArray())
                    outs.flush()
                    var binSize = 0
                    while (true) {
                        val ln = readLine(ins) ?: break
                        if (ln == "OK" || ln.startsWith("ACK")) break
                        if (ln.startsWith("binary: ")) {
                            binSize = ln.substring(8).trim().toIntOrNull() ?: 0
                            break
                        }
                    }
                    if (binSize <= 0) break
                    val chunk = ByteArray(binSize)
                    var readTotal = 0
                    while (readTotal < binSize) {
                        val r = ins.read(chunk, readTotal, binSize - readTotal)
                        if (r <= 0) break
                        readTotal += r
                    }
                    outBuf.write(chunk, 0, readTotal)
                    readLine(ins)
                    readLine(ins)
                    offset += readTotal
                    if (readTotal < binSize) break
                }
                outs.write("close\n".toByteArray())
                outs.flush()
                val res = outBuf.toByteArray()
                if (res.isNotEmpty()) res else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeScaledBitmap(bytes: ByteArray?, file: File?, maxDim: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (bytes != null) {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            } else if (file != null && file.exists() && file.length() > 0L) {
                BitmapFactory.decodeFile(file.absolutePath, bounds)
            } else return null

            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val raw = if (bytes != null) {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            } else {
                BitmapFactory.decodeFile(file!!.absolutePath, opts)
            } ?: return null

            if (raw.width > maxDim || raw.height > maxDim) {
                val scale = maxDim.toFloat() / maxOf(raw.width, raw.height).toFloat()
                Bitmap.createScaledBitmap(
                    raw,
                    (raw.width * scale).toInt().coerceAtLeast(1),
                    (raw.height * scale).toInt().coerceAtLeast(1),
                    true
                ).also { if (it !== raw) raw.recycle() }
            } else raw
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveCoverArt(relFile: String): Bitmap? {
        if (relFile.isEmpty()) return null
        val emb = fetchMpdArtBytes("readpicture", relFile) ?: fetchMpdArtBytes("albumart", relFile)
        decodeScaledBitmap(emb, null, 256)?.let { return it }

        val musicRoot = File(musicRootPath)
        val trackFile = File(musicRoot, relFile)
        val baseName = trackFile.nameWithoutExtension
        val parentDir = trackFile.parentFile
        val candidates = mutableListOf<File>()
        if (parentDir != null) {
            candidates.add(File(parentDir, "$baseName.jpg"))
            if (parentDir.absolutePath != musicRoot.absolutePath) {
                for (name in listOf("cover.jpg", "cover.png", "folder.jpg", "front.jpg")) {
                    candidates.add(File(parentDir, name))
                }
            }
        }
        candidates.add(File(filesDir, "media/cover.jpg"))
        for (f in candidates) {
            decodeScaledBitmap(null, f, 256)?.let { return it }
        }
        return null
    }

    private fun formatAudioBadge(audioRaw: String): String {
        val parts = audioRaw.split(":")
        if (parts.size < 2) return "Bit-Perfect ALSA"
        val rate = parts[0].toIntOrNull() ?: 0
        val bits = parts[1].toIntOrNull() ?: 0
        val bStr = if (bits > 0) "${bits}-bit" else "FLAC"
        val rStr = if (rate > 0) {
            val khz = rate / 1000.0
            if (khz % 1.0 == 0.0) "${khz.toInt()} kHz" else "${khz} kHz"
        } else ""
        return if (rStr.isNotEmpty()) "$bStr • $rStr • ALSA" else "$bStr • ALSA"
    }

    private fun pollLoop() {
        val nm = getSystemService(NotificationManager::class.java)
        while (running) {
            try {
                val info = queryMpdInfo()
                if (info != null) {
                    val state = info["state"] ?: "stop"
                    val relFile = info["file"] ?: ""
                    handleTrackFormatRouting(relFile, state)

                    val title = info["Title"]?.takeIf { it.isNotBlank() }
                        ?: File(relFile).nameWithoutExtension.takeIf { it.isNotBlank() }
                        ?: "TOFF Bit-Perfect"
                    val artist = info["Artist"]?.takeIf { it.isNotBlank() } ?: "TOFF"
                    val album = info["Album"]?.takeIf { it.isNotBlank() } ?: ""
                    val isM4a = relFile.endsWith(".m4a", ignoreCase = true)
                    val badge = if (isM4a) {
                        "Dolby Atmos AC-4 • ALSA"
                    } else {
                        formatAudioBadge(info["audio"] ?: "")
                    }
                    val baseSub = if (album.isNotEmpty()) "$artist • $album" else artist
                    val sub = "$baseSub | $badge"

                    val durSec = info["duration"]?.toDoubleOrNull()
                        ?: info["Time"]?.toDoubleOrNull()
                        ?: 0.0
                    val mpdDurMs = (durSec * 1000.0).toLong().coerceAtLeast(0L)
                    val durationMs = if (mpdDurMs > 0L) {
                        mpdDurMs
                    } else if (isM4a && relFile.isNotEmpty()) {
                        extractMp4DurationMs(relFile)
                    } else 0L

                    val elapsedSec = info["elapsed"]?.toDoubleOrNull()
                        ?: info["time"]?.substringBefore(":")?.toDoubleOrNull()
                        ?: 0.0
                    val elapsedMs = (elapsedSec * 1000.0).toLong().coerceAtLeast(0L)

                    lastDurationMs = durationMs
                    lastStateStr = state

                    if (relFile != cachedFile) {
                        cachedFile = relFile
                        cachedArt = resolveCoverArt(relFile)
                    } else if (cachedArt == null && relFile.isNotEmpty()) {
                        cachedArt = resolveCoverArt(relFile)
                    }

                    val displayTitle = when (state) {
                        "play" -> title
                        "pause" -> "$title (Pausa)"
                        else -> "TOFF Detenido"
                    }
                    val displaySub = if (state == "stop") "Listo para reproducir" else sub

                    val now = SystemClock.elapsedRealtime()
                    if (state == "stop") {
                        lastSyncElapsedMs = -1L
                        lastSyncWallMs = 0L
                    }
                    val expectedElapsed = if (state == "play" && lastSyncElapsedMs >= 0L) {
                        lastSyncElapsedMs + (now - lastSyncWallMs)
                    } else {
                        lastSyncElapsedMs
                    }
                    val drifted = state != "stop" && (lastSyncElapsedMs < 0L || kotlin.math.abs(elapsedMs - expectedElapsed) > 1500L)
                    val periodicSync = (state == "play" && (now - lastSyncWallMs) >= 5000L)

                    val key = "$state|$relFile|$displayTitle|$displaySub|$durationMs|${cachedArt != null}"
                    if (key != lastKey || drifted || periodicSync) {
                        lastKey = key
                        lastSyncElapsedMs = elapsedMs
                        lastSyncWallMs = now
                        val artSnapshot = cachedArt
                        mainHandler.post {
                            if (!running) return@post
                            nm.notify(
                                notifId,
                                buildNotification(displayTitle, displaySub, album, state, durationMs, elapsedMs, artSnapshot)
                            )
                        }
                    }
                }
            } catch (_: Exception) {}
            try {
                Thread.sleep(500)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun extractMp4DurationMs(relFile: String): Long {
        val candidates = listOf(
            File(relFile),
            File(musicRootPath, relFile.trimStart('/')),
            File("/data/media/0/Music/Tidal", relFile.trimStart('/'))
        )
        val m4aFile = candidates.firstOrNull { it.exists() && it.canRead() && it.length() > 0L } ?: return 0L
        return try {
            RandomAccessFile(m4aFile, "r").use { raf ->
                val moov = findMp4Box(raf, 0L, raf.length(), "moov") ?: return 0L
                val mvhd = findMp4Box(raf, moov.first + 8L, moov.second, "mvhd") ?: return 0L
                raf.seek(mvhd.first + 8L)
                val version = raf.read()
                if (version == 0) {
                    raf.skipBytes(11)
                    val timescale = raf.readInt().toLong() and 0xFFFFFFFFL
                    val duration = raf.readInt().toLong() and 0xFFFFFFFFL
                    if (timescale > 0L) (duration * 1000L) / timescale else 0L
                } else if (version == 1) {
                    raf.skipBytes(19)
                    val timescale = raf.readInt().toLong() and 0xFFFFFFFFL
                    val duration = raf.readLong()
                    if (timescale > 0L) (duration * 1000L) / timescale else 0L
                } else 0L
            }
        } catch (_: Exception) {
            0L
        }
    }

    private fun findMp4Box(raf: RandomAccessFile, start: Long, end: Long, target: String): Pair<Long, Long>? {
        var pos = start
        val hdr = ByteArray(8)
        while (pos + 8L <= end) {
            raf.seek(pos)
            if (raf.read(hdr) < 8) return null
            val sz = ((hdr[0].toLong() and 0xFF) shl 24) or
                ((hdr[1].toLong() and 0xFF) shl 16) or
                ((hdr[2].toLong() and 0xFF) shl 8) or
                (hdr[3].toLong() and 0xFF)
            if (sz < 8L || pos + sz > end) return null
            val tag = String(hdr, 4, 4, Charsets.US_ASCII)
            if (tag == target) return Pair(pos, pos + sz)
            pos += sz
        }
        return null
    }

    private fun updateMediaSession(
        title: String,
        sub: String,
        album: String,
        state: String,
        durationMs: Long,
        elapsedMs: Long,
        art: Bitmap?
    ) {
        val mb = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, sub)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, album)
        if (durationMs > 0L) {
            mb.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs)
        }
        if (art != null) {
            mb.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art)
            mb.putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, art)
        }
        mediaSession.setMetadata(mb.build())

        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_STOP or
            (if (durationMs > 0L) PlaybackStateCompat.ACTION_SEEK_TO else 0L)

        val pbState = when (state) {
            "play" -> PlaybackStateCompat.STATE_PLAYING
            "pause" -> PlaybackStateCompat.STATE_PAUSED
            else -> PlaybackStateCompat.STATE_STOPPED
        }

        val safePos = if (durationMs > 0L) {
            elapsedMs.coerceIn(0L, durationMs)
        } else {
            PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN
        }
        mediaSession.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(
                    pbState,
                    safePos,
                    if (state == "play") 1.0f else 0f,
                    SystemClock.elapsedRealtime()
                )
                .build()
        )
    }

    private fun actionIntent(act: String, req: Int): PendingIntent =
        PendingIntent.getBroadcast(
            this,
            req,
            Intent(this, ToffActionReceiver::class.java).apply { action = act },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun buildNotification(
        title: String,
        sub: String,
        album: String,
        state: String,
        durationMs: Long,
        elapsedMs: Long,
        art: Bitmap?
    ): Notification {
        val playing = (state == "play")
        updateMediaSession(title, sub, album, state, durationMs, elapsedMs, art)
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_toff_notif)
            .setContentTitle(title)
            .setContentText(sub)
            .setContentIntent(openIntent)
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_previous, "Anterior", actionIntent("PREV", 1))
            .addAction(
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (playing) "Pausar" else "Reproducir",
                actionIntent("TOGGLE", 2)
            )
            .addAction(android.R.drawable.ic_media_next, "Siguiente", actionIntent("NEXT", 3))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cerrar", actionIntent("STOP_APP", 4))
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
        if (art != null) builder.setLargeIcon(art)
        return builder.build()
    }

    private fun cleanupAlsaEngine() {
        stopAc4Stream()
        Thread {
            try {
                val bins = listOf("/debug_ramdisk/su", "/sbin/su", "/system/bin/su", "/system/xbin/su", "/data/adb/ksu/bin/su", "/data/adb/ap/bin/su")
                val su = bins.firstOrNull { File(it).canExecute() } ?: "su"
                Runtime.getRuntime().exec(arrayOf(su, "-c", "pkill -TERM -x mpd; sleep 0.2; pkill -9 -x mpd; start audioserver; echo toff_alsa_lock > /sys/power/wake_unlock")).waitFor()
            } catch (_: Exception) {}
        }.start()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        cleanupAlsaEngine()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        running = false
        cleanupAlsaEngine()
        if (::mediaSession.isInitialized) {
            mediaSession.isActive = false
            mediaSession.release()
        }
        if (wakeLock?.isHeld == true) wakeLock?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
