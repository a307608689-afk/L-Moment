package com.lmcamera.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 光圈叶片自绘 View：模拟机械光圈（虹膜）开合，用于「极致一瞬」进入仪式感动画的 L2 层。
 *
 * fraction：0 = 闭合（叶片覆盖中心），1 = 全开（孔径最大）。
 * 6 片叶片拼成环形，内孔随 fraction 由小到大张开；每片带金属明暗与描边，呈现机械感。
 *
 * 说明：L2 层为「锦上添花」，若真机观感不佳可整体摘除，不影响 L1 保底仪式感。
 */
class ApertureView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val bladeCount = 6
    private var fraction = 0f

    private val bladePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f
        color = 0x40FFFFFF
    }
    private val path = Path()
    private val outerRect = RectF()

    // 每片叶片的金属灰（明暗交替，模拟反光）
    private val shades = intArrayOf(
        Color.rgb(0x1A, 0x1A, 0x1D),
        Color.rgb(0x22, 0x22, 0x26),
        Color.rgb(0x16, 0x16, 0x19),
        Color.rgb(0x26, 0x26, 0x2A),
        Color.rgb(0x1C, 0x1C, 0x20),
        Color.rgb(0x20, 0x20, 0x24)
    )

    fun setOpenFraction(f: Float) {
        fraction = f.coerceIn(0f, 1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(width, height) / 2f * 0.94f
        if (r <= 0f) return
        val rIn = r * (0.06f + 0.94f * fraction)
        val overlapDeg = 6f
        val stepDeg = 360f / bladeCount
        outerRect.set(cx - r, cy - r, cx + r, cy + r)

        for (i in 0 until bladeCount) {
            val a0 = i * stepDeg - overlapDeg / 2
            val a1 = (i + 1) * stepDeg + overlapDeg / 2
            val a0Rad = a0 * PI / 180.0
            val a1Rad = a1 * PI / 180.0
            path.reset()
            // 内孔顶点（六边形边）
            path.moveTo(cx + (rIn * cos(a0Rad)).toFloat(), cy + (rIn * sin(a0Rad)).toFloat())
            path.lineTo(cx + (rIn * cos(a1Rad)).toFloat(), cy + (rIn * sin(a1Rad)).toFloat())
            // 外弧（从 a1 逆时针回到 a0）
            path.addArc(outerRect, a1, -(a1 - a0))
            path.close()
            bladePaint.color = shades[i % shades.size]
            canvas.drawPath(path, bladePaint)
            canvas.drawPath(path, edgePaint)
        }
    }
}
