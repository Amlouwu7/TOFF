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
import android.graphics.Bitmap
import android.graphics.Color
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
import android.os.SystemClock
import android.text.Editable
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.amlouwu7.toff.audio.AudioBackendSelector
import com.amlouwu7.toff.audio.AudioOutputDiagnostics
import com.amlouwu7.toff.audio.PcmFormat
import com.amlouwu7.toff.audio.OutputMode
import com.amlouwu7.toff.audio.UsbDirectBackend
import com.amlouwu7.toff.engine.PlaybackEngine
import com.amlouwu7.toff.library.LibraryRepository
import com.amlouwu7.toff.library.MediaStoreAudioWriter
import com.amlouwu7.toff.library.Track
import com.amlouwu7.toff.media.CoverArtManager
import com.amlouwu7.toff.media.LyricsManager
import com.amlouwu7.toff.tidal.AuthOutcome
import com.amlouwu7.toff.tidal.TidalApiClient
import com.amlouwu7.toff.tidal.TidalAuthManager
import com.amlouwu7.toff.tidal.TidalDownloadGuard
import com.amlouwu7.toff.tidal.TidalDownloader
import com.amlouwu7.toff.tidal.TidalParsers

/**
 * UI nativa OLED Negro/Rojo fiel a las capturas originales (toff_1..4.png) y a
 * alpine/toff_ui.py, sin root ni Python:
 *  - Tarjeta Now Playing (carátula real o placeholder terminal, título/artista/
 *    álbum, especificación de audio real y estado de cola).
 *  - Seekbar interactiva, botones terminal con corchetes ([Rnd] [Lop] [Let]
 *    [Sig] [/]), volumen hardware DAC en pasos de 5%.
 *  - Área inferior con Biblioteca / Letras sincronizadas / Siguientes / Filtro.
 *  - Utilidades no-root discretas en menú: USB Direct, Info USB, ↻, 📁, TIDAL,
 *    descarga en lote de letras y carátulas.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val MAX_BATCH_LOG_LINES = 12
    }

    private enum class ContentMode { LIBRARY, LYRICS, UPCOMING }

    private var service: ToffPlaybackService? = null
    private var bound = false
    private var tracks: List<Track> = emptyList()
    private var filteredTracks: List<Track> = emptyList()
    private var scanning = false
    private var libraryInfo: String = ""
    private var libraryDetail: String = ""

    // --- Vistas principales ---
    private lateinit var tvScanStatus: TextView
    private lateinit var tvPlayState: TextView
    private lateinit var tvVolume: TextView
    private lateinit var tvTitle: TextView
    private lateinit var tvArtist: TextView
    private lateinit var tvAlbum: TextView
    private lateinit var tvAudioSpec: TextView
    private lateinit var tvCounts: TextView
    private lateinit var coverImage: ImageView
    private lateinit var coverPlaceholder: View
    private lateinit var tvTimePos: TextView
    private lateinit var tvTimeDur: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var btnShuffle: TextView
    private lateinit var btnLoop: TextView
    private lateinit var btnLyrics: TextView
    private lateinit var btnUpcoming: TextView
    private lateinit var btnSearch: TextView
    private lateinit var tvBatchLine: TextView

    // --- Vistas de contenido ---
    private lateinit var libraryView: View
    private lateinit var lyricsView: View
    private lateinit var upcomingView: View
    private lateinit var tvLibraryHeader: TextView
    private lateinit var tvLibraryCount: TextView
    private lateinit var searchRow: View
    private lateinit var etSearch: EditText
    private lateinit var listTracks: ListView
    private lateinit var lyricsScroll: ScrollView
    private lateinit var lyricsContainer: LinearLayout
    private lateinit var tvLyricsHeader: TextView
    private lateinit var tvLyricsEmpty: TextView
    private lateinit var tvUpcomingHeader: TextView
    private lateinit var listUpcoming: ListView
    private lateinit var tvUpcomingEmpty: TextView

    private val trackAdapter = TrackAdapter()
    private val upcomingAdapter = UpcomingAdapter()

    private var contentMode = ContentMode.LIBRARY
    private var searchActive = false
    private var searchQuery = ""
    private var isSeeking = false
    private var currentTrackKey = ""
    private var coverRequestKey = ""

    // --- Letras ---
    private lateinit var lyricsManager: LyricsManager
    private var currentLyrics: LyricsManager.Lyrics? = null
    private var lyricsForUri = ""
    private val lyricViews = ArrayList<TextView>()
    private var activeLyricIndex = -1

    // --- Carátulas ---
    private lateinit var coverManager: CoverArtManager

    private val mainHandler = Handler(Looper.getMainLooper())
    private var batchHideRunnable: Runnable? = null

    // --- TIDAL / preferencias ---
    private val prefs by lazy { getSharedPreferences("toff_prefs", Context.MODE_PRIVATE) }
    private var tidalAuth: TidalAuthManager? = null
    private var tidalApi: TidalApiClient? = null
    private var tidalDownloader: TidalDownloader? = null
    private var pendingTidalLogin: TidalAuthManager.PendingLogin? = null
    private val tidalQualityValues = listOf(
        TidalDownloader.Q_HIRESS, TidalDownloader.Q_LOSSLESS, TidalDownloader.Q_LOW
    )
    private var tvTidalSession: TextView? = null
    private var tvTidalProgress: TextView? = null
    private var llTidalResults: LinearLayout? = null
    private var spTidalQuality: Spinner? = null

    private val uiListener = object : PlaybackEngine.Listener {
        override fun onTrackStarted(track: Track, format: PcmFormat?, backend: com.amlouwu7.toff.audio.AudioOutputBackend?) {
            refreshStatus()
            handleTrackChanged(track)
        }

        override fun onStateChanged(playing: Boolean) {
            refreshStatus()
        }

        override fun onPosition(positionMs: Long, durationMs: Long) {
            updatePositionUi(positionMs, durationMs)
        }

        override fun onQueueEnded() {
            refreshStatus()
        }

        override fun onError(message: String) {
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
            refreshStatus()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as? ToffPlaybackService.LocalBinder)?.getService()
            bound = service != null
            if (bound && service != null) {
                service!!.playbackEngine().addListener(uiListener)
                refreshStatus()
                val cur = service!!.playbackEngine().currentTrack
                if (cur != null) handleTrackChanged(cur)
                if (tracks.isEmpty() && hasAudioPermission()) scanLibrary()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            service = null
        }
    }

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

        lyricsManager = LyricsManager(this)
        coverManager = CoverArtManager(this)

        bindViews()
        setupListeners()
        requestRuntimePermissions()
        startForegroundService(Intent(this, ToffPlaybackService::class.java))
    }

    private fun bindViews() {
        tvScanStatus = findViewById(R.id.tv_scan_status)
        tvPlayState = findViewById(R.id.tv_play_state)
        tvVolume = findViewById(R.id.tv_volume)
        tvTitle = findViewById(R.id.tv_title)
        tvArtist = findViewById(R.id.tv_artist)
        tvAlbum = findViewById(R.id.tv_album)
        tvAudioSpec = findViewById(R.id.tv_audio_spec)
        tvCounts = findViewById(R.id.tv_counts)
        coverImage = findViewById(R.id.cover_image)
        coverPlaceholder = findViewById(R.id.cover_placeholder)
        tvTimePos = findViewById(R.id.tv_time_pos)
        tvTimeDur = findViewById(R.id.tv_time_dur)
        seekBar = findViewById(R.id.seek_bar)
        btnShuffle = findViewById(R.id.btn_shuffle)
        btnLoop = findViewById(R.id.btn_loop)
        btnLyrics = findViewById(R.id.btn_lyrics)
        btnUpcoming = findViewById(R.id.btn_upcoming)
        btnSearch = findViewById(R.id.btn_search)
        tvBatchLine = findViewById(R.id.tv_batch_line)

        libraryView = findViewById(R.id.library_view)
        lyricsView = findViewById(R.id.lyrics_view)
        upcomingView = findViewById(R.id.upcoming_view)
        tvLibraryHeader = findViewById(R.id.tv_library_header)
        tvLibraryCount = findViewById(R.id.tv_library_count)
        searchRow = findViewById(R.id.search_row)
        etSearch = findViewById(R.id.et_search)
        listTracks = findViewById(R.id.list_tracks)
        lyricsScroll = findViewById(R.id.lyrics_scroll)
        lyricsContainer = findViewById(R.id.lyrics_container)
        tvLyricsHeader = findViewById(R.id.tv_lyrics_header)
        tvLyricsEmpty = findViewById(R.id.tv_lyrics_empty)
        tvUpcomingHeader = findViewById(R.id.tv_upcoming_header)
        listUpcoming = findViewById(R.id.list_upcoming)
        tvUpcomingEmpty = findViewById(R.id.tv_upcoming_empty)

        listTracks.adapter = trackAdapter
        listUpcoming.adapter = upcomingAdapter
    }

    private fun setupListeners() {
        findViewById<View>(R.id.btn_menu).setOnClickListener { showUtilitiesMenu() }
        findViewById<View>(R.id.btn_prev).setOnClickListener { service?.playbackEngine()?.previous() }
        findViewById<View>(R.id.btn_play).setOnClickListener { service?.playPause() }
        findViewById<View>(R.id.btn_next).setOnClickListener { service?.playbackEngine()?.next() }
        findViewById<View>(R.id.btn_vol_down).setOnClickListener {
            service?.playbackEngine()?.adjustHardwareVolume(-5)
            refreshStatus()
        }
        findViewById<View>(R.id.btn_vol_up).setOnClickListener {
            service?.playbackEngine()?.adjustHardwareVolume(5)
            refreshStatus()
        }
        btnShuffle.setOnClickListener {
            service?.playbackEngine()?.toggleShuffle()
            refreshStatus()
        }
        btnLoop.setOnClickListener {
            service?.playbackEngine()?.cycleLoopMode()
            refreshStatus()
        }
        btnLyrics.setOnClickListener { toggleContent(ContentMode.LYRICS) }
        btnUpcoming.setOnClickListener { toggleContent(ContentMode.UPCOMING) }
        btnSearch.setOnClickListener { toggleSearch() }
        findViewById<View>(R.id.btn_dl_lyrics).setOnClickListener { toggleBatchLyrics() }
        findViewById<View>(R.id.btn_dl_covers).setOnClickListener { toggleBatchCovers() }

        listTracks.setOnItemClickListener { _, _, position, _ ->
            val tr = filteredTracks.getOrNull(position) ?: return@setOnItemClickListener
            service?.playFrom(tracks, tracks.indexOf(tr))
        }
        listUpcoming.setOnItemClickListener { _, _, position, _ ->
            val item = upcomingAdapter.items.getOrNull(position) ?: return@setOnItemClickListener
            service?.playbackEngine()?.playAt(item.queueIndex)
            setContentMode(ContentMode.LIBRARY)
        }
        findViewById<View>(R.id.tv_search_clear).setOnClickListener {
            etSearch.setText("")
        }
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                updateFilteredTracks()
                updateButtonStates()
            }
        })
        etSearch.setOnEditorActionListener { _, _, _ ->
            hideKeyboard()
            true
        }

        seekBar.max = 1000
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val eng = service?.playbackEngine() ?: return
                val dur = eng.durationMs
                if (dur > 0) tvTimePos.text = fmtTime(dur * progress / 1000L)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                isSeeking = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                isSeeking = false
                val eng = service?.playbackEngine() ?: return
                val dur = eng.durationMs
                val progress = sb?.progress ?: return
                if (dur > 0L) eng.seekTo(dur * progress / 1000L)
            }
        })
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

    /**
     * Teclas multimedia HID del DAC cuando la Activity está en primer plano.
     * Se delega al servicio para compartir el mismo debounce que MediaSession.
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val svc = service
        if (svc != null && isMediaControlKey(keyCode)) {
            if (event == null || (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)) {
                Log.d(TAG, "onKeyDown media key=$keyCode")
                svc.handleMediaKeyEvent(keyCode)
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (service != null && isMediaControlKey(keyCode)) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun isMediaControlKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_NEXT,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE -> true
        else -> false
    }

    // ================= Utilidades / menú =================

    private fun showUtilitiesMenu() {
        val items = arrayOf(
            "USB Direct",
            "Info USB",
            "Estado de audio / diagnóstico",
            "↻ Reescanear biblioteca",
            "📁 Carpeta SAF",
            "TIDAL",
            "↓ Letras (lote)",
            "↓ Carátulas (lote)"
        )
        AlertDialog.Builder(this)
            .setTitle("Utilidades TOFF")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> onUsbDirectClicked()
                    1 -> onUsbInfoClicked()
                    2 -> showAudioStatusDialog()
                    3 -> scanLibrary()
                    4 -> openFolderPicker()
                    5 -> showTidalDialog()
                    6 -> toggleBatchLyrics()
                    7 -> toggleBatchCovers()
                }
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun showAudioStatusDialog() {
        val svc = service
        if (svc == null) {
            Toast.makeText(this, "Servicio aún no conectado", Toast.LENGTH_SHORT).show()
            return
        }
        val dump = buildAudioStatusText(svc.playbackEngine())
        val scroll = ScrollView(this)
        val tv = TextView(this).apply {
            text = dump
            typeface = Typeface.MONOSPACE
            setTextSize(11f)
            setTextColor(0xFFEEEEEE.toInt())
            setPadding(24, 24, 24, 24)
            setTextIsSelectable(true)
        }
        scroll.addView(tv)
        AlertDialog.Builder(this)
            .setTitle("Estado de audio")
            .setView(scroll)
            .setPositiveButton("Cerrar", null)
            .show()
    }

    private fun buildAudioStatusText(eng: PlaybackEngine): String {
        val track = eng.currentTrack
        val fmt = eng.currentFormat
        val src = eng.currentSourceFormat
        val backend = eng.activeBackend
        val sb = StringBuilder()
        sb.append("Estado: ").append(eng.state.name).append('\n')
        sb.append("Pista: ").append(track?.let { "${it.title} — ${it.artist}" } ?: "Sin pista").append('\n')
        sb.append("Álbum: ").append(track?.album?.ifBlank { "—" } ?: "—").append('\n')
        val formatoLine = if (src != null) {
            val pcmBits = fmt?.bitsPerSample ?: 0
            val trunc = if (pcmBits in 1 until src.bitsPerSample) " [truncado por codec]" else ""
            "Fuente: ${src.describe()} | PCM: ${fmt?.describe() ?: "—"}$trunc"
        } else {
            "PCM: ${fmt?.describe() ?: "—"}"
        }
        sb.append(formatoLine).append('\n')
        val salida = if (backend != null) {
            val base = AudioBackendSelector.modeLabel(backend.mode) + " — " + backend.detail
            if (backend.mode != OutputMode.USB_BIT_PERFECT) {
                val bp = AudioOutputDiagnostics.bitPerfectReport
                if (!bp.isNullOrBlank()) "$base | nota: $bp" else base
            } else base
        } else "—"
        sb.append("Salida: ").append(salida).append('\n')
        val diag = backend?.diagnostics()
        if (!diag.isNullOrBlank()) sb.append("Diag: ").append(diag).append('\n')
        sb.append("Posición: ").append(fmtTime(eng.positionMs)).append(" / ")
            .append(fmtTime(eng.durationMs)).append('\n')
        sb.append("Volumen HW: ").append(eng.hardwareVolumePercent).append("%\n")
        val loop = when (eng.loopMode) {
            PlaybackEngine.LoopMode.OFF -> "OFF"
            PlaybackEngine.LoopMode.ALL -> "ALL"
            PlaybackEngine.LoopMode.ONE -> "ONE"
        }
        sb.append("Cola: ").append(eng.queueSize())
            .append(" pistas | Rnd:").append(if (eng.shuffleEnabled) "ON" else "OFF")
            .append(" Loop:").append(loop).append('\n')
        if (libraryDetail.isNotBlank()) sb.append(libraryDetail).append('\n')
        return sb.toString()
    }

    // ================= USB Direct =================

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
            setTextColor(0xFFEEEEEE.toInt())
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

    // ================= Permisos / biblioteca =================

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
            libraryInfo = "Biblioteca: ✗ sin permiso de audio"
            libraryDetail = libraryInfo + " (READ_MEDIA_AUDIO en Android 13+ / " +
                "READ_EXTERNAL_STORAGE) — concédelo y toca ↻"
            updateScanStatus()
            requestRuntimePermissions()
            return
        }
        scanning = true
        libraryInfo = "Escaneando MediaStore…"
        updateScanStatus()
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
        libraryInfo = "Escaneando carpeta (SAF)…"
        updateScanStatus()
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
        libraryInfo = "$source: ${list.size} pistas"
        libraryDetail = buildString {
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
        updateFilteredTracks()
        updateScanStatus()
        refreshStatus()
    }

    private fun updateScanStatus() {
        if (!::tvScanStatus.isInitialized) return
        tvScanStatus.text = when {
            scanning -> libraryInfo.ifBlank { "Escaneando…" }
            libraryInfo.isNotBlank() -> libraryInfo
            else -> ""
        }
    }

    private fun updateFilteredTracks() {
        val q = searchQuery.trim().lowercase()
        filteredTracks = if (q.isEmpty()) {
            tracks
        } else {
            tracks.filter { t ->
                t.title.lowercase().contains(q) ||
                    t.artist.lowercase().contains(q) ||
                    t.album.lowercase().contains(q) ||
                    t.displayName.lowercase().contains(q)
            }
        }
        trackAdapter.items = filteredTracks
        trackAdapter.notifyDataSetChanged()
        if (::tvLibraryHeader.isInitialized) {
            tvLibraryHeader.text = if (searchActive || q.isNotEmpty()) "FILTRO" else "BIBLIOTECA"
            tvLibraryCount.text = if (q.isNotEmpty()) {
                "${filteredTracks.size}/${tracks.size}"
            } else {
                "${tracks.size}"
            }
        }
    }

    // ================= Reproducción / estado UI =================

    private fun refreshStatus() {
        val svc = service ?: return
        val eng = svc.playbackEngine()
        val track = eng.currentTrack
        val state = eng.state
        val playing = state == PlaybackEngine.State.PLAYING
        val paused = state == PlaybackEngine.State.PAUSED

        tvPlayState.text = when {
            playing -> "▸ PLAY"
            paused -> "‖ PAUSE"
            else -> "■ STOP"
        }
        tvPlayState.setTextColor(if (playing) 0xFFEB2337.toInt() else 0xFF888888.toInt())
        tvVolume.text = "Vol: ${eng.hardwareVolumePercent}%"

        tvTitle.text = track?.title?.takeIf { it.isNotBlank() } ?: "Sin reproducción"
        tvArtist.text = if (track == null) {
            connectedDacName() ?: "Sin DAC USB"
        } else {
            track.artist.ifBlank { "—" }
        }
        tvArtist.setTextColor(0xFFEB2337.toInt())
        tvAlbum.text = if (track == null) "—" else track.album.ifBlank { "—" }
        tvAudioSpec.text = audioSpecLine(eng, track)
        val loopTxt = when (eng.loopMode) {
            PlaybackEngine.LoopMode.OFF -> "OFF"
            PlaybackEngine.LoopMode.ALL -> "ON"
            PlaybackEngine.LoopMode.ONE -> "ONE"
        }
        val totalTracks = maxOf(eng.queueSize(), tracks.size)
        tvCounts.text = "Pistas:$totalTracks | Rnd:${if (eng.shuffleEnabled) "ON" else "OFF"} " +
            "Loop:$loopTxt"

        updateButtonStates()
        updatePositionUi(eng.positionMs, eng.durationMs)
        handleTrackChanged(track)
        if (contentMode == ContentMode.UPCOMING) updateUpcoming(eng)
        if (contentMode == ContentMode.LYRICS && track != null) {
            val uri = track.uri.toString()
            if (lyricsForUri != uri) loadLyrics(track)
        }
    }

    private fun connectedDacName(): String? {
        val mgr = getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
        val dev = UsbDirectBackend.findAudioDevice(mgr) ?: return null
        val product = try {
            dev.productName?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val manufacturer = try {
            dev.manufacturerName?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        if (product.isNotEmpty()) {
            return if (manufacturer.isNotEmpty() &&
                !product.startsWith(manufacturer, ignoreCase = true)
            ) {
                "$manufacturer $product"
            } else {
                product
            }
        }
        if (manufacturer.isNotEmpty()) return manufacturer
        return String.format("DAC USB %04x:%04x", dev.vendorId, dev.productId)
    }

    private fun audioSpecLine(eng: PlaybackEngine, track: Track?): String {
        val src = eng.currentSourceFormat ?: eng.currentFormat
        val bits = src?.bitsPerSample ?: 0
        val rate = src?.sampleRate ?: 0
        val ext = track?.displayName?.substringAfterLast('.', "")?.uppercase().orEmpty()
        val codec = when (ext) {
            "FLAC" -> "FLAC"
            "MP3" -> "MP3"
            "M4A", "MP4", "AAC" -> "AAC"
            "WAV" -> "WAV"
            "OGG", "OPUS" -> "OGG"
            "" -> if (track == null) "FLAC" else ext.ifBlank { "AUDIO" }
            else -> ext
        }
        val bitStr = if (bits > 0) "$bits-bit" else "—"
        val rateStr = if (rate > 0) formatRate(rate) else "—"
        val backend = when (eng.activeBackend?.mode) {
            OutputMode.USB_BIT_PERFECT -> "USB Direct"
            OutputMode.ANDROID14_BIT_PERFECT -> "Android 14"
            OutputMode.STANDARD -> "AudioTrack"
            null -> "—"
        }
        return "$codec • $bitStr / $rateStr • $backend"
    }

    private fun formatRate(rate: Int): String {
        return if (rate % 1000 == 0) "${rate / 1000} kHz" else String.format("%.1f", rate / 1000.0) + " kHz"
    }

    private fun updateButtonStates() {
        val eng = service?.playbackEngine() ?: return
        setToggleActive(btnShuffle, eng.shuffleEnabled)
        setToggleActive(btnLoop, eng.loopMode != PlaybackEngine.LoopMode.OFF)
        setToggleActive(btnLyrics, contentMode == ContentMode.LYRICS)
        setToggleActive(btnUpcoming, contentMode == ContentMode.UPCOMING)
        setToggleActive(btnSearch, searchActive || searchQuery.isNotEmpty())
    }

    private fun setToggleActive(view: TextView, active: Boolean) {
        if (active) {
            view.setBackgroundResource(R.drawable.bg_toggle_active)
            view.setTextColor(0xFFEB2337.toInt())
            view.setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        } else {
            view.setBackgroundColor(Color.TRANSPARENT)
            view.setTextColor(0xFFEEEEEE.toInt())
            view.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL)
        }
    }

    private fun updatePositionUi(positionMs: Long, durationMs: Long) {
        if (!isSeeking) {
            tvTimePos.text = fmtTime(positionMs)
            tvTimeDur.text = fmtTime(durationMs)
            seekBar.progress = if (durationMs > 0L) {
                (positionMs.coerceIn(0L, durationMs) * 1000L / durationMs).toInt()
            } else 0
        }
        updateLyricsPosition(positionMs)
    }

    private fun handleTrackChanged(track: Track?) {
        val key = track?.uri?.toString().orEmpty()
        if (key == currentTrackKey) return
        currentTrackKey = key
        coverRequestKey = key
        showCover(null)
        currentLyrics = null
        lyricsForUri = ""
        lyricViews.clear()
        lyricsContainer.removeAllViews()
        activeLyricIndex = -1

        if (track == null) {
            updateUpcomingIfVisible()
            return
        }
        val cached = coverManager.cached(track)
        if (cached != null) {
            showCover(cached)
        } else {
            coverManager.load(track) { t, bmp ->
                if (currentTrackKey == t.uri.toString()) showCover(bmp)
            }
        }
        if (contentMode == ContentMode.LYRICS) loadLyrics(track)
        if (contentMode == ContentMode.UPCOMING) updateUpcomingIfVisible()
    }

    private fun showCover(bitmap: Bitmap?) {
        if (bitmap != null) {
            coverImage.setImageBitmap(bitmap)
            coverImage.visibility = View.VISIBLE
            coverPlaceholder.visibility = View.GONE
        } else {
            coverImage.setImageDrawable(null)
            coverImage.visibility = View.GONE
            coverPlaceholder.visibility = View.VISIBLE
        }
    }

    // ================= Letras =================

    private fun loadLyrics(track: Track) {
        val uri = track.uri.toString()
        lyricsForUri = uri
        val cached = lyricsManager.cached(track)
        if (cached != null && cached.status != LyricsManager.Status.LOADING) {
            renderLyrics(cached)
            // Si no hay letra y el usuario acaba de pedirla, se permite reintentar
            // sólo en la primera apertura; el manager ya cachea NONE.
            return
        }
        renderLyrics(LyricsManager.Lyrics(LyricsManager.Status.LOADING))
        lyricsManager.load(track) { t, lyr ->
            if (lyricsForUri == t.uri.toString()) renderLyrics(lyr)
        }
    }

    private fun retryLyricsIfNone(track: Track) {
        val cur = lyricsManager.cached(track)
        if (cur == null || cur.status == LyricsManager.Status.NONE) {
            val uri = track.uri.toString()
            lyricsForUri = uri
            renderLyrics(LyricsManager.Lyrics(LyricsManager.Status.LOADING))
            lyricsManager.load(track, force = true) { t, lyr ->
                if (lyricsForUri == t.uri.toString()) renderLyrics(lyr)
            }
        } else if (cur.status == LyricsManager.Status.READY) {
            lyricsForUri = track.uri.toString()
            renderLyrics(cur)
        }
    }

    private fun renderLyrics(lyr: LyricsManager.Lyrics) {
        currentLyrics = lyr
        lyricViews.clear()
        lyricsContainer.removeAllViews()
        activeLyricIndex = -1

        if (lyr.status != LyricsManager.Status.READY) {
            tvLyricsHeader.text = if (lyr.status == LyricsManager.Status.LOADING) {
                "LETRA • buscando…"
            } else {
                "LETRA"
            }
            lyricsScroll.visibility = View.GONE
            tvLyricsEmpty.visibility = View.VISIBLE
            tvLyricsEmpty.text = if (lyr.status == LyricsManager.Status.LOADING) {
                "Buscando letra…"
            } else {
                "Sin letra disponible (pulsa [Let] de nuevo para reintentar)"
            }
            return
        }
        if (lyr.lines.isEmpty()) {
            tvLyricsHeader.text = "LETRA"
            lyricsScroll.visibility = View.GONE
            tvLyricsEmpty.visibility = View.VISIBLE
            tvLyricsEmpty.text = "Sin letra disponible"
            return
        }
        tvLyricsHeader.text = "LETRA • ${lyr.lines.size} líneas" +
            (if (lyr.source.isNotBlank()) " • ${lyr.source}" else "")
        lyricsScroll.visibility = View.VISIBLE
        tvLyricsEmpty.visibility = View.GONE

        val density = resources.displayMetrics.density
        for ((idx, line) in lyr.lines.withIndex()) {
            val tv = TextView(this).apply {
                typeface = Typeface.MONOSPACE
                textSize = 13f
                setLineSpacing(2f * density, 1f)
                setPadding((8 * density).toInt(), (6 * density).toInt(), (8 * density).toInt(), (6 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            if (lyr.mode == LyricsManager.Mode.SYNCED) {
                tv.setOnClickListener {
                    val pos = line.timeMs.coerceAtLeast(0L)
                    val eng = service?.playbackEngine()
                    eng?.seekTo(pos)
                    // Actualización optimista: la letra y el seekbar responden
                    // al instante sin esperar al siguiente onPosition (500 ms).
                    val dur = eng?.durationMs ?: 0L
                    if (dur > 0L) {
                        seekBar.progress = (pos.coerceIn(0L, dur) * 1000L / dur).toInt()
                    }
                    tvTimePos.text = fmtTime(pos)
                    updateLyricsPosition(pos, forceScroll = true)
                }
            }
            lyricsContainer.addView(tv)
            lyricViews.add(tv)
        }
        val pos = service?.playbackEngine()?.positionMs ?: 0L
        updateLyricsPosition(pos, forceScroll = true)
    }

    private fun updateLyricsPosition(positionMs: Long, forceScroll: Boolean = false) {
        if (contentMode != ContentMode.LYRICS) return
        val lyr = currentLyrics ?: return
        if (lyr.status != LyricsManager.Status.READY || lyr.lines.isEmpty()) return
        val synced = lyr.mode == LyricsManager.Mode.SYNCED
        val newActive = if (synced) LyricsManager.activeIndex(lyr, positionMs) else -1
        if (!forceScroll && newActive == activeLyricIndex) return
        activeLyricIndex = newActive
        for (i in lyricViews.indices) {
            val line = lyr.lines.getOrNull(i) ?: continue
            val view = lyricViews[i]
            if (synced) {
                val isActive = i == newActive
                val isPast = i < newActive
                val bg = if (isActive) 0xFF20080C.toInt() else Color.TRANSPARENT
                view.setBackgroundColor(bg)
                val prefix = if (isActive) "▸ " else if (isPast) "♪ " else "♪ "
                val prefixColor = if (isActive) 0xFFEB2337.toInt() else 0xFF888888.toInt()
                val textColor = when {
                    isActive -> 0xFFFFFFFF.toInt()
                    isPast -> 0xFF888888.toInt()
                    else -> 0xFFEEEEEE.toInt()
                }
                view.setTypeface(Typeface.MONOSPACE, if (isActive) Typeface.BOLD else Typeface.NORMAL)
                view.text = styledLine(prefix, prefixColor, line.text, textColor)
            } else {
                view.setBackgroundColor(Color.TRANSPARENT)
                view.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL)
                view.text = styledLine("♪ ", 0xFF888888.toInt(), line.text, 0xFFEEEEEE.toInt())
            }
        }
        if (synced && newActive in lyricViews.indices) {
            mainHandler.post {
                val v = lyricViews.getOrNull(newActive) ?: return@post
                val target = (v.top - lyricsScroll.height / 3).coerceAtLeast(0)
                lyricsScroll.smoothScrollTo(0, target)
            }
        }
    }

    private fun styledLine(
        prefix: String,
        prefixColor: Int,
        text: String,
        textColor: Int
    ): CharSequence {
        val sb = SpannableStringBuilder()
        sb.append(prefix)
        sb.setSpan(
            ForegroundColorSpan(prefixColor), 0, prefix.length,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        sb.append(text)
        sb.setSpan(
            ForegroundColorSpan(textColor), prefix.length, sb.length,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return sb
    }

    // ================= Vistas intercambiables =================

    private fun toggleContent(target: ContentMode) {
        val next = if (contentMode == target) ContentMode.LIBRARY else target
        setContentMode(next)
    }

    private fun setContentMode(mode: ContentMode) {
        contentMode = mode
        libraryView.visibility = if (mode == ContentMode.LIBRARY) View.VISIBLE else View.GONE
        lyricsView.visibility = if (mode == ContentMode.LYRICS) View.VISIBLE else View.GONE
        upcomingView.visibility = if (mode == ContentMode.UPCOMING) View.VISIBLE else View.GONE
        if (mode == ContentMode.LYRICS) {
            val track = service?.playbackEngine()?.currentTrack
            if (track != null) loadLyricsOrRetry(track) else renderLyrics(
                LyricsManager.Lyrics(LyricsManager.Status.NONE)
            )
        } else if (mode == ContentMode.UPCOMING) {
            updateUpcomingIfVisible()
        }
        updateButtonStates()
    }

    private fun loadLyricsOrRetry(track: Track) {
        val cached = lyricsManager.cached(track)
        if (cached == null) {
            loadLyrics(track)
        } else if (cached.status == LyricsManager.Status.READY) {
            lyricsForUri = track.uri.toString()
            renderLyrics(cached)
        } else if (cached.status == LyricsManager.Status.NONE) {
            // Reintento explícito al abrir [Let] (por si antes no había red).
            retryLyricsIfNone(track)
        } else {
            renderLyrics(cached)
        }
    }

    private fun updateUpcomingIfVisible() {
        if (contentMode == ContentMode.UPCOMING) {
            val eng = service?.playbackEngine() ?: return
            updateUpcoming(eng)
        }
    }

    private fun updateUpcoming(eng: PlaybackEngine) {
        val items = eng.getUpcomingQueue()
        upcomingAdapter.items = items
        upcomingAdapter.notifyDataSetChanged()
        tvUpcomingHeader.text = "SIGUIENTES (${items.size}) | Bucle (Sig volver)"
        listUpcoming.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        tvUpcomingEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        tvUpcomingEmpty.text = if (eng.loopMode == PlaybackEngine.LoopMode.OFF) {
            "Fin de playlist (activa [Lop] para bucle)"
        } else {
            "Fin de playlist"
        }
    }

    // ================= Búsqueda =================

    private fun toggleSearch() {
        if (searchActive) {
            deactivateSearch()
        } else {
            searchActive = true
            setContentMode(ContentMode.LIBRARY)
            searchRow.visibility = View.VISIBLE
            updateFilteredTracks()
            updateButtonStates()
            etSearch.requestFocus()
            etSearch.post {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(etSearch, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun deactivateSearch() {
        searchActive = false
        searchQuery = ""
        if (etSearch.text.toString().isNotEmpty()) etSearch.setText("")
        searchRow.visibility = View.GONE
        hideKeyboard()
        updateFilteredTracks()
        updateButtonStates()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(etSearch.windowToken, 0)
        etSearch.clearFocus()
    }

    // ================= Descargas en lote =================

    private fun showBatchLine(text: String, autoHideMs: Long? = null) {
        batchHideRunnable?.let { mainHandler.removeCallbacks(it) }
        tvBatchLine.visibility = View.VISIBLE
        tvBatchLine.text = text
        if (autoHideMs != null) {
            val r = Runnable {
                tvBatchLine.visibility = View.GONE
                tvBatchLine.text = ""
            }
            batchHideRunnable = r
            mainHandler.postDelayed(r, autoHideMs)
        }
    }

    private fun toggleBatchLyrics() {
        val list = tracks
        val started = lyricsManager.toggleBatch(list) { state ->
            showBatchLine(state.message, if (!state.running) 6000L else null)
            if (!state.running) {
                val cur = service?.playbackEngine()?.currentTrack
                if (cur != null && contentMode == ContentMode.LYRICS) {
                    val cached = lyricsManager.cached(cur)
                    if (cached != null && cached.status == LyricsManager.Status.READY) {
                        lyricsForUri = cur.uri.toString()
                        renderLyrics(cached)
                    }
                }
            }
        }
        if (!started && !lyricsManager.batchState.running) {
            showBatchLine(lyricsManager.batchState.message, 4000L)
        }
    }

    private fun toggleBatchCovers() {
        val list = tracks
        val started = coverManager.toggleBatch(list) { state ->
            showBatchLine(state.message, if (!state.running) 6000L else null)
            if (!state.running) {
                service?.refreshArtworkForCurrent()
                val cur = service?.playbackEngine()?.currentTrack
                if (cur != null) {
                    coverManager.load(cur, force = true) { t, bmp ->
                        if (currentTrackKey == t.uri.toString()) showCover(bmp)
                    }
                }
            }
        }
        if (!started && !coverManager.batchState.running) {
            showBatchLine(coverManager.batchState.message, 4000L)
        }
    }

    // ================= Adaptadores =================

    private inner class TrackAdapter : BaseAdapter() {
        var items: List<Track> = emptyList()

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = items[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: LayoutInflater.from(this@MainActivity)
                .inflate(R.layout.item_track, parent, false)
            val tr = items[position]
            val eng = service?.playbackEngine()
            val isCurrent = eng?.currentTrack?.uri == tr.uri
            view.setBackgroundColor(if (isCurrent) 0xFF20080C.toInt() else Color.TRANSPARENT)
            val prefix = view.findViewById<TextView>(R.id.tv_track_prefix)
            val title = view.findViewById<TextView>(R.id.tv_track_title)
            val dur = view.findViewById<TextView>(R.id.tv_track_duration)
            prefix.text = if (isCurrent) "▸" else " "
            prefix.setTextColor(0xFFEB2337.toInt())
            val artist = tr.artist.trim()
            title.text = if (artist.isEmpty()) tr.title else "${tr.title} - $artist"
            title.setTextColor(if (isCurrent) 0xFFEB2337.toInt() else 0xFFEEEEEE.toInt())
            title.setTypeface(Typeface.MONOSPACE, if (isCurrent) Typeface.BOLD else Typeface.NORMAL)
            dur.text = fmtTime(tr.durationMs)
            dur.setTextColor(0xFF888888.toInt())
            return view
        }
    }

    private inner class UpcomingAdapter : BaseAdapter() {
        var items: List<PlaybackEngine.UpcomingItem> = emptyList()

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = items[position].queueIndex.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: LayoutInflater.from(this@MainActivity)
                .inflate(R.layout.item_upcoming, parent, false)
            val item = items[position]
            val tr = item.track
            view.setBackgroundColor(Color.TRANSPARENT)
            val label = view.findViewById<TextView>(R.id.tv_upcoming_label)
            val title = view.findViewById<TextView>(R.id.tv_upcoming_title)
            val dur = view.findViewById<TextView>(R.id.tv_upcoming_duration)
            label.text = "[${item.label}]"
            label.setTextColor(
                when (item.label) {
                    "LOOP" -> 0xFFEB2337.toInt()
                    "RND" -> 0xFF8C1623.toInt()
                    else -> 0xFF888888.toInt()
                }
            )
            label.setTypeface(Typeface.MONOSPACE, if (item.label == "LOOP") Typeface.BOLD else Typeface.NORMAL)
            val artist = tr.artist.trim()
            title.text = if (artist.isEmpty()) tr.title else "${tr.title} - $artist"
            title.setTextColor(0xFFEEEEEE.toInt())
            title.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL)
            dur.text = fmtTime(tr.durationMs)
            dur.setTextColor(0xFF888888.toInt())
            return view
        }
    }

    private fun fmtTime(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L)) / 1000L
        return "%02d:%02d".format(totalSec / 60, totalSec % 60)
    }

    // ================= TIDAL (cliente nativo + descargas) =================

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
            typeface = Typeface.MONOSPACE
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
                            Toast.makeText(this, "Sesión TIDAL OK", Toast.LENGTH_SHORT).show()
                            tvTidalProgress?.text = ""
                            updateTidalSession()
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
        val session = tidalAuthMgr().validSession()
        if (session == null) {
            val authErr = tidalAuthMgr().lastSessionError
            tvTidalProgress?.text = "Sin sesión TIDAL válida." +
                (if (authErr != null) " Motivo: $authErr" else " Haz Login PKCE o importa auth.json.")
            return
        }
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

        if (results.size > 1) {
            val batchBtn = Button(this).apply {
                text = "⬇ Descargar todas (saltando existentes)"
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(0xFFEB2337.toInt())
                setBackgroundColor(0xFF20080C.toInt())
                setOnClickListener { downloadTidalBatch(results, currentTidalQuality()) }
            }
            container.addView(batchBtn)
        }
        for (r in results) {
            container.addView(buildTidalResultRow(r))
        }
    }

    private fun downloadTidalBatch(
        results: List<TidalApiClient.SearchResult>,
        quality: String
    ) {
        if (!TidalDownloadGuard.beginExclusive()) {
            Toast.makeText(this, "Ya hay una descarga en curso", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val safTree = prefs.getString("saf_tree_uri", null)?.let { Uri.parse(it) }
            val batch = results.toList()
            val tracksSnapshot = tracks.toList()
            Thread {
                var ok = 0
                var skipped = 0
                var failed = 0
                val logLines = ArrayList<String>(MAX_BATCH_LOG_LINES + 1)
                fun addLog(line: String) {
                    logLines.add(line)
                    while (logLines.size > MAX_BATCH_LOG_LINES) logLines.removeAt(0)
                }
                fun renderLog(active: String? = null): String = buildString {
                    append("Lote ($quality): ${batch.size} pistas\n")
                    for (line in logLines) append(line).append('\n')
                    if (!active.isNullOrBlank()) append(active)
                }
                var lastProgressKey = ""
                var lastProgressAt = 0L
                var lastPostedText = ""
                fun postProgress(active: String) {
                    val text = renderLog(active)
                    if (text == lastPostedText) return
                    lastPostedText = text
                    runOnUiThread { tvTidalProgress?.text = text }
                }
                try {
                    val libraryKeys = tracksSnapshot.mapTo(HashSet()) { t ->
                        MediaStoreAudioWriter.normalizeName(t.title) + "\u0000" +
                            MediaStoreAudioWriter.normalizeName(t.artist)
                    }
                    val seenIds = HashSet<Long>()
                    val seenNames = HashSet<String>()
                    for ((idx, r) in batch.withIndex()) {
                        val tag = "[${idx + 1}/${batch.size}]"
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
                            skipped++
                            addLog("$tag ↷ ya existe/duplicada: ${r.title}")
                            postProgress("")
                            continue
                        }
                        postProgress("$tag ⬇ ${r.title}…")
                        val res = tidalDownloaderMgr().download(r, quality, safTree) progress@{ p ->
                            val txt = if (p.percent >= 0) {
                                "${p.phase} ${p.percent}% (${p.bytesDone / 1048576}/${p.bytesTotal / 1048576} MB)"
                            } else {
                                "${p.phase} ${p.bytesDone / 1048576} MB"
                            }
                            val key = "${p.phase}|${p.percent}"
                            val now = SystemClock.elapsedRealtime()
                            if (key == lastProgressKey && now - lastProgressAt < 400L) {
                                return@progress
                            }
                            if (now - lastProgressAt < 120L && p.percent != 100) {
                                return@progress
                            }
                            lastProgressKey = key
                            lastProgressAt = now
                            postProgress("$tag $txt")
                        }
                        if (res.success) {
                            ok++
                            addLog("$tag ✓ ${res.fileName ?: r.title} (${res.realQuality})")
                        } else if (res.skipped) {
                            skipped++
                            addLog("$tag ↷ ${r.title}: ${res.message}")
                        } else {
                            failed++
                            addLog("$tag ✗ ${r.title}: ${res.message}")
                        }
                        postProgress("")
                    }
                    addLog("Fin lote: $ok descargadas · $skipped omitidas (existentes) · $failed fallidas")
                    val finalText = renderLog()
                    runOnUiThread {
                        tvTidalProgress?.text = finalText
                        if (ok > 0) {
                            Toast.makeText(this, "Lote completo: $ok descargadas", Toast.LENGTH_LONG).show()
                            refreshLibraryAfterDownload()
                        }
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "downloadTidalBatch falló", t)
                    val msg = "Lote interrumpido: ${t.javaClass.simpleName}: ${t.message ?: "sin detalle"}"
                    addLog(msg)
                    val finalText = renderLog()
                    runOnUiThread {
                        tvTidalProgress?.text = finalText
                        Toast.makeText(this, msg.take(160), Toast.LENGTH_LONG).show()
                    }
                } finally {
                    TidalDownloadGuard.endExclusive()
                }
            }.start()
        } catch (t: Throwable) {
            TidalDownloadGuard.endExclusive()
            throw t
        }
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
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val btn = Button(this).apply {
            text = "⬇"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFEB2337.toInt())
            setBackgroundColor(0xFF20080C.toInt())
            setOnClickListener { downloadTidalTrack(r, currentTidalQuality()) }
        }
        row.addView(info)
        row.addView(btn)
        return row
    }

    private fun downloadTidalTrack(r: TidalApiClient.SearchResult, quality: String) {
        if (!TidalDownloadGuard.beginExclusive()) {
            Toast.makeText(this, "Ya hay una descarga en curso", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            tvTidalProgress?.text = "Iniciando descarga ($quality)…"
            val safTree = prefs.getString("saf_tree_uri", null)?.let { Uri.parse(it) }
            Thread {
                try {
                    val expectedName = MediaStoreAudioWriter.cleanFileName(
                        r.artist, r.title, "flac"
                    )
                    if (MediaStoreAudioWriter.existsAudio(this, expectedName, safTree)) {
                        runOnUiThread {
                            tvTidalProgress?.text = "Omitida: ya existe $expectedName"
                            Toast.makeText(
                                this, "Ya existe: $expectedName", Toast.LENGTH_SHORT
                            ).show()
                        }
                        return@Thread
                    }
                    val res = tidalDownloaderMgr().download(r, quality, safTree) { p ->
                        val txt = if (p.percent >= 0) {
                            "${p.phase} ${p.percent}% (${p.bytesDone / 1048576} MB / ${p.bytesTotal / 1048576} MB)"
                        } else {
                            "${p.phase} ${p.bytesDone / 1048576} MB"
                        }
                        runOnUiThread { tvTidalProgress?.text = txt }
                    }
                    runOnUiThread {
                        tvTidalProgress?.text = res.message
                        if (res.success) {
                            Toast.makeText(
                                this, "Descarga completa: ${res.fileName}", Toast.LENGTH_LONG
                            ).show()
                            refreshLibraryAfterDownload()
                        } else if (res.skipped) {
                            Toast.makeText(
                                this, res.message.take(140), Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "downloadTidalTrack falló", t)
                    runOnUiThread {
                        val msg = "Descarga falló: ${t.javaClass.simpleName}: ${t.message ?: "sin detalle"}"
                        tvTidalProgress?.text = msg
                        Toast.makeText(this, msg.take(160), Toast.LENGTH_LONG).show()
                    }
                } finally {
                    TidalDownloadGuard.endExclusive()
                }
            }.start()
        } catch (t: Throwable) {
            TidalDownloadGuard.endExclusive()
            throw t
        }
    }

    private fun refreshLibraryAfterDownload() {
        scanLibrary()
        val saf = prefs.getString("saf_tree_uri", null)
        mainHandler.postDelayed({
            if (saf != null) scanSaFTree(Uri.parse(saf)) else scanLibrary()
        }, 2000)
    }
}
