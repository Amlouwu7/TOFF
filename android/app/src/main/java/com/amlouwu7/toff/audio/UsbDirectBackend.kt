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
import android.os.SystemClock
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
    private val claimedIfaces = ArrayList<UsbInterface>()
    @Volatile
    private var handle: Long = 0L
    private val handleLock = Any()
    private var descBlob: ByteArray? = null

    // Sesión abierta: se usa para decidir si se puede reutilizar entre pistas
    // (misma tasa/canales/altSetting sin pasar por nativeStop/alt=0/open).
    @Volatile private var openedSampleRate: Int = 0
    @Volatile private var openedChannels: Int = 0
    @Volatile private var activeAltSetting: Int = -1

    // --- JNI (com.amlouwu7.toff.audio.UsbDirectBackend) ---
    private external fun nativeStart(
        fd: Int, descBlob: ByteArray,
        sampleRate: Int, channels: Int, bitDepthSrc: Int
    ): Long
    private external fun nativeWrite(
        handle: Long, pcm: ByteArray, offset: Int, length: Int, seekGen: Long
    ): Int
    private external fun nativeGetUnderruns(handle: Long): Long
    private external fun nativeGetFramesSent(handle: Long): Long
    private external fun nativeGetUrbErrors(handle: Long): Long
    private external fun nativeGetClockRate(handle: Long): Int
    private external fun nativeGetDetail(handle: Long): String
    private external fun nativeGetLastStartError(): String
    private external fun nativeSetVolume(handle: Long, percent: Float): Boolean
    private external fun nativeStop(handle: Long)
    private external fun nativeFlush(handle: Long, seekGen: Long)
    private external fun nativeGetAltSetting(handle: Long): Int
    private external fun nativePickAlt(
        descBlob: ByteArray, sampleRate: Int, channels: Int, bitDepthSrc: Int
    ): Int
    private external fun nativeAttachKernelDriver(fd: Int, ifaceNumber: Int): Int

    companion object {
        private const val TAG = "UsbDirectBackend"
        const val ACTION_USB_PERMISSION = "com.amlouwu7.toff.USB_PERMISSION"

        /** ¿Está cargada la librería nativa? (false -> nunca se elige USB). */
        @Volatile
        var nativeAvailable: Boolean = false
            private set

        /** Instante EXACTO (SystemClock.elapsedRealtime) en que terminaron el
         *  último releaseInterface + attachKernelDriver del DAC USB (marcado
         *  justo al concluir el re-acople, dentro de usbTransitionLock). Permite
         *  a PlaybackEngine esperar la re-enumeración por AudioFlinger y el
         *  enfriamiento del HAL MediaTek (~2.1 s de standby que destruye un
         *  AudioALSAPlaybackHandlerUsb zombi con mPcm == NULL) antes de abrir
         *  AudioTrack al pasar a AudioTrack. */
        @Volatile
        var lastReleaseElapsedMs: Long = 0L
            private set

        // --- Telemetría GLOBAL (companion): sobrevive a la instancia. El motor
        // recrea UsbDirectBackend en cada pista y, tras un fallback a otro
        // backend, la instancia anterior ya no existe; «Info USB» imprime estos
        // espejos aunque handle == 0 para saber por qué falló o se cerró. ---

        /** Último error de CUALQUIER instancia (sticky: no se limpia al reintentar). */
        @Volatile
        var lastOpenError: String? = null

        /** Último nativeGetDetail() capturado (open OK, estado FINAL en close(),
         *  o detalle de nativeStart si falló al arrancar). */
        @Volatile
        var lastNativeDetail: String = "—"

        /** Resultado del último open()/close()/fallback: "open OK …",
         *  "open falló: …", "write falló: …", "close(): …", "USB Direct no activo: …". */
        @Volatile
        var lastOpenEvent: String = "—"

        /** Snapshot del resumen de [AudioOutputDiagnostics] en el último evento
         *  USB (fallo/apertura): el fallback puede sobrescribir el global
         *  compartido, pero «Info USB» conserva el estado real del USB. */
        @Volatile
        var lastDiagnostics: String = "—"

        /**
         * Lock GLOBAL que serializa las transiciones USB (open/close/re-acople
         * snd-usb-audio) entre instancias e hilos: el motor recrea
         * [UsbDirectBackend] por pista y el servicio puede reiniciarse mientras
         * el writer anterior aún está cerrando. Evita dos cierres/aperturas
         * solapados sobre el mismo DAC USB (causa de re-acoples fallidos y
         * silencio al repetir el ciclo [BP] ON->OFF).
         */
        private val usbTransitionLock = Any()

        /** true mientras hay una transición USB (open/close/re-acople) en curso. */
        @Volatile
        var usbTransitionActive: Boolean = false
            private set

        /** Informe del último cierre USB: resultado por interfaz de
         *  releaseInterface()/nativeAttachKernelDriver() y URBs en vuelo.
         *  Visible en «Info USB» (telemetría global). */
        @Volatile
        var lastUsbCloseReport: String = "—"
            private set

        /**
         * Registra un fallo ocurrido FUERA de [open] (p. ej. FlacNativeDecoder
         * no pudo preparar un FLAC) para que «Info USB» muestre el motivo real
         * aunque el backend activo sea el fallback.
         */
        fun noteExternalFailure(reason: String) {
            lastOpenError = reason
            lastOpenEvent = "USB Direct no activo: $reason"
            AudioOutputDiagnostics.note(reason)
            lastDiagnostics = AudioOutputDiagnostics.summary()
        }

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

    /**
     * Registra un fallo de [open]: espeja el error a la telemetría GLOBAL del
     * companion (visible en «Info USB» incluso tras el fallback a otro backend)
     * y lo anota en [AudioOutputDiagnostics]. Devuelve false para usarlo como
     * `return` directo en cada ruta de fallo.
     */
    private fun failOpen(reason: String): Boolean {
        lastError = reason
        lastOpenError = reason
        lastOpenEvent = "open falló: $reason"
        AudioOutputDiagnostics.note(reason)
        lastDiagnostics = AudioOutputDiagnostics.summary()
        return false
    }

    /**
     * Libera handle nativo, claims y conexión USB sin tocar la telemetría
     * (para limpiar fallos dentro de open() sin pisar lastOpenEvent). Con
     * [captureDetail]/[markClosed] replica la telemetría de [close].
     */
    private fun releaseConnectionResources(
        captureDetail: Boolean = false,
        markClosed: Boolean = false
    ) {
        val h = synchronized(handleLock) {
            val cur = handle
            if (cur != 0L && captureDetail) {
                try {
                    lastNativeDetail = nativeGetDetail(cur)
                } catch (_: Throwable) {
                }
            }
            handle = 0L
            cur
        }
        if (h != 0L) {
            try {
                nativeStop(h) // join hilo iso + mute/alt0 + close fd dup
            } catch (_: Throwable) {
            }
            if (markClosed) lastOpenEvent = "close(): sesión USB activa cerrada"
        }
        // URBs en vuelo al parar (del detalle FINAL capturado EN ESTA llamada
        // antes de nativeStop: campo "urbSubmitted=<urbActive>/<total>"). >0 en
        // cierres repetidos = el motor salió sin drenar (sospechoso del bug;
        // nativeStop lo precisa en logcat). Si no hubo handle ni captura, "?".
        val urbsInFlight = if (h != 0L && captureDetail) {
            Regex("urbSubmitted=(\\d+)/")
                .find(lastNativeDetail)?.groupValues?.getOrNull(1) ?: "?"
        } else {
            "?"
        }
        val conn = connection
        connection = null
        val ifaces = ArrayList(claimedIfaces)
        claimedIfaces.clear()
        if (conn != null) {
            val report = StringBuilder()
            // Lock GLOBAL: este cierre (release + USBDEVFS_CONNECT) nunca se
            // solapa con otra open/close sobre el mismo DAC.
            synchronized(usbTransitionLock) {
                usbTransitionActive = true
                try {
                    // 1) Liberar TODAS las interfaces — AudioStreaming OUT
                    //    (subclass 0x02) primero y AudioControl (0x01) después
                    //    — antes de pedir USBDEVFS_CONNECT: si AS siguiera
                    //    reclamada cuando snd-usb-audio haga probe en AC,
                    //    fallaría con EBUSY. Orden explícito por subclass (no
                    //    sólo por orden de claim) para DACs compuestos.
                    val releaseOrder = ifaces.sortedWith(
                        compareBy({ if (it.interfaceSubclass == 0x02) 0 else 1 }, { it.id })
                    )
                    for (intf in releaseOrder) {
                        val relOk = try {
                            conn.releaseInterface(intf)
                        } catch (t: Throwable) {
                            Log.w(TAG, "releaseInterface(id=${intf.id}) error", t)
                            false
                        }
                        report.append(if (relOk) "R${intf.id}:ok " else "R${intf.id}:FAIL ")
                        Log.i(
                            TAG,
                            "USB: releaseInterface(id=${intf.id} sub=${intf.interfaceSubclass}" +
                                " alt=${intf.alternateSetting}) ok=$relOk"
                        )
                    }
                    if (releaseOrder.isNotEmpty()) {
                        // SIN pausa entre releaseInterface y el re-acople: el HAL
                        // MediaTek (FIIO QX13) dispara createOrUpdatePatch/flag 4
                        // ~22-26 ms antes de que termine releaseInterface(iface=1);
                        // cualquier pausa alarga la ventana en que la interfaz
                        // sigue reclamada y provoca "proxy_prepare fail, ret -22"
                        // con mPcm == NULL (AudioALSAPlaybackHandlerUsb zombi
                        // hasta el standby ~2.1 s). Se encadena lo más rápido posible.
                        // 2) Re-acoplar el driver del kernel (snd-usb-audio)
                        //    antes de cerrar conn.fileDescriptor para que
                        //    Android/AudioFlinger recupere el DAC sin
                        //    desconectarlo físicamente. AudioControl (0x01)
                        //    primero: enlaza todo el card de una vez.
                        val connectOrder = ifaces.sortedBy {
                            if (it.interfaceSubclass == 0x01) 0 else 1
                        }
                        val fd = try {
                            conn.fileDescriptor
                        } catch (_: Throwable) {
                            -1
                        }
                        if (nativeAvailable && fd >= 0) {
                            val reattachedIds = HashSet<Int>()
                            for (intf in connectOrder) {
                                if (!reattachedIds.add(intf.id)) continue
                                val rc = try {
                                    nativeAttachKernelDriver(fd, intf.id)
                                } catch (t: Throwable) {
                                    Log.w(TAG, "attachKernelDriver(id=${intf.id}) error", t)
                                    -1
                                }
                                report.append(
                                    when {
                                        rc > 0 -> "C${intf.id}:bound "
                                        rc == 0 -> "C${intf.id}:nodrv "
                                        else -> "C${intf.id}:err$rc "
                                    }
                                )
                                Log.i(
                                    TAG,
                                    "USB: attachKernelDriver(iface=${intf.id}) rc=$rc " +
                                        "(1=acoplada 0=sin driver <0=-errno)"
                                )
                            }
                        } else {
                            report.append("C:sin-fd/native-no-disp ")
                            Log.w(TAG, "USB: re-acople omitido (nativeAvailable=$nativeAvailable fd=$fd)")
                        }
                    }
                    // Timestamp EXACTO de fin de releaseInterface +
                    // attachKernelDriver: se marca JUSTO al terminar el
                    // re-acople (dentro del usbTransitionLock, no antes ni
                    // después de conn.close()). PlaybackEngine lo usa para el
                    // enfriamiento del HAL MediaTek (~2.1 s de standby que
                    // destruye el handler USB zombi) antes de abrir AudioTrack.
                    if (ifaces.isNotEmpty()) {
                        lastReleaseElapsedMs = SystemClock.elapsedRealtime()
                    }
                    lastUsbCloseReport =
                        "urbsEnVuelo=$urbsInFlight ${report.toString().trim()}".trim()
                    Log.i(TAG, "USB close: $lastUsbCloseReport")
                } finally {
                    usbTransitionActive = false
                }
                try {
                    conn.close()
                } catch (_: Throwable) {
                }
            }
            if (ifaces.isNotEmpty()) {
                if (markClosed && h != 0L) {
                    lastOpenEvent =
                        "close(): sesión USB cerrada y driver re-acoplado | $lastUsbCloseReport"
                }
            }
        }
        device = null
        descBlob = null
        openedSampleRate = 0
        openedChannels = 0
        activeAltSetting = -1
    }

    override fun open(format: PcmFormat): Boolean {
        close() // limpia estado previo (handle/conexión)
        // Serialización GLOBAL de la transición USB: claim/nativeStart de esta
        // apertura nunca se solapan con el close/re-acople de otra instancia
        // (motor por pista, servicio reiniciado, [BP] alternado dos veces).
        var result = false
        synchronized(usbTransitionLock) {
            usbTransitionActive = true
            try {
                result = openLocked(format)
            } finally {
                usbTransitionActive = false
            }
        }
        return result
    }

    private fun openLocked(format: PcmFormat): Boolean {
        lastError = null
        if (!nativeAvailable) return failOpen("librería nativa toff_usb_audio no disponible")
        val mgr = usbManager ?: return failOpen("UsbManager no disponible")
        val dev = findAudioDevice(mgr) ?: return failOpen("no hay DAC USB de audio conectado")
        if (!hasPermission(mgr, dev)) {
            return failOpen("falta permiso USB — toca «USB Direct» para concederlo")
        }
        device = dev
        return try {
            val conn = mgr.openDevice(dev)
            if (conn == null) {
                releaseConnectionResources()
                return failOpen("openDevice devolvió null")
            }
            connection = conn
            val blob = fetchConfigDescriptor(conn, dev)
            if (blob == null || blob.isEmpty()) {
                releaseConnectionResources()
                return failOpen("GET_DESCRIPTOR(config) falló")
            }
            descBlob = blob
            if (!claimAudioInterfaces(conn, dev)) {
                releaseConnectionResources()
                return failOpen("claimInterface falló (¿interfaz de micrófono / ocupada?)")
            }
            val fd = conn.fileDescriptor
            if (fd < 0) {
                releaseConnectionResources()
                return failOpen("fileDescriptor inválido ($fd)")
            }
            val h = nativeStart(fd, blob, format.sampleRate, format.channelCount, sourceBitDepth)
            if (h <= 0L) {
                val nativeErr = try {
                    nativeGetLastStartError()
                } catch (_: Throwable) {
                    null
                }
                if (!nativeErr.isNullOrBlank() && nativeErr != "—") {
                    lastNativeDetail = nativeErr
                }
                releaseConnectionResources()
                return failOpen("nativeStart err=$h (${nativeErr ?: "sin alternate setting para " +
                    "${format.sampleRate}Hz/${format.channelCount}ch/${sourceBitDepth}bit"})")
            }
            synchronized(handleLock) {
                handle = h
                openedSampleRate = format.sampleRate
                openedChannels = format.channelCount
                activeAltSetting = try {
                    nativeGetAltSetting(h)
                } catch (_: Throwable) {
                    -1
                }
            }
            // nativeStart ya muteó el FU, pasó por alt 0, aplicó el alt/rate
            // destino, esperó la estabilización (~25 ms) y arrancó los URBs:
            // recién ahora es seguro aplicar UNMUTE (Mute=0) + volumen HW.
            // 100% envía 0 dB (bit-perfect). En DACs sin Feature Unit devuelve
            // false de forma benigna (no hay volumen HW).
            val okVol = nativeSetVolume(h, volumePercent / 100f)
            val nd = nativeGetDetail(h)
            detail = "USB Direct (Bit-Perfect) — $nd • ${deviceName(dev)}"
            lastNativeDetail = nd
            lastOpenEvent =
                "open OK ${format.sampleRate}Hz/${format.channelCount}ch/${sourceBitDepth}bit"
            AudioOutputDiagnostics.note("USB Direct activo: $nd")
            if (!okVol) {
                // Distinguir "DAC sin Feature Unit" (benigno: no hay volumen HW)
                // de "FU presente pero ningún SET_CUR se aplicó": esto último
                // DEBE quedar como error real en la telemetría (si no, el
                // FreeDSP puede reproducir en silencio sin rastro).
                val hasHwFu = Regex("\\bfpu=(\\d+)").find(nd)
                    ?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { it > 0 } == true
                if (volumePercent < 100 || hasHwFu) {
                    val msg = if (hasHwFu) {
                        "volumen/unmute HW no aplicado (${volumePercent}%): $nd"
                    } else {
                        "volumen HW no aplicado (${volumePercent}%): $nd"
                    }
                    lastError = msg
                    lastOpenError = msg
                    lastOpenEvent = "open parcial: $msg"
                    AudioOutputDiagnostics.append(msg)
                } else {
                    AudioOutputDiagnostics.append("sin Feature Unit / unmute HW no aplicable")
                }
            }
            lastDiagnostics = AudioOutputDiagnostics.summary()
            true
        } catch (se: SecurityException) {
            releaseConnectionResources()
            failOpen("SecurityException: ${se.message}")
        } catch (t: Throwable) {
            releaseConnectionResources()
            failOpen("open: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * Vuelca el PCM int32 (little-endian, left-aligned) al ring nativo. Bloquea
     * (con tope) mientras el ring esté lleno: el hilo isócrono lo drena a tasa
     * real, lo que provee el pacing/anti-cortes. false = error o motor parado.
     */
    override fun write(pcm: ByteArray, size: Int): Boolean =
        writeInternal(pcm, size, -1L)

    /**
     * Escribe [pcm] etiquetado con la generación de seek [seekGen]. El motor
     * nativo aborta (-3) si llegó un flush más nuevo, incluso si el seek ya
     * se aplicó antes de entrar aquí.
     */
    fun writeForSeekGeneration(pcm: ByteArray, size: Int, seekGen: Long): Boolean =
        writeInternal(pcm, size, seekGen)

    private fun writeInternal(pcm: ByteArray, size: Int, seekGen: Long): Boolean {
        val h = handle
        if (h == 0L) {
            lastError = "USB Direct sin handle (motor cerrado)"
            lastOpenError = lastError
            lastOpenEvent = "write falló: $lastError"
            return false
        }
        if (size <= 0) return true
        var off = 0
        var idleSpins = 0
        while (off < size) {
            var exception: String? = null
            val w = try {
                nativeWrite(h, pcm, off, size - off, seekGen)
            } catch (t: Throwable) {
                exception = "${t.javaClass.simpleName}: ${t.message}"
                -1
            }
            if (w > 0) {
                off += w
                idleSpins = 0
                continue
            }
            if (w == -3) {
                // Flush nativo (seek/cambio de pista): no es un fallo del DAC.
                Log.d(TAG, "nativeWrite abortado por flush/seek")
                return false
            }
            if (w < 0) {
                lastError = when {
                    exception != null -> "nativeWrite excepción ($exception)"
                    w == -12 -> "nativeWrite err=-12 (sin memoria)"
                    else -> "nativeWrite err=$w (motor parado)"
                }
                lastOpenError = lastError
                lastOpenEvent = "write falló: $lastError"
                return false
            }
            // w == 0: ring lleno momentáneamente; espera a que el iso drene.
            idleSpins++
            if (idleSpins > 600) { // ~600 ms sin progreso
                lastError = "write timeout (ring lleno / DAC no drena)"
                lastOpenError = lastError
                lastOpenEvent = "write falló: $lastError"
                return false
            }
            try {
                Thread.sleep(1)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                lastError = "write interrumpido (hilo detenido)"
                lastOpenError = lastError
                lastOpenEvent = "write falló: $lastError"
                return false
            }
        }
        return true
    }

    override fun onPausedChanged(paused: Boolean) {
        // En pausa el decodificador deja de producir; el ring drena y los URBs
        // se quedan sin datos (silencio). No se paran los URBs para evitar clics.
    }

    /** ¿Hay una sesión USB nativa abierta y el DAC sigue presente/permiso? */
    fun isSessionActive(): Boolean {
        if (handle == 0L || connection == null || descBlob == null) return false
        return try {
            hasPermission(usbManager, device)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * ¿Se puede reutilizar la sesión abierta para [format] sin
     * nativeStop/close/open/alt=0? Requiere misma tasa, canales y que
     * toff_pick_alt elija el MISMO alternate setting para [bitDepth].
     * (En DACs como FreeDSP 16-bit y 24-bit comparten alt/subslot=4.)
     */
    fun canReuseFor(format: PcmFormat, bitDepth: Int): Boolean {
        val h = handle
        if (h == 0L || connection == null) return false
        val blob = descBlob ?: return false
        if (format.sampleRate != openedSampleRate ||
            format.channelCount != openedChannels
        ) return false
        val mgr = usbManager ?: return false
        val dev = device ?: return false
        if (!hasPermission(mgr, dev)) return false
        val stillConnected = try {
            mgr.deviceList.values.any {
                it.deviceId == dev.deviceId && it.deviceName == dev.deviceName
            }
        } catch (_: Throwable) {
            true
        }
        if (!stillConnected) return false
        val targetAlt = try {
            nativePickAlt(blob, format.sampleRate, format.channelCount, bitDepth)
        } catch (_: Throwable) {
            -1
        }
        if (targetAlt <= 0) return false
        val curAlt = activeAltSetting
        if (curAlt <= 0 || targetAlt != curAlt) return false
        return true
    }

    /**
     * Descarta el audio ya encolado en el ring nativo (seek / reutilización de
     * sesión). Seguro desde cualquier hilo: solo marca un flag atómico que el
     * hilo iso aplica en microsegundos y despierta cualquier nativeWrite.
     */
    override fun flush() {
        // Sincroniza con releaseConnectionResources/open: el handle no puede
        // liberarse (nativeStop/free del Engine) mientras nativeFlush lo usa.
        synchronized(handleLock) {
            val h = handle
            if (h == 0L) return
            try {
                nativeFlush(h, -1L)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Flush de seek: además de vaciar el ring (con mini fade), fija la
     * generación mínima [seekGen] para que cualquier write de una posición
     * anterior que entre después sea abortado por el motor nativo.
     */
    fun flushForSeek(seekGen: Long) {
        synchronized(handleLock) {
            val h = handle
            if (h == 0L) return
            try {
                nativeFlush(h, seekGen)
            } catch (_: Throwable) {
            }
        }
    }

    override fun diagnostics(): String {
        synchronized(handleLock) {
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
    }

    /** Ajusta el volumen por hardware (Feature Unit). 100 = bit-perfect. */
    fun setVolume(percent: Int) {
        volumePercent = percent.coerceIn(0, 100)
        synchronized(handleLock) {
            val h = handle
            if (h != 0L) {
                try {
                    nativeSetVolume(h, volumePercent / 100f)
                } catch (_: Throwable) {
                }
            }
        }
    }

    /**
     * Telemetría GLOBAL del companion (sobrevive a close()/fallback): por qué
     * falló o se cerró UsbDirectBackend la última vez, el último detalle del
     * motor nativo y el diagnóstico de salida compartido. Se imprime en
     * «Info USB» incluso con handle == 0.
     */
    private fun appendGlobalTelemetry(sb: StringBuilder) {
        sb.append("lastOpenError: ").append(lastOpenError ?: "—").append('\n')
        sb.append("lastOpen/close: ").append(lastOpenEvent).append('\n')
        sb.append("lastNativeDetail: ").append(lastNativeDetail).append('\n')
        sb.append("lastDiagnostics: ").append(lastDiagnostics).append('\n')
        sb.append("lastUsbClose: ").append(lastUsbCloseReport).append('\n')
        sb.append("usbTransitionActive: ").append(usbTransitionActive).append('\n')
        sb.append("diagnostics: ").append(AudioOutputDiagnostics.summary()).append('\n')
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
            sb.append("lastError: ").append(lastError ?: lastOpenError ?: "—").append('\n')
            appendGlobalTelemetry(sb)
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
        val nativeLine = synchronized(handleLock) {
            val h = handle
            if (h != 0L) {
                try {
                    nativeGetDetail(h)
                } catch (_: Throwable) {
                    "motor activo (sin detalle)"
                }
            } else {
                "motor parado"
            }
        }
        sb.append("native: ").append(nativeLine).append('\n')
        sb.append("lastError: ").append(lastError ?: lastOpenError ?: "—").append('\n')
        appendGlobalTelemetry(sb)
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
        // Captura el estado FINAL del motor (frames/urbErr/urbSubmitted/
        // errSetIf/...) antes de pararlo: «Info USB» lo mostrará como
        // lastNativeDetail aunque la sesión ya no exista (fallback/cierre).
        // Sin handle no se toca lastOpenEvent: conserva el último "open falló"
        // (el fallback llama close() justo tras un open fallido).
        releaseConnectionResources(captureDetail = true, markClosed = true)
    }

    // --- internos ---

    /**
     * Reclama SÓLO las interfaces necesarias para la reproducción: AudioControl
     * (subclass 0x01, controles de clock/volumen) y AudioStreaming OUT
     * (subclass 0x02 con endpoint isócrono OUT). SALTA el AudioStreaming IN
     * (micrófono) para no desacoplar/estorbar la interfaz de captura, y
     * deduplica por [UsbInterface.getId] (nunca reclamar el mismo id dos veces).
     *
     * CLAVE: [UsbDevice.getInterface] expone TODOS los alternate settings; el
     * primer descriptor de una interfaz AS suele ser alt 0 (sin endpoints). El
     * id se marca como visto SÓLO cuando el descriptor sirve (AS con EP OUT),
     * para no saltarse alt 1/2/3 y dejar la interfaz AS OUT sin reclamar.
     */
    private fun claimAudioInterfaces(conn: UsbDeviceConnection, dev: UsbDevice): Boolean {
        var claimedAc = false
        var sawAsOut = false
        var claimedAsOut = false
        val seenIds = HashSet<Int>()
        for (i in 0 until dev.interfaceCount) {
            try {
                val intf = dev.getInterface(i) ?: continue
                if (intf.interfaceClass != UsbConstants.USB_CLASS_AUDIO) continue
                val id = intf.id
                if (seenIds.contains(id)) continue
                val sub = intf.interfaceSubclass
                val want = when (sub) {
                    0x01 -> true // AudioControl: clock source + feature unit
                    0x02 -> hasOutEndpoint(intf) // AS: sólo con EP OUT (salida)
                    else -> false // MIDI/vendor: no tocar
                }
                if (!want) continue
                // Si este alt no sirve (p.ej. alt 0 sin EP OUT), NO se marca el
                // id: el siguiente alt de la misma interfaz sí podrá reclamarse.
                seenIds.add(id)
                if (sub == 0x02) sawAsOut = true
                // force=true: desacopla snd-usb-audio y deja la interfaz en
                // exclusive para usbdevfs (ioctls isócronos). Reintentos breves
                // por si snd-usb-audio/AudioFlinger aún está soltando el DAC
                // (p. ej. al reactivar [BP] justo tras usar AudioTrack).
                var ok = false
                for (attempt in 0 until 4) {
                    ok = conn.claimInterface(intf, true)
                    if (ok) break
                    if (attempt < 3) {
                        try {
                            Thread.sleep(50)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                }
                if (ok) {
                    claimedIfaces.add(intf)
                    if (sub == 0x01) claimedAc = true
                    if (sub == 0x02) claimedAsOut = true
                    Log.i(TAG, "USB: claimed iface id=$id sub=$sub alt=${intf.alternateSetting}")
                } else {
                    Log.w(TAG, "claimInterface(id=$id sub=$sub alt=${intf.alternateSetting}) falló")
                }
            } catch (se: SecurityException) {
                Log.w(TAG, "claimInterface SecurityException i=$i", se)
            } catch (t: Throwable) {
                Log.w(TAG, "claimInterface i=$i", t)
            }
        }
        return if (sawAsOut) claimedAsOut else claimedAc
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