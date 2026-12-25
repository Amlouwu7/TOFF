package com.amlouwu7.toff

import android.view.GestureDetector
import android.view.MotionEvent

/**
 * Listener de gestos para la carátula:
 *  - Deslizar L/R: pista anterior / siguiente.
 *  - Deslizar arriba/abajo: ciclo Carátula → Letras → Cola.
 *  - Doble toque: play / pausa.
 * El umbral de 60 px evita falsos positivos con toques cortos.
 */
class CoverGestureListener private constructor(
    private val onFlingCallback: (dx: Float, dy: Float) -> Boolean,
    private val onDoubleTapCallback: () -> Unit
) : GestureDetector.SimpleOnGestureListener() {

    override fun onFling(
        e1: MotionEvent, e2: MotionEvent,
        velocityX: Float, velocityY: Float
    ): Boolean {
        return onFlingCallback(e2.x - e1.x, e2.y - e1.y)
    }

    override fun onDoubleTap(e: MotionEvent): Boolean {
        onDoubleTapCallback()
        return true
    }

    companion object {
        fun create(
            onFling: (Float, Float) -> Boolean,
            onDoubleTap: () -> Unit
        ): CoverGestureListener =
            CoverGestureListener(onFling, onDoubleTap)
    }
}
