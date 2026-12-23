package com.amlouwu7.toff

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.amlouwu7.toff.library.LibraryRepository
import com.amlouwu7.toff.library.MediaStoreAudioWriter
import com.amlouwu7.toff.tidal.TidalApiClient
import com.amlouwu7.toff.tidal.TidalAuthManager
import com.amlouwu7.toff.tidal.TidalDownloadGuard
import com.amlouwu7.toff.tidal.TidalDownloader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Servicio foreground (tipo dataSync) para descargas TIDAL.
 *
 * Mueve la ejecución de los lotes/pistas individuales fuera de MainActivity
 * para que las descargas de playlist NO se corten al mandar la app a
 * segundo plano:
 *  - Foreground service persistente con notificación de progreso propia.
 *  - PARTIAL_WAKE_LOCK + WifiManager.WifiLock mientras haya descargas
 *    activas (liberados siempre en finally / onDestroy).
 *  - Workers acotados a 1..3 hilos con prioridad NORMAL (no se usa
 *    THREAD_PRIORITY_BACKGROUND, que frena excesivamente el throughput).
 *  - Progreso reportado a la UI vía [progressListener] (hilo principal) y
 *    reflejado en la notificación.
 */
class TidalDownloadService : Service() {

    /** Snapshot de una descarga activa en paralelo (barras de la UI). */
    data class ActiveSlotSnapshot(
        val title: String,
        val phase: String,
        val percent: Int,
        val bytesDone: Long,
        val bytesTotal: Long
    )

    /**
     * Progreso entregado a la UI. Siempre despachado en el hilo principal.
     * [finalMessage] sólo lo trae el snapshot final de una descarga
     * individual (mensaje exacto del [TidalDownloader.Result]).
     */
    data class ProgressSnapshot(
        val summary: String,
        val logText: String,
        val batchPermille: Int,
        val active: List<ActiveSlotSnapshot>,
        val finished: Boolean,
        val okCount: Int,
        val finalMessage: String? = null
    )

