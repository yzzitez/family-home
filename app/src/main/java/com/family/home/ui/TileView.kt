package com.family.home.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Shader
import android.animation.ValueAnimator
import android.util.AttributeSet
import android.view.View

/**
 * 一个色块。三种内容：圆形真人照片 / 应用图标 / 相册占位。
 * 高亮 = 6dp 白边 + 呼吸光晕，不做缩放（3×2 格子已经够大，缩放会顶到邻格）。
 */
class TileView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var label: String = ""
        set(v) { field = v; invalidate() }

    var bgColor: Int = 0xFF2E7D32.toInt()
        set(v) { field = v; invalidate() }

    private var photo: Bitmap? = null
    private var icon: Bitmap? = null

    var highlighted: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            if (v) startBreath() else stopBreath()
            invalidate()
        }

    private var breath = 0f
    private var anim: ValueAnimator? = null

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    fun setPhoto(bmp: Bitmap?) {
        photo = bmp
        validate()
    }

    fun setIcon(bmp: Bitmap?) {
        icon = bmp
        validate()
    }

    private fun validate() {
        if (photo != null || icon != null) invalidate()
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    private fun startBreath() {
        anim?.cancel()
        anim = ValueAnimator.ofFloat(0.35f, 1f).apply {
            duration = 900
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            addUpdateListener {
                breath = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopBreath() {
        anim?.cancel()
        anim = null
        breath = 0f
    }

    override fun onDetachedFromWindow() {
        stopBreath()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val r = dp(24f)
        rect.set(dp(6f), dp(6f), width - dp(6f), height - dp(6f))

        // 底色
        fillPaint.color = bgColor
        canvas.drawRoundRect(rect, r, r, fillPaint)

        // 内容：图片直径取较窄边的一半
        val cx = width / 2f
        val imgD = minOf(width, height) * 0.46f
        val cy = height * 0.44f
        val target = photo ?: icon
        if (target != null) {
            canvas.save()
            val circle = android.graphics.Path().apply {
                addCircle(cx, cy, imgD / 2f, android.graphics.Path.Direction.CW)
            }
            canvas.clipPath(circle)
            val side = minOf(target.width, target.height).toFloat()
            // 源矩形必须是整型 Rect（Canvas 没有 RectF 源的 drawBitmap 重载）
            val src = android.graphics.Rect(
                ((target.width - side) / 2f).toInt(), ((target.height - side) / 2f).toInt(),
                ((target.width + side) / 2f).toInt(), ((target.height + side) / 2f).toInt()
            )
            if (side > 0f && imgD > 0f && src.width() > 0 && src.height() > 0) {
                val dst = android.graphics.RectF(cx - imgD / 2f, cy - imgD / 2f, cx + imgD / 2f, cy + imgD / 2f)
                canvas.drawBitmap(target, src, dst, imgPaint)
            }
            canvas.restore()
        }

        // 称呼（小字，给家属看）
        if (label.isNotEmpty()) {
            textPaint.textSize = dp(20f)
            canvas.drawText(label, cx, height * 0.44f + imgD / 2f + dp(34f), textPaint)
        }

        // 高亮
        if (highlighted) {
            glowPaint.strokeWidth = dp(14f)
            glowPaint.color = Color.WHITE
            glowPaint.alpha = (70 * breath).toInt()
            canvas.drawRoundRect(rect, r, r, glowPaint)

            strokePaint.strokeWidth = dp(6f)
            strokePaint.color = Color.WHITE
            canvas.drawRoundRect(rect, r, r, strokePaint)
        }
    }
}
