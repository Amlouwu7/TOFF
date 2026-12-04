package com.amlouwu7.toff

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.File
import java.net.Socket

class ToffPlaybackService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var mediaSession: MediaSessionCompat

    private val handler = Handler(Looper.getMainLooper())
    private val channelId = "toff_playback"
    private val notifId = 1301

    private val watcher = object : Runnable {
        override fun run() {
            checkMediaUpdate()
            handler.postDelayed(this, 450)
        }
    }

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
            })
            isActive = true
        }

        createChannel()
        val initialNotif = buildNotification("TOFF Bit-Perfect", "Iniciando motor ALSA...", false, null)
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        ServiceCompat.startForeground(this, notifId, initialNotif, fgType)
        handler.post(watcher)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_NOT_STICKY
    }

    private fun sendMpdCmd(cmd: String) {
        Thread {
            try {
                Socket("127.0.0.1", 6600).use { s ->
                    s.soTimeout = 1500
                    s.getInputStream().read(ByteArray(128))
                    s.getOutputStream().write("$cmd\nclose\n".toByteArray())
                }
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId,
                "TOFF Reproducción Bit-Perfect",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun checkMediaUpdate() {
        val mdir = File(filesDir, "media")
        val upd = File(mdir, "upd")
        if (!upd.exists()) return
        upd.delete()

        val status = File(mdir, "status").takeIf { it.exists() }?.readText()?.trim() ?: ""
        val title = File(mdir, "title").takeIf { it.exists() }?.readText()?.trim() ?: "TOFF"
        val sub = File(mdir, "sub").takeIf { it.exists() }?.readText()?.trim() ?: "Bit-Perfect ALSA"
        val art = loadScaledCover(File(mdir, "cover.jpg"), 256)

        val nm = getSystemService(NotificationManager::class.java)
        when (status) {
            "Playing" -> nm.notify(notifId, buildNotification(title, sub, true, art))
            "Paused" -> nm.notify(notifId, buildNotification("$title (Pausa)", sub, false, art))
            "Stopped" -> nm.notify(notifId, buildNotification("TOFF Detenido", "Listo", false, null))
        }
    }

    private fun loadScaledCover(file: File, maxDim: Int): Bitmap? {
        if (!file.exists() || file.length() <= 0L) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val raw = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
            if (raw.width > maxDim || raw.height > maxDim) {
                val scale = maxDim.toFloat() / maxOf(raw.width, raw.height).toFloat()
                val w = (raw.width * scale).toInt().coerceAtLeast(1)
                val h = (raw.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(raw, w, h, true).also {
                    if (it !== raw) raw.recycle()
                }
            } else {
                raw
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun updateMediaSession(title: String, sub: String, playing: Boolean, art: Bitmap?) {
        val pbState = if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        val state = PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                    PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackStateCompat.ACTION_STOP
            )
            .setState(pbState, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, if (playing) 1.0f else 0f)
            .build()
        mediaSession.setPlaybackState(state)

        val metaBuilder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, sub)
        if (art != null) {
            metaBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art)
        }
        mediaSession.setMetadata(metaBuilder.build())
    }

    private fun actionIntent(act: String, req: Int): PendingIntent {
        val i = Intent(this, ToffActionReceiver::class.java).apply { action = act }
        return PendingIntent.getBroadcast(
            this, req, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(title: String, sub: String, playing: Boolean, art: Bitmap?): Notification {
        updateMediaSession(title, sub, playing, art)

        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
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
                actionIntent(if (playing) "PAUSE" else "PLAY", 2)
            )
            .addAction(android.R.drawable.ic_media_next, "Siguiente", actionIntent("NEXT", 3))
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )

        if (art != null) builder.setLargeIcon(art)
        return builder.build()
    }

    override fun onDestroy() {
        handler.removeCallbacks(watcher)
        if (::mediaSession.isInitialized) {
            mediaSession.isActive = false
            mediaSession.release()
        }
        if (wakeLock?.isHeld == true) wakeLock?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