    companion object {
        private const val TAG = "TidalDownloadService"
        private const val CHANNEL_ID = "toff_tidal_dl"
        private const val NOTIF_ID = 1303
        private const val MAX_BATCH_LOG_LINES = 12
        private const val ACTION_BATCH = "com.amlouwu7.toff.tidal.ACTION_BATCH"
        private const val ACTION_TRACK = "com.amlouwu7.toff.tidal.ACTION_TRACK"

        // Payload entre MainActivity (UI) y este servicio (mismo proceso).
        @Volatile private var pendingBatch: List<TidalApiClient.SearchResult>? = null
        @Volatile private var pendingTrack: TidalApiClient.SearchResult? = null
        @Volatile private var pendingQuality: String = TidalDownloader.Q_LOSSLESS

        @Volatile private var jobRunning = false

        /**
         * Listener de progreso que registra MainActivity; se invoca en el
         * hilo principal. Null cuando no hay UI suscrita (el servicio sigue
         * descargando y mostrando su propia notificación).
         */
        @Volatile
        var progressListener: ((ProgressSnapshot) -> Unit)? = null

        val isBusy: Boolean get() = jobRunning

        /** Encola un lote completo. false si ya hay un trabajo en curso. */
        fun startBatch(
            context: Context,
            results: List<TidalApiClient.SearchResult>,
            quality: String
        ): Boolean {
            if (jobRunning || results.isEmpty()) return false
            pendingBatch = results.toList()
            pendingTrack = null
            pendingQuality = quality
            jobRunning = true
            ContextCompat.startForegroundService(
                context,
                Intent(context, TidalDownloadService::class.java).setAction(ACTION_BATCH)
            )
            return true
        }

        /** Encola una pista individual. false si ya hay un trabajo en curso. */
        fun startTrack(
            context: Context,
            result: TidalApiClient.SearchResult,
            quality: String
        ): Boolean {
            if (jobRunning) return false
            pendingBatch = null
            pendingTrack = result
            pendingQuality = quality
            jobRunning = true
            ContextCompat.startForegroundService(
                context,
                Intent(context, TidalDownloadService::class.java).setAction(ACTION_TRACK)
            )
            return true
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private lateinit var auth: TidalAuthManager
    private lateinit var api: TidalApiClient
    private lateinit var downloader: TidalDownloader

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        auth = TidalAuthManager(this)
        api = TidalApiClient()
        downloader = TidalDownloader(this, auth, api)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Foreground inmediato (obligatorio al usar startForegroundService).
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else 0
        ServiceCompat.startForeground(
            this,
            NOTIF_ID,
            buildNotification("Descargando TIDAL", "Iniciando…", 0),
            fgType
        )
        when (intent?.action) {
            ACTION_BATCH -> {
                val batch = pendingBatch
                pendingBatch = null
                if (batch != null) runBatchJob(batch, pendingQuality)
            }
            ACTION_TRACK -> {
                val track = pendingTrack
                pendingTrack = null
                if (track != null) runTrackJob(track, pendingQuality)
            }
        }
        return START_NOT_STICKY
    }

    // ================= Lote =================

    private fun runBatchJob(batch: List<TidalApiClient.SearchResult>, quality: String) {
        Thread({
            var executor: ExecutorService? = null
            try {
                acquireLocks()
                updateNotification("Descargando TIDAL ($quality)", "Preparando ${batch.size} pistas…", 0)
                if (!TidalDownloadGuard.beginExclusive()) {
                    publish(
                        ProgressSnapshot(
                            summary = "Ya hay una descarga en curso",
                            logText = "", batchPermille = 0,
                            active = emptyList(), finished = true, okCount = 0
                        )
                    )
                    return@Thread
                }
                try {
                    val safTree = safTreeUri()
                    val concurrency = computeDownloadConcurrency()
                    // Biblioteca actual para deduplicar (fuente fresca, no la
                    // lista en RAM de la UI que puede estar desactualizada).
                    val libraryKeys = HashSet<String>()
                    try {
                        for (t in LibraryRepository(this).scanMediaStore()) {
                            libraryKeys.add(
                                MediaStoreAudioWriter.normalizeName(t.title) + "\u0000" +
                                    MediaStoreAudioWriter.normalizeName(t.artist)
                            )
                        }
                    } catch (_: Throwable) {
                    }
                    val ok = AtomicInteger(0)
                    val skipped = AtomicInteger(0)
                    val failed = AtomicInteger(0)
                    val completed = AtomicInteger(0)
                    val logLines = ArrayList<String>(MAX_BATCH_LOG_LINES + 1)
                    val logLock = Any()
                    fun addLog(line: String) {
                        synchronized(logLock) {
                            logLines.add(line)
                            while (logLines.size > MAX_BATCH_LOG_LINES) logLines.removeAt(0)
                        }
                    }
                    fun renderLog(): String = synchronized(logLock) {
                        buildString {
                            append("Lote ($quality): ${batch.size} pistas\n")
                            for (line in logLines) append(line).append('\n')
                        }
                    }
                    // Pistas que se están descargando en paralelo en este instante.
                    val active = ConcurrentHashMap<Int, ActiveSlotSnapshot>()
                    // Throttle de UI por hilo worker (~200 ms).
                    val lastUiPost = ConcurrentHashMap<String, Long>()
                    fun postUi(force: Boolean) {
                        val workerKey = Thread.currentThread().name
                        val now = SystemClock.elapsedRealtime()
                        val last = lastUiPost[workerKey] ?: 0L
                        if (!force && now - last < 200L) return
                        lastUiPost[workerKey] = now
                        val done = completed.get()
                        val total = batch.size.coerceAtLeast(1)
                        val pct = (done * 100) / total
                        val permille = (done * 1000) / total
                        val summary = "Lote: $done/${batch.size} ($pct%) • $concurrency hilos • " +
                            "ok:${ok.get()} om:${skipped.get()} err:${failed.get()}"
                        publish(
                            ProgressSnapshot(
                                summary = summary,
                                logText = renderLog(),
                                batchPermille = permille,
                                active = active.values.toList(),
                                finished = false,
                                okCount = ok.get()
                            )
                        )
                        updateNotification("Descargando TIDAL ($quality)", summary, permille)
                    }
                    val seenIds = ConcurrentHashMap.newKeySet<Long>()
                    val seenNames = ConcurrentHashMap.newKeySet<String>()
                    executor = Executors.newFixedThreadPool(concurrency)
                    for ((idx, r) in batch.withIndex()) {
                        executor.execute {
                            // Prioridad NORMAL del hilo: THREAD_PRIORITY_BACKGROUND
                            // frena excesivamente el throughput en segundo plano.
                            val tag = "[${idx + 1}/${batch.size}]"
                            try {
                                val expectedName = MediaStoreAudioWriter.cleanFileName(
                                    r.artist, r.title, "flac"
                                )
                                val dupId = !seenIds.add(r.trackId)
                                val dupName = !seenNames.add(
                                    MediaStoreAudioWriter.normalizeName(expectedName)
                                )
                                val libraryKey =
                                    MediaStoreAudioWriter.normalizeName(r.title) + "\u0000" +
                                        MediaStoreAudioWriter.normalizeName(r.artist)
                                val exists = libraryKey in libraryKeys ||
                                    dupId || dupName ||
                                    MediaStoreAudioWriter.existsAudio(this, expectedName, safTree)
                                if (exists) {
                                    skipped.incrementAndGet()
                                    addLog("$tag ↷ ya existe/duplicada: ${r.title}")
                                    return@execute
                                }
                                active[idx] = ActiveSlotSnapshot(r.title, "inicio", -1, 0L, 0L)
                                postUi(force = true)
                                val res = downloader.download(r, quality, safTree) { p ->
                                    active[idx] = ActiveSlotSnapshot(
                                        r.title, p.phase, p.percent, p.bytesDone, p.bytesTotal
                                    )
                                    postUi(force = false)
                                }
                                if (res.success) {
                                    ok.incrementAndGet()
                                    addLog("$tag ✓ ${res.fileName ?: r.title} (${res.realQuality})")
                                } else if (res.skipped) {
                                    skipped.incrementAndGet()
                                    addLog("$tag ↷ ${r.title}: ${res.message}")
                                } else {
                                    failed.incrementAndGet()
                                    addLog("$tag ✗ ${r.title}: ${res.message}")
                                }
                            } catch (t: Throwable) {
                                failed.incrementAndGet()
                                addLog(
                                    "$tag ✗ ${r.title}: ${t.javaClass.simpleName}: " +
                                        "${t.message ?: "sin detalle"}"
                                )
                            } finally {
                                active.remove(idx)
                                completed.incrementAndGet()
                                postUi(force = true)
                            }
                        }
                    }
                    executor.shutdown()
                    if (!executor.awaitTermination(24, TimeUnit.HOURS)) {
                        executor.shutdownNow()
                    }
                    executor = null
                    addLog(
                        "Fin lote: ${ok.get()} descargadas · ${skipped.get()} omitidas " +
                            "(existentes) · ${failed.get()} fallidas"
                    )
                    publish(
                        ProgressSnapshot(
                            summary = "Lote: ${batch.size}/${batch.size} (100%) • $concurrency hilos • " +
                                "ok:${ok.get()} om:${skipped.get()} err:${failed.get()}",
                            logText = renderLog(),
                            batchPermille = 1000,
                            active = emptyList(),
                            finished = true,
                            okCount = ok.get()
                        )
                    )
                    updateNotification(
                        "Lote TIDAL completado",
                        "${ok.get()} descargadas · ${skipped.get()} omitidas · ${failed.get()} fallidas",
                        1000
                    )
                } finally {
                    TidalDownloadGuard.endExclusive()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "runBatchJob falló", t)
                executor?.shutdownNow()
                val msg = "Lote interrumpido: ${t.javaClass.simpleName}: ${t.message ?: "sin detalle"}"
                publish(
                    ProgressSnapshot(
                        summary = "Lote interrumpido: ${t.javaClass.simpleName}",
                        logText = msg, batchPermille = 1000,
                        active = emptyList(), finished = true, okCount = 0, finalMessage = msg
                    )
                )
            } finally {
                jobRunning = false
                releaseLocks()
                stopSelf()
            }
        }, "ToffTidalBatch").start()
    }

    // ================= Pista individual =================

    private fun runTrackJob(track: TidalApiClient.SearchResult, quality: String) {
        Thread({
            try {
                acquireLocks()
                updateNotification("Descargando TIDAL ($quality)", track.title, 0)
                if (!TidalDownloadGuard.beginExclusive()) {
                    publish(
                        ProgressSnapshot(
                            summary = "Ya hay una descarga en curso",
                            logText = "", batchPermille = 0,
                            active = emptyList(), finished = true, okCount = 0
                        )
                    )
                    return@Thread
                }
                try {
                    val safTree = safTreeUri()
                    var lastPost = 0L
                    val res = downloader.download(track, quality, safTree) { p ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastPost < 200L && p.percent != 100) return@download
                        lastPost = now
                        val txt = when {
                            p.percent >= 0 && p.bytesTotal > 0L ->
                                "${p.phase} ${p.percent}% " +
                                    "(${fmtBytes(p.bytesDone)}/${fmtBytes(p.bytesTotal)})"
                            p.bytesDone > 0L -> "${p.phase} ${fmtBytes(p.bytesDone)}"
                            else -> p.phase
                        }
                        val permille = if (p.percent >= 0) (p.percent * 10).coerceIn(0, 1000) else 0
                        publish(
                            ProgressSnapshot(
                                summary = "Descarga: ${track.title} • ${p.phase}" +
                                    (if (p.percent >= 0) " ${p.percent}%" else ""),
                                logText = txt,
                                batchPermille = permille,
                                active = emptyList(),
                                finished = false,
                                okCount = 0
                            )
                        )
                        updateNotification("Descargando TIDAL (${track.title})", txt, permille)
                    }
                    val summary = when {
                        res.success -> "Descarga completa: ${res.fileName}"
                        res.skipped -> "Omitida: ${res.message}"
                        else -> "Error: ${res.message}"
                    }
                    publish(
                        ProgressSnapshot(
                            summary = summary,
                            logText = res.message,
                            batchPermille = 1000,
                            active = emptyList(),
                            finished = true,
                            okCount = if (res.success) 1 else 0,
                            finalMessage = res.message
                        )
                    )
                } finally {
                    TidalDownloadGuard.endExclusive()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "runTrackJob falló", t)
                val msg = "Descarga falló: ${t.javaClass.simpleName}: ${t.message ?: "sin detalle"}"
                publish(
                    ProgressSnapshot(
                        summary = "Descarga falló: ${t.javaClass.simpleName}",
                        logText = msg, batchPermille = 1000,
                        active = emptyList(), finished = true, okCount = 0, finalMessage = msg
                    )
                )
            } finally {
                jobRunning = false
                releaseLocks()
                stopSelf()
            }
        }, "ToffTidalTrack").start()
    }

