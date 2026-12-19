package com.amlouwu7.toff

import android.Manifest
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.amlouwu7.toff.audio.AudioBackendSelector
import com.amlouwu7.toff.audio.AudioOutputDiagnostics
import com.amlouwu7.toff.audio.OutputMode
import com.amlouwu7.toff.audio.UsbDirectBackend
import com.amlouwu7.toff.engine.PlaybackEngine
import com.amlouwu7.toff.library.LibraryRepository
import com.amlouwu7.toff.library.Track
import com.amlouwu7.toff.tidal.AuthOutcome
import com.amlouwu7.toff.tidal.TidalApiClient
import com.amlouwu7.toff.tidal.TidalAuthManager
import com.amlouwu7.toff.tidal.TidalDownloader
import com.amlouwu7.toff.tidal.TidalParsers

/**
 * UI de prueba mínima (Fase 1): biblioteca local (MediaStore + SAF),
 * reproducción vía [ToffPlaybackService] (motor nativo, sin root) y estado
 * en vivo del formato PCM y del backend de salida realmente activo
 * (USB_BIT_PERFECT / ANDROID14_BIT_PERFECT / STANDARD).
 *
 * TerminalView/Alpine/tiddl ya no se usan (su limpieza definitiva queda para
 * la Fase 3/4; la dependencia terminal-view se conservará por ahora).
 */
class MainActivity : AppCompatActivity() {

    private var service: ToffPlaybackService? = null
    private var bound = false
    private var tracks: List<Track> = emptyList()
    private var scanning = false
    private var libraryInfo: String = ""

    private lateinit var statusText: TextView
    private lateinit var trackList: ListView

