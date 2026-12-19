package com.amlouwu7.toff.engine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.amlouwu7.toff.audio.AudioBackendSelector
import com.amlouwu7.toff.audio.AudioOutputBackend
import com.amlouwu7.toff.audio.AudioTrackBackend
import com.amlouwu7.toff.audio.PcmFormat
import com.amlouwu7.toff.audio.UsbDirectBackend
import com.amlouwu7.toff.library.Track
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Motor de reproducción nativo (Fase 1, sin root): gestiona la cola, el
 * decodificador activo y el backend de salida, y expone estado/posición para
 * el MediaSession y la notificación.
 *
 * Sustituye por completo al esquema anterior MPD (:6600) + FIFO/HTTP (:6605)
 * + ALSA: no hay sockets locales ni procesos externos.
 *
 * --- Arquitectura anti-cortes (Fase 1.1) ---
 *
 * La decodificación y la escritura al hardware están EN HILOS SEPARADOS unidos
 * por una cola acotada de chunks PCM etiquetados por epoch:
 *
 *   [ToffDecoder] (productor)  --pcmQueue-->  [ToffWriter] (consumidor)
 *        MediaCodec → ByteArray                 AudioTrack.write (WRITE_BLOCKING)
 *
 * - El hilos decodificador va por delante llenando la cola (hasta ~1.7 s de
 *   PCM) mientras el escritor vuelca al AudioTrack en tiempo real; el buffer
 *   de hardware (~300 ms) + la cola absorban el jitter del decodificador y
 *   eliminan los underruns que provocaban los cortes rítmicos.
 * - Ownership estricto para evitar conditions de carrera:
 *     * ToffWriter crea/cierra el [AudioOutputBackend] y publica la [Session].
 *     * ToffDecoder crea/usa/libera el [AudioDecoder] y produce chunks.
 *   Ningún hilo toca el objeto del otro; los chunks obsoletos (epoch viejo) se
 *   descartan en el consumidor.
 * - Ambos hilos corren con [Process.THREAD_PRIORITY_AUDIO].
 * - El seek lo aplica el decodificador (dueño del decoder) y el escritor adopta
 *   la nueva posición vía [positionOverrideMs].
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
        private const val QUEUE_CAPACITY = 10 // ~1.7 s de PCM a 48 kHz/16-bit/estéreo
    }

    // --- Estado público (lo leen UI/servicio desde su hilo) ---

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
    /** Formato REAL de origen (STREAMINFO del FLAC); null si se desconoce. */
    @Volatile var currentSourceFormat: PcmFormat? = null
        private set
    @Volatile var activeBackend: AudioOutputBackend? = null
        private set
    @Volatile var currentIndex: Int = -1
        private set

    // --- Sesión activa (la publica ToffWriter; ToffDecoder la consume) ---

    private class Session(
        val epoch: Int,
        val track: Track,
        val decoder: AudioDecoder,
        val backend: AudioOutputBackend,
        val format: PcmFormat,
        val sourceFormat: PcmFormat?
    )

    @Volatile private var session: Session? = null

    // --- Control (el hilo principal escribe; los workers leen) ---

    @Volatile private var targetIndex: Int = -1
    @Volatile private var epoch: Int = 0
    @Volatile private var stopRequested: Boolean = false
    @Volatile private var seekRequestMs: Long = -1L
    @Volatile private var positionOverrideMs: Long = -1L

    // --- Cola PCM acotada (productor=decoder → consumidor=writer) ---

    private class Chunk(val epoch: Int, val data: ByteArray, val size: Int)

    private val pcmQueue = ArrayBlockingQueue<Chunk>(QUEUE_CAPACITY)

    @Volatile private var eosPending: Boolean = false
    @Volatile private var decodeErrorMessage: String? = null

    private var writerThread: Thread? = null
    private var decoderThread: Thread? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val tracks = ArrayList<Track>()
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var focusRequest: AudioFocusRequest? = null
    private var consecutiveErrors = 0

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
        // epoch++ invalida los chunks PCM de la pista anterior (mismo mecanismo
        // que el auto-avance): el consumidor los descarta al cambiar de epoch.
        epoch++
        targetIndex = index
        currentIndex = index
        seekRequestMs = -1L
        positionOverrideMs = -1L
        state = State.PLAYING
        ensureThreads()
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
        val n = targetIndex + 1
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
        val p = targetIndex - 1
        if (p in 0 until queueSize()) playAt(p)
    }

    fun seekTo(ms: Long) {
        seekRequestMs = ms.coerceAtLeast(0L)
    }

    fun stopPlayback() {
        state = State.STOPPED
        epoch++
        targetIndex = -1
        currentIndex = -1
        currentTrack = null
        currentFormat = null
        currentSourceFormat = null
        activeBackend = null
        positionMs = 0L
        durationMs = 0L
        seekRequestMs = -1L
        positionOverrideMs = -1L
        notifyStateChanged()
        // ToffWriter cierra la sesión y vacía la cola en su próximo ciclo.
    }

    fun release() {
        stopRequested = true
        state = State.STOPPED
        try {
            writerThread?.interrupt()
        } catch (_: Throwable) {
        }
        try {
            decoderThread?.interrupt()
        } catch (_: Throwable) {
        }
        abandonFocus()
        listeners.clear()
    }

    // --- Gestión de hilos ---

    private fun ensureThreads() {
        if (writerThread == null) {
            writerThread = Thread({ writerLoop() }, "ToffWriter").apply {
                isDaemon = true
                start()
            }
        }
        if (decoderThread == null) {
            decoderThread = Thread({ decoderLoop() }, "ToffDecoder").apply {
                isDaemon = true
                start()
            }
        }
    }

    // --- Hilos de trabajo ---

    /** Consumidor: crea/cierra el backend, vuelca la cola al hardware. */
    private fun writerLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        var current: Session? = null
        var pausedNotified = false
        var lastNotifyWall = 0L

        while (!stopRequested) {
            try {
                val desired = targetIndex
                val needNew = current == null ||
                    current!!.epoch != epoch ||
                    current!!.track !== trackAt(desired)

                if (needNew) {
                    // Cierra la sesión anterior (backend es de este hilo; el
                    // decoder lo libera ToffDecoder al ver el cambio de sesión).
                    if (current != null) {
                        closeBackendQuietly(current!!.backend)
                        current = null
                        session = null
                        pcmQueue.clear()
                    }
                    if (state == State.STOPPED || state == State.IDLE || desired < 0) {
                        sleepQuiet(50)
                        continue
                    }
                    val track = trackAt(desired)
                    if (track == null) {
                        sleepQuiet(50)
                        continue
                    }
                    val newSession = createSession(epoch, track)
                    if (newSession == null) {
                        handleTrackError("No se pudo abrir: ${track.displayName}")
                        sleepQuiet(300)
                        continue
                    }
                    current = newSession
                    // Reset de estado de pista ANTES de publicar (orden de
                    // escritura volatile: el decoder nunca ve eosPending viejo).
                    eosPending = false
                    decodeErrorMessage = null
                    currentFormat = newSession.format
                    currentSourceFormat = newSession.sourceFormat
                    activeBackend = newSession.backend
                    currentTrack = newSession.track
                    durationMs = newSession.track.durationMs.coerceAtLeast(0L)
                    positionMs = 0L
                    consecutiveErrors = 0
                    session = newSession // publica
                    requestFocus()
                    notifyTrackStarted()
                    pausedNotified = false
                    lastNotifyWall = SystemClock.elapsedRealtime()
                }

                val s = current
                if (s == null) {
                    sleepQuiet(30)
                    continue
                }

                if (state == State.STOPPED) {
                    sleepQuiet(30)
                    continue
                }
                if (state == State.PAUSED) {
                    if (!pausedNotified) {
                        s.backend.onPausedChanged(true)
                        pausedNotified = true
                    }
                    sleepQuiet(50)
                    continue
                }
                if (pausedNotified) {
                    s.backend.onPausedChanged(false)
                    pausedNotified = false
                }

                // Seek aplicado por el decoder → adoptar posición.
                val override = positionOverrideMs
                if (override >= 0) {
                    positionMs = override
                    positionOverrideMs = -1L
                }

                val chunk = pcmQueue.poll(100, TimeUnit.MILLISECONDS)
                if (chunk != null) {
                    if (chunk.epoch == s.epoch) {
                        val bytesPerSec = s.format.bytesPerFrame.toLong() * s.format.framesPerSecond
                        val ok = s.backend.write(chunk.data, chunk.size)
                        if (!ok) {
                            handleTrackError("Error de escritura al DAC")
                            continue
                        }
                        if (bytesPerSec > 0) {
                            positionMs += chunk.size.toLong() * 1000L / bytesPerSec
                        }
                    }
                    // chunk.epoch != s.epoch → obsoleto, se descarta.
                } else if (eosPending) {
                    onTrackFinished()
                }
                // Cola vacía sin EOS: el decoder va por detrás; el buffer de
                // hardware absorbe. Simplemente reintentamos.

                val now = SystemClock.elapsedRealtime()
                if (now - lastNotifyWall >= 500L) {
                    lastNotifyWall = now
                    notifyPosition()
                }
            } catch (_: InterruptedException) {
                break
            } catch (t: Throwable) {
                Log.w(TAG, "writer error", t)
                sleepQuiet(200)
            }
        }
        current?.let { closeBackendQuietly(it.backend) }
        session = null
    }

    /** Productor: decodifica al PCM y lo encola (cola acotada con backpressure). */
    private fun decoderLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        var current: Session? = null
        val buf = ByteArray(CHUNK_BYTES)

        while (!stopRequested) {
            try {
                val s = session
                if (s == null) {
                    if (current != null) {
                        releaseDecoderQuietly(current!!.decoder)
                        current = null
                    }
                    sleepQuiet(20)
                    continue
                }
                // Cambio de sesión: libera el decoder anterior (es suyo).
                if (current !== null && current !== s) {
                    releaseDecoderQuietly(current!!.decoder)
                    current = null
                    eosPending = false
                    decodeErrorMessage = null
                    continue
                }
                current = s

                if (state == State.STOPPED || state == State.IDLE) {
                    sleepQuiet(30)
                    continue
                }
                if (state == State.PAUSED) {
                    sleepQuiet(50)
                    continue
                }
                if (s.epoch != epoch) {
                    sleepQuiet(10)
                    continue
                }

                // Seek: lo aplica el dueño del decoder.
                val seek = seekRequestMs
                if (seek >= 0) {
                    seekRequestMs = -1L
                    if (s.decoder.seekToMs(seek)) {
                        pcmQueue.clear()
                        positionOverrideMs = seek
                        eosPending = false
                    }
                    continue
                }

                if (eosPending) {
                    sleepQuiet(30)
                    continue
                }

                val n = try {
                    s.decoder.decodeNext(buf)
                } catch (_: Throwable) {
                    -2
                }
                when {
                    n > 0 -> {
                        val chunk = Chunk(s.epoch, buf.copyOf(n), n)
                        // Backpressure: si la cola está llena (writer por detrás),
                        // Esperar hueco SIN descartar (descartar causaría glitches).
                        // Solo se abandona si la sesión muere o se pide stop.
                        while (!pcmQueue.offer(chunk, 100, TimeUnit.MILLISECONDS)) {
                            if (session !== s || s.epoch != epoch || stopRequested) break
                        }
                        // Si la sesión murió aquí, el chunk (epoch viejo) se descarta.
                    }
                    n == -1 -> eosPending = true
                    n == -2 -> {
                        decodeErrorMessage = "Error de decodificación"
                        eosPending = true
                    }
                    else -> sleepQuiet(5) // n == 0: codec sin datos aún
                }
            } catch (_: InterruptedException) {
                break
            } catch (t: Throwable) {
                Log.w(TAG, "decoder error", t)
                sleepQuiet(200)
            }
        }
        current?.let { releaseDecoderQuietly(it.decoder) }
    }

    // --- Creación / cierre de sesiones ---

    private fun createSession(sessionEpoch: Int, track: Track): Session? {
        // --- Ruta USB Direct bit-perfect (sólo FLAC vía dr_flac, PCM int32) ---
        // dr_flac entrega cada muestra int32 left-aligned (24/32-bit reales, sin
        // truncar) que UsbDirectBackend empaqueta al formato exacto del DAC. Si
        // falta el DAC, el permiso, la librería nativa o la pista no es FLAC, se
        // cae limpiamente a la ruta MediaCodec de abajo.
        if (FlacNativeDecoder.nativeAvailable) {
            val usb = UsbDirectBackend(context)
            if (usb.isAvailable()) {
                val fn = FlacNativeDecoder()
                if (fn.prepare(context, track.uri) && fn.awaitFormat()) {
                    val fmt = fn.format
                    if (fmt != null) {
                        usb.sourceBitDepth = fn.sourceFormat?.bitsPerSample ?: fmt.bitsPerSample
                        if (usb.open(fmt)) {
                            return Session(sessionEpoch, track, fn, usb, fmt, fn.sourceFormat)
                        }
                        usb.close()
                    } else {
                        UsbDirectBackend.noteExternalFailure(
                            "FlacNativeDecoder: formato nulo (${fn.lastError ?: "sin detalle"})"
                        )
                    }
                } else {
                    val err = fn.lastError ?: "prepare/awaitFormat falló"
                    // Si la pista simplemente no es FLAC (p.ej. MP3/AAC), no es un
                    // fallo de USB Direct: no se pisa el diagnóstico real.
                    if (!err.contains("no es un FLAC")) {
                        UsbDirectBackend.noteExternalFailure(
                            "FlacNativeDecoder: $err (${track.displayName})"
                        )
                    }
                }
                fn.release()
            }
        }

        // --- Ruta normal: MediaCodec + Android14BitPerfect / AudioTrack ---
        val dec = DecoderFactory.createFor(context, track.uri) ?: return null
        if (!dec.prepare(context, track.uri)) {
            dec.release()
            return null
        }
        if (!dec.awaitFormat()) {
            dec.release()
 return null
        }
        val fmt = dec.format ?: run {
            dec.release()
            return null
        }
        // Selección de backend en tiempo de ejecución, con fallback.
        var be = AudioBackendSelector.select(context)
        if (!be.open(fmt)) {
            be.close()
            val fallback = AudioTrackBackend(context)
            if (!fallback.open(fmt)) {
                fallback.close()
                dec.release()
                return null
            }
            be = fallback
        }
        return Session(sessionEpoch, track, dec, be, fmt, dec.sourceFormat)
    }

    private fun onTrackFinished() {
        closeBackendQuietly(session?.backend)
        session = null
        pcmQueue.clear()
        val n = targetIndex + 1
        if (n < queueSize()) {
            targetIndex = n
            currentIndex = n
            epoch++
            // state sigue PLAYING: el writer creará la siguiente sesión.
        } else {
            state = State.STOPPED
            notifyStateChanged()
            notifyQueueEnded()
        }
    }

    private fun handleTrackError(message: String) {
        consecutiveErrors++
        notifyError(message)
        closeBackendQuietly(session?.backend)
        session = null
        pcmQueue.clear()
        val size = queueSize()
        val n = targetIndex + 1
        if (consecutiveErrors <= size && n < size) {
            targetIndex = n
            currentIndex = n
            epoch++
            state = State.PLAYING
        } else {
            state = State.PAUSED
            notifyStateChanged()
        }
    }

    private fun closeBackendQuietly(be: AudioOutputBackend?) {
        try {
            be?.close()
        } catch (_: Throwable) {
        }
        if (activeBackend === be) activeBackend = null
    }

    private fun releaseDecoderQuietly(dec: AudioDecoder?) {
        try {
            dec?.release()
        } catch (_: Throwable) {
        }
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
