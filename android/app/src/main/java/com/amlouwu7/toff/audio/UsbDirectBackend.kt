package com.amlouwu7.toff.audio

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log

/**
 * Salida USB audio DIRECTA (estilo UAPP) para DACs UAC1/UAC2 (p. ej. Moondrop
 * FreeDSP), by-passando AudioFlinger/MediaCodec para lograr bit-perfect real.
 *
 * Cómo funciona:
 *  1. [isAvailable]: ¿hay un DAC USB de audio conectado Y con permiso concedido?
 *     (chequeo rápido y sin UI; el selector de backends lo usa por pista).
 *  2. [open]: obtiene [UsbDeviceConnection], hace claim de las interfaces de
 *     audio (desacopla snd-usb-audio), lee el blob de descriptores de
 *     configuración y arranca el motor nativo ([nativeStart]) con el fd + los
 *     descriptores + el formato (sampleRate/canales/bitDepth de origen). El
 *     motor fija la tasa (SET_CUR al Clock Source/endpoint), selecciona el
 *     alternate setting y lanza transferencias ISÓCRONAS.
 *  3. [write]: vuelca el PCM int32 (left-aligned, de FlacNativeDecoder) al ring
 *     buffer nativo ([nativeWrite]); el hilo isócrono lo empaqueta al formato
 *     exacto del DAC (S16_LE/S24_3LE/S32_LE) sin truncar.
 *  4. [close]: [nativeStop] (hace join del hilo iso y cierra el fd dup), libera
 *     las interfaces y cierra la conexión.
 *
 * El permiso USB se pide desde la UI (ver [requestPermission]); [open] sólo
 * informa si falta (devuelve false -> el motor cae a AudioTrackBackend).
 *
 * Clase JNI: com.amlouwu7.toff.audio.UsbDirectBackend
 */
class UsbDirectBackend(private val context: Context) : AudioOutputBackend {

    override val mode: OutputMode = OutputMode.USB_BIT_PERFECT

    @Volatile
    override var detail: String = "USB Direct (DAC no conectado)"
        private set

    /**
     * Profundidad de bits REAL de origen (p. ej. 24 para un FLAC 24-bit). La
     * fija [com.amlouwu7.toff.engine.PlaybackEngine] desde sourceFormat antes
     * de [open]; el motor nativo la usa para elegir el alternate setting sin
     * degradar a 16-bit.
     */
    @Volatile
    var sourceBitDepth: Int = 16

    /** Volumen deseado (0..100). 100 = bit-perfect (sin atenuación). */
    @Volatile
    var volumePercent: Int = 100

    @Volatile
    var lastError: String? = null
        private set

    private val usbManager: UsbManager? =
        context.getSystemService(Context.USB_SERVICE) as? UsbManager

    private var device: UsbDevice? = null
    private var connection: UsbDeviceConnection? = null
    private val claimedIfaces = ArrayList<Int>()
    private var handle: Long = 0L
    private var descBlob: ByteArray? = null

    // --- JNI (com.amlouwu7.toff.audio.UsbDirectBackend) ---
    private external fun nativeStart(
        fd: Int, descBlob: ByteArray,
        sampleRate: Int, channels: Int, bitDepthSrc: Int
    ): Long
    private external fun nativeWrite(handle: Long, pcm: ByteArray, offset: Int, length: Int): Int
    private external fun nativeGetUnderruns(handle: Long): Long
    private external fun nativeGetFramesSent(handle: Long): Long
    private external fun nativeGetUrbErrors(handle: Long): Long
    private external fun nativeGetClockRate(handle: Long): Int
    private external fun nativeGetDetail(handle: Long): String
    private external fun nativeSetVolume(handle: Long, percent: Float): Boolean
    private external fun nativeStop(handle: Long)

