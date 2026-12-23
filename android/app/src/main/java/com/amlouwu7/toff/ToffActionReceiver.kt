package com.amlouwu7.toff

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Acciones de notificación/atajos (Fase 1).
 *
 * Ya no hay sockets MPD (:6600): los comandos se reenvían a
 * [ToffPlaybackService] vía startService. La notificación activa usa
 * PendingIntent.getService directamente (más fiable en Android 12+); este
 * receiver queda para broadcasts externos (widgets/atajos futuros) y para
 * STOP_APP, que detiene el servicio.
 */
class ToffActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            "STOP_APP" -> {
                context.stopService(Intent(context, ToffPlaybackService::class.java))
                return
            }
            "PREV", "TOGGLE", "NEXT", "PLAY", "PAUSE",
            "VOL_DOWN", "VOL_UP", "VOL_RESET" -> {
                val action = when (intent.action) {
                    "PREV" -> ToffPlaybackService.ACTION_PREV
                    "NEXT" -> ToffPlaybackService.ACTION_NEXT
                    "VOL_DOWN" -> ToffPlaybackService.ACTION_VOL_DOWN
                    "VOL_UP" -> ToffPlaybackService.ACTION_VOL_UP
                    "VOL_RESET" -> ToffPlaybackService.ACTION_VOL_RESET
                    else -> ToffPlaybackService.ACTION_TOGGLE
                }
                try {
                    context.startService(
                        Intent(context, ToffPlaybackService::class.java).setAction(action)
                    )
                } catch (_: Exception) {
                }
            }
        }
    }
}
