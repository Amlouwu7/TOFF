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
import android.media.MediaMetadataRetriever
import android.os.Binder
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
import com.amlouwu7.toff.audio.AudioBackendSelector
import com.amlouwu7.toff.audio.AudioOutputBackend
import com.amlouwu7.toff.audio.PcmFormat
import com.amlouwu7.toff.engine.PlaybackEngine
import com.amlouwu7.toff.library.LibraryRepository
import com.amlouwu7.toff.library.Track

/**
 * Servicio de reproducción (Fase 1, sin root).
 *
 * Conserva del diseño anterior: foreground service con tipo mediaPlayback,
 * MediaSession con seekbar, notificación MediaStyle con acciones, carátula
 * embebida y WakeLock.
 *
 * Elimina: comandos MPD por socket 127.0.0.1:6600, pollLoop de MPD,
 * readpicture/albumart vía MPD y cleanupAlsaEngine (su + pkill mpd +
 * start audioserver). Ahora todo pasa por [PlaybackEngine] nativo.
 * WakeLock renombrado de "TOFF::AlsaPlaybackLock" a "TOFF::ToffPlayback".
 */
class ToffPlaybackService : Service() {

    companion object {
        const val ACTION_TOGGLE = "com.amlouwu7.toff.action.TOGGLE"
        const val ACTION_NEXT = "com.amlouwu7.toff.action.NEXT"
        const val ACTION_PREV = "com.amlouwu7.toff.action.PREV"
        const val ACTION_STOP = "com.amlouwu7.toff.action.STOP"
        const val ACTION_RESYNC_LIBRARY = "com.amlouwu7.toff.action.RESYNC_LIBRARY"
    }

    private val channelId = "toff_playback"
    private val notifId = 1301
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var engine: PlaybackEngine
    private lateinit var repository: LibraryRepository
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var mediaSession: MediaSessionCompat

    private var cachedArt: Bitmap? = null
    private var durationOverrideMs = 0L
    private var lastKey = ""
    private var lastMetaTrack: Track? = null
    private var lastStateStr = "stop"

    private val engineListener = object : PlaybackEngine.Listener {
        override fun onTrackStarted(track: Track, format: PcmFormat?, backend: AudioOutputBackend?) {
            // Already on main thread (engine dispatches there).
            durationOverrideMs = 0L
            loadArtAsync(track)
            refreshNotification(force = true)
        }

        override fun onStateChanged(playing: Boolean) {
            refreshNotification(force = true)
        }

        override fun onPosition(positionMs: Long, durationMs: Long) {
            refreshNotification(force = false)
        }

        override fun onQueueEnded() {
            refreshNotification(force = true)
        }

        override fun onError(message: String) {
            refreshNotification(force = true)
        }
    }

    inner class LocalBinder : Binder() {
        fun getService(): ToffPlaybackService = this@ToffPlaybackService
    }

    private val binder = LocalBinder()

    override fun onCreate() {
        super.onCreate()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TOFF::ToffPlayback").apply {
            setReferenceCounted(false)
            acquire()
        }

        repository = LibraryRepository(this)
        engine = PlaybackEngine(this)
        engine.addListener(engineListener)