    companion object {
        private const val TAG = "UsbDirectBackend"
        const val ACTION_USB_PERMISSION = "com.amlouwu7.toff.USB_PERMISSION"

        /** ¿Está cargada la librería nativa? (false -> nunca se elige USB). */
        @Volatile
        var nativeAvailable: Boolean = false
            private set

        init {
            nativeAvailable = try {
                System.loadLibrary("toff_usb_audio")
                true
            } catch (_: Throwable) {
                false
            }
        }

        /** Primer dispositivo USB con alguna interfaz de clase Audio. */
        fun findAudioDevice(mgr: UsbManager?): UsbDevice? {
            mgr ?: return null
            return try {
                mgr.deviceList.values.firstOrNull { dev ->
                    (0 until dev.interfaceCount).any { i ->
                        try {
                            dev.getInterface(i)?.interfaceClass == UsbConstants.USB_CLASS_AUDIO
                        } catch (_: Throwable) {
                            false
                        }
                    }
                }
            } catch (_: Throwable) {
                null
            }
        }

        fun hasPermission(mgr: UsbManager?, device: UsbDevice?): Boolean {
            if (mgr == null || device == null) return false
            return try {
                mgr.hasPermission(device)
            } catch (_: Throwable) {
                false
            }
        }

        /**
         * Pide permiso USB para [device] mostrando el diálogo del sistema. El
         * resultado llega por un BroadcastReceiver de un solo uso (registered
         * con RECEIVER_NOT_EXPORTED en Android 13+) usando un PendingIntent
         * FLAG_MUTABLE en Android 12+ (el sistema añade EXTRA_PERMISSION_GRANTED).
         */
        fun requestPermission(
            context: Context,
            device: UsbDevice,
            onResult: ((Boolean) -> Unit)? = null
        ) {
            val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            if (mgr == null) {
                onResult?.invoke(false)
                return
            }
            if (mgr.hasPermission(device)) {
                onResult?.invoke(true)
                return
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_IMMUTABLE
            }
            val pi = PendingIntent.getBroadcast(
                context, 0,
                Intent(ACTION_USB_PERMISSION).setPackage(context.packageName),
                piFlags
            )
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    try {
                        ctx.unregisterReceiver(this)
                    } catch (_: Throwable) {
                    }
                    val granted = intent.getBooleanExtra(
                        UsbManager.EXTRA_PERMISSION_GRANTED, false
                    )
                    onResult?.invoke(granted)
                }
            }
            val filter = IntentFilter(ACTION_USB_PERMISSION)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    context.registerReceiver(receiver, filter)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "registerReceiver(usb permission)", t)
                onResult?.invoke(false)
                return
            }
            try {
                mgr.requestPermission(device, pi)
            } catch (se: SecurityException) {
                Log.w(TAG, "requestPermission SecurityException", se)
                try {
                    context.unregisterReceiver(receiver)
                } catch (_: Throwable) {
                }
                onResult?.invoke(false)
            } catch (t: Throwable) {
                Log.w(TAG, "requestPermission", t)
                try {
                    context.unregisterReceiver(receiver)
                } catch (_: Throwable) {
                }
                onResult?.invoke(false)
            }
        }
    }

    override fun isAvailable(): Boolean {
        if (!nativeAvailable) return false
        val mgr = usbManager ?: return false
        val dev = findAudioDevice(mgr) ?: return false
        return hasPermission(mgr, dev)
    }

    override fun open(format: PcmFormat): Boolean {
        close() // limpia estado previo (handle/conexión)
        lastError = null
        if (!nativeAvailable) {
            lastError = "librería nativa toff_usb_audio no disponible"
            AudioOutputDiagnostics.note(lastError!!)
            return false
        }
        val mgr = usbManager ?: run {
            lastError = "UsbManager no disponible"
            AudioOutputDiagnostics.note(lastError!!)
            return false
        }
        val dev = findAudioDevice(mgr) ?: run {
            lastError = "no hay DAC USB de audio conectado"
            AudioOutputDiagnostics.note(lastError!!)
            return false
        }
        device = dev
        if (!hasPermission(mgr, dev)) {
            lastError = "falta permiso USB — toca «USB Direct» para concederlo"
            AudioOutputDiagnostics.note(lastError!!)
            return false
        }
        return try {
            val conn = mgr.openDevice(dev) ?: run {
                lastError = "openDevice devolvió null"
                AudioOutputDiagnostics.note(lastError!!)
                return false
            }
            connection = conn
            val blob = fetchConfigDescriptor(conn, dev)
            if (blob == null || blob.isEmpty()) {
                lastError = "GET_DESCRIPTOR(config) falló"
                AudioOutputDiagnostics.note(lastError!!)
                return false
            }
            descBlob = blob
            if (!claimAudioInterfaces(conn, dev)) {
                lastError = "claimInterface falló (¿interfaz de micropfono / ocupada?)"
                AudioOutputDiagnostics.note(lastError!!)
                return false
            }
            val fd = conn.fileDescriptor
            if (fd < 0) {
                lastError = "fileDescriptor inválido ($fd)"
                AudioOutputDiagnostics.note(lastError!!)
                return false
            }
            val h = nativeStart(fd, blob, format.sampleRate, format.channelCount, sourceBitDepth)
            if (h <= 0L) {
                lastError = "nativeStart err=$h (sin alternate setting para " +
                    "${format.sampleRate}Hz/${format.channelCount}ch/${sourceBitDepth}bit)"
                AudioOutputDiagnostics.note(lastError!!)
                return false
            }
            handle = h
            val nd = nativeGetDetail(h)
            detail = "USB Direct (Bit-Perfect) — $nd • ${deviceName(dev)}"
            if (volumePercent < 100) {
                val ok = nativeSetVolume(h, volumePercent / 100f)
                if (!ok) {
                    lastError = "volumen HW no aplicado (${volumePercent}%)"
                }
            }
            AudioOutputDiagnostics.note("USB Direct activo: $nd")
            true
        } catch (se: SecurityException) {
            lastError = "SecurityException: ${se.message}"
            AudioOutputDiagnostics.note(lastError!!)
            false
        } catch (t: Throwable) {
            lastError = "open: ${t.javaClass.simpleName}: ${t.message}"
            AudioOutputDiagnostics.note(lastError!!)
            false
        }
    }

    /**
     * Vuelca el PCM int32 (little-endian, left-aligned) al ring nativo. Bloquea
     * (con tope) mientras el ring esté lleno: el hilo isócrono lo drena a tasa
     * real, lo que provee el pacing/anti-cortes. false = error o motor parado.
     */
    override fun write(pcm: ByteArray, size: Int): Boolean {
        val h = handle
        if (h == 0L) return false
        if (size <= 0) return true
        var off = 0
        var idleSpins = 0
        while (off < size) {
            val w = try {
                nativeWrite(h, pcm, off, size - off)
            } catch (_: Throwable) {
                -1
            }
            if (w > 0) {
                off += w
                idleSpins = 0
                continue
            }
            if (w < 0) {
                lastError = "nativeWrite err=$w (motor parado)"
                return false
            }
            // w == 0: ring lleno momentáneamente; espera a que el iso drene.
            idleSpins++
            if (idleSpins > 600) { // ~600 ms sin progreso
                lastError = "write timeout (ring lleno / DAC no drena)"
                return false
            }
            try {
                Thread.sleep(1)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return true
    }

    override fun onPausedChanged(paused: Boolean) {
        // En pausa el decodificador deja de producir; el ring drena y los URBs
        // se quedan sin datos (silencio). No se paran los URBs para evitar clics.
    }

    override fun diagnostics(): String {
        val h = handle
        if (h == 0L) return lastError ?: "sin abrir"
        return buildString {
            append(nativeGetDetail(h))
            append(" | underruns=").append(nativeGetUnderruns(h))
            append(" frames=").append(nativeGetFramesSent(h))
            append(" urbErr=").append(nativeGetUrbErrors(h))
            append(" clock=").append(nativeGetClockRate(h)).append("Hz")
            if (volumePercent < 100) append(" | vol=${volumePercent}% (ya NO bit-perfect)")
            if (lastError != null) append(" | err=").append(lastError)
        }
    }

    /** Ajusta el volumen por hardware (Feature Unit). 100 = bit-perfect. */
    fun setVolume(percent: Int) {
        volumePercent = percent.coerceIn(0, 100)
        val h = handle
        if (h != 0L) {
            try {
                nativeSetVolume(h, volumePercent / 100f)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Volcado para el botón «Info USB»: identificación, permiso, interfaces /
     * endpoints (API Java), detalle del motor nativo, último error y el blob de
     * descriptores de configuración en hex. Es autónomo: si no hay una sesión
     * USB activa, abre una conexión temporal sólo para leer el descriptor
     * (GET_DESCRIPTOR no requiere claimInterface) y la cierra.
     */
    fun infoDump(): String {
        val sb = StringBuilder()
        sb.append("=== INFO USB DIRECT ===\n")
        val mgr = usbManager
        sb.append("nativeAvailable: ").append(nativeAvailable).append('\n')
        val dev = device ?: findAudioDevice(mgr)
        if (dev == null) {
            sb.append("sin dispositivo USB de audio conectado\n")
            sb.append("lastError: ").append(lastError ?: "—").append('\n')
            return sb.toString()
        }
        sb.append("dispositivo: ").append(deviceName(dev)).append('\n')
        sb.append("VID:PID: ")
            .append(String.format("%04x", dev.vendorId))
            .append(':')
            .append(String.format("%04x", dev.productId)).append('\n')
        sb.append("permiso: ").append(hasPermission(mgr, dev)).append('\n')
        sb.append("interfaces: ").append(dev.interfaceCount).append('\n')
        for (i in 0 until dev.interfaceCount) {
            try {
                val intf = dev.getInterface(i) ?: continue
                sb.append("  iface[$i] class=").append(intf.interfaceClass)
                    .append(" subclass=").append(intf.interfaceSubclass)
                    .append(" proto=").append(intf.interfaceProtocol)
                    .append(" alt=").append(intf.alternateSetting)
                    .append(" eps=").append(intf.endpointCount).append('\n')
                for (j in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(j) ?: continue
                    sb.append("    ep addr=0x").append(String.format("%02x", ep.address))
                        .append(" attr=0x").append(String.format("%02x", ep.attributes))
                        .append(" maxPacket=").append(ep.maxPacketSize)
                        .append(" interval=").append(ep.interval).append('\n')
                }
            } catch (_: Throwable) {
            }
        }
        sb.append("native: ").append(if (handle != 0L) {
            try {
                nativeGetDetail(handle)
            } catch (_: Throwable) {
                "motor activo (sin detalle)"
            }
        } else {
            "motor parado"
        }).append('\n')
        sb.append("lastError: ").append(lastError ?: "—").append('\n')
        // Blob de descriptores: caché de la sesión activa o lectura temporal.
        var blob = descBlob
        if (blob == null) {
            var tempConn: UsbDeviceConnection? = null
            try {
                tempConn = mgr?.openDevice(dev)
                if (tempConn != null) blob = fetchConfigDescriptor(tempConn, dev)
            } catch (_: Throwable) {
            }
            try {
                tempConn?.close()
            } catch (_: Throwable) {
            }
        }
        if (blob != null) {
            sb.append("config descriptor (").append(blob.size).append(" bytes) hex:\n")
            sb.append(hexDump(blob))
        } else {
            sb.append("config descriptor: (no se pudo leer)\n")
        }
        return sb.toString()
    }

    override fun close() {
        val h = handle
        if (h != 0L) {
            try {
                nativeStop(h) // join hilo iso + close fd dup
            } catch (_: Throwable) {
            }
            handle = 0L
        }
        val conn = connection
        if (conn != null) {
            val dev = device
            for (i in claimedIfaces) {
                try {
                    dev?.getInterface(i)?.let { conn.releaseInterface(it) }
                } catch (_: Throwable) {
                }
            }
            claimedIfaces.clear()
            try {
                conn.close()
            } catch (_: Throwable) {
            }
        }
        connection = null
        device = null
        descBlob = null
    }

    // --- internos ---

    /**
     * Recla ONLY las interfaces necesarias para la reproducción: AudioControl
     * (subclass 0x01, controles de clock/volumen) y AudioStreaming OUT
     * (subclass 0x02 con endpoint isócrono OUT). SALTA el AudioStreaming IN
     * (micrófono) para no desacoplar/estorbar la interfaz de captura, y
     * deduplica por [UsbInterface.getId] (nunca reclamar el mismo id dos veces).
     */
    private fun claimAudioInterfaces(conn: UsbDeviceConnection, dev: UsbDevice): Boolean {
        var any = false
        val seenIds = HashSet<Int>()
        for (i in 0 until dev.interfaceCount) {
            try {
                val intf = dev.getInterface(i) ?: continue
                if (intf.interfaceClass != UsbConstants.USB_CLASS_AUDIO) continue
                val id = intf.id
                if (!seenIds.add(id)) continue // dedup por intf.id
                val sub = intf.interfaceSubclass
                if (sub == 0x01) {
                    // AudioControl: se reclama (clock source + feature unit).
                } else if (sub == 0x02) {
                    // AudioStreaming: sólo si tiene endpoint OUT (reproducción).
                    if (!hasOutEndpoint(intf)) {
                        Log.i(TAG, "USB: AS iface id=$id sin EP OUT (micrófono) -> no se reclama")
                        continue
                    }
                } else {
                    continue // otra subclass (MIDI/vendor): no tocar
                }
                // force=true: desacopla snd-usb-audio y deja la interfaz en
                // exclusive para usbdevfs (ioctls isócronos).
                val ok = conn.claimInterface(intf, true)
                if (ok) {
                    claimedIfaces.add(i)
                    any = true
                    Log.i(TAG, "USB: claimed iface id=$id sub=$sub alt=${intf.alternateSetting}")
                } else {
                    Log.w(TAG, "claimInterface(id=$id sub=$sub) falló")
                }
            } catch (se: SecurityException) {
                Log.w(TAG, "claimInterface SecurityException i=$i", se)
            } catch (t: Throwable) {
                Log.w(TAG, "claimInterface i=$i", t)
            }
        }
        return any
    }

    /** ¿Tiene la interfaz algún endpoint OUT (dirección con bit7=0)? */
    private fun hasOutEndpoint(intf: UsbInterface): Boolean = try {
        (0 until intf.endpointCount).any { j ->
            val ep = intf.getEndpoint(j) ?: return@any false
            ep.direction != UsbConstants.USB_DIR_IN
        }
    } catch (_: Throwable) {
        false
    }

    /**
     * Lee el blob completo del descriptor de configuración. Usa el valor de
     * configuración REAL (dev.getConfiguration(0).id, normalmente 1); si el
     * dispositivo no responde (algunos DAC son laxos y sólo contestan al índice
     * 0), reintenta con índice 0. GET_DESCRIPTOR no requiere claimInterface.
     */
    private fun fetchConfigDescriptor(conn: UsbDeviceConnection, dev: UsbDevice): ByteArray? {
        return try {
            val configValue = try {
                if (dev.configurationCount > 0) dev.getConfiguration(0)?.id ?: 1 else 1
            } catch (_: Throwable) {
                1
            }
            for (idx in intArrayOf(configValue, 0)) {
                val blob = readConfigWith(conn, (0x02 shl 8) or (idx and 0xFF))
                if (blob != null) return blob
            }
            null
        } catch (t: Throwable) {
            Log.w(TAG, "fetchConfigDescriptor", t)
            null
        }
    }

    /** GET_DESCRIPTOR(CONFIGURATION, wValue): cabecera 9B -> wTotalLength -> blob. */
    private fun readConfigWith(conn: UsbDeviceConnection, wValue: Int): ByteArray? {
        val header = ByteArray(9)
        val r = conn.controlTransfer(
            0x80, /* USB_DIR_IN | USB_TYPE_STANDARD */
            0x06, /* USB_REQ_GET_DESCRIPTOR */
            wValue, /* DT_CONFIG<<8 | configIndex */
            0, header, header.size, 1000
        )
        if (r < 9) return null
        val totalLen = ((header[3].toInt() and 0xFF) shl 8) or (header[2].toInt() and 0xFF)
        if (totalLen <= 9 || totalLen > 4096) return null
        val blob = ByteArray(totalLen)
        val r2 = conn.controlTransfer(0x80, 0x06, wValue, 0, blob, blob.size, 1000)
        if (r2 <= 0) return null
        return if (r2 < totalLen) blob.copyOf(r2) else blob
    }

    private fun deviceName(dev: UsbDevice): String {
        // productName requiere el permiso; usamos fallback a nombre genérico.
        return try {
            dev.productName?.toString()?.ifBlank { "DAC USB" } ?: "DAC USB"
        } catch (_: Throwable) {
            "DAC USB"
        }
    }

    private fun hexDump(data: ByteArray): String {
        val sb = StringBuilder()
        var i = 0
        while (i < data.size) {
            val end = minOf(i + 16, data.size)
            sb.append(String.format("%04x", i)).append(": ")
            for (j in i until end) {
                sb.append(String.format("%02x ", data[j].toInt() and 0xFF))
            }
            sb.append('\n')
            i = end
        }
        return sb.toString()
    }
}