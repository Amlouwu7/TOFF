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
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale

class ToffPlaybackService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var mediaSession: MediaSessionCompat
    private val channelId = "toff_playback"
    private val notifId = 1301

    @Volatile private var running = false
    @Volatile private var atmosStatusMsg: String? = null
    private var lastKey = ""
    private var cachedFile = ""
    private var cachedArt: Bitmap? = null
    private var lastSyncElapsedMs = -1L
    private var lastSyncWallMs = 0L

    override fun onCreate() {
        super.onCreate()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TOFF::AlsaPlaybackLock").apply {
            setReferenceCounted(false)
            acquire()
        }
        mediaSession = MediaSessionCompat(this, "TOFF").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = sendMpdCmd("pause 0")
                override fun onPause() = sendMpdCmd("pause 1")
                override fun onSkipToNext() = sendMpdCmd("next")
                override fun onSkipToPrevious() = sendMpdCmd("previous")
                override fun onStop() = sendMpdCmd("stop")
                override fun onSeekTo(pos: Long) {
                    val sec = pos.coerceAtLeast(0L) / 1000.0
                    lastSyncElapsedMs = pos.coerceAtLeast(0L)
                    lastSyncWallMs = SystemClock.elapsedRealtime()
                    sendMpdCmd(String.format(Locale.US, "seekcur %.3f", sec))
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
        Thread({
            try {
                Thread.sleep(2000)
                while (running) {
                    Ac4Converter.convertLibraryAc4ToFlac(this) { msg ->
                        atmosStatusMsg = msg
                    }
                    Thread.sleep(10_000)
                }
            } catch (_: Exception) {}
        }, "TOFF-Ac4Watcher").start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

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
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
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
        fetchMpdArtBytes("readpicture", relFile)?.let { bytes ->
            decodeScaledBitmap(bytes, null, 256)?.let { return it }
        }
        fetchMpdArtBytes("albumart", relFile)?.let { bytes ->
            decodeScaledBitmap(bytes, null, 256)?.let { return it }
        }
        val musicRoot = File("/sdcard/Music/Tidal")
        val trackFile = File(musicRoot, relFile)
        val parentDir = trackFile.parentFile
        val baseName = trackFile.nameWithoutExtension
        val candidates = ArrayList<File>()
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
                    val title = info["Title"]?.takeIf { it.isNotBlank() }
                        ?: File(relFile).nameWithoutExtension.takeIf { it.isNotBlank() }
                        ?: "TOFF Bit-Perfect"
                    val artist = info["Artist"]?.takeIf { it.isNotBlank() } ?: "TOFF"
                    val album = info["Album"]?.takeIf { it.isNotBlank() } ?: ""
                    val badge = formatAudioBadge(info["audio"] ?: "")
                    val baseSub = if (album.isNotEmpty()) "$artist • $album" else artist
                    val sub = "$baseSub | $badge"

                    val durSec = info["duration"]?.toDoubleOrNull()
                        ?: info["Time"]?.toDoubleOrNull()
                        ?: 0.0
                    val durationMs = (durSec * 1000.0).toLong().coerceAtLeast(0L)

                    val elapsedSec = info["elapsed"]?.toDoubleOrNull()
                        ?: info["time"]?.substringBefore(":")?.toDoubleOrNull()
                        ?: 0.0
                    val elapsedMs = (elapsedSec * 1000.0).toLong().coerceAtLeast(0L)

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
                    val convNote = atmosStatusMsg
                    val displaySub = when {
                        convNote != null -> convNote
                        state == "stop" -> "Listo para reproducir"
                        else -> sub
                    }

                    val now = SystemClock.elapsedRealtime()
                    val expectedElapsed = if (state == "play" && lastSyncElapsedMs >= 0L) {
                        lastSyncElapsedMs + (now - lastSyncWallMs)
                    } else {
                        lastSyncElapsedMs
                    }
                    val drifted = state != "stop" && (lastSyncElapsedMs < 0L || kotlin.math.abs(elapsedMs - expectedElapsed) > 1500L)

                    val key = "$state|$relFile|$displayTitle|$displaySub|$durationMs|${cachedArt != null}"
                    if (key != lastKey || drifted) {
                        lastKey = key
                        lastSyncElapsedMs = elapsedMs
                        lastSyncWallMs = now
                        nm.notify(
                            notifId,
                            buildNotification(displayTitle, displaySub, album, state, durationMs, elapsedMs, cachedArt)
                        )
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

    private fun updateMediaSession(
        title: String,
        sub: String,
        album: String,
        state: String,
        durationMs: Long,
        elapsedMs: Long,
        art: Bitmap?
    ) {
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

        mediaSession.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(
                    pbState,
                    if (durationMs > 0L) elapsedMs else PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN,
                    if (state == "play") 1.0f else 0f,
                    SystemClock.elapsedRealtime()
                )
                .build()
        )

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
