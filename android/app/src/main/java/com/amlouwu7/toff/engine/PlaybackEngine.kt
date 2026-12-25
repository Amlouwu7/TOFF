package com.amlouwu7.toff.engine

import android.content.Context
import android.hardware.usb.UsbManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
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
import com.amlouwu7.toff.audio.OutputMode
import com.amlouwu7.toff.audio.PcmFormat
import com.amlouwu7.toff.audio.UsbAudioDevices
import com.amlouwu7.toff.audio.UsbDirectBackend
import com.amlouwu7.toff.library.Track
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.random.Random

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

    /** Modo de bucle: OFF, ALL (toda la cola) o ONE (pista actual). */
    enum class LoopMode { OFF, ALL, ONE }

    /** Entrada de la cola siguiente con la etiqueta que muestra la vista [Sig]. */
    data class UpcomingItem(val track: Track, val label: String, val queueIndex: Int)

    companion object {
        private const val TAG = "ToffEngine"
        private const val CHUNK_BYTES = 32 * 1024
        private const val QUEUE_CAPACITY = 10 // ~1.7 s de PCM a 48 kHz/16-bit/estéreo
        private const val MAX_WRITE_TIMEOUT_RETRIES = 2
        private const val PREFS = "toff_prefs"
        private const val KEY_SHUFFLE = "play_shuffle"
        private const val KEY_LOOP = "play_loop"
        private const val KEY_DAC_VOLUME = "dac_volume"
        private const val KEY_CROSSFADE_ENABLED = "crossfade_enabled"
        private const val KEY_CROSSFADE_DURATION = "crossfade_duration_ms"
        private const val KEY_CROSSFADE_ALLOW_USB = "crossfade_allow_usb"
        private const val KEY_BIT_PERFECT = "bit_perfect_enabled"
        /** Última sesión para reanudar tras reiniciar la app. */
        private const val KEY_RESUME_URI = "resume_uri"
        private const val KEY_RESUME_POS = "resume_pos"
        private const val KEY_RESUME_SHUFFLE = "resume_shuffle"
        /** ReplayGain opcional (sólo con [BP] OFF; ignorado con [BP] ON). */
        private const val KEY_REPLAY_GAIN = "replay_gain_enabled"
        /** Throttle mínimo entre guardados de sesión (ms). */
        private const val RESUME_SAVE_THROTTLE_MS = 4000L
        /** Ventana de precarga gapless de la siguiente pista FLAC (ms). */
        private const val PRELOAD_AHEAD_MS = 4000L
        /** Fade-out del temporizador [Zzz] antes de pausar (ms). */
        private const val SLEEP_FADE_MS = 1500L
    }

    /** Perfil guardado por DAC USB (VID:PID): volumen seguro, [BP] y UAC2. */
    data class DacProfile(
        val volumePercent: Int,
        val bitPerfect: Boolean,
        val uac2Prefered: Boolean
    )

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

    /** Aleatorio real: la cola se recorre en un orden barajado y estable. */
    @Volatile var shuffleEnabled: Boolean = false
        private set

    /** Bucle de la cola (OFF / ALL / ONE). */
    @Volatile var loopMode: LoopMode = LoopMode.OFF
        private set

    /** Volumen por hardware del DAC (0..100; 100 = 0 dB, bit-perfect). */
    @Volatile var hardwareVolumePercent: Int = 100
        private set

    /** Crossfade configurable (desactivado por defecto para preservar bit-perfect). */
    @Volatile var crossfadeEnabled: Boolean = false
        private set
    @Volatile var crossfadeDurationMs: Int = 3000
        private set
    @Volatile var crossfadeAllowOnUsb: Boolean = false
        private set

    /**
     * Bit-Perfect activado (botón [BP] de la pantalla principal): true = rutas
     * bit-perfect (USB Direct UAC1/UAC2 y Android 14 MIXER_BEHAVIOR_BIT_PERFECT)
     * si el dispositivo lo permite; false = siempre [AudioTrackBackend].
     * Persistido como "bit_perfect_enabled" en toff_prefs (default true);
     * [ToffPlaybackService] lo inicializa al crear el motor.
     */
    @Volatile var bitPerfectEnabled: Boolean = true
        private set

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val shuffleOrder = ArrayList<Int>()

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
    @Volatile private var seekGeneration: Long = 0L
    @Volatile private var backendFlushPending: Boolean = false
    @Volatile private var positionOverrideMs: Long = -1L
    @Volatile private var positionOverrideGen: Long = -1L
    @Volatile private var autoFadeInArmed: Boolean = false
    @Volatile private var deferSessionOpenUntilPlay: Boolean = false

    /** true mientras writerLoop cierra el backend de la sesión anterior
     *  (closeBackendQuietly; en USB puede tardar ~0.5-1 s: drain de URBs,
     *  unmute del FU, release y re-acople snd-usb-audio). Alternar [BP] o
     *  pulsar Play en esta ventana NO fuerza reaperturas paralelas: el writer
     *  converge al estado nuevo en su siguiente ciclo y la transición USB en
     *  sí queda serializada por UsbDirectBackend.usbTransitionLock. */
    @Volatile private var usbSessionClosing: Boolean = false

    /** true cuando setBitPerfectEnabled(false) OMITió el notifyStateChanged()
     *  inmediato para no adelantar el releaseInterface USB con el cambio a
     *  PAUSED (MediaSession/Toast): writerLoop lo consume y notifica al
     *  concluir closeBackendQuietly(). */
    @Volatile private var stateNotifyPendingAfterUsbClose: Boolean = false

    // --- ReplayGain opcional (sólo con [BP] OFF; ignorado con [BP] ON) ---

    /** ReplayGain activo (menú ≡). Con [BP] ON se ignora por completo. */
    @Volatile var replayGainEnabled: Boolean = false
        private set

    /** Ganancia lineal por URI (1f = sin tag / procesada). */
    private val replayGainCache = java.util.concurrent.ConcurrentHashMap<String, Float>()

    // --- Temporizador [Zzz]: fade-out antes de pausar / fin de pista ---

    /** "[Zzz] Fin de pista": pausa en el fin REAL de la pista actual. */
    @Volatile var sleepPauseAtTrackEnd: Boolean = false
        private set

    @Volatile private var sleepFadeStartWallMs: Long = 0L
    @Volatile private var sleepFadeDurationMs: Long = 0L
    @Volatile private var sleepHardwareFadeArmed: Boolean = false

    // --- Gapless: decodificador FLAC precargado de la siguiente pista ---

    @Volatile private var preloadTrackUri: String? = null
    @Volatile private var preloadDecoder: FlacNativeDecoder? = null
    @Volatile private var preloadInFlight: Boolean = false

    private val seekLock = Any()

    // --- Cola PCM acotada (productor=decoder → consumidor=writer) ---

    private class Chunk(
        val epoch: Int,
        val data: ByteArray,
        val size: Int,
        val seekGen: Long
    )

    private val pcmQueue = ArrayBlockingQueue<Chunk>(QUEUE_CAPACITY)
    // Centinela para despertar al writer de su poll(100 ms) en un seek (así
    // aplica el flush pendiente de AudioTrack/Android14 de inmediato).
    private val seekWakeChunk = Chunk(-1, ByteArray(0), 0, -1L)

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

    init {
        shuffleEnabled = prefs.getBoolean(KEY_SHUFFLE, false)
        loopMode = try {
            LoopMode.valueOf(prefs.getString(KEY_LOOP, LoopMode.OFF.name) ?: LoopMode.OFF.name)
        } catch (_: Throwable) {
            LoopMode.OFF
        }
        hardwareVolumePercent = prefs.getInt(KEY_DAC_VOLUME, 100).coerceIn(0, 100)
        crossfadeEnabled = prefs.getBoolean(KEY_CROSSFADE_ENABLED, false)
        crossfadeDurationMs = prefs.getInt(KEY_CROSSFADE_DURATION, 3000).coerceIn(1000, 12000)
        crossfadeAllowOnUsb = prefs.getBoolean(KEY_CROSSFADE_ALLOW_USB, false)
        replayGainEnabled = prefs.getBoolean(KEY_REPLAY_GAIN, false)
    }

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
            if (tracks.isEmpty()) {
                targetIndex = -1
                currentIndex = -1
            } else if (targetIndex >= tracks.size) {
                targetIndex = tracks.size - 1
                currentIndex = targetIndex
            }
            rebuildShuffleOrderLocked(targetIndex)
        }
    }

    fun queueSize(): Int = synchronized(tracks) { tracks.size }

    fun queueSnapshot(): List<Track> = synchronized(tracks) { ArrayList(tracks) }

    fun setShuffleEnabled(enabled: Boolean) {
        if (shuffleEnabled == enabled) return
        shuffleEnabled = enabled
        synchronized(tracks) { rebuildShuffleOrderLocked(targetIndex) }
        prefs.edit().putBoolean(KEY_SHUFFLE, enabled).apply()
        notifyStateChanged()
    }

    fun toggleShuffle() = setShuffleEnabled(!shuffleEnabled)

    fun setLoopMode(mode: LoopMode) {
        if (loopMode == mode) return
        loopMode = mode
        prefs.edit().putString(KEY_LOOP, mode.name).apply()
        notifyStateChanged()
    }

    /** Cicla OFF -> ALL -> ONE -> OFF para el botón [Lop]. */
    fun cycleLoopMode() {
        val next = when (loopMode) {
            LoopMode.OFF -> LoopMode.ALL
            LoopMode.ALL -> LoopMode.ONE
            LoopMode.ONE -> LoopMode.OFF
        }
        setLoopMode(next)
    }

    /** Volumen hardware del DAC en pasos de 5% (0..100). 100 = 0 dB. */
    fun setHardwareVolume(percent: Int) {
        val v = percent.coerceIn(0, 100)
        hardwareVolumePercent = v
        prefs.edit().putInt(KEY_DAC_VOLUME, v).apply()
        val be = activeBackend
        if (be is UsbDirectBackend) {
            try {
                be.setVolume(v)
            } catch (_: Throwable) {
            }
        }
        // Cambio de volumen del usuario → guarda el perfil del DAC conectado.
        persistProfileForConnectedDac()
        notifyStateChanged()
    }

    fun adjustHardwareVolume(delta: Int) = setHardwareVolume(hardwareVolumePercent + delta)

    /**
     * Configura el crossfade entre pistas y lo persiste en toff_prefs.
     * En USB Direct (bit-perfect) sólo se aplica si [allowOnUsb] es true;
     * en ese caso las rampas de ganancia alteran el PCM original.
     */
    fun setCrossfade(enabled: Boolean, durationMs: Int, allowOnUsb: Boolean = false) {
        val safeDuration = durationMs.coerceIn(1000, 12000)
        crossfadeEnabled = enabled
        crossfadeDurationMs = safeDuration
        crossfadeAllowOnUsb = allowOnUsb
        prefs.edit()
            .putBoolean(KEY_CROSSFADE_ENABLED, enabled)
            .putInt(KEY_CROSSFADE_DURATION, safeDuration)
            .putBoolean(KEY_CROSSFADE_ALLOW_USB, allowOnUsb)
            .apply()
    }

    /**
     * Activa/desactiva Bit-Perfect (botón [BP]) y persiste
     * "bit_perfect_enabled" en toff_prefs.
     *
     * - Al desactivar ([enabled] == false) con una pista cargada: pausa la
     *   reproducción, invalida la sesión para que ToffWriter cierre y libere
     *   limpiamente UsbDirectBackend (devolviendo el DAC al sistema) y deja
     *   pendiente la apertura de AudioTrack hasta que el usuario vuelva a
     *   pulsar Play/Reanudar.
     * - Al activar ([enabled] == true): si estaba pausado esperando Play tras
     *   apagar [BP], mantiene la pausa (al pulsar Play abrirá con Bit-Perfect);
     *   en otro caso reabre la sesión conservando [positionMs].
     */
    fun setBitPerfectEnabled(enabled: Boolean) {
        if (bitPerfectEnabled == enabled) return
        if (usbSessionClosing) {
            // El writer sigue cerrando el backend anterior (release + re-acople
            // USB puede tardar ~0.5-1 s): no se fuerza una reapertura paralela.
            // El flag queda publicado y el writer convergerá al nuevo estado en
            // su siguiente ciclo; las operaciones USB reales las serializa
            // UsbDirectBackend.usbTransitionLock.
            Log.i(TAG, "[BP]->$enabled durante cierre de sesión USB; el writer convergerá")
        }
        bitPerfectEnabled = enabled
        prefs.edit().putBoolean(KEY_BIT_PERFECT, enabled).apply()
        // Cambio de [BP] por el usuario → guarda el perfil del DAC conectado.
        persistProfileForConnectedDac()
        if (!enabled) {
            // Al apagar [BP] con una sesión viva NO se notifica desde aquí:
            // el cambio a PAUSED (MediaSession/Toast) no debe adelantar el
            // releaseInterface USB. pauseAndReleaseCurrentSession() devuelve
            // true y writerLoop notifica al concluir closeBackendQuietly().
            if (!pauseAndReleaseCurrentSession()) {
                notifyStateChanged()
            }
        } else {
            if (!(deferSessionOpenUntilPlay && state == State.PAUSED)) {
                reopenCurrentSession()
            }
            notifyStateChanged()
        }
    }

    /**
     * Pausa la reproducción actual e invalida la sesión vigente para que
     * ToffWriter cierre y libere de inmediato el backend activo (p. ej.
     * UsbDirectBackend + re-acople de snd-usb-audio), sin abrir AudioTrack
     * todavía. La posición se conserva para reanudar al pulsar Play.
     *
     * Devuelve true si efectivamente pausó/invalidó una sesión viva: en ese
     * caso quien llama NO debe notificar el cambio de estado de inmediato —
     * writerLoop notifica al concluir closeBackendQuietly() para que el
     * MediaSession/Toast del PAUSED no adelanten el releaseInterface USB.
     */
    private fun pauseAndReleaseCurrentSession(): Boolean {
        if (currentTrack == null || state == State.STOPPED || state == State.IDLE) {
            deferSessionOpenUntilPlay = false
            return false
        }
        if (usbSessionClosing) {
            // Hay un cierre USB previo aún en curso: epoch++ es seguro (el
            // writer aún no publicó la siguiente sesión) y convergerá a este
            // estado sin solapar open/close sobre el mismo DAC.
            Log.i(TAG, "pauseAndReleaseCurrentSession durante cierre USB (writer convergerá)")
        }
        val keepPos = positionMs
        val prevBackend = activeBackend
        state = State.PAUSED
        deferSessionOpenUntilPlay = true
        autoFadeInArmed = false
        resetSleepFade()
        epoch++
        synchronized(seekLock) {
            val next = seekGeneration + 1
            if (prevBackend is UsbDirectBackend) {
                // Aborta de inmediato cualquier nativeWrite en vuelo (<=1 ms).
                try {
                    prevBackend.flushForSeek(next)
                } catch (_: Throwable) {
                }
            }
            seekGeneration = next
            seekRequestMs = keepPos
            positionMs = keepPos
            positionOverrideMs = -1L
            positionOverrideGen = -1L
        }
        pcmQueue.clear()
        backendFlushPending = false
        notifyPosition()
        pcmQueue.offer(seekWakeChunk)
        // El writer notificará el PAUSED al terminar closeBackendQuietly()
        // (ver stateNotifyPendingAfterUsbClose): no se dispara desde aquí para
        // que MediaSession/Toast no adelanten el releaseInterface USB.
        stateNotifyPendingAfterUsbClose = true
        return true
    }

    /**
     * Fuerza la reapertura limpia de la sesión actual conservando [positionMs]
     * (no-op si no hay pista cargada o la cola terminó). epoch++ invalida la
     * sesión vigente del writer: cierra el backend anterior y createSession()
     * abre una nueva con el backend que corresponda al flag Bit-Perfect vigente
     * (p. ej. pasar de AudioTrack a UsbDirectBackend en cuanto se concede el
     * permiso USB o al reactivar [BP]). La petición de seek pendiente la
     * consume el decoder NUEVO (el viejo comprueba epoch antes de
     * takeSeekRequest), así que la reproducción continúa en keepPos sin perder
     * la posición.
     */
    fun reopenCurrentSession() {
        if (currentTrack == null || state == State.STOPPED || state == State.IDLE) return
        if (usbSessionClosing) {
            // epoch++ es seguro durante el cierre: el writer aún no publicó la
            // siguiente sesión, así que convergerá a este epoch con el flag
            // [BP] vigente (sin solapar open/close sobre el mismo DAC).
            Log.i(TAG, "reopenCurrentSession durante cierre USB (epoch++ seguro; writer convergerá)")
        }
        val keepPos = positionMs
        val prevBackend = activeBackend
        deferSessionOpenUntilPlay = false
        resetSleepFade()
        epoch++
        synchronized(seekLock) {
            val next = seekGeneration + 1
            if (prevBackend is UsbDirectBackend) {
                try {
                    prevBackend.flushForSeek(next)
                } catch (_: Throwable) {
                }
            }
            seekGeneration = next
            seekRequestMs = keepPos
            positionMs = keepPos
            positionOverrideMs = -1L
            positionOverrideGen = -1L
        }
        pcmQueue.clear()
        backendFlushPending = false
        pcmQueue.offer(seekWakeChunk)
    }

    /** Alterna Bit-Perfect y devuelve el nuevo estado (para el Toast de UI). */
    fun toggleBitPerfect(): Boolean {
        setBitPerfectEnabled(!bitPerfectEnabled)
        return bitPerfectEnabled
    }

    // --- ReplayGain opcional (menú ≡; sólo con [BP] OFF) ---

    fun setReplayGainEnabled(enabled: Boolean) {
        replayGainEnabled = enabled
        prefs.edit().putBoolean(KEY_REPLAY_GAIN, enabled).apply()
        if (enabled) loadReplayGainAsync()
    }

    /**
     * Lee en segundo plano los tags ReplayGain de la pista actual
     * (REPLAYGAIN_TRACK_GAIN / REPLAYGAIN_ALBUM_GAIN, en dB) y cachea la
     * ganancia lineal. Sólo tiene efecto con [BP] OFF: con [BP] ON la ganancia
     * se ignora por completo para preservar el bit-perfect.
     */
    private fun loadReplayGainAsync() {
        if (!replayGainEnabled || bitPerfectEnabled) return
        val t = currentTrack ?: return
        val key = t.uri.toString()
        if (replayGainCache.containsKey(key)) return
        Thread({
            try {
                val info = com.amlouwu7.toff.metadata.FlacTags.read(context, t.uri)
                val raw = info?.comment("REPLAYGAIN_TRACK_GAIN", "REPLAYGAIN_ALBUM_GAIN")
                    ?.removeSuffix("dB")?.trim()
                val db = raw?.toFloatOrNull()
                if (db != null) {
                    val lin = Math.pow(10.0, db.toDouble() / 20.0).coerceIn(0.03, 4.0)
                    replayGainCache[key] = lin.toFloat()
                    Log.i(TAG, "ReplayGain $key: ${db} dB -> ${lin}")
                } else {
                    replayGainCache[key] = 1f // sin tag: marcada como procesada
                }
            } catch (_: Throwable) {
            }
        }, "ToffReplayGain").start()
    }

    // --- Temporizador [Zzz]: fade-out suave antes de pausar ---

    fun setSleepPauseAtTrackEnd(enabled: Boolean) {
        sleepPauseAtTrackEnd = enabled
    }

    /**
     * Pausa suave para el temporizador [Zzz] (opciones 15/30/60 m):
     *  - [BP] OFF: rampa de ganancia PCM en el writer (ruta AudioTrack; el
     *    fade software no compromete nada ahí).
     *  - [BP] ON + USB Direct: rampa de volumen HARDWARE del DAC (no toca el
     *    PCM → bit-perfect intacto; "fade hardware seguro").
     *  - [BP] ON sin USB (A14 bit-perfect): pausa directa (no se toca el PCM).
     */
    fun sleepFadeOutAndPause(durationMs: Long = SLEEP_FADE_MS) {
        if (state != State.PLAYING) {
            // Sin reproducción activa (PAUSED/STOPPED/IDLE): no hay nada que
            // pausar ni fade que aplicar.
            return
        }
        val dur = durationMs.coerceIn(200L, 5000L)
        val be = activeBackend
        if (bitPerfectEnabled && be is UsbDirectBackend) {
            armSleepHardwareFade(be, dur, pauseWhenDone = true, epochAtArm = epoch)
        } else if (!bitPerfectEnabled) {
            val now = SystemClock.elapsedRealtime()
            sleepFadeStartWallMs = now
            sleepFadeDurationMs = dur
        } else {
            state = State.PAUSED
            saveResume(force = true)
            notifyStateChanged()
        }
    }

    /**
     * [Zzz] "Fin de pista": arma el fade-out durante los últimos
     * [SLEEP_FADE_MS] de la pista actual. La pausa REAL la hace
     * onTrackFinished() al concluir la pista (vigilia del fin verdadero, sin
     * CountDownTimer fijo). Con [BP] OFF el fade es una rampa de ganancia PCM
     * en el writer; con [BP] ON + USB Direct es una rampa de volumen hardware
     * segura (el PCM bit-perfect no se toca).
     */
    private fun maybeSleepTrackEndFade(s: Session) {
        if (!sleepPauseAtTrackEnd) return
        val dur = durationMs
        if (dur <= 0L) return
        val remaining = dur - positionMs
        if (remaining <= 0L || remaining > SLEEP_FADE_MS) return
        val be = s.backend
        if (bitPerfectEnabled && be is UsbDirectBackend) {
            if (!sleepHardwareFadeArmed) {
                sleepHardwareFadeArmed = true
                armSleepHardwareFade(be, SLEEP_FADE_MS.toLong(), false, epoch)
            }
        } else if (!bitPerfectEnabled) {
            if (sleepFadeDurationMs == 0L) {
                sleepFadeStartWallMs = SystemClock.elapsedRealtime()
                sleepFadeDurationMs = SLEEP_FADE_MS.toLong()
            }
        }
        // [BP] ON sin USB (A14 bit-perfect): no se toca el PCM; onTrackFinished
        // pausa directamente en el fin real de la pista.
    }

    /**
     * Rampa de volumen hardware del DAC (Feature Unit) hacia 0 para el fade
     * [Zzz]: NO toca el PCM (bit-perfect intacto). [pauseWhenDone]=false en
     * "Fin de pista" (la pausa la pone onTrackFinished en el fin verdadero);
     * true en las opciones temporizadas. Si el usuario pausa/salta/cambia de
     * pista durante la rampa (epoch viejo), se restaura el volumen y aborta.
     */
    private fun armSleepHardwareFade(
        be: UsbDirectBackend,
        durationMs: Long,
        pauseWhenDone: Boolean,
        epochAtArm: Int
    ) {
        val startVol = hardwareVolumePercent
        Thread({
            val steps = 12
            val stepMs = (durationMs / steps).coerceAtLeast(40L)
            try {
                for (i in steps down to 0) {
                    if (stopRequested || state != State.PLAYING || epochAtArm != epoch) break
                    be.setVolume((startVol * i / steps).coerceIn(0, 100))
                    Thread.sleep(stepMs)
                }
            } catch (_: InterruptedException) {
            } catch (_: Throwable) {
            } finally {
                sleepHardwareFadeArmed = false
                try {
                    be.setVolume(startVol) // restaura para la próxima reproducción
                } catch (_: Throwable) {
                }
                if (pauseWhenDone && state == State.PLAYING &&
                    !stopRequested && epochAtArm == epoch
                ) {
                    state = State.PAUSED
                    saveResume(force = true)
                    notifyStateChanged()
                }
            }
        }, "ToffSleepFade").start()
    }

    /** Cancela un fade software [Zzz] pendiente (cambio de pista/seek/pausa). */
    private fun resetSleepFade() {
        sleepFadeStartWallMs = 0L
        sleepFadeDurationMs = 0L
    }

    /** Aplica la rampa lineal del fade [Zzz] (1→0) a un chunk PCM in-place. */
    private fun applySleepFadeGain(pcm: ByteArray, size: Int, format: PcmFormat) {
        if (size <= 0 || sleepFadeDurationMs <= 0L) return
        val elapsed = (SystemClock.elapsedRealtime() - sleepFadeStartWallMs).toDouble()
        val g = (1.0 - elapsed / sleepFadeDurationMs.toDouble()).coerceIn(0.0, 1.0)
        if (g >= 0.999) return
        applyScalarGain(pcm, size, format, g)
    }

    /**
     * Aplica una ganancia escalar constante in-place a PCM 16/24/32-bit (y
     * float/8-bit por completitud). Acota al rango de la muestra (no satura).
     * Compartido por ReplayGain y el fade-out del [Zzz].
     */
    private fun applyScalarGain(pcm: ByteArray, size: Int, format: PcmFormat, gain: Double) {
        if (size <= 0) return
        val g = gain.coerceIn(0.0, 4.0)
        when (format.pcmEncoding) {
            AudioFormat.ENCODING_PCM_16BIT -> {
                val bb = ByteBuffer.wrap(pcm, 0, size).order(ByteOrder.LITTLE_ENDIAN)
                var off = 0
                while (off + 1 < size) {
                    val v = bb.getShort(off).toDouble() * g
                    bb.putShort(off, v.roundToInt().coerceIn(-32768, 32767).toShort())
                    off += 2
                }
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                var off = 0
                while (off + 2 < size) {
                    val b0 = pcm[off].toInt() and 0xFF
                    val b1 = pcm[off + 1].toInt() and 0xFF
                    val b2 = pcm[off + 2].toInt() and 0xFF
                    var v = b0 or (b1 shl 8) or (b2 shl 16)
                    if (v and 0x800000 != 0) v = v or -0x1000000
                    val s = (v.toDouble() * g).roundToInt().coerceIn(-8388608, 8388607)
                    pcm[off] = (s and 0xFF).toByte()
                    pcm[off + 1] = ((s shr 8) and 0xFF).toByte()
                    pcm[off + 2] = ((s shr 16) and 0xFF).toByte()
                    off += 3
                }
            }
            AudioFormat.ENCODING_PCM_32BIT -> {
                val bb = ByteBuffer.wrap(pcm, 0, size).order(ByteOrder.LITTLE_ENDIAN)
                var off = 0
                while (off + 3 < size) {
                    val v = bb.getInt(off).toLong()
                    val s = (v.toDouble() * g).roundToLong()
                        .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                    bb.putInt(off, s)
                    off += 4
                }
            }
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val bb = ByteBuffer.wrap(pcm, 0, size).order(ByteOrder.LITTLE_ENDIAN)
                var off = 0
                while (off + 3 < size) {
                    bb.putFloat(off, (bb.getFloat(off) * g).toFloat())
                    off += 4
                }
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                var off = 0
                while (off < size) {
                    val v = ((pcm[off].toInt() and 0xFF) - 128).toDouble() * g
                    pcm[off] = (v.roundToInt().coerceIn(-128, 127) + 128).toByte()
                    off++
                }
            }
        }
    }

    // --- Gapless: precarga de la siguiente pista FLAC ---

    /** Libera el decodificador precargado (cambio de pista, stop, release). */
    private fun releasePreload() {
        preloadTrackUri = null
        val d = preloadDecoder
        preloadDecoder = null
        try {
            d?.release()
        } catch (_: Throwable) {
        }
    }

    /**
     * Si [track] coincide con el precargado, adopta su decodificador (ya
     * preparado con STREAMINFO leído); si no, lo libera y devuelve null. La
     * propiedad pasa a la [Session] y ToffDecoder lo libera al cambiar sesión.
     */
    private fun takePreloadedDecoder(track: Track): FlacNativeDecoder? {
        val d = preloadDecoder
        val uri = preloadTrackUri
        preloadDecoder = null
        preloadTrackUri = null
        if (d != null && uri == track.uri.toString()) return d
        try {
            d?.release()
        } catch (_: Throwable) {
        }
        return null
    }

    /**
     * Gapless: cuando faltan ~[PRELOAD_AHEAD_MS] de la pista actual, prepara
     * en segundo plano la siguiente pista FLAC (open + STREAMINFO con dr_flac)
     * para que el writer no pague ese coste al cambiar de pista. Sólo con
     * [BP] ON (ruta USB Direct): si sample rate/bit depth coinciden, USB
     * Direct continúa SIN corte (createReusedUsbSession); si cambian, se
     * reabre limpio.
     */
    private fun maybePreloadNext() {
        if (state != State.PLAYING) return
        if (!bitPerfectEnabled || !FlacNativeDecoder.nativeAvailable) return
        if (preloadInFlight || preloadDecoder != null) return
        val dur = durationMs
        if (dur <= 0L) return
        val remaining = dur - positionMs
        if (remaining <= 0L || remaining > PRELOAD_AHEAD_MS) return
        val n = synchronized(tracks) { nextQueueIndexLocked(auto = true) } ?: return
        val next = trackAt(n) ?: return
        val nextUri = next.uri.toString()
        if (nextUri == currentTrack?.uri?.toString()) return // LOOP ONE
        if (!nextUri.substringAfterLast('.', "").equals("flac", ignoreCase = true)) return
        preloadInFlight = true
        val epochAtStart = epoch
        Thread({
            var d: FlacNativeDecoder? = null
            try {
                val fn = FlacNativeDecoder()
                d = fn
                val ready = fn.prepare(context, next.uri) && fn.awaitFormat() && fn.format != null
                if (ready && epochAtStart == epoch && !stopRequested) {
                    preloadTrackUri = nextUri
                    preloadDecoder = fn
                    d = null // la propiedad pasa a la caché de precarga
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    d?.release()
                } catch (_: Throwable) {
                }
                preloadInFlight = false
            }
        }, "ToffPreload").start()
    }

    // --- Perfil de DAC por VID:PID (fase 3) ---

    /**
     * Guarda el último perfil seguro de un DAC USB (volumen hardware, [BP],
     * preferencia UAC2) indexado por VID:PID, para restaurarlo al volver a
     * conectar el mismo DAC.
     */
    fun saveDacProfile(vid: Int, pid: Int, volume: Int, bitPerfect: Boolean, uac2: Boolean) {
        val p = "dac_${vid}_${pid}_"
        prefs.edit()
            .putInt("${p}vol", volume.coerceIn(0, 100))
            .putBoolean("${p}bp", bitPerfect)
            .putBoolean("${p}uac2", uac2)
            .apply()
    }

    /**
     * Devuelve el perfil guardado para [vid]:[pid], o null si nunca se guardó.
     */
    fun loadDacProfile(vid: Int, pid: Int): DacProfile? {
        val p = "dac_${vid}_${pid}_"
        val vol = prefs.getInt("${p}vol", -1)
        if (vol < 0) return null
        return DacProfile(
            volumePercent = vol,
            bitPerfect = prefs.getBoolean("${p}bp", true),
            uac2Prefered = prefs.getBoolean("${p}uac2", false)
        )
    }

    /**
     * Guarda el perfil (volumen y [BP] actuales) del DAC USB conectado, si
     * hay alguno, CONSERVANDO su preferencia UAC1/UAC2 ya guardada (nunca se
     * hardcodea). Lo llaman setHardwareVolume y setBitPerfectEnabled cuando el
     * usuario cambia alguno de esos valores; al conectar el DAC sólo se
     * RESTAURA el perfil (loadDacProfile), nunca se sobrescribe.
     */
    private fun persistProfileForConnectedDac() {
        try {
            val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
            val dev = UsbDirectBackend.findAudioDevice(mgr) ?: return
            val existing = loadDacProfile(dev.vendorId, dev.productId)
            saveDacProfile(
                dev.vendorId, dev.productId,
                hardwareVolumePercent, bitPerfectEnabled,
                existing?.uac2Prefered ?: false
            )
        } catch (_: Throwable) {
        }
    }

    // --- Persistencia de sesión (última pista, posición y aleatorio) ---

    /** Punto de reanudación guardado: pista, posición y aleatorio. */
    data class ResumePoint(val uri: String, val positionMs: Long, val shuffle: Boolean)

    @Volatile private var lastResumeSaveMs: Long = 0L

    /**
     * Guarda la pista actual, su posición y el aleatorio. Con [force]=false
     * está throttleado a [RESUME_SAVE_THROTTLE_MS] para no escribir prefs en
     * cada notificación de posición (~500 ms); al iniciar pista y al pausar se
     * fuerza el guardado.
     */
    private fun saveResume(force: Boolean = false) {
        val t = currentTrack ?: return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastResumeSaveMs < RESUME_SAVE_THROTTLE_MS) return
        lastResumeSaveMs = now
        prefs.edit()
            .putString(KEY_RESUME_URI, t.uri.toString())
            .putLong(KEY_RESUME_POS, positionMs)
            .putBoolean(KEY_RESUME_SHUFFLE, shuffleEnabled)
            .apply()
    }

    /**
     * Devuelve la última sesión guardada y la borra para usarla una sola vez
     * al reiniciar la app. Null si no hay sesión guardada.
     */
    fun popResume(): ResumePoint? {
        val uri = prefs.getString(KEY_RESUME_URI, null) ?: return null
        val pos = prefs.getLong(KEY_RESUME_POS, 0L)
        val shuf = prefs.getBoolean(KEY_RESUME_SHUFFLE, false)
        prefs.edit()
            .remove(KEY_RESUME_URI).remove(KEY_RESUME_POS).remove(KEY_RESUME_SHUFFLE)
            .apply()
        return ResumePoint(uri, pos, shuf)
    }

    /** Lee (sin consumir) la sesión guardada para reintentar la restauración
     *  cuando la biblioteca termine de cargarse. */
    fun peekResume(): ResumePoint? {
        val uri = prefs.getString(KEY_RESUME_URI, null) ?: return null
        val pos = prefs.getLong(KEY_RESUME_POS, 0L)
        val shuf = prefs.getBoolean(KEY_RESUME_SHUFFLE, false)
        return ResumePoint(uri, pos, shuf)
    }

    /**
     * Carga la pista [index] EN PAUSA en la posición [posMs] (restauración de
     * sesión en frío): publica pista/duración/posición para la UI pero NO abre
     * backend ni emite audio hasta que el usuario pulse Play. Al reproducir,
     * el decoder aplica la posición guardada sin disparar audio inesperado.
     */
    fun preparePausedAt(index: Int, posMs: Long) {
        val size = queueSize()
        if (index < 0 || index >= size) return
        val tr = trackAt(index) ?: return
        autoFadeInArmed = false
        deferSessionOpenUntilPlay = true
        releasePreload()
        epoch++
        targetIndex = index
        currentIndex = index
        currentTrack = tr
        currentFormat = null
        currentSourceFormat = null
        activeBackend = null
        session = null
        durationMs = tr.durationMs.coerceAtLeast(0L)
        positionMs = if (durationMs > 0L) {
            posMs.coerceIn(0L, durationMs)
        } else {
            posMs.coerceAtLeast(0L)
        }
        resetSleepFade()
        synchronized(seekLock) {
            seekGeneration++
            // Petición de seek pendiente: el decoder NUEVO la consumirá al
            // pulsar Play y arrancará en la posición guardada.
            seekRequestMs = positionMs
            positionOverrideMs = -1L
            positionOverrideGen = -1L
        }
        pcmQueue.clear()
        backendFlushPending = false
        notifyStateChanged()
        notifyPosition()
    }

    /** Salto directo (toque en biblioteca/cola). Reancla el orden aleatorio si aplica. */
    fun playAt(index: Int) {
        val size = queueSize()
        if (index < 0 || index >= size) return
        synchronized(tracks) {
            if (shuffleEnabled) rebuildShuffleOrderLocked(index)
        }
        startAt(index)
    }

    // --- Edición de cola ([Sig]): mover, quitar, reproducir a continuación ---

    /**
     * Mueve la pista en [fromIndex] a [toIndex] (reordenar la cola). No se
     * permite mover la pista actual. Con aleatorio activo la reordenación se
     * delega en [moveUpcomingDisplay] (el orden mostrado es shuffleOrder).
     * Devuelve true si el orden cambió.
     */
    fun moveQueueItem(fromIndex: Int, toIndex: Int): Boolean {
        if (fromIndex == toIndex) return false
        synchronized(tracks) {
            if (fromIndex !in tracks.indices || toIndex !in tracks.indices) return false
            if (fromIndex == targetIndex) return false
            val t = tracks.removeAt(fromIndex)
            tracks.add(toIndex, t)
            // Reajusta el índice actual tras el desplazamiento de la lista.
            if (targetIndex > fromIndex && targetIndex <= toIndex) {
                targetIndex--
            } else if (targetIndex < fromIndex && targetIndex >= toIndex) {
                targetIndex++
            }
            currentIndex = targetIndex
            if (shuffleEnabled) rebuildShuffleOrderLocked(targetIndex)
        }
        notifyStateChanged()
        return true
    }

    /**
     * Mueve la entrada mostrada en [displayFrom] de [getUpcomingQueue]
     * [displayDelta] posiciones (Subir/Bajar desde [Sig]). Con aleatorio
     * activo reordena shuffleOrder (respeta el orden mostrado); en orden
     * normal mueve en la lista base. Devuelve true si cambió.
     */
    fun moveUpcomingDisplay(displayFrom: Int, displayDelta: Int): Boolean {
        if (displayDelta == 0) return false
        var moved = false
        synchronized(tracks) {
            val size = tracks.size
            if (size == 0) return false
            val cur = targetIndex
            if (!shuffleEnabled) {
                // Orden normal: la vista muestra la cola rotada desde cur+1;
                // mapear posiciones mostradas a índices de cola y mover.
                val items = getUpcomingQueueLocked()
                val to = displayFrom + displayDelta
                if (displayFrom in items.indices && to in items.indices) {
                    moveQueueItemLocked(items[displayFrom].queueIndex, items[to].queueIndex)
                    moved = true
                }
            } else {
                // Aleatorio: reordenar shuffleOrder sin re-mezclar.
                if (shuffleOrder.size != size) rebuildShuffleOrderLocked(cur)
                val posCur = shuffleOrder.indexOf(cur)
                if (posCur >= 0) {
                    val p1 = (posCur + displayFrom + 1) % size
                    val p2 = (posCur + displayFrom + displayDelta + 1) % size
                    if (p1 in shuffleOrder.indices && p2 in shuffleOrder.indices &&
                        shuffleOrder[p1] != cur && shuffleOrder[p2] != cur
                    ) {
                        val qi = shuffleOrder.removeAt(p1)
                        shuffleOrder.add(p2, qi)
                        moved = true
                    }
                }
            }
        }
        if (moved) notifyStateChanged()
        return moved
    }

    /** Variante interna de [moveQueueItem] ya dentro de synchronized(tracks). */
    private fun moveQueueItemLocked(fromIndex: Int, toIndex: Int) {
        if (fromIndex == toIndex) return
        if (fromIndex !in tracks.indices || toIndex !in tracks.indices) return
        if (fromIndex == targetIndex) return
        val t = tracks.removeAt(fromIndex)
        tracks.add(toIndex, t)
        if (targetIndex > fromIndex && targetIndex <= toIndex) {
            targetIndex--
        } else if (targetIndex < fromIndex && targetIndex >= toIndex) {
            targetIndex++
        }
        currentIndex = targetIndex
        if (shuffleEnabled) rebuildShuffleOrderLocked(targetIndex)
    }

    /**
     * Quita la pista [index] de la cola (botón [✕] en [Sig]). No se permite
     * quitar la pista actual. Con aleatorio activo ajusta shuffleOrder sin
     * re-mezclar. Devuelve true si se quitó.
     */
    fun removeQueueItem(index: Int): Boolean {
        synchronized(tracks) {
            if (index !in tracks.indices) return false
            if (index == targetIndex) return false
            tracks.removeAt(index)
            if (index < targetIndex) targetIndex--
            if (tracks.isEmpty()) {
                targetIndex = -1
                currentIndex = -1
            } else {
                currentIndex = targetIndex
            }
            if (shuffleEnabled) {
                val adjusted = ArrayList<Int>(shuffleOrder.size - 1)
                for (qi in shuffleOrder) {
                    when {
                        qi == index -> {}
                        qi > index -> adjusted.add(qi - 1)
                        else -> adjusted.add(qi)
                    }
                }
                shuffleOrder.clear()
                shuffleOrder.addAll(adjusted)
            }
        }
        notifyStateChanged()
        return true
    }

    /**
     * Inserta [track] JUSTO DESPUÉS de la actual ("Reproducir a continuación"
     * desde [/] o [Sig]). Con aleatorio activo se coloca tras la actual en
     * shuffleOrder. Devuelve true si se insertó.
     */
    fun insertNext(track: Track): Boolean {
        synchronized(tracks) {
            val existing = tracks.indexOfFirst { it.uri == track.uri }
            val idx = if (existing >= 0) {
                if (existing == targetIndex) return false // ya es la actual
                tracks.removeAt(existing)
                if (existing < targetIndex) targetIndex--
                targetIndex + 1
            } else {
                if (targetIndex in tracks.indices) targetIndex + 1 else 0
            }
            tracks.add(idx.coerceIn(0, tracks.size), track)
            if (shuffleEnabled) {
                // El orden aleatorio se re-enlaza (la actual primero) y la
                // pista insertada se coloca JUSTO detrás de la actual.
                rebuildShuffleOrderLocked(targetIndex)
                val newIdx = tracks.indexOfFirst { it.uri == track.uri }
                val posCur = shuffleOrder.indexOf(targetIndex)
                if (newIdx >= 0 && posCur >= 0) {
                    shuffleOrder.remove(newIdx)
                    shuffleOrder.add((posCur + 1).coerceAtMost(shuffleOrder.size), newIdx)
                }
            }
        }
        notifyStateChanged()
        return true
    }

    /**
     * Añade [track] al FINAL de la cola ("Añadir a la cola" desde [/]). Con
     * aleatorio activo se acrescenta a shuffleOrder sin re-mezclar lo demás.
     */
    fun addToQueue(track: Track) {
        synchronized(tracks) {
            tracks.add(track)
            if (shuffleEnabled) {
                if (shuffleOrder.size == tracks.size - 1) {
                    shuffleOrder.add(tracks.size - 1)
                } else {
                    rebuildShuffleOrderLocked(targetIndex)
                }
            }
        }
        notifyStateChanged()
    }

    /** Lista de próximas pistas SIN lock (uso interno dentro de synchronized). */
    private fun getUpcomingQueueLocked(): List<UpcomingItem> =
        buildUpcomingQueue()

    private fun buildUpcomingQueue(): List<UpcomingItem> {
        val size = tracks.size
        if (size == 0) return emptyList()
        val cur = targetIndex
        val out = ArrayList<UpcomingItem>()
        val hasCur = cur in 0 until size

        if (!hasCur) {
            if (shuffleEnabled) {
                if (shuffleOrder.size != size) rebuildShuffleOrderLocked(-1)
                for (qi in shuffleOrder) {
                    out.add(UpcomingItem(tracks[qi], if (loopMode != LoopMode.OFF) "LOOP" else "RND", qi))
                }
            } else {
                for (i in 0 until size) {
                    out.add(UpcomingItem(tracks[i], if (loopMode != LoopMode.OFF) "LOOP" else "SIG", i))
                }
            }
            return out
        }

        if (loopMode == LoopMode.ONE) {
            out.add(UpcomingItem(tracks[cur], "LOOP", cur))
            return out
        }

        if (shuffleEnabled) {
            if (shuffleOrder.size != size) rebuildShuffleOrderLocked(cur)
            val pos = shuffleOrder.indexOf(cur).let { if (it >= 0) it else 0 }
            for (k in 1 until size) {
                val qi = shuffleOrder[(pos + k) % size]
                out.add(UpcomingItem(tracks[qi], "RND", qi))
            }
            if (loopMode == LoopMode.ALL) {
                out.add(UpcomingItem(tracks[cur], "LOOP", cur))
            }
            return out
        }

        for (i in cur + 1 until size) {
            out.add(UpcomingItem(tracks[i], "SIG", i))
        }
        if (loopMode != LoopMode.OFF) {
            for (i in 0..cur) {
                out.add(UpcomingItem(tracks[i], "LOOP", i))
            }
        }
        return out
    }

    /** Arranca desde el primer elemento de la cola (aleatorio si está activo). */
    fun playFirst() {
        val size = queueSize()
        if (size == 0) return
        val first = synchronized(tracks) {
            if (!shuffleEnabled) {
                0
            } else {
                if (shuffleOrder.size != size) rebuildShuffleOrderLocked(targetIndex)
                shuffleOrder.firstOrNull() ?: 0
            }
        }
        startAt(first)
    }

    private fun startAt(index: Int) {
        val size = queueSize()
        if (index < 0 || index >= size) return
        autoFadeInArmed = false
        deferSessionOpenUntilPlay = false
        // Cambio de pista manual: cancela fade [Zzz] pendiente y la precarga
        // obsoleta (maybePreloadNext la rearma para la nueva siguiente).
        resetSleepFade()
        releasePreload()
        // epoch++ invalida los chunks PCM de la pista anterior (mismo mecanismo
        // que el auto-avance): el consumidor los descarta al cambiar de epoch.
        epoch++
        targetIndex = index
        currentIndex = index
        // Invalidar cualquier seek en vuelo de la pista anterior: aunque el
        // decoder termine seekToMs(), ya no publicará posición ni tocará la
        // cola de la pista nueva.
        synchronized(seekLock) {
            seekGeneration++
            seekRequestMs = -1L
            positionOverrideMs = -1L
            positionOverrideGen = -1L
        }
        backendFlushPending = false
        state = State.PLAYING
        ensureThreads()
        notifyStateChanged()
    }

    fun playPause() {
        if (usbSessionClosing) {
            // Pulsa Play/Pause mientras el writer cierra el backend USB: sólo
            // se cambia el estado (y si procede, se limpia el defer); al
            // terminar el cierre el writer crea la sesión nueva y la aplica
            // (pause/play) en su siguiente ciclo. Sin reaperturas solapadas.
            Log.i(TAG, "playPause durante cierre de sesión USB (state=$state); writer convergerá")
        }
        when (state) {
            State.PLAYING -> {
                state = State.PAUSED
                // Guarda la sesión al pausar (además del throttle de posición).
                saveResume(force = true)
                resetSleepFade()
            }
            State.IDLE -> {
                playFirst()
                return
            }
            else -> {
                deferSessionOpenUntilPlay = false
                state = State.PLAYING
                resetSleepFade()
                ensureThreads()
                pcmQueue.offer(seekWakeChunk)
            }
        }
        notifyStateChanged()
    }

    fun next() {
        val n = synchronized(tracks) { nextQueueIndexLocked(auto = false) }
        if (n != null) {
            startAt(n)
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
        val p = synchronized(tracks) { previousQueueIndexLocked() }
        if (p != null) startAt(p)
    }

    /**
     * Próximas pistas respetando aleatorio y bucle. Cada entrada lleva la
     * etiqueta que pinta la vista [Sig] ([RND] en aleatorio, [LOOP] al volver
     * al principio con bucle, [SIG] en orden normal).
     */
    fun getUpcomingQueue(): List<UpcomingItem> = synchronized(tracks) {
        buildUpcomingQueue()
    }

    private fun rebuildShuffleOrderLocked(current: Int) {
        shuffleOrder.clear()
        val size = tracks.size
        if (size == 0) return
        val rest = ArrayList<Int>(size)
        for (i in 0 until size) if (i != current) rest.add(i)
        rest.shuffle(Random(System.nanoTime() xor current.toLong()))
        if (current in 0 until size) shuffleOrder.add(current)
        shuffleOrder.addAll(rest)
    }

    /** Próximo índice de cola; auto=true respeta LOOP ONE. Devuelve null si no hay. */
    private fun nextQueueIndexLocked(auto: Boolean): Int? {
        val size = tracks.size
        if (size == 0) return null
        val cur = targetIndex
        if (auto && loopMode == LoopMode.ONE && cur in 0 until size) return cur
        if (shuffleEnabled) {
            if (shuffleOrder.size != size) rebuildShuffleOrderLocked(cur)
            val pos = shuffleOrder.indexOf(cur)
            if (pos < 0) return shuffleOrder.firstOrNull()
            if (pos + 1 < shuffleOrder.size) return shuffleOrder[pos + 1]
            return if (loopMode == LoopMode.ALL || (!auto && loopMode == LoopMode.ONE)) {
                shuffleOrder.firstOrNull()
            } else null
        }
        if (cur < 0) return 0
        if (cur + 1 < size) return cur + 1
        return if (loopMode == LoopMode.ALL || (!auto && loopMode == LoopMode.ONE)) 0 else null
    }

    private fun previousQueueIndexLocked(): Int? {
        val size = tracks.size
        if (size == 0) return null
        val cur = targetIndex
        if (shuffleEnabled) {
            if (shuffleOrder.size != size) rebuildShuffleOrderLocked(cur)
            val pos = shuffleOrder.indexOf(cur)
            if (pos > 0) return shuffleOrder[pos - 1]
            return if (loopMode != LoopMode.OFF) shuffleOrder.lastOrNull() else null
        }
        if (cur > 0) return cur - 1
        return if (loopMode != LoopMode.OFF) size - 1 else null
    }

    fun seekTo(ms: Long) {
        val target = ms.coerceAtLeast(0L)
        // Un seek cancela cualquier fade [Zzz] en vuelo (la posición cambia).
        resetSleepFade()
        val be = activeBackend
        // Generación nueva + petición atómica (no se pierde si el decoder
        // estaba tomando un seek anterior): invalida chunks viejos incluso si
        // llegan tarde a la cola y permite abortar una escritura en vuelo.
        // Para USB el flush nativo se marca DENTRO del lock antes de publicar
        // la nueva generación: ningún chunk de la posición nueva puede colarse
        // antes del flush ni ser descartado por él.
        synchronized(seekLock) {
            val next = seekGeneration + 1
            if (be is UsbDirectBackend) {
                // nativeFlush solo marca flags atómicos: no bloquea.
                try {
                    be.flushForSeek(next)
                } catch (_: Throwable) {
                }
            }
            seekGeneration = next
            seekRequestMs = target
            positionMs = target
        }
        pcmQueue.clear()
        if (be is UsbDirectBackend) {
            backendFlushPending = false
        } else {
            // AudioTrack/Android14: el writer (dueño del backend) hará flush
            // antes de volcar el siguiente chunk.
            backendFlushPending = true
        }
        notifyPosition()
        // Despierta al writer si estaba esperando cola vacía.
        pcmQueue.offer(seekWakeChunk)
    }

    fun stopPlayback() {
        state = State.STOPPED
        autoFadeInArmed = false
        deferSessionOpenUntilPlay = false
        sleepPauseAtTrackEnd = false
        resetSleepFade()
        releasePreload()
        epoch++
        targetIndex = -1
        currentIndex = -1
        currentTrack = null
        currentFormat = null
        currentSourceFormat = null
        activeBackend = null
        positionMs = 0L
        durationMs = 0L
        synchronized(seekLock) {
            seekGeneration++
            seekRequestMs = -1L
            positionOverrideMs = -1L
            positionOverrideGen = -1L
        }
        backendFlushPending = false
        notifyStateChanged()
        // ToffWriter cierra la sesión y vacía la cola en su próximo ciclo.
    }

    fun release() {
        stopRequested = true
        state = State.STOPPED
        releasePreload()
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
        var fadeInEndMs = 0L

        while (!stopRequested) {
            try {
                val desired = targetIndex
                val needNew = current == null ||
                    current!!.epoch != epoch ||
                    current!!.track !== trackAt(desired)

                if (needNew) {
                    val openEpoch = epoch
                    val wantAutoFadeIn = autoFadeInArmed
                    autoFadeInArmed = false
                    val old = current
                    val deferOpen = state == State.PAUSED && deferSessionOpenUntilPlay
                    val newTrack = if (state != State.STOPPED && state != State.IDLE &&
                        !deferOpen && desired >= 0
                    ) trackAt(desired) else null
                    var newSession: Session? = null
                    // Reutiliza el backend USB abierto si el DAC sigue conectado
                    // y la nueva pista conserva sampleRate/canales/altSetting
                    // (p. ej. 24-bit -> 16-bit): solo flush suave del ring.
                    if (old != null && newTrack != null) {
                        val usb = old.backend as? UsbDirectBackend
                        if (usb != null && usb.isSessionActive()) {
                            newSession = createReusedUsbSession(openEpoch, newTrack, usb)
                        }
                    }
                    if (newSession == null) {
                        // Cierra la sesión anterior (backend es de este hilo; el
                        // decoder lo libera ToffDecoder al ver el cambio de sesión).
                        if (old != null) {
                            // Marca la ventana de cierre: toggles de [BP] o pulsos
                            // de Play durante el release/re-acople USB quedan
                            // registrados y el writer converge (ver usbSessionClosing).
                            usbSessionClosing = true
                            try {
                                closeBackendQuietly(old.backend)
                            } finally {
                                usbSessionClosing = false
                            }
                            current = null
                            session = null
                            pcmQueue.clear()
                        }
                        backendFlushPending = false
                        // Notifica recién ahora que el cierre terminó: cubre el
                        // old != null habitual y el flag delegado por
                        // setBitPerfectEnabled(false) (pausa con writer entre
                        // ciclos: old == null pero el PAUSED aún no se notificó).
                        val notifyAfterClose = old != null || stateNotifyPendingAfterUsbClose
                        stateNotifyPendingAfterUsbClose = false
                        if (state == State.STOPPED || state == State.IDLE || desired < 0 ||
                            (state == State.PAUSED && deferSessionOpenUntilPlay)
                        ) {
                            if (notifyAfterClose) notifyStateChanged()
                            sleepQuiet(50)
                            continue
                        }
                        val track = trackAt(desired)
                        if (track == null) {
                            sleepQuiet(50)
                            continue
                        }
                        newSession = createSession(openEpoch, track)
                        if (openEpoch != epoch || stopRequested) {
                            newSession?.let {
                                closeBackendQuietly(it.backend)
                                releaseDecoderQuietly(it.decoder)
                            }
                            continue
                        }
                    } else {
                        // Sesión USB reutilizada: descarta audio viejo (cola +
                        // ring ya flusheado por createReusedUsbSession).
                        pcmQueue.clear()
                        backendFlushPending = false
                    }
                    if (newSession == null) {
                        val name = trackAt(desired)?.displayName ?: "pista"
                        handleTrackError("No se pudo abrir: $name")
                        sleepQuiet(300)
                        continue
                    }
                    current = newSession
                    fadeInEndMs = if (wantAutoFadeIn && crossfadeAllowedFor(newSession)) {
                        crossfadeDurationMs.toLong()
                    } else {
                        0L
                    }
                    // Reset de estado de pista ANTES de publicar (orden de
                    // escritura volatile: el decoder nunca ve eosPending viejo).
                    eosPending = false
                    decodeErrorMessage = null
                    currentFormat = newSession.format
                    currentSourceFormat = newSession.sourceFormat
                    activeBackend = newSession.backend
                    currentTrack = newSession.track
                    durationMs = newSession.track.durationMs.coerceAtLeast(0L)
                    // Con seek pendiente (reapertura por [BP] o permiso USB),
                    // conserva positionMs en lugar de reiniciarlo a 0:00.
                    val preservePos = synchronized(seekLock) { seekRequestMs >= 0L }
                    if (!preservePos) positionMs = 0L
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

                // Seek aplicado por el decoder → adoptar posición (solo si
                // corresponde a la generación vigente; un seek más nuevo manda).
                synchronized(seekLock) {
                    val overrideMs = positionOverrideMs
                    if (overrideMs >= 0L) {
                        if (positionOverrideGen == seekGeneration) positionMs = overrideMs
                        positionOverrideMs = -1L
                        positionOverrideGen = -1L
                    }
                }

                val chunk = pcmQueue.poll(100, TimeUnit.MILLISECONDS)
                if (backendFlushPending) {
                    backendFlushPending = false
                    try {
                        s.backend.flush()
                    } catch (_: Throwable) {
                    }
                }
                if (chunk != null) {
                    if (chunk.epoch == s.epoch && chunk.seekGen == seekGeneration) {
                        val bytesPerSec = s.format.bytesPerFrame.toLong() * s.format.framesPerSecond
                        // Crossfade: sólo toca el PCM si el backend lo permite
                        // (USB Direct queda intacto salvo crossfadeAllowOnUsb).
                        if (crossfadeAllowedFor(s)) {
                            applyCrossfadeGainIfNeeded(
                                chunk.data, chunk.size, s.format,
                                positionMs, s.track.durationMs, fadeInEndMs
                            )
                        }
                        // ReplayGain: sólo con [BP] OFF (con [BP] ON se ignora
                        // por completo para preservar el bit-perfect). Nunca se
                        // aplica sobre USB Direct.
                        if (replayGainEnabled && !bitPerfectEnabled &&
                            s.backend.mode != OutputMode.USB_BIT_PERFECT
                        ) {
                            val rg = replayGainCache[s.track.uri.toString()]
                            if (rg != null && rg < 0.999f) {
                                applyScalarGain(chunk.data, chunk.size, s.format, rg.toDouble())
                            }
                        }
                        // [Zzz] fade-out software ([BP] OFF; USB Direct intacto).
                        if (sleepFadeDurationMs > 0L &&
                            s.backend.mode != OutputMode.USB_BIT_PERFECT
                        ) {
                            applySleepFadeGain(chunk.data, chunk.size, s.format)
                        }
                        var writeOk = false
                        var writeFailed = false
                        var timeoutRetries = 0
                        while (true) {
                            if (isStaleWriteSession(s)) {
                                Log.d(
                                    TAG,
                                    "write descartado (sesión obsoleta/cambio): " +
                                        "epoch=${s.epoch}/$epoch target=$targetIndex/" +
                                        "$currentIndex state=$state"
                                )
                                break
                            }
                            if (chunk.seekGen != seekGeneration) {
                                Log.d(TAG, "chunk descartado (seek más reciente)")
                                break
                            }
                            val ok = if (s.backend is UsbDirectBackend) {
                                s.backend.writeForSeekGeneration(
                                    chunk.data, chunk.size, chunk.seekGen
                                )
                            } else {
                                s.backend.write(chunk.data, chunk.size)
                            }
                            if (ok) {
                                writeOk = true
                                if (timeoutRetries > 0) {
                                    Log.d(TAG, "write DAC recuperado tras $timeoutRetries timeout(s)")
                                }
                                break
                            }
                            // Un seek pudo abortar el write con flush nativo:
                            // es un chunk viejo, no un error del DAC.
                            if (chunk.seekGen != seekGeneration) {
                                Log.d(TAG, "write abortado por seek; chunk descartado")
                                break
                            }
                            val usbErr = (s.backend as? UsbDirectBackend)
                                ?.lastError?.takeIf { it.isNotBlank() }
                            if (isStaleWriteSession(s)) {
                                Log.d(
                                    TAG,
                                    "write falló durante transición/cierre; se descarta " +
                                        "(epoch=${s.epoch}/$epoch target=$targetIndex/" +
                                        "$currentIndex state=$state usbErr=${usbErr ?: "—"})"
                                )
                                break
                            }
                            val transientTimeout = usbErr?.contains("timeout", ignoreCase = true) == true
                            if (transientTimeout && timeoutRetries < MAX_WRITE_TIMEOUT_RETRIES) {
                                timeoutRetries++
                                Log.w(
                                    TAG,
                                    "write timeout transitorio (reintento $timeoutRetries/" +
                                        "$MAX_WRITE_TIMEOUT_RETRIES) pista=${s.track.displayName} " +
                                        "usbErr=$usbErr"
                                )
                                sleepQuiet(50)
                                continue
                            }
                            val closingErr = usbErr?.contains("sin handle", ignoreCase = true) == true ||
                                usbErr?.contains("interrumpido", ignoreCase = true) == true
                            if (closingErr) {
                                Log.w(
                                    TAG,
                                    "write falló por cierre/interrupción del backend " +
                                        "(sesión aún vigente): pista=${s.track.displayName} " +
                                        "usbErr=$usbErr"
                                )
                            }
                            val msg = if (usbErr != null) {
                                "Error de escritura al DAC: $usbErr"
                            } else {
                                "Error de escritura al DAC"
                            }
                            Log.w(
                                TAG,
                                "write DAC falló definitivamente (closing=$closingErr " +
                                    "timeout=$transientTimeout retries=$timeoutRetries) " +
                                    "pista=${s.track.displayName} usbErr=${usbErr ?: "—"} msg=$msg"
                            )
                            handleTrackError(msg)
                            writeFailed = true
                            break
                        }
                        if (writeFailed) continue
                        if (writeOk && bytesPerSec > 0) {
                            synchronized(seekLock) {
                                if (chunk.seekGen == seekGeneration) {
                                    positionMs += chunk.size.toLong() * 1000L / bytesPerSec
                                }
                            }
                        }
                    }
                    // chunk.epoch/seekGen obsoleto → se descarta.
                } else if (eosPending && seekRequestMs < 0L) {
                    onTrackFinished()
                }
                // Cola vacía sin EOS: el decoder va por detrás; el buffer de
                // hardware absorbe. Simplemente reintentamos.

                // --- [Zzz]: arma el fade de "Fin de pista" y pausa al concluir
                // el fade software (el fin REAL de la pista lo vigila
                // onTrackFinished, no un CountDownTimer fijo).
                maybeSleepTrackEndFade(s)
                if (sleepFadeDurationMs > 0L &&
                    SystemClock.elapsedRealtime() - sleepFadeStartWallMs >= sleepFadeDurationMs
                ) {
                    resetSleepFade()
                    if (state == State.PLAYING) {
                        state = State.PAUSED
                        saveResume(force = true)
                        notifyStateChanged()
                    }
                }
                // --- Gapless: precarga la siguiente FLAC cuando faltan ~4 s ---
                maybePreloadNext()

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

    /**
     * ¿Se puede aplicar crossfade sobre la sesión [s]? En USB Direct
     * (bit-perfect) nunca se toca el PCM salvo permiso explícito.
     */
    private fun crossfadeAllowedFor(s: Session): Boolean {
        if (!crossfadeEnabled || crossfadeDurationMs <= 0) return false
        if (s.backend.mode == OutputMode.USB_BIT_PERFECT && !crossfadeAllowOnUsb) return false
        return true
    }

    /**
     * Aplica in-place una rampa cosine de salida (últimos [crossfadeDurationMs]
     * de la pista) y/o de entrada (primeros [crossfadeDurationMs] de la pista
     * entrante) sobre PCM 16/24/32-bit (y float/8-bit por completitud).
     * No satura: la ganancia está acotada a [0, 1].
     */
    private fun applyCrossfadeGainIfNeeded(
        pcm: ByteArray,
        size: Int,
        format: PcmFormat,
        startPosMs: Long,
        trackDurationMs: Long,
        fadeInEndMs: Long
    ) {
        if (size <= 0) return
        val duration = crossfadeDurationMs.toLong()
        if (duration <= 0L) return
        val sampleRate = format.sampleRate
        val channels = format.channelCount
        val bytesPerSample = when (format.pcmEncoding) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            AudioFormat.ENCODING_PCM_32BIT -> 4
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> return
        }
        if (sampleRate <= 0 || channels <= 0) return
        val frameBytes = bytesPerSample * channels
        val frames = size / frameBytes
        if (frames <= 0) return

        val fadeOutStartMs = if (trackDurationMs > duration * 2L) {
            trackDurationMs - duration
        } else {
            -1L
        }
        val chunkEndMs = startPosMs + frames * 1000.0 / sampleRate
        val hasFadeIn = fadeInEndMs > 0L && startPosMs < fadeInEndMs
        val hasFadeOut = fadeOutStartMs >= 0L && chunkEndMs >= fadeOutStartMs
        if (!hasFadeIn && !hasFadeOut) return

        val frameMs = 1000.0 / sampleRate.toDouble()
        val fadeOutStart = fadeOutStartMs.toDouble()
        val fadeOutSpan = if (hasFadeOut) {
            (trackDurationMs - fadeOutStartMs).toDouble().coerceAtLeast(1.0)
        } else {
            1.0
        }
        val fadeInSpan = if (hasFadeIn) fadeInEndMs.toDouble().coerceAtLeast(1.0) else 1.0

        fun gainAt(posMs: Double): Double {
            var gain = 1.0
            if (hasFadeOut && posMs >= fadeOutStart) {
                val t = ((posMs - fadeOutStart) / fadeOutSpan).coerceIn(0.0, 1.0)
                gain *= 0.5 * (1.0 + cos(PI * t))
            }
            if (hasFadeIn && posMs < fadeInEndMs.toDouble()) {
                val t = (posMs / fadeInSpan).coerceIn(0.0, 1.0)
                gain *= 0.5 * (1.0 - cos(PI * t))
            }
            return gain.coerceIn(0.0, 1.0)
        }

        val bb = ByteBuffer.wrap(pcm, 0, size).order(ByteOrder.LITTLE_ENDIAN)
        var posMs = startPosMs.toDouble()
        var frameOffset = 0

        when (format.pcmEncoding) {
            AudioFormat.ENCODING_PCM_16BIT -> {
                for (f in 0 until frames) {
                    val g = gainAt(posMs)
                    if (g < 0.9999999) {
                        for (c in 0 until channels) {
                            val off = frameOffset + c * 2
                            val v = bb.getShort(off).toDouble() * g
                            val s = v.roundToInt().coerceIn(-32768, 32767)
                            bb.putShort(off, s.toShort())
                        }
                    }
                    frameOffset += frameBytes
                    posMs += frameMs
                }
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                for (f in 0 until frames) {
                    val g = gainAt(posMs)
                    if (g < 0.9999999) {
                        for (c in 0 until channels) {
                            val off = frameOffset + c * 3
                            val b0 = pcm[off].toInt() and 0xFF
                            val b1 = pcm[off + 1].toInt() and 0xFF
                            val b2 = pcm[off + 2].toInt() and 0xFF
                            var v = b0 or (b1 shl 8) or (b2 shl 16)
                            if (v and 0x800000 != 0) v = v or -0x1000000
                            val s = (v.toDouble() * g).roundToInt()
                                .coerceIn(-8388608, 8388607)
                            pcm[off] = (s and 0xFF).toByte()
                            pcm[off + 1] = ((s shr 8) and 0xFF).toByte()
                            pcm[off + 2] = ((s shr 16) and 0xFF).toByte()
                        }
                    }
                    frameOffset += frameBytes
                    posMs += frameMs
                }
            }
            AudioFormat.ENCODING_PCM_32BIT -> {
                for (f in 0 until frames) {
                    val g = gainAt(posMs)
                    if (g < 0.9999999) {
                        for (c in 0 until channels) {
                            val off = frameOffset + c * 4
                            val v = bb.getInt(off).toDouble() * g
                            val s = v.roundToLong()
                                .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                                .toInt()
                            bb.putInt(off, s)
                        }
                    }
                    frameOffset += frameBytes
                    posMs += frameMs
                }
            }
            AudioFormat.ENCODING_PCM_FLOAT -> {
                for (f in 0 until frames) {
                    val g = gainAt(posMs)
                    if (g < 0.9999999) {
                        for (c in 0 until channels) {
                            val off = frameOffset + c * 4
                            bb.putFloat(off, bb.getFloat(off) * g.toFloat())
                        }
                    }
                    frameOffset += frameBytes
                    posMs += frameMs
                }
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                for (f in 0 until frames) {
                    val g = gainAt(posMs)
                    if (g < 0.9999999) {
                        for (c in 0 until channels) {
                            val off = frameOffset + c
                            val v = ((pcm[off].toInt() and 0xFF) - 128).toDouble() * g
                            val s = v.roundToInt().coerceIn(-128, 127) + 128
                            pcm[off] = s.toByte()
                        }
                    }
                    frameOffset += frameBytes
                    posMs += frameMs
                }
            }
        }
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
                val req = takeSeekRequest()
                if (req != null) {
                    val seek = req.first
                    val genAtSeek = req.second
                    if (s.decoder.seekToMs(seek)) {
                        var notify = false
                        synchronized(seekLock) {
                            // Solo publica/limpia si no llegó un seek más nuevo
                            // (ni un cambio de pista) mientras se ejecutaba.
                            if (seekGeneration == genAtSeek) {
                                pcmQueue.clear()
                                eosPending = false
                                positionOverrideGen = genAtSeek
                                positionOverrideMs = seek
                                positionMs = seek
                                notify = true
                            }
                        }
                        if (notify) {
                            // Notifica la nueva posición de inmediato (sin
                            // esperar al throttle de 500 ms del writer).
                            notifyPosition()
                        }
                    }
                    continue
                }

                if (eosPending) {
                    sleepQuiet(30)
                    continue
                }

                val genBeforeDecode = seekGeneration
                val n = try {
                    s.decoder.decodeNext(buf)
                } catch (_: Throwable) {
                    -2
                }
                when {
                    n > 0 -> {
                        val chunk = Chunk(s.epoch, buf.copyOf(n), n, genBeforeDecode)
                        // Si llegó un seek durante decodeNext(), este PCM es de
                        // la posición vieja: se descarta (la petición de seek se
                        // aplica en la siguiente iteración del bucle).
                        if (chunk.seekGen != seekGeneration || seekRequestMs >= 0L) {
                            continue
                        }
                        // Backpressure: si la cola está llena (writer por detrás),
                        // Esperar hueco SIN descartar (descartar causaría glitches).
                        // Solo se abandona si la sesión muere, se pide stop o hay
                        // un seek más nuevo (pcmQueue.clear() despierta el offer).
                        while (!pcmQueue.offer(chunk, 100, TimeUnit.MILLISECONDS)) {
                            if (session !== s || s.epoch != epoch || stopRequested ||
                                seekRequestMs >= 0L || chunk.seekGen != seekGeneration
                            ) break
                        }
                        // Si la sesión murió o llegó un seek, el chunk viejo se descarta.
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

    /**
     * Intenta crear la sesión reutilizando [usb] ya abierto (mismo sampleRate,
     * canales y alternate setting elegido: p. ej. FLAC 24-bit → 16-bit en un
     * DAC que comparte alt/subslot). Hace flush del ring en vez de
     * nativeStop/close/open/nativeStart. Devuelve null si no es reutilizable
     * (el llamador cerrará y reabrirá de forma normal).
     */
    private fun createReusedUsbSession(
        sessionEpoch: Int,
        track: Track,
        usb: UsbDirectBackend
    ): Session? {
        // Con [BP] desactivado no se reutiliza nunca el DAC USB: el writer
        // cierra la sesión anterior y createSession() abre AudioTrack.
        if (!bitPerfectEnabled) return null
        if (!FlacNativeDecoder.nativeAvailable) return null
        // Gapless: reutiliza el decodificador precargado (~4 s antes) si
        // coincide con la pista; si no, prepare() normal.
        val preloaded = takePreloadedDecoder(track)
        val fn = preloaded ?: FlacNativeDecoder()
        var keep = false
        try {
            val ready = preloaded != null ||
                (fn.prepare(context, track.uri) && fn.awaitFormat())
            if (ready) {
                val fmt = fn.format
                if (fmt != null) {
                    val bitDepth = fn.sourceFormat?.bitsPerSample ?: fmt.bitsPerSample
                    if (usb.canReuseFor(fmt, bitDepth)) {
                        usb.sourceBitDepth = bitDepth
                        // Flush suave del ring (descarta la pista anterior con
                        // mini fade-out y deja ganancia 0) y reaplica el volumen
                        // HW actual; nativeSetVolume reactiva el fade-in.
                        usb.flush()
                        usb.setVolume(hardwareVolumePercent)
                        keep = true
                        return Session(sessionEpoch, track, fn, usb, fmt, fn.sourceFormat)
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            if (!keep) {
                try {
                    fn.release()
                } catch (_: Throwable) {
                }
            }
        }
        return null
    }

    private fun createSession(sessionEpoch: Int, track: Track): Session? {
        // --- Ruta USB Direct bit-perfect (sólo FLAC vía dr_flac, PCM int32) ---
        // dr_flac entrega cada muestra int32 left-aligned (24/32-bit reales, sin
        // truncar) que UsbDirectBackend empaqueta al formato exacto del DAC. Si
        // falta el DAC, el permiso, la librería nativa o la pista no es FLAC, se
        // cae limpiamente a la ruta MediaCodec de abajo. Con [BP] desactivado
        // (bitPerfectEnabled == false) esta ruta se omite por completo.
        if (bitPerfectEnabled && FlacNativeDecoder.nativeAvailable) {
            val usb = UsbDirectBackend(context)
            if (usb.isAvailable()) {
                // Gapless: adopta el decodificador precargado si coincide.
                val preloaded = takePreloadedDecoder(track)
                val fn = preloaded ?: FlacNativeDecoder()
                if (preloaded != null ||
                    (fn.prepare(context, track.uri) && fn.awaitFormat())
                ) {
                    val fmt = fn.format
                    if (fmt != null) {
                        usb.sourceBitDepth = fn.sourceFormat?.bitsPerSample ?: fmt.bitsPerSample
                        usb.volumePercent = hardwareVolumePercent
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
        // Si acabamos de liberar UsbDirectBackend (USBDEVFS_CONNECT), esperar
        // brevemente a que AudioFlinger vuelva a exponer el DAC USB (y, con
        // [BP] OFF, al enfriamiento de ~2.1 s del HAL MediaTek) para no
        // arrancar AudioTrack por el altavoz/silencio si el usuario pulsa
        // Play enseguida. Esta es la ÚNICA ruta de writerLoop hacia
        // AudioBackendSelector.select/AudioTrackBackend.open: toda reapertura
        // en AudioTrack tras un cierre USB reciente pasa por aquí antes de
        // construir/iniciar el AudioTrackBackend.
        waitBrieflyForReattachedUsbAudio(sessionEpoch)
        if (sessionEpoch != epoch || stopRequested) {
            dec.release()
            return null
        }
        // Selección de backend en tiempo de ejecución, con fallback. Con [BP]
        // desactivado el selector omite Android14BitPerfect y usa AudioTrack.
        var be = AudioBackendSelector.select(context, bitPerfectEnabled)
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

    /**
     * Tras cerrar UsbDirectBackend y re-acoplar snd-usb-audio con
     * USBDEVFS_CONNECT, AudioFlinger/AudioService puede tardar cientos de ms
     * (a veces >1 s) en volver a listar el DAC en AudioManager. Si
     * AudioTrackBackend abre antes, no encuentra el DAC (o encuentra uno
     * obsoleto) y "reproduce" en el silencio — el bug del 2o ciclo
     * [BP] ON->OFF en LUXOR.
     *
     * Sólo espera si: (a) hubo liberación/re-acople reciente
     * (lastReleaseElapsedMs, marcado justo al terminar release + re-acople),
     * (b) el DAC sigue presente en UsbManager (si el usuario lo desconectó,
     * no se bloquea) y (c) la sesión/epoch sigue vigente y se reproduce:
     * cancelación inmediata si openEpoch != epoch || stopRequested ||
     * state != PLAYING.
     *
     * Doble criterio de fin de espera:
     *  1. Re-enumeración: UsbAudioDevices.findUsbOutput(context) != null
     *     (tope 1800 ms; antes AudioTrack abría sin dispositivo USB porque
     *     AudioService aún no terminaba "listAudioPorts"). Mientras
     *     UsbDirectBackend era dueño del DAC, snd-usb-audio estaba desacoplado
     *     y el DAC NO figuraba en AudioManager.getDevices: cualquier salida
     *     USB que aparezca ahora es una enumeración nueva, no obsoleta.
     *  2. Enfriamiento del HAL MediaTek: con [BP] desactivado
     *     (bitPerfectEnabled == false) se exigen >= 2800 ms desde
     *     lastReleaseElapsedMs. El HAL sólo destruye un
     *     AudioALSAPlaybackHandlerUsb zombi (flag 4, mPcm == NULL, "proxy_
     *     prepare fail, ret -22") en su standby(), ~2.1 s después del último
     *     sonido; si AudioTrack (flag 8) reutiliza ese handler antes (ej. a
     *     los 1.77 s del 2o ciclo), el silencio es permanente (~178 "write(),
     *     mPcm is NULL!" por segundo).
     */
    private fun waitBrieflyForReattachedUsbAudio(openEpoch: Int) {
        val releasedAt = UsbDirectBackend.lastReleaseElapsedMs
        if (releasedAt <= 0L) return
        val usbMgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager
        if (UsbDirectBackend.findAudioDevice(usbMgr) == null) {
            Log.i(TAG, "USB: re-acople reciente pero DAC ausente en UsbManager (¿desconectado?) — sin espera")
            return
        }
        val enumTimeoutMs = 1800L
        // Con [BP] OFF el próximo AudioTrack debe esperar al standby del HAL
        // (~2.1 s) para no reutilizar el handler USB zombi; con [BP] ON el
        // cooldown es 0 (la ruta bit-perfect se reabre por sí misma, sin
        // AudioTrack por encima del handler zombi).
        val halCooldownMs = if (!bitPerfectEnabled) 2800L else 0L
        val startedAt = SystemClock.elapsedRealtime()
        var usbSeen: AudioDeviceInfo? = null
        var cooldownAnnounced = false
        while (openEpoch == epoch && !stopRequested && state == State.PLAYING) {
            val sinceRelease = SystemClock.elapsedRealtime() - releasedAt
            if (sinceRelease < 0L) break // reloj inesperado: no bloquear
            if (usbSeen == null) {
                usbSeen = UsbAudioDevices.findUsbOutput(context)
            }
            val cooldownDone = sinceRelease >= halCooldownMs
            val enumDone = usbSeen != null || sinceRelease >= enumTimeoutMs
            if (cooldownDone && enumDone) break
            if (!cooldownDone && !cooldownAnnounced) {
                cooldownAnnounced = true
                Log.i(
                    TAG,
                    "USB: [BP] OFF — esperando enfriamiento del HAL MediaTek " +
                        "(standby ~2.1 s; faltan ${halCooldownMs - sinceRelease} ms de " +
                        "$halCooldownMs ms) antes de abrir AudioTrack"
                )
            }
            sleepQuiet(50)
        }
        val waitedMs = SystemClock.elapsedRealtime() - startedAt
        if (waitedMs > 0L) {
            Log.i(
                TAG,
                "USB: espera post-re-acople ${waitedMs} ms (DAC re-enumerado=" +
                    "${usbSeen != null}, cooldown HAL=${halCooldownMs} ms, " +
                    "[BP]=$bitPerfectEnabled)"
            )
        }
        if (usbSeen != null) {
            Log.i(
                TAG,
                "USB: DAC re-enumerado por AudioService " +
                    "(id=${usbSeen.id} type=${usbSeen.type} product=${usbSeen.productName})"
            )
        } else if (openEpoch == epoch && !stopRequested && state == State.PLAYING) {
            Log.w(
                TAG,
                "USB: timeout ${enumTimeoutMs}ms esperando re-enumeración del DAC; AudioTrack " +
                    "podría abrir sin dispositivo USB (salida del sistema / silencio en el DAC)"
            )
        }
    }

    private fun onTrackFinished() {
        // [Zzz] "Fin de pista": pausa en el fin REAL de la pista actual (el
        // fade-out ya se armó en los últimos SLEEP_FADE_MS por
        // maybeSleepTrackEndFade). Consume la bandera y no avanza.
        if (sleepPauseAtTrackEnd) {
            sleepPauseAtTrackEnd = false
            resetSleepFade()
            state = State.PAUSED
            saveResume(force = true)
            notifyStateChanged()
            return
        }
        pcmQueue.clear()
        val n = synchronized(tracks) { nextQueueIndexLocked(auto = true) }
        if (n != null && n in 0 until queueSize()) {
            // Auto-avance: libera el decoder (session=null) pero deja el
            // backend abierto; si es USB compatible el writer reutilizará la
            // sesión con solo un flush suave en vez de cerrar/reabrir el DAC.
            session = null
            targetIndex = n
            currentIndex = n
            autoFadeInArmed = true
            epoch++
            // state sigue PLAYING: el writer creará la siguiente sesión
            // (o la misma pista otra vez en LOOP ONE).
        } else {
            autoFadeInArmed = false
            closeBackendQuietly(session?.backend)
            session = null
            state = State.STOPPED
            notifyStateChanged()
            notifyQueueEnded()
        }
    }

    private fun handleTrackError(message: String) {
        consecutiveErrors++
        autoFadeInArmed = false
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

    private fun takeSeekRequest(): Pair<Long, Long>? = synchronized(seekLock) {
        val ms = seekRequestMs
        if (ms < 0L) {
            null
        } else {
            seekRequestMs = -1L
            ms to seekGeneration
        }
    }

    private fun trackAt(i: Int): Track? = synchronized(tracks) { tracks.getOrNull(i) }

    /** Un fallo de write() con la sesión ya cambiada/parada no es un error real. */
    private fun isStaleWriteSession(s: Session): Boolean {
        return s.epoch != epoch ||
            targetIndex != currentIndex ||
            state != State.PLAYING ||
            session !== s ||
            stopRequested
    }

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
        saveResume(force = true)
        loadReplayGainAsync()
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
        // Guardado throttleado (>= 4 s): notifyPosition se llama cada ~500 ms
        // desde writerLoop y no debe escribir prefs en cada tick.
        saveResume()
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
