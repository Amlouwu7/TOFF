package com.amlouwu7.toff

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.os.PowerManager
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import java.io.File

class ToffPlaybackService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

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
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TOFF::AlsaPlaybackLock").apply {
            setReferenceCounted(false)
            acquire()
        }
        super.onCreate()
        createChannel()
        startForeground(notifId, buildNotification("TOFF Bit-Perfect", "Iniciando motor ALSA...", false))
        handler.post(watcher)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId,
                "TOFF Reproducción Bit-Perfect",
                NotificationManager.IMPORTANCE_LOW
            )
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

        val nm = getSystemService(NotificationManager::class.java)
        when (status) {
            "Playing" -> nm.notify(notifId, buildNotification(title, sub, true))
            "Paused" -> nm.notify(notifId, buildNotification("$title (Pausa)", sub, false))
            "Stopped" -> nm.notify(notifId, buildNotification("TOFF Detenido", "Listo", false))
        }
    }

    private fun actionIntent(act: String, req: Int): PendingIntent {
        val i = Intent(this, ToffActionReceiver::class.java).apply { action = act }
        return PendingIntent.getBroadcast(
            this, req, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(title: String, sub: String, playing: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val artFile = File(filesDir, "media/cover.jpg")
        val art = if (artFile.exists()) BitmapFactory.decodeFile(artFile.absolutePath) else null

        val builder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_toff_launcher)
            .setContentTitle(title)
            .setContentText(sub)
            .setContentIntent(openIntent)
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_previous, "Anterior", actionIntent("PREV", 1))
            .addAction(
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (playing) "Pausar" else "Reproducir",
                actionIntent(if (playing) "PAUSE" else "PLAY", 2)
            )
            .addAction(android.R.drawable.ic_media_next, "Siguiente", actionIntent("NEXT", 3))
            .setStyle(androidx.media.app.NotificationCompat.MediaStyle().setShowActionsInCompactView(0, 1, 2))

        if (art != null) builder.setLargeIcon(art)
        return builder.build()
    }

    override fun onDestroy() {
        if (wakeLock?.isHeld == true) wakeLock?.release()
        handler.removeCallbacks(watcher)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