    // --- Fase 2: TIDAL (cliente nativo + descargas) ---
    private val prefs by lazy { getSharedPreferences("toff_prefs", Context.MODE_PRIVATE) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tidalAuth: TidalAuthManager? = null
    private var tidalApi: TidalApiClient? = null
    private var tidalDownloader: TidalDownloader? = null
    private var pendingTidalLogin: TidalAuthManager.PendingLogin? = null
    private var downloadingTidal = false
    private val tidalQualityValues = listOf(
        TidalDownloader.Q_HIRESS, TidalDownloader.Q_LOSSLESS, TidalDownloader.Q_LOW
    )

    // Vistas del panel TIDAL (vivas mientras el diálogo está abierto)
    private var tvTidalSession: TextView? = null
    private var tvTidalProgress: TextView? = null
    private var llTidalResults: LinearLayout? = null
    private var spTidalQuality: Spinner? = null

    private val uiListener = object : PlaybackEngine.Listener {
        override fun onTrackStarted(track: Track, format: com.amlouwu7.toff.audio.PcmFormat?, backend: com.amlouwu7.toff.audio.AudioOutputBackend?) {
            refreshStatus()
        }

        override fun onStateChanged(playing: Boolean) {
            refreshStatus()
        }

        override fun onPosition(positionMs: Long, durationMs: Long) {
            refreshStatus()
        }

        override fun onQueueEnded() {
            refreshStatus()
        }

        override fun onError(message: String) {
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as? ToffPlaybackService.LocalBinder)?.getService()
            bound = service != null
            if (bound && service != null) {
                service!!.playbackEngine().addListener(uiListener)
                refreshStatus()
                if (tracks.isEmpty() && hasAudioPermission()) scanLibrary()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            service = null
        }
    }

    /**
     * Detección en caliente de DAC USB (sin intent-filter en el manifest): al
     * conectar/desconectar un dispositivo de audio USB refresca el estado. El
     * permiso se pide con el botón «USB Direct» (la primera vez se persiste;
     * tras ello, reconectar lo activa automáticamente).
     */
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    val dev = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    if (dev != null && hasAudioClass(dev)) {
                        runOnUiThread {
                            Toast.makeText(
                                this@MainActivity,
                                "DAC USB conectado — toca «USB Direct» si aún no tiene permiso",
                                Toast.LENGTH_LONG
                            ).show()
                            refreshStatus()
                        }
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    runOnUiThread { refreshStatus() }
                }
            }
        }
    }

    private fun hasAudioClass(dev: UsbDevice): Boolean = try {
        (0 until dev.interfaceCount).any { i ->
            dev.getInterface(i)?.interfaceClass == UsbConstants.USB_CLASS_AUDIO
        }
    } catch (_: Throwable) {
        false
    }

    private val treePicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val uri: Uri = result.data?.data ?: return@registerForActivityResult
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            // La carpeta elegida es fuente de escaneo Y destino de descargas.
            prefs.edit().putString("saf_tree_uri", uri.toString()).apply()
            Toast.makeText(this, "Carpeta configurada (escaneo + descargas)", Toast.LENGTH_SHORT).show()
            scanSaFTree(uri)
        }
    }

    private val tidalImportLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val clientId = prefs.getString("tidal_client_id", TidalAuthManager.DEFAULT_CLIENT_ID)
            ?: TidalAuthManager.DEFAULT_CLIENT_ID
        Thread {
            val text = try {
                contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            } catch (_: Throwable) {
                null
            }
            // importAuthJson verifica el roundtrip save→load internamente.
            val outcome = if (text != null) {
                tidalAuthMgr().importAuthJson(text, clientId)
            } else {
                AuthOutcome(null, "No se pudo leer el archivo seleccionado")
            }
            runOnUiThread {
                if (outcome.ok) {
                    Toast.makeText(this, "Sesión importada (auth.json)", Toast.LENGTH_SHORT).show()
                    tvTidalProgress?.text = ""
                    updateTidalSession()
                } else {
                    val reason = outcome.error ?: "error desconocido"
                    tvTidalProgress?.text = "Importar falló: $reason"
                    Toast.makeText(
                        this, "Importar falló: ${reason.take(140)}", Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_toff_native)

        requestRuntimePermissions()
        startForegroundService(Intent(this, ToffPlaybackService::class.java))

        statusText = findViewById(R.id.status_text)
        trackList = findViewById(R.id.track_list)

        findViewById<Button>(R.id.btn_play).setOnClickListener { service?.playPause() }
        findViewById<Button>(R.id.btn_prev).setOnClickListener { service?.playbackEngine()?.previous() }
        findViewById<Button>(R.id.btn_next).setOnClickListener { service?.playbackEngine()?.next() }
        findViewById<Button>(R.id.btn_rescan).setOnClickListener { scanLibrary() }
        findViewById<Button>(R.id.btn_folder).setOnClickListener { openFolderPicker() }
        findViewById<Button>(R.id.btn_tidal).setOnClickListener { showTidalDialog() }
        findViewById<Button>(R.id.btn_usb).setOnClickListener { onUsbDirectClicked() }
        findViewById<Button>(R.id.btn_usb_info).setOnClickListener { onUsbInfoClicked() }

        trackList.setOnItemClickListener { _, _, position, _ ->
            service?.playFrom(tracks, position)
        }
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, ToffPlaybackService::class.java), connection, Context.BIND_AUTO_CREATE)
        try {
            val filter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(usbReceiver, filter)
            }
        } catch (_: Throwable) {
        }
    }

    override fun onStop() {
        super.onStop()
        try {
            unregisterReceiver(usbReceiver)
        } catch (_: Throwable) {
        }
        if (bound) {
            service?.playbackEngine()?.removeListener(uiListener)
            unbindService(connection)
            bound = false
            service = null
        }
    }

    // ================= USB Direct (bit-perfect UAC1/UAC2) =================

    /** Botón «USB Direct»: pide permiso USB la primera vez; informa del estado. */
    private fun onUsbDirectClicked() {
        val mgr = getSystemService(Context.USB_SERVICE) as? UsbManager
        val dev = UsbDirectBackend.findAudioDevice(mgr)
        if (dev == null) {
            Toast.makeText(this, "No hay DAC USB de audio conectado", Toast.LENGTH_SHORT).show()
            return
        }
        if (!UsbDirectBackend.nativeAvailable) {
            Toast.makeText(this, "Librería nativa USB no disponible (build sin NDK)", Toast.LENGTH_LONG).show()
            return
        }
        if (UsbDirectBackend.hasPermission(mgr, dev)) {
            Toast.makeText(
                this,
                "USB Direct listo — se usará automáticamente al reproducir FLAC (Bit-Perfect)",
                Toast.LENGTH_LONG
            ).show()
            refreshStatus()
        } else {
            UsbDirectBackend.requestPermission(this, dev) { granted ->
                runOnUiThread {
                    if (granted) {
                        Toast.makeText(
                            this,
                            "Permiso USB concedido — USB Direct activo para FLAC",
                            Toast.LENGTH_LONG
                        ).show()
                        refreshStatus()
                    } else {
                        Toast.makeText(this, "Permiso USB denegado", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    /** Botón «Info USB»: volcado de descriptores + último error, copiable. */
    private fun onUsbInfoClicked() {
        val active = service?.playbackEngine()?.activeBackend
        val dump = if (active is UsbDirectBackend) {
            active.infoDump()
        } else {
            try {
                UsbDirectBackend(this).infoDump()
            } catch (_: Throwable) {
                "No se pudo leer la información USB"
            }
        }
        val scroll = ScrollView(this)
        val tv = TextView(this).apply {
            text = dump
            typeface = Typeface.MONOSPACE
            setTextSize(11f)
            setPadding(24, 24, 24, 24)
            setTextIsSelectable(true)
        }
        scroll.addView(tv)
        AlertDialog.Builder(this)
            .setTitle("Info USB")
            .setView(scroll)
            .setPositiveButton("Copiar") { _, _ ->
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("usb_info", dump))
                    Toast.makeText(this, "Copiado al portapapeles", Toast.LENGTH_SHORT).show()
                } catch (_: Throwable) {
                    Toast.makeText(this, "No se pudo copiar", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100 && hasAudioPermission()) scanLibrary()
    }

    private fun requestRuntimePermissions() {
        val wanted = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                wanted.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                wanted.add(Manifest.permission.READ_MEDIA_AUDIO)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                wanted.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), 100)
    }

    private fun hasAudioPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun openFolderPicker() {
        try {
            treePicker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE))
        } catch (_: Throwable) {
            Toast.makeText(this, "Selector de carpetas no disponible", Toast.LENGTH_SHORT).show()
        }
    }

    private fun scanLibrary() {
        if (scanning) return
        if (!hasAudioPermission()) {
            libraryInfo = "Biblioteca: ✗ sin permiso de audio " +
                "(READ_MEDIA_AUDIO en Android 13+ / READ_EXTERNAL_STORAGE) — concédelo y toca ↻"
            refreshStatus()
            requestRuntimePermissions()
            return
        }
        scanning = true
        libraryInfo = "Biblioteca: escaneando MediaStore…"
        refreshStatus()
        Thread {
            val result = LibraryRepository(this).scanMediaStoreWithStats()
            runOnUiThread {
                scanning = false
                setTracks(result.tracks, "MediaStore", result.stats)
            }
        }.start()
    }

    private fun scanSaFTree(uri: Uri) {
        if (scanning) return
        scanning = true
        statusText.text = "Escaneando carpeta (SAF)…"
        Thread {
            val list = LibraryRepository(this).scanDocumentTree(uri)
            runOnUiThread {
                scanning = false
                val merged = tracks + list.filter { t -> tracks.none { it.uri == t.uri } }
                setTracks(merged, "MediaStore + SAF")
            }
        }.start()
    }

    private fun setTracks(
        list: List<Track>,
        source: String,
        stats: LibraryRepository.ScanStats? = null
    ) {
        tracks = list
        trackList.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, list)
        // Diagnóstico visible del escaneo (sin depender de logcat).
        libraryInfo = buildString {
            append("Biblioteca ($source): ${list.size} pistas")
            if (stats != null) {
                append(" — filas=${stats.totalRows}, excluidasRuta=${stats.excludedByPath}, " +
                    "cortas=${stats.excludedShort}, erroresFila=${stats.rowErrors}")
                if (stats.queryError != null) append(" — error: ${stats.queryError}")
                if (list.isEmpty() && stats.totalRows == 0 && stats.queryError == null) {
                    append(" — MediaStore devolvió 0 filas: no hay audio indexado. " +
                        "Descarga con TIDAL o escanea una carpeta 📁")
                }
            } else if (list.isEmpty()) {
                append(" — sin pistas (descarga con TIDAL o escanea una carpeta 📁)")
            }
        }
        refreshStatus()
    }

    private fun refreshStatus() {
        val svc = service
        if (svc == null) {
            statusText.text = "Conectando con TOFF…"
            return
        }
        val eng = svc.playbackEngine()
        val track = eng.currentTrack
        val fmt = eng.currentFormat
        val src = eng.currentSourceFormat
        val backend = eng.activeBackend
        val stateStr = when (eng.state) {
            PlaybackEngine.State.PLAYING -> "▶ REPRODUCIENDO"
            PlaybackEngine.State.PAUSED -> "⏸ EN PAUSA"
            else -> "■ DETENIDO"
        }
        val sb = StringBuilder()
        sb.append(stateStr).append('\n')
        sb.append(track?.let { "♪ $it" } ?: "Sin pista activa").append('\n')

        // Formato: real de origen (STREAMINFO del FLAC) vs PCM que suena, con
        // aviso de truncado si el PCM perdió bits respecto al archivo.
        val formatoLine = if (src != null) {
            val srcBits = src.bitsPerSample
            val pcmBits = fmt?.bitsPerSample ?: 0
            val trunc = if (pcmBits in 1 until srcBits) " [truncado por codec]" else ""
            "Fuente: ${src.describe()} | PCM: ${fmt?.describe() ?: "—"}$trunc"
        } else {
            "PCM: ${fmt?.describe() ?: "—"}"
        }
        sb.append(formatoLine).append('\n')

        // Salida: modo + detalle + informe bit-perfect. Cuando NO hay USB
        // Direct activo se muestra la nota (p. ej. el motivo exacto por el que
        // se cayó de USB Direct a AudioTrack, con UAC/alt/EP/errno) sin logcat.
        val salida = StringBuilder()
        if (backend != null) {
            salida.append(AudioBackendSelector.modeLabel(backend.mode)).append(" — ").append(backend.detail)
            if (backend.mode != OutputMode.USB_BIT_PERFECT) {
                val bp = AudioOutputDiagnostics.bitPerfectReport
                if (!bp.isNullOrBlank()) salida.append(" | nota: ").append(bp)
            }
        } else {
            salida.append("—")
        }
        sb.append("Salida: ").append(salida)

        // Diagnóstico anti-cortes en vivo: ch/Hz/encoding reales, buffer en ms
        // y conteo de underruns de hardware (getUnderrunCount()).
        val diag = backend?.diagnostics()
        if (!diag.isNullOrBlank()) {
            sb.append('\n').append("Diag: ").append(diag)
        }
        val dur = eng.durationMs
        if (dur > 0L) {
            sb.append('\n').append("Posición: ")
                .append(fmtTime(eng.positionMs)).append(" / ").append(fmtTime(dur))
        }
        if (libraryInfo.isNotEmpty()) {
            sb.append('\n').append(libraryInfo)
        }
        statusText.text = sb.toString()
    }

    private fun fmtTime(ms: Long): String {
        val totalSec = ms / 1000
        return "%d:%02d".format(totalSec / 60, totalSec % 60)
    }

    // ================= Fase 2: TIDAL (cliente nativo) =================

    private fun tidalAuthMgr(): TidalAuthManager =
        tidalAuth ?: TidalAuthManager(this).also { tidalAuth = it }

    private fun tidalApiMgr(): TidalApiClient =
        tidalApi ?: TidalApiClient().also { tidalApi = it }

    private fun tidalDownloaderMgr(): TidalDownloader =
        tidalDownloader ?: TidalDownloader(this, tidalAuthMgr(), tidalApiMgr())
            .also { tidalDownloader = it }

    private fun showTidalDialog() {
        val view = layoutInflater.inflate(R.layout.tidal_panel, null)
        tvTidalSession = view.findViewById(R.id.tv_tidal_session)
        tvTidalProgress = view.findViewById(R.id.tv_tidal_progress)
        llTidalResults = view.findViewById(R.id.ll_tidal_results)
        spTidalQuality = view.findViewById(R.id.sp_tidal_quality)
        val etClientId = view.findViewById<EditText>(R.id.et_tidal_client_id)
        val etSearch = view.findViewById<EditText>(R.id.et_tidal_search)

        etClientId.setText(
            prefs.getString("tidal_client_id", TidalAuthManager.DEFAULT_CLIENT_ID)
                ?: TidalAuthManager.DEFAULT_CLIENT_ID
        )

        val qLabels = listOf("MAX (HI_RES_LOSSLESS)", "HIGH (LOSSLESS)", "LOW (AAC)")
        spTidalQuality?.adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, qLabels)

        updateTidalSession()

        view.findViewById<Button>(R.id.btn_tidal_login).setOnClickListener {
            val cid = etClientId.text.toString().trim()
                .ifBlank { TidalAuthManager.DEFAULT_CLIENT_ID }
            prefs.edit().putString("tidal_client_id", cid).apply()
            startTidalLogin(cid)
        }
        view.findViewById<Button>(R.id.btn_tidal_import).setOnClickListener {
            tidalImportLauncher.launch(arrayOf("*/*"))
        }
        view.findViewById<Button>(R.id.btn_tidal_logout).setOnClickListener {
            tidalAuthMgr().clearSession()
            updateTidalSession()
        }
        view.findViewById<Button>(R.id.btn_tidal_search).setOnClickListener {
            doTidalSearch(etSearch.text.toString().trim())
        }

        AlertDialog.Builder(this)
            .setTitle("TOFF × TIDAL — descargas nativas")
            .setView(view)
            .setPositiveButton("Cerrar", null)
            .show()
    }

    private fun updateTidalSession() {
        val tv = tvTidalSession ?: return
        val outcome = tidalAuthMgr().loadSessionWithReason()
        tv.text = when {
            outcome.error != null ->
                "Sesión: ✗ error al leer la sesión cifrada — ${outcome.error}"
            outcome.session == null ->
                "Sesión: ✗ sin autenticar (Login PKCE o importar auth.json)"
            else -> {
                val s = outcome.session
                val exp = if (s.isExpired()) " (expirada; se refrescará al usar)" else ""
                "Sesión: ✓ user=${s.userId.ifBlank { "?" }} · país=${s.countryCode}" +
                    " · expira en ${s.expiresInSeconds() / 3600}h$exp"
            }
        }
    }

    /**
     * Login PKCE (S256): abre login.tidal.com/authorize en el navegador y
     * pide pegar la URL de redirección con ?code=… (mismo flujo práctico que
     * tiddl, sin depender de un redirect_uri registrado para esta app).
     */
    private fun startTidalLogin(clientId: String) {
        val pending = tidalAuthMgr().beginPkceLogin(clientId)
        pendingTidalLogin = pending
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(pending.authUrl)))
        } catch (_: Throwable) {
            Toast.makeText(this, "No se pudo abrir el navegador", Toast.LENGTH_SHORT).show()
        }
        val input = EditText(this).apply {
            hint = "URL con ?code=…"
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFF888888.toInt())
        }
        AlertDialog.Builder(this)
            .setTitle("Pegar URL de redirección")
            .setMessage(
                "1) Inicia sesión en TIDAL en el navegador.\n" +
                    "2) Al terminar, copia la URL completa de redirección " +
                    "(…?code=…)\n" +
                    "3) Pégala aquí para intercambiar el code por tokens (PKCE)."
            )
            .setView(input)
            .setPositiveButton("Intercambiar") { _, _ ->
                val p = pendingTidalLogin ?: return@setPositiveButton
                val text = input.text.toString().trim()
                Thread {
                    val outcome = tidalAuthMgr().completePkceLogin(p, text, clientId)
                    runOnUiThread {
                        if (outcome.ok && outcome.session != null) {
                            // El toast solo se emite tras verificar el roundtrip
                            // save→load de la sesión cifrada (Keystore AES-GCM).
                            Toast.makeText(this, "Sesión TIDAL OK", Toast.LENGTH_SHORT).show()
                            tvTidalProgress?.text = "" // limpiar el error rojo
                            updateTidalSession()       // encabezado "Sesión: ✓ …"
                        } else {
                            val reason = outcome.error ?: "error desconocido"
                            tvTidalProgress?.text = "Login fallido: $reason"
                            Toast.makeText(
                                this, "Login fallido: ${reason.take(140)}", Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }.start()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun doTidalSearch(query: String) {
        if (query.isEmpty()) return
        // Buscar/Descargar siempre leen la sesión viva desde TidalAuthManager.
        val session = tidalAuthMgr().validSession()
        if (session == null) {
            val authErr = tidalAuthMgr().lastSessionError
            tvTidalProgress?.text = "Sin sesión TIDAL válida." +
                (if (authErr != null) " Motivo: $authErr" else " Haz Login PKCE o importa auth.json.")
            return
        }
        // Prioridad: URL de track (tidal.com/(browse/)track/{id}[/u]) →
        // UUID/URL de playlist → búsqueda por texto. Los números sueltos NO
        // se tratan como ID (búsquedas tipo "1999" siguen funcionando).
        val trackId = TidalParsers.extractTrackId(query)
        val playlistUuid = if (trackId == null) TidalParsers.extractPlaylistUuid(query) else null
        tvTidalProgress?.text = when {
            trackId != null -> "Cargando track $trackId…"
            playlistUuid != null -> "Cargando playlist $playlistUuid…"
            else -> "Buscando…"
        }
        llTidalResults?.removeAllViews()
        val api = tidalApiMgr()
        Thread {
            val results = when {
                trackId != null -> api.fetchTrackById(session, trackId.toLong())
                playlistUuid != null -> api.fetchPlaylistTracks(session, playlistUuid)
                else -> api.searchTracks(session, query)
            }
            val sourceLabel = when {
                trackId != null -> "Track $trackId"
                playlistUuid != null -> "Playlist $playlistUuid"
                else -> null
            }
            runOnUiThread { renderTidalResults(results, sourceLabel) }
        }.start()
    }

    private fun currentTidalQuality(): String =
        tidalQualityValues[spTidalQuality?.selectedItemPosition ?: 0]

    private fun renderTidalResults(
        results: List<TidalApiClient.SearchResult>,
        sourceLabel: String?
    ) {
        val container = llTidalResults ?: return
        val api = tidalApiMgr()
        container.removeAllViews()
        if (results.isEmpty()) {
            // El cliente trae el diagnóstico real (HTTP, totalNumberOfItems,
            // items vistos, descartadas, claves del primer elemento, …).
            val base = sourceLabel?.let { "$it sin pistas" } ?: "Sin resultados"
            tvTidalProgress?.text = "$base. ${api.lastError ?: ""}"
            return
        }
        val label = when {
            sourceLabel != null && results.size == 1 -> "$sourceLabel: 1 pista lista para descargar"
            sourceLabel != null -> "$sourceLabel: ${results.size} pistas"
            results.size == 1 -> "1 resultado"
            else -> "${results.size} resultados"
        }
        tvTidalProgress?.text = "$label — toca ⬇ para descargar"

        // Opción de lote solo con más de una (para pista única basta el ⬇).
        if (results.size > 1) {
            val batchBtn = Button(this).apply {
                text = "⬇ Descargar todas (saltando existentes)"
                textSize = 12f
                setTextColor(0xFFE50914.toInt())
                setBackgroundColor(0xFF141414.toInt())
                setOnClickListener { downloadTidalBatch(results, currentTidalQuality()) }
            }
            container.addView(batchBtn)
        }
        for (r in results) {
            container.addView(buildTidalResultRow(r))
        }
    }

    /**
     * Descarga en lote secuencial: salta pistas ya existentes en la biblioteca
     * (título+artista), muestra el progreso por pista y la calidad REAL que
     * devuelve la API en cada una (sin degradar silenciosamente).
     */
    private fun downloadTidalBatch(
        results: List<TidalApiClient.SearchResult>,
        quality: String
    ) {
        if (downloadingTidal) {
            Toast.makeText(this, "Ya hay una descarga en curso", Toast.LENGTH_SHORT).show()
            return
        }
        downloadingTidal = true
        val safTree = prefs.getString("saf_tree_uri", null)?.let { Uri.parse(it) }
        Thread {
            var ok = 0
            var skipped = 0
            var failed = 0
            val sb = StringBuilder("Lote ($quality): ${results.size} pistas\n")
            for ((idx, r) in results.withIndex()) {
                val tag = "[${idx + 1}/${results.size}]"
                val exists = tracks.any { t ->
                    t.title.equals(r.title, ignoreCase = true) &&
                        t.artist.equals(r.artist, ignoreCase = true)
                }
                if (exists) {
                    skipped++
                    sb.append("$tag ↷ ya existe: ${r.title}\n")
                    runOnUiThread { tvTidalProgress?.text = sb.toString() }
                    continue
                }
                runOnUiThread { tvTidalProgress?.text = "$sb\n$tag ⬇ ${r.title}…" }
                val res = tidalDownloaderMgr().download(r, quality, safTree) { p ->
                    val txt = if (p.percent >= 0) {
                        "${p.phase} ${p.percent}% (${p.bytesDone / 1048576}/${p.bytesTotal / 1048576} MB)"
                    } else {
                        "${p.phase} ${p.bytesDone / 1048576} MB"
                    }
                    runOnUiThread { tvTidalProgress?.text = "$sb\n$tag $txt" }
                }
                if (res.success) {
                    ok++
                    // res.realQuality = calidad/códec/bitDepth/sampleRate REALES de la API.
                    sb.append("$tag ✓ ${res.fileName ?: r.title} (${res.realQuality})\n")
                } else {
                    failed++
                    sb.append("$tag ✗ ${r.title}: ${res.message}\n")
                }
                runOnUiThread { tvTidalProgress?.text = sb.toString() }
            }
            sb.append("Fin lote: $ok descargadas · $skipped omitidas (existentes) · $failed fallidas")
            runOnUiThread {
                downloadingTidal = false
                tvTidalProgress?.text = sb.toString()
                if (ok > 0) {
                    Toast.makeText(this, "Lote completo: $ok descargadas", Toast.LENGTH_LONG).show()
                    refreshLibraryAfterDownload()
                }
            }
        }.start()
    }

    private fun buildTidalResultRow(r: TidalApiClient.SearchResult): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 8, 0, 8)
        }
        val dur = if (r.durationSec > 0) {
            " (%d:%02d)".format(r.durationSec / 60, r.durationSec % 60)
        } else ""
        val info = TextView(this).apply {
            text = "${r.title} — ${r.artist}$dur\n${r.album}"
            setTextColor(0xFFEEEEEE.toInt())
            setTextSize(12f)
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val btn = Button(this).apply {
            text = "⬇"
            textSize = 12f
            setTextColor(0xFFE50914.toInt())
            setBackgroundColor(0xFF141414.toInt())
            setOnClickListener { downloadTidalTrack(r, currentTidalQuality()) }
        }
        row.addView(info)
        row.addView(btn)
        return row
    }

    private fun downloadTidalTrack(r: TidalApiClient.SearchResult, quality: String) {
        if (downloadingTidal) {
            Toast.makeText(this, "Ya hay una descarga en curso", Toast.LENGTH_SHORT).show()
            return
        }
        downloadingTidal = true
        tvTidalProgress?.text = "Iniciando descarga ($quality)…"
        val safTree = prefs.getString("saf_tree_uri", null)?.let { Uri.parse(it) }
        Thread {
            val res = tidalDownloaderMgr().download(r, quality, safTree) { p ->
                val txt = if (p.percent >= 0) {
                    "${p.phase} ${p.percent}% (${p.bytesDone / 1048576} MB / ${p.bytesTotal / 1048576} MB)"
                } else {
                    "${p.phase} ${p.bytesDone / 1048576} MB"
                }
                runOnUiThread { tvTidalProgress?.text = txt }
            }
            runOnUiThread {
                downloadingTidal = false
                tvTidalProgress?.text = res.message
                if (res.success) {
                    Toast.makeText(
                        this, "Descarga completa: ${res.fileName}", Toast.LENGTH_LONG
                    ).show()
                    refreshLibraryAfterDownload()
                }
            }
        }.start()
    }

    /** Refresco automático de la biblioteca al terminar una descarga. */
    private fun refreshLibraryAfterDownload() {
        // MediaStore tarda un momento tras IS_PENDING=0: escaneo inmediato + reintento.
        scanLibrary()
        val saf = prefs.getString("saf_tree_uri", null)
        mainHandler.postDelayed({
            if (saf != null) scanSaFTree(Uri.parse(saf)) else scanLibrary()
        }, 2000)
    }
}
