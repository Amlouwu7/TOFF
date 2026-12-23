package com.amlouwu7.toff.media

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.max
import kotlin.math.min

/**
 * Paleta de acento derivada de la carátula actual (color promedio ajustado a
 * un rango legible sobre fondo OLED negro).
 */
data class AccentPalette(
    val primary: Int,
    val dim: Int,
    val selectionBg: Int
) {
    companion object {
        val DEFAULT = AccentPalette(
            primary = 0xFFEB2337.toInt(),
            dim = 0xFF8C1623.toInt(),
            selectionBg = 0xFF20080C.toInt()
        )

        private const val MAX_SAMPLE_SIZE = 24
        private const val NEUTRAL_PRIMARY = 0xFFD0D0D0.toInt()
        private const val NEUTRAL_DIM = 0xFF707070.toInt()
        private const val NEUTRAL_SELECTION = 0xFF1E1E1E.toInt()

        /**
         * Escala una copia temporal a máx. 24×24 (sin reciclar el bitmap
         * original), ignora píxeles transparentes/casi negros y devuelve una
         * paleta legible. Si no hay píxeles útiles devuelve [DEFAULT].
         */
        fun fromBitmap(bitmap: Bitmap?): AccentPalette {
            if (bitmap == null || bitmap.isRecycled) return DEFAULT
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0) return DEFAULT

            val scaled: Bitmap = if (max(w, h) > MAX_SAMPLE_SIZE) {
                val ratio = MAX_SAMPLE_SIZE.toFloat() / max(w, h).toFloat()
                val sw = max(1, (w * ratio + 0.5f).toInt()).coerceAtMost(MAX_SAMPLE_SIZE)
                val sh = max(1, (h * ratio + 0.5f).toInt()).coerceAtMost(MAX_SAMPLE_SIZE)
                try {
                    Bitmap.createScaledBitmap(bitmap, sw, sh, true)
                } catch (_: Throwable) {
                    bitmap
                }
            } else {
                bitmap
            }

            var rSum = 0L
            var gSum = 0L
            var bSum = 0L
            var count = 0L
            try {
                val pixels = IntArray(scaled.width * scaled.height)
                scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
                for (px in pixels) {
                    val alpha = (px ushr 24) and 0xFF
                    if (alpha < 128) continue
                    val r = (px shr 16) and 0xFF
                    val g = (px shr 8) and 0xFF
                    val b = px and 0xFF
                    if (r < 18 && g < 18 && b < 18) continue
                    rSum += r
                    gSum += g
                    bSum += b
                    count++
                }
            } catch (_: Throwable) {
                return DEFAULT
            } finally {
                if (scaled !== bitmap && !scaled.isRecycled) {
                    try {
                        scaled.recycle()
                    } catch (_: Throwable) {
                    }
                }
            }

            if (count <= 0L) return DEFAULT
            val avgR = (rSum / count).toInt().coerceIn(0, 255)
            val avgG = (gSum / count).toInt().coerceIn(0, 255)
            val avgB = (bSum / count).toInt().coerceIn(0, 255)

            val hsv = FloatArray(3)
            Color.RGBToHSV(avgR, avgG, avgB, hsv)
            val hue = hsv[0]
            val sat = hsv[1]
            val value = hsv[2]

            // Carátula B/N, gris o casi monocromática: paleta neutra legible.
            // El chroma además del canal de saturación evita el tinte verde de
            // los grises oscuros (p. ej. portadas negras/blanco y negro).
            val chroma = max(avgR, max(avgG, avgB)) - min(avgR, min(avgG, avgB))
            if (chroma < 14 || sat < 0.16f) {
                return AccentPalette(
                    primary = NEUTRAL_PRIMARY,
                    dim = NEUTRAL_DIM,
                    selectionBg = NEUTRAL_SELECTION
                )
            }

            val primarySat = sat.coerceIn(0.18f, 0.90f)
            val primaryVal = value.coerceIn(0.72f, 0.98f)
            val primary = Color.HSVToColor(floatArrayOf(hue, primarySat, primaryVal))
            val dimVal = (primaryVal * 0.56f).coerceIn(0f, 1f)
            val dim = Color.HSVToColor(
                floatArrayOf(hue, primarySat.coerceAtMost(0.85f), dimVal)
            )
            val selectionBg = Color.HSVToColor(
                floatArrayOf(hue, primarySat.coerceAtMost(0.75f), 0.14f)
            )
            return AccentPalette(primary, dim, selectionBg)
        }
    }
}
