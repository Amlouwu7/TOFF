package com.amlouwu7.toff

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import java.io.File

class MainActivity : AppCompatActivity(), TerminalSessionClient, TerminalViewClient {

    private lateinit var terminalView: TerminalView
    private var session: TerminalSession? = null
    private var ctrlActive = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    100
                )
            }
        }

        extractBundledAssets()
        startForegroundService(Intent(this, ToffPlaybackService::class.java))

        terminalView = findViewById(R.id.terminal_view)
        terminalView.setTerminalViewClient(this)
        var textSizePx = (10.5f * resources.displayMetrics.density).toInt()
        terminalView.setTextSize(textSizePx)
        terminalView.keepScreenOn = true
        terminalView.isFocusable = true
        terminalView.isFocusableInTouchMode = true

        setupShortcutBar()
        startTerminalSession()
    }

    private fun extractBundledAssets() {
        val binDir = File(filesDir, "bin").apply { mkdirs() }
        val alpineDir = File(filesDir, "alpine").apply { mkdirs() }
        File(alpineDir, "ncmpcpp").mkdirs()
        File(filesDir, "media").mkdirs()

        val scripts = listOf("toff-entry.sh", "toff-daemon.sh", "tidal-dl.sh", "toff-recap.sh")
        for (s in scripts) {
            val out = File(binDir, s)
            assets.open("scripts/$s").use { input ->
                out.outputStream().use { input.copyTo(it) }
            }
            out.setExecutable(true, false)
        }

        val toffCmd = File(binDir, "TOFF")
        toffCmd.writeText("#!/system/bin/sh\ncase \"\$1\" in\n  recap|RECAP|Recap) exec /system/bin/sh \"${binDir.absolutePath}/toff-recap.sh\" ;;\n  *) exec /system/bin/sh \"${binDir.absolutePath}/toff-entry.sh\" ;;\nesac\n")
        toffCmd.setExecutable(true, false)

        val alpineFiles = listOf(
            "toff_ui.py",
            "tidal-dl-runner.py",
            "mpd.conf",
            "ncmpcpp/config",
            "ncmpcpp/bindings"
        )
        for (af in alpineFiles) {
            val out = File(alpineDir, af)
            out.parentFile?.mkdirs()
            assets.open("alpine/$af").use { input ->
                out.outputStream().use { input.copyTo(it) }
            }
            out.setExecutable(true, false)
        }
    }

    private fun startTerminalSession() {
        val entryScript = File(filesDir, "bin/toff-entry.sh").absolutePath
        val env = arrayOf(
            "TERM=xterm-256color",
            "HOME=${filesDir.absolutePath}",
            "PATH=/debug_ramdisk:/sbin:/product/bin:/apex/com.android.runtime/bin:/system/bin:/system/xbin",
            "TOFF_APP_DIR=${filesDir.absolutePath}"
        )
        val termSession = TerminalSession(
            "/system/bin/sh",
            filesDir.absolutePath,
            arrayOf("-c", entryScript),
            env,
            2000,
            this
        )
        session = termSession
        terminalView.attachSession(termSession)
        terminalView.requestFocus()
    }

    private fun setupShortcutBar() {
        val bar = findViewById<LinearLayout>(R.id.shortcut_bar)
        val items = listOf(
            "TIDAL-DL" to { showTidalDlDialog() },
            "LOGIN" to { launchTidalLogin() },
            "URL" to { openLastLoginUrl() },
            "RECAP" to { session?.write("recap\n") },
            "ESC" to { session?.write("\u001b") },
            "CTRL" to {
                ctrlActive = !ctrlActive
                Toast.makeText(this, if (ctrlActive) "CTRL ON" else "CTRL OFF", Toast.LENGTH_SHORT).show()
            },
            "PAUSA" to { session?.write("p") },
            "ANT" to { session?.write("b") },
            "SIG" to { session?.write("n") },
            "VOL-" to { session?.write("9") },
            "VOL+" to { session?.write("0") },
            "/" to { session?.write("/") },
            "SALIR" to { session?.write("q") }
        )

        for ((label, action) in items) {
            val btn = Button(this).apply {
                text = label
                textSize = 11f
                setTextColor(if (label == "TIDAL-DL" || label == "LOGIN") 0xFFE50914.toInt() else 0xFFEEEEEE.toInt())
                setBackgroundColor(0xFF141414.toInt())
                setPadding(22, 0, 22, 0)
                setOnClickListener { action() }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            ).apply { setMargins(4, 4, 4, 4) }
            bar.addView(btn, lp)
        }
    }

    private fun launchTidalLogin() {
        session?.write("q")
        terminalView.postDelayed({
            session?.write("dl\n")
            terminalView.postDelayed({ session?.write("login\n") }, 350)
        }, 400)
        Toast.makeText(this, "Generando enlace PKCE... toca URL cuando aparezca", Toast.LENGTH_LONG).show()
    }

    private fun openLastLoginUrl() {
        val text = session?.emulator?.screen?.getTranscriptText() ?: ""
        val regex = Regex("https://login\\.tidal\\.com/authorize\\S+")
        val url = regex.findAll(text).lastOrNull()?.value
        if (url != null) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } else {
            Toast.makeText(this, "No hay enlace de login activo en pantalla", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showTidalDlDialog() {
        val input = EditText(this).apply {
            hint = "https://tidal.com/browse/... o fav"
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFF888888.toInt())
        }
        AlertDialog.Builder(this)
            .setTitle("Descargar Hi-Res FLAC / Atmos")
            .setMessage("Detiene temporalmente el reproductor, descarga en 24-bit/96kHz y vuelve a TOFF.")
            .setView(input)
            .setPositiveButton("Descargar") { _, _ ->
                val target = input.text.toString().trim()
                if (target.isNotEmpty()) {
                    session?.write("q")
                    terminalView.postDelayed({
                        session?.write("dl\n")
                        terminalView.postDelayed({ session?.write("$target\n") }, 350)
                    }, 400)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    override fun onTextChanged(changedSession: TerminalSession) = terminalView.onScreenUpdated()
    override fun onTitleChanged(changedSession: TerminalSession) {}
    override fun onSessionFinished(finishedSession: TerminalSession) = finish()
    override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("TOFF", text))
    }
    override fun onPasteTextFromClipboard(session: TerminalSession?) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val paste = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: return
        session?.write(paste)
    }
    override fun onBell(session: TerminalSession) {}
    override fun onColorsChanged(session: TerminalSession) = terminalView.onScreenUpdated()
    override fun onTerminalCursorStateChange(state: Boolean) {}
    override fun getTerminalCursorStyle(): Int? = 0
    override fun onScale(scale: Float): Float {
        val current = (10.5f * resources.displayMetrics.density * scale).toInt().coerceIn(18, 64)
        terminalView.setTextSize(current)
        return scale
    }
    override fun onSingleTapUp(e: MotionEvent) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(terminalView, InputMethodManager.SHOW_IMPLICIT)
    }
    override fun shouldBackButtonBeMappedToEscape(): Boolean = false
    override fun shouldEnforceCharBasedInput(): Boolean = true
    override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
    override fun isTerminalViewSelected(): Boolean = true
    override fun copyModeChanged(copyMode: Boolean) {}
    override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean = false
    override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false
    override fun onLongPress(event: MotionEvent): Boolean = false
    override fun readControlKey(): Boolean {
        val c = ctrlActive
        ctrlActive = false
        return c
    }
    override fun readAltKey(): Boolean = false
    override fun readShiftKey(): Boolean = false
    override fun readFnKey(): Boolean = false
    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean = false
    override fun onEmulatorSet() {}
    override fun logError(tag: String, message: String) {}
    override fun logWarn(tag: String, message: String) {}
    override fun logInfo(tag: String, message: String) {}
    override fun logDebug(tag: String, message: String) {}
    override fun logVerbose(tag: String, message: String) {}
    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {}
    override fun logStackTrace(tag: String, e: Exception) {}
}
