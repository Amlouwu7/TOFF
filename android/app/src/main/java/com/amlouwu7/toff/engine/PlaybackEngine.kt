package com.amlouwu7.toff.engine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.amlouwu7.toff.audio.AudioBackendSelector
import com.amlouwu7.toff.audio.AudioOutputBackend
import com.amlouwu7.toff.audio.AudioTrackBackend
import com.amlouwu7.toff.audio.PcmFormat
import com.amlouwu7.toff.library.Track
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Motor de reproducción nativo (Fase 1, sin root): gestiona la cola, el
 * decodificador activo y el backend de salida, y expone estado/posición para
 * el MediaSession y la notificación.
 *
 * Sustituye por completo al esquema anterior MPD (:6600) + FIFO/HTTP (:6605)
 * + ALSA: no hay sockets locales ni procesos externos.
 *
 * - El ciclo de vida de decodificador/backend vive en un único hilo worker
 *   ("ToffEngine"); la API pública se llama desde el hilo principal.
 * - Los listeners se notifican siempre en el hilo principal.
 * - La selección de backend es en tiempo de ejecución por pista
 *   ([AudioBackendSelector]) con fallback a [AudioTrackBackend] si open() falla.
 */
class PlaybackEngine(private val context: Context) {

    interface Listener {
        fun onTrackStarted(track: Track, format: PcmFormat?, backend: AudioOutputBackend?)
        fun onStateChanged(playing: Boolean)
        fun onPosition(positionMs: Long, durationMs: Long)
        fun onQueueEnded()
        fun onError(message: String)
    }

    enum class State { IDLE, PLAYING, PAUSED, STOPPED }

