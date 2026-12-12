package com.doing.browser

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat

/**
 * 取景框遮罩：四周压暗、四角描边、中间一条往返的扫描线。
 *
 * 只负责画，不参与识别。所有尺寸都按「短的边框」推导，横竖屏都不会失控。
 */
class ScanOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val frame = RectF()

    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.scan_mask)
    }

    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = ContextCompat.getColor(context, R.color.scan_frame)
        strokeWidth = dp(3f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.scan_line)
    }

    private val cornerPath = Path()

    private var animator: ValueAnimator? = null
    private var progress = 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val side = minOf(w * 0.72f, dp(270f), h * 0.5f)
        val cx = w / 2f
        val cy = h * 0.44f
        frame.set(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f)

        val half = dp(1.2f)
        linePaint.shader = LinearGradient(
            frame.left + dp(10f), 0f, frame.right - dp(10f), 0f,
            intArrayOf(
                linePaint.color and 0x00FFFFFF,
                linePaint.color,
                linePaint.color,
                linePaint.color and 0x00FFFFFF
            ),
            floatArrayOf(0f, 0.18f, 0.82f, 1f),
            Shader.TileMode.CLAMP
        )

        cornerPath.reset()
        val len = dp(22f)
        // 左上
        cornerPath.moveTo(frame.left, frame.top + len)
        cornerPath.lineTo(frame.left, frame.top)
        cornerPath.lineTo(frame.left + len, frame.top)
        // 右上
        cornerPath.moveTo(frame.right - len, frame.top)
        cornerPath.lineTo(frame.right, frame.top)
        cornerPath.lineTo(frame.right, frame.top + len)
        // 左下
        cornerPath.moveTo(frame.left, frame.bottom - len)
        cornerPath.lineTo(frame.left, frame.bottom)
        cornerPath.lineTo(frame.left + len, frame.bottom)
        // 右下
        cornerPath.moveTo(frame.right, frame.bottom - len)
        cornerPath.lineTo(frame.right, frame.bottom)
        cornerPath.lineTo(frame.right - len, frame.bottom)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (frame.isEmpty) return

        // 四周压暗，中间留空
        canvas.drawRect(0f, 0f, width.toFloat(), frame.top, maskPaint)
        canvas.drawRect(0f, frame.bottom, width.toFloat(), height.toFloat(), maskPaint)
        canvas.drawRect(0f, frame.top, frame.left, frame.bottom, maskPaint)
        canvas.drawRect(frame.right, frame.top, width.toFloat(), frame.bottom, maskPaint)

        canvas.drawPath(cornerPath, cornerPaint)

        val travel = frame.height() - dp(14f)
        val y = frame.top + dp(7f) + progress * travel
        canvas.drawRect(
            frame.left + dp(10f), y - dp(1.2f),
            frame.right - dp(10f), y + dp(1.2f),
            linePaint
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startScanLine()
    }

    override fun onDetachedFromWindow() {
        stopScanLine()
        super.onDetachedFromWindow()
    }

    fun pause() {
        animator?.pause()
    }

    fun resume() {
        animator?.resume()
    }

    private fun startScanLine() {
        if (animator != null) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2200L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = LinearInterpolator()
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopScanLine() {
        animator?.cancel()
        animator = null
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
