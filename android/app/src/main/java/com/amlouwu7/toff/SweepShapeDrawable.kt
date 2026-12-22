package com.amlouwu7.toff

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * Drawable simple con relleno y borde redondeados que admite [Shader] tanto en
 * el relleno como en el trazo. Lo usa el acento dinámico de la UI para el
 * degradado horizontal (animación fade izquierda → derecha) sin crear recursos
 * XML por color.
 */
class SweepShapeDrawable(
    private val cornerRadius: Float = 0f,
    fillColor: Int = Color.TRANSPARENT,
    private val strokeWidth: Float = 0f,
    strokeColor: Int = Color.TRANSPARENT
) : Drawable() {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = fillColor
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = this@SweepShapeDrawable.strokeWidth
        color = strokeColor
    }
    private val rect = RectF()
    private var drawAlpha = 255

    fun setFillColor(color: Int) {
        fillPaint.shader = null
        fillPaint.color = color
        fillPaint.alpha = drawAlpha
        invalidateSelf()
    }

    fun setFillShader(shader: Shader?) {
        fillPaint.shader = shader
        if (shader == null) fillPaint.alpha = drawAlpha
        invalidateSelf()
    }

    fun setStrokeColor(color: Int) {
        strokePaint.shader = null
        strokePaint.color = color
        strokePaint.alpha = drawAlpha
        invalidateSelf()
    }

    fun setStrokeShader(shader: Shader?) {
        strokePaint.shader = shader
        if (shader == null) strokePaint.alpha = drawAlpha
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val inset = if (strokeWidth > 0f) strokeWidth / 2f else 0f
        rect.set(
            b.left + inset,
            b.top + inset,
            b.right - inset,
            b.bottom - inset
        )
        if (rect.isEmpty) return

        val hasFill = fillPaint.shader != null || fillPaint.color != Color.TRANSPARENT
        if (hasFill) {
            if (cornerRadius > 0f) {
                canvas.drawRoundRect(rect, cornerRadius, cornerRadius, fillPaint)
            } else {
                canvas.drawRect(rect, fillPaint)
            }
        }
        val hasStroke = strokeWidth > 0f &&
            (strokePaint.shader != null || strokePaint.color != Color.TRANSPARENT)
        if (hasStroke) {
            if (cornerRadius > 0f) {
                canvas.drawRoundRect(rect, cornerRadius, cornerRadius, strokePaint)
            } else {
                canvas.drawRect(rect, strokePaint)
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        drawAlpha = alpha.coerceIn(0, 255)
        fillPaint.alpha = drawAlpha
        strokePaint.alpha = drawAlpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