    companion object {
        private const val TAG = "ToffEngine"
        private const val CHUNK_BYTES = 32 * 1024
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val tracks = ArrayList<Track>()

    @Volatile var state: State = State.IDLE
        private set
    @Volatile var positionMs: Long = 0L
        private set
    @Volatile var durationMs: Long = 0L
        private set
    @Volatile var currentTrack: Track? = null
        private set
    @Volatile var currentFormat: PcmFormat? = null
        private set
    @Volatile var activeBackend: AudioOutputBackend? = null
        private set
    @Volatile var currentIndex: Int = -1
        private set

    private var decoder: AudioDecoder? = null
    private var backend: AudioOutputBackend? = null
    private var worker: Thread? = null

    @Volatile private var seekTargetMs = -1L
    @Volatile private var stopRequested = false
    private var samplesWritten = 0L
    private var positionBaseMs = 0L
    private var lastNotifyWallMs = 0L
    private var consecutiveErrors = 0
    private var zeroRounds = 0

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var focusRequest: AudioFocusRequest? = null

    // --- API pública (hilo principal) ---

    fun addListener(l: Listener) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    fun setQueue(list: List<Track>) {
        synchronized(tracks) {
            tracks.clear()
            tracks.addAll(list)
        }
    }

    fun queueSize(): Int = synchronized(tracks) { tracks.size }

    fun playAt(index: Int) {
        val size = queueSize()
        if (index < 0 || index >= size) return
        currentIndex = index
        seekTargetMs = -1L
        state = State.PLAYING
        ensureWorker()
        notifyStateChanged()
    }

    fun playPause() {
        when (state) {
            State.PLAYING -> state = State.PAUSED
            State.IDLE -> {
                if (queueSize() == 0) return
                playAt(0)
                return
            }
            else -> state = State.PLAYING
        }
        notifyStateChanged()
    }

    fun next() {
        val n = currentIndex + 1
        if (n in 0 until queueSize()) {
            playAt(n)
        } else {
            state = State.STOPPED
            notifyStateChanged()
            notifyQueueEnded()
        }
    }

    fun previous() {
        if (positionMs > 3000L) {
            seekTo(0L)
            return
        }
        val p = currentIndex - 1
        if (p in 0 until queueSize()) playAt(p)
    }

    fun seekTo(ms: Long) {
        val target = ms.coerceAtLeast(0L)
        seekTargetMs = target
        if (decoder == null) {
            // Sin pista abierta: ajuste cosmético hasta la próxima apertura.
            positionBaseMs = target
            positionMs = target
            samplesWritten = 0
            notifyPosition()
        }
        // Si está PAUSED, el worker aplica el seek y mantiene la pausa.
    }

    fun stopPlayback() {
        state = State.STOPPED
        currentIndex = -1
        currentTrack = null
        currentFormat = null
        positionMs = 0L
        durationMs = 0L
        samplesWritten = 0
        positionBaseMs = 0L
        notifyStateChanged()
        // El worker cierra decodificador/backend en su próximo ciclo.
    }

    fun release() {
        stopRequested = true
        state = State.STOPPED
        try {
            worker?.interrupt()
        } catch (_: Throwable) {
        }
        closeOutputs()
        abandonFocus()
        listeners.clear()
    }

    // --- Worker ---

    private fun ensureWorker() {
        if (worker != null) return
        worker = Thread({ runWorker() }, "ToffEngine").apply {
            isDaemon = true
            start()
        }
    }

    private fun runWorker() {
        val buffer = ByteArray(CHUNK_BYTES)
        var pausedNotified = false
        while (!stopRequested) {
            try {
                when (state) {
                    State.PLAYING -> {
                        if (pausedNotified) {
                            backend?.onPausedChanged(false)
                            pausedNotified = false
                        }
                        playCurrentChunk(buffer)
                    }
                    State.PAUSED -> {
                        if (!pausedNotified) {
                            backend?.onPausedChanged(true)
                            pausedNotified = true
                        }
                        val dec = decoder
                        if (dec != null && seekTargetMs >= 0) applySeek(dec)
                        sleepQuiet(60)
                    }
                    else -> {
                        pausedNotified = false
                        closeOutputs()
                        sleepQuiet(60)
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (t: Throwable) {
                Log.w(TAG, "worker error", t)
                sleepQuiet(200)
            }
        }
        closeOutputs()
    }

    private fun playCurrentChunk(buffer: ByteArray) {
        val track = trackAt(currentIndex)
        if (track == null) {
            state = State.STOPPED
            notifyStateChanged()
            return
        }
        if (decoder == null || currentTrack !== track) {
            if (!openTrack(track)) return
        }
        val dec = decoder ?: return
        if (seekTargetMs >= 0) applySeek(dec)

        while (state == State.PLAYING && !stopRequested) {
            val n = dec.decodeNext(buffer)
            when {
                n == -1 -> {
                    onTrackFinished()
                    return
                }
                n == -2 -> {
                    handleTrackError("Error de decodificación")
                    return
                }
                n == 0 -> {
                    zeroRounds++
                    if (zeroRounds > 300) {
                        handleTrackError("Decodificador estancado")
                        return
                    }
                    sleepQuiet(10)
                    continue
                }
                else -> zeroRounds = 0
            }
            val be = backend
            if (be == null || !be.write(buffer, n)) {
                if (!reopenBackend(dec)) {
                    handleTrackError("Salida de audio no disponible")
                    return
                }
                continue
            }
            samplesWritten += n
            val fmt = dec.format
            if (fmt != null && fmt.framesPerSecond > 0) {
                positionMs = positionBaseMs + samplesWritten * 1000L / fmt.framesPerSecond
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastNotifyWallMs >= 500L) {
                lastNotifyWallMs = now
                notifyPosition()
            }
        }
    }

    private fun openTrack(track: Track): Boolean {
        closeOutputs()
        currentTrack = track
        currentFormat = null
        activeBackend = null
        samplesWritten = 0
        positionBaseMs = 0L
        positionMs = 0L
        durationMs = track.durationMs.coerceAtLeast(0L)

        val dec = DecoderFactory.createFor(context, track.uri)
        if (dec == null) {
            notifyError("Formato no soportado: ${track.displayName}")
            handleTrackError("unsupported")
            return false
        }
        if (!dec.prepare(context, track.uri)) {
            dec.release()
            notifyError("No se pudo preparar: ${track.displayName}")
            handleTrackError("prepare failed")
            return false
        }
        if (!dec.awaitFormat()) {
            dec.release()
            notifyError("Formato PCM desconocido: ${track.displayName}")
            handleTrackError("format unknown")
            return false
        }
        val fmt = dec.format
        if (fmt == null) {
            dec.release()
            handleTrackError("no format")
            return false
        }
        currentFormat = fmt

        // Selección de backend en tiempo de ejecución, con fallback.
        var be = AudioBackendSelector.select(context)
        if (!be.open(fmt)) {
            be.close()
            val fallback = AudioTrackBackend(context)
            if (!fallback.open(fmt)) {
                fallback.close()
                dec.release()
                notifyError("Salida de audio no disponible")
                handleTrackError("no output")
                return false
            }
            be = fallback
        }
        decoder = dec
        backend = be
        activeBackend = be
        consecutiveErrors = 0
        requestFocus()
        notifyTrackStarted()
        return true
    }

    private fun reopenBackend(dec: AudioDecoder): Boolean {
        try {
            backend?.close()
        } catch (_: Throwable) {
        }
        backend = null
        activeBackend = null
        val fmt = dec.format ?: return false
        var be = AudioBackendSelector.select(context)
        if (!be.open(fmt)) {
            be.close()
            val fallback = AudioTrackBackend(context)
            if (!fallback.open(fmt)) {
                fallback.close()
                return false
            }
            be = fallback
        }
        backend = be
        activeBackend = be
        return true
    }

    private fun applySeek(dec: AudioDecoder) {
        val target = seekTargetMs
        seekTargetMs = -1L
        if (dec.seekToMs(target)) {
            samplesWritten = 0
            positionBaseMs = target
            positionMs = target
            notifyPosition()
        }
    }

    private fun onTrackFinished() {
        closeOutputs()
        val n = currentIndex + 1
        if (n < queueSize()) {
            currentIndex = n
            // state sigue PLAYING: el worker abrirá la siguiente pista.
        } else {
            state = State.STOPPED
            notifyStateChanged()
            notifyQueueEnded()
        }
    }

    private fun handleTrackError(message: String) {
        consecutiveErrors++
        notifyError(message)
        closeOutputs()
        val size = queueSize()
        val n = currentIndex + 1
        if (consecutiveErrors <= size && n < size) {
            currentIndex = n
            state = State.PLAYING
        } else {
            state = State.PAUSED
            notifyStateChanged()
        }
    }

    private fun closeOutputs() {
        try {
            decoder?.release()
        } catch (_: Throwable) {
        }
        decoder = null
        try {
            backend?.close()
        } catch (_: Throwable) {
        }
        backend = null
        activeBackend = null
        currentFormat = null
    }

    private fun trackAt(i: Int): Track? = synchronized(tracks) { tracks.getOrNull(i) }

    // --- Audio focus ---

    private fun requestFocus() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            if (focusRequest == null) {
                focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setOnAudioFocusChangeListener { focus ->
                        if (focus == AudioManager.AUDIOFOCUS_LOSS ||
                            focus == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                        ) {
                            if (state == State.PLAYING) {
                                state = State.PAUSED
                                notifyStateChanged()
                            }
                        }
                    }
                    .build()
            }
            audioManager?.requestAudioFocus(focusRequest!!)
        } catch (_: Throwable) {
        }
    }

    private fun abandonFocus() {
        try {
            focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
        } catch (_: Throwable) {
        }
        focusRequest = null
    }

    // --- Notificaciones a listeners (hilo principal) ---

    private fun notifyTrackStarted() {
        val t = currentTrack ?: return
        val f = currentFormat
        val b = activeBackend
        post { listeners.forEach { it.onTrackStarted(t, f, b) } }
    }

    private fun notifyStateChanged() {
        val playing = state == State.PLAYING
        post { listeners.forEach { it.onStateChanged(playing) } }
    }

    private fun notifyPosition() {
        val pos = positionMs
        val dur = durationMs
        post { listeners.forEach { it.onPosition(pos, dur) } }
    }

    private fun notifyQueueEnded() {
        post { listeners.forEach { it.onQueueEnded() } }
    }

    private fun notifyError(message: String) {
        post { listeners.forEach { it.onError(message) } }
    }

    private fun post(action: () -> Unit) {
        mainHandler.post(action)
    }

    private fun sleepQuiet(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            // El flag stopRequested terminará el bucle en la próxima vuelta.
        }
    }
}