    // ================= Locks / notificación / helpers =================

    private fun publish(snapshot: ProgressSnapshot) {
        val listener = progressListener ?: return
        mainHandler.post {
            try {
                listener(snapshot)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * PARTIAL_WAKE_LOCK + WifiLock mientras haya descargas activas. Se
     * liberan SIEMPRE en el finally del worker y en [onDestroy].
     */
    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TOFF::TidalDownload")
                .apply {
                    setReferenceCounted(false)
                    // Tope de seguridad: 12 h (un lote normal termina antes).
                    acquire(12L * 60L * 60L * 1000L)
                }
        }
        if (wifiLock == null) {
            val wm = getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "TOFF::TidalDownload").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        } finally {
            wakeLock = null
        }
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        } finally {
            wifiLock = null
        }
    }

    override fun onDestroy() {
        // Si el worker sigue vivo (jobRunning), él liberará los locks en su
        // finally; aquí sólo se limpian si no hay trabajo activo.
        if (!jobRunning) releaseLocks()
        super.onDestroy()
    }

    /**
     * Concurrencia de descargas: 1..3 hilos con prioridad normal. Más hilos
     * satura CPU/I/O y arriesga HTTP 429 (rate limiting) por parte de TIDAL.
     */
    private fun computeDownloadConcurrency(): Int {
        return try {
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mem = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mem)
            val isLowRam = am?.isLowRamDevice == true || mem.lowMemory
            val totalRamGb = mem.totalMem / (1024.0 * 1024.0 * 1024.0)
            val availRamGb = mem.availMem / (1024.0 * 1024.0 * 1024.0)
            when {
                isLowRam || totalRamGb < 3.5 || cores <= 2 -> 1
                totalRamGb < 6.0 || cores <= 4 || availRamGb < 1.5 -> 2
                else -> 3
            }
        } catch (_: Throwable) {
            2
        }.coerceIn(1, 3)
    }

    private fun safTreeUri(): Uri? =
        getSharedPreferences("toff_prefs", Context.MODE_PRIVATE)
            .getString("saf_tree_uri", null)?.let { Uri.parse(it) }

    /** Tamaño legible (B / KB / MB) para los progresos de TIDAL. */
    private fun fmtBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format("%.0f KB", bytes / 1024.0)
        else -> String.format("%.1f MB", bytes / 1048576.0)
    }

    private fun createChannel() {
        val ch = NotificationChannel(
            CHANNEL_ID,
            "TOFF Descargas TIDAL",
            NotificationManager.IMPORTANCE_LOW
        ).apply { setShowBadge(false) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification(title: String, text: String, permille: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_toff_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        if (permille in 1..999) {
            builder.setProgress(1000, permille, false)
        }
        return builder.build()
    }

    private fun updateNotification(title: String, text: String, permille: Int) {
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, buildNotification(title, text, permille))
        } catch (_: Throwable) {
        }
    }
}