        mediaSession = MediaSessionCompat(this, "TOFF").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    if (engine.state == PlaybackEngine.State.IDLE ||
                        engine.state == PlaybackEngine.State.STOPPED
                    ) {
                        resyncLibraryThenPlay()
                    } else {
                        engine.playPause()
                    }
                }

                override fun onPause() {
                    if (engine.state == PlaybackEngine.State.PLAYING) engine.playPause()
                }

                override fun onSkipToNext() = engine.next()

                override fun onSkipToPrevious() = engine.previous()

                override fun onStop() = engine.stopPlayback()

                override fun onSeekTo(pos: Long) {
                    val targetMs = pos.coerceAtLeast(0L)
                    engine.seekTo(targetMs)
                    // Posición optimista para el seekbar hasta que el engine confirme.
                    refreshNotification(force = false)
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
            buildNotification("TOFF", "Motor de reproducción nativo", "", "stop", 0L, 0L, null),
            fgType
        )
        Thread({ resyncLibrary() }, "ToffLibraryScan").start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> engine.playPause()
            ACTION_NEXT -> engine.next()
            ACTION_PREV -> engine.previous()
            ACTION_STOP -> {
                engine.stopPlayback()
                stopSelf()
            }
            ACTION_RESYNC_LIBRARY -> resyncLibrary()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    // --- API for bound clients (MainActivity) ---

    fun playbackEngine(): PlaybackEngine = engine

    fun playFrom(list: List<Track>, index: Int) {
        engine.setQueue(list)
        engine.playAt(index)
    }

    fun playPause() = engine.playPause()

    fun rescanLibrary() = resyncLibrary()

    // --- Internals ---

    private fun resyncLibraryThenPlay() {
        Thread {
            val list = repository.scanMediaStore()
            mainHandler.post {
                engine.setQueue(list)
                engine.playAt(0)
            }
        }.start()
    }

    private fun resyncLibrary() {
        val list = repository.scanMediaStore()
        mainHandler.post {
            engine.setQueue(list)
            refreshNotification(force = true)
        }
    }

    private fun createChannel() {
        val ch = NotificationChannel(
            channelId,
            "TOFF Reproducción Bit-Perfect",
            NotificationManager.IMPORTANCE_LOW
        ).apply { setShowBadge(false) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun effectiveDurationMs(): Long {
        val trackDur = engine.currentTrack?.durationMs ?: 0L
        return maxOf(trackDur, durationOverrideMs)
    }

    private fun audioBadge(): String {
        val fmt = engine.currentFormat
        val backend = engine.activeBackend
        val fmtStr = fmt?.describe() ?: "sin formato"
        val modeStr = AudioBackendSelector.modeLabel(backend?.mode)
        return "$fmtStr • $modeStr"
    }

    private fun refreshNotification(force: Boolean) {
        val track = engine.currentTrack
        val stateStr = when (engine.state) {
            PlaybackEngine.State.PLAYING -> "play"
            PlaybackEngine.State.PAUSED -> "pause"
            else -> "stop"
        }
        lastStateStr = stateStr

        val baseTitle = track?.title?.takeIf { it.isNotBlank() }
            ?: track?.displayName?.substringBeforeLast('.')
            ?: "TOFF"
        val title = when (stateStr) {
            "play" -> baseTitle
            "pause" -> "$baseTitle (Pausa)"
            else -> if (track == null) "TOFF" else "TOFF Detenido"
        }
        val artist = track?.artist?.takeIf { it.isNotBlank() } ?: "TOFF"
        val album = track?.album.orEmpty()
        val badge = audioBadge()
        val sub = if (track == null) badge else {
            val baseSub = if (album.isNotEmpty()) "$artist • $album" else artist
            "$baseSub | $badge"
        }

        val durationMs = effectiveDurationMs()
        val elapsedMs = engine.positionMs

        val key = "$stateStr|${track?.uri}|$title|$sub|$durationMs"
        val metaChanged = force || track !== lastMetaTrack
        if (force || key != lastKey) {
            lastKey = key
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(
                notifId,
                buildNotification(title, sub, album, stateStr, durationMs, elapsedMs, cachedArt)
            )
        }
        updateMediaSession(title, sub, album, stateStr, durationMs, elapsedMs, cachedArt, metaChanged)
    }

    private fun updateMediaSession(
        title: String,
        sub: String,
        album: String,
        state: String,
        durationMs: Long,
        elapsedMs: Long,
        art: Bitmap?,
        refreshMeta: Boolean
    ) {
        val track = engine.currentTrack
        if (refreshMeta) {
            lastMetaTrack = track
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
                    android.os.SystemClock.elapsedRealtime()
                )
                .build()
        )
    }

    private fun actionServiceIntent(action: String, req: Int): PendingIntent =
        PendingIntent.getService(
            this,
            req,
            Intent(this, ToffPlaybackService::class.java).setAction(action),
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
            .addAction(android.R.drawable.ic_media_previous, "Anterior", actionServiceIntent(ACTION_PREV, 1))
            .addAction(
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (playing) "Pausar" else "Reproducir",
                actionServiceIntent(ACTION_TOGGLE, 2)
            )
            .addAction(android.R.drawable.ic_media_next, "Siguiente", actionServiceIntent(ACTION_NEXT, 3))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cerrar", actionServiceIntent(ACTION_STOP, 4))
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
        if (art != null) builder.setLargeIcon(art)
        return builder.build()
    }

    private fun loadArtAsync(track: Track) {
        Thread {
            var art: Bitmap? = null
            var dur = 0L
            try {
                val mmr = MediaMetadataRetriever()
                try {
                    contentResolver.openFileDescriptor(track.uri, "r")?.use { pfd ->
                        mmr.setDataSource(pfd.fileDescriptor)
                    }
                    val pic = mmr.embeddedPicture
                    if (pic != null && pic.isNotEmpty()) {
                        art = decodeScaledBitmap(pic, 256)
                    }
                    dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull() ?: 0L
                } finally {
                    try {
                        mmr.release()
                    } catch (_: Throwable) {
                    }
                }
            } catch (_: Throwable) {
            }
            mainHandler.post {
                if (engine.currentTrack === track) {
                    cachedArt = art
                    if (dur > 0L) durationOverrideMs = dur
                    refreshNotification(force = true)
                }
            }
        }.start()
    }

    private fun decodeScaledBitmap(bytes: ByteArray, maxDim: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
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

    override fun onDestroy() {
        engine.removeListener(engineListener)
        engine.release()
        if (::mediaSession.isInitialized) {
            mediaSession.isActive = false
            mediaSession.release()
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}
