package com.family.home.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Bitmap
import android.animation.ValueAnimator
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.ColorUtils
import com.family.home.data.Tile

/**
 * 一个色块。三种内容：圆形真人照片 / 应用图标 / 相册占位。
 * 高亮 = 6dp 白边 + 呼吸光晕，不做缩放（3×2 格子已经够大，缩放会顶到邻格）。
 */
class TileView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var label: String = ""
        set(v) {
            field = v
            contentDescription = v
            labelLayout = null
            invalidate()
        }

    var bgColor: Int = 0xFF2E7D32.toInt()
        set(v) { field = v; invalidate() }

    var kind: Tile.Kind = Tile.Kind.PERSON
        set(value) { field = value; invalidate() }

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
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        isFakeBoldText = true
    }
    private var labelLayout: StaticLayout? = null
    private val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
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
        invalidate()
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

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        labelLayout = null
    }

    override fun onDraw(canvas: Canvas) {
        val r = dp(24f)
        rect.set(dp(6f), dp(6f), width - dp(6f), height - dp(6f))

        // 底色
        fillPaint.color = bgColor
        canvas.drawRoundRect(rect, r, r, fillPaint)

        // 浅色块用黑字、深色块用白字，照片和文字不依赖单一颜色辨认。
        val foreground = if (ColorUtils.calculateLuminance(bgColor) > 0.179) Color.BLACK else Color.WHITE
        textPaint.color = foreground
        textPaint.textSize = minOf(30f * resources.displayMetrics.scaledDensity, rect.height() * 0.23f)
        val labelWidth = (rect.width() - dp(24f)).toInt().coerceAtLeast(1)
        val text = labelLayout ?: StaticLayout.Builder.obtain(label, 0, label.length, textPaint, labelWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setMaxLines(2)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build().also { labelLayout = it }

        // 文字最多两行，头像使用剩余空间，放大系统字体时也不互相覆盖。
        val cx = width / 2f
        val imgD = minOf(rect.width() * 0.60f, rect.height() - text.height - dp(40f)).coerceAtLeast(0f)
        val blockHeight = imgD + dp(14f) + text.height
        val top = rect.top + ((rect.height() - blockHeight) / 2f).coerceAtLeast(dp(8f))
        val cy = top + imgD / 2f
        val target = photo ?: icon
        if (target != null) {
            canvas.save()
            val circle = android.graphics.Path().apply {
                addCircle(cx, cy, imgD / 2f, android.graphics.Path.Direction.CW)
            }
            canvas.clipPath(circle)
            // 旧式图标可能已带透明圆角；补满圆形底色，不能只裁剪后仍露出方形轮廓。
            if (photo == null && icon != null) {
                fillPaint.color = Color.BLACK
                fillPaint.alpha = 255
                canvas.drawCircle(cx, cy, imgD / 2f, fillPaint)
            }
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
        } else if (imgD > 0f) {
            drawPlaceholder(canvas, cx, cy, imgD, foreground)
        }

        // 大字完整显示两行；超长名称省略，辅助朗读仍保留完整称呼。
        if (label.isNotEmpty()) {
            canvas.save()
            canvas.translate(cx - labelWidth / 2f, top + imgD + dp(14f))
            text.draw(canvas)
            canvas.restore()
        }

        // 高亮
        if (highlighted) {
            glowPaint.strokeWidth = dp(14f)
            glowPaint.color = Color.WHITE
            glowPaint.alpha = (70 * breath).toInt()
            canvas.drawRoundRect(rect, r, r, glowPaint)

            strokePaint.strokeWidth = dp(6f)
            strokePaint.color = foreground
            canvas.drawRoundRect(rect, r, r, strokePaint)
        }
    }

    private fun drawPlaceholder(canvas: Canvas, centerX: Float, centerY: Float, diameter: Float, foreground: Int) {
        val radius = diameter / 2f
        fillPaint.color = foreground
        fillPaint.alpha = 28
        canvas.drawCircle(centerX, centerY, radius, fillPaint)
        fillPaint.alpha = 255
        fillPaint.color = foreground
        if (kind == Tile.Kind.PERSON) {
            canvas.drawCircle(centerX, centerY - radius * 0.30f, radius * 0.25f, fillPaint)
            canvas.drawRoundRect(centerX - radius * 0.48f, centerY + radius * 0.08f,
                centerX + radius * 0.48f, centerY + radius * 0.62f, radius * 0.22f, radius * 0.22f, fillPaint)
        } else {
            strokePaint.color = foreground
            strokePaint.strokeWidth = dp(3f)
            canvas.drawRoundRect(centerX - radius * 0.58f, centerY - radius * 0.45f,
                centerX + radius * 0.58f, centerY + radius * 0.45f, dp(7f), dp(7f), strokePaint)
            canvas.drawCircle(centerX + radius * 0.25f, centerY - radius * 0.16f, radius * 0.10f, fillPaint)
            val mountain = android.graphics.Path().apply {
                moveTo(centerX - radius * 0.48f, centerY + radius * 0.34f)
                lineTo(centerX - radius * 0.10f, centerY - radius * 0.08f)
                lineTo(centerX + radius * 0.34f, centerY + radius * 0.34f)
                close()
            }
            canvas.drawPath(mountain, fillPaint)
        }
    }
}
