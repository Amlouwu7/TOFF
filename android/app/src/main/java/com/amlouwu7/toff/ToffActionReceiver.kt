package com.amlouwu7.toff

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.net.Socket

class ToffActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "STOP_APP") {
            context.stopService(Intent(context, ToffPlaybackService::class.java))
            return
        }
        val cmd = when (intent.action) {
            "PREV" -> "previous"
            "PAUSE" -> "pause 1"
            "PLAY" -> "pause 0"
            "TOGGLE" -> "pause"
            "NEXT" -> "next"
            else -> return
        }
        Thread {
            try {
                Socket("127.0.0.1", 6600).use { s ->
                    s.soTimeout = 1500
                    s.getInputStream().read(ByteArray(128))
                    s.getOutputStream().write("$cmd\nclose\n".toByteArray())
                    s.getOutputStream().flush()
                }
            } catch (_: Exception) {}
        }.start()
    }
}
