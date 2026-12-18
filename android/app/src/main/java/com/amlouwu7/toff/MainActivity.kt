package com.amlouwu7.toff

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.amlouwu7.toff.audio.AudioBackendSelector
import com.amlouwu7.toff.engine.PlaybackEngine
import com.amlouwu7.toff.library.LibraryRepository
import com.amlouwu7.toff.library.Track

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

    private lateinit var statusText: TextView
    private lateinit var trackList: ListView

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

    private val treePicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val uri: Uri = result.data?.data ?: return@registerForActivityResult
            try {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            scanSaFTree(uri)
        }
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

        trackList.setOnItemClickListener { _, _, position, _ ->
            service?.playFrom(tracks, position)
        }
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, ToffPlaybackService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        if (bound) {
            service?.playbackEngine()?.removeListener(uiListener)
            unbindService(connection)
            bound = false
            service = null
        }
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
            statusText.text = "Concede el permiso de audio para escanear la biblioteca."
            requestRuntimePermissions()
            return
        }
        scanning = true
        statusText.text = "Escaneando biblioteca (MediaStore)…"
        Thread {
            val list = LibraryRepository(this).scanMediaStore()
            runOnUiThread {
                scanning = false
                setTracks(list, "MediaStore")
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

    private fun setTracks(list: List<Track>, source: String) {
        tracks = list
        trackList.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, list)
        statusText.text = "Biblioteca ($source): ${list.size} pistas. Toca una para reproducir."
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
        val backend = eng.activeBackend
        val stateStr = when (eng.state) {
            PlaybackEngine.State.PLAYING -> "▶ REPRODUCIENDO"
            PlaybackEngine.State.PAUSED -> "⏸ EN PAUSA"
            else -> "■ DETENIDO"
        }
        val sb = StringBuilder()
        sb.append(stateStr).append('\n')
        sb.append(track?.let { "♪ $it" } ?: "Sin pista activa").append('\n')
        sb.append("Formato: ").append(fmt?.describe() ?: "—").append('\n')
        sb.append("Salida: ").append(
            backend?.let { "${AudioBackendSelector.modeLabel(it.mode)} — ${it.detail}" } ?: "—"
        )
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
        statusText.text = sb.toString()
    }

    private fun fmtTime(ms: Long): String {
        val totalSec = ms / 1000
        return "%d:%02d".format(totalSec / 60, totalSec % 60)
    }
}
