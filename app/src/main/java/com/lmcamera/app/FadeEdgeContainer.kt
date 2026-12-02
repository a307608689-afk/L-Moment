package com.lmcamera.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout

/**
 * 滑动渐隐容器（严格对齐 Inkvol「智能书夹」横滚行 SystemFoldersRow 的双缘渐隐设计）：
 * - 离屏层内 **DST_IN** 只淡出本容器内容的 alpha，不叠色——玻璃透底场景唯一正确做法
 *   （Android 原生 fadingEdge 会画背景色渐变，会污染照片透底）；
 * - 渐隐带宽 = 容器宽/高的 8%（Inkvol 口径 0→T / 0.08→实 / 0.92→实 / 1→T）；
 * - **起点缘仅在滚动过后渐隐**（水平=scrollX>0、垂直=scrollY>0），与 Inkvol pastStart 语义一致；
 * - horizontal 包 HorizontalScrollView、vertical 包滚动网格/列表；滚动态变化自动失效重绘。
 *
 * 用法：把滚动容器作为唯一子 View 放进本容器。
 */
class FadeEdgeContainer @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        const val HORIZONTAL = 0
        const val VERTICAL = 1

        private const val TRANSPARENT = 0x00000000
        private val BLACK_MASK = 0xFF000000.toInt()
    }

    /** HORIZONTAL / VERTICAL */
    var fadeOrientation: Int = HORIZONTAL

    /** 渐隐带占比（Inkvol = 0.08f） */
    var fadeFraction: Float = 0.08f

    private val fadePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var shader: LinearGradient? = null
    private var shaderKey = 0L

    private val scrollWatcher = View.OnScrollChangeListener { _, _, _, _, _ -> invalidate() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // 监听唯一滚动子件的滚动：起点缘显隐/失效重绘（Inkvol 用 draw 作用域读 state，这里等价）
        (0 until childCount).forEach { getChildAt(it).setOnScrollChangeListener(scrollWatcher) }
    }

    override fun dispatchDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) {
            super.dispatchDraw(canvas)
            return
        }
        val sc = canvas.saveLayer(null, null)
        super.dispatchDraw(canvas)

        // 双端判断（用户定稿）：滑到顶 → 顶缘不渐隐；滑到底 → 底缘不渐隐
        val (scroll, maxScroll) = scrollState()
        val fadeStart = scroll > 0
        val fadeEnd = scroll < maxScroll
        if (!fadeStart && !fadeEnd) {
            // 内容不足一屏 / 已在极端位置且无可滚动余量：不做任何渐隐
            canvas.restoreToCount(sc)
            return
        }
        val key = (w.toLong() shl 32) or (h.toLong() shl 12) or
            (if (fadeStart) 2L else 0L) or (if (fadeEnd) 1L else 0L)
        if (shader == null || shaderKey != key) {
            val frac = if (fadeOrientation == HORIZONTAL) (w * fadeFraction / w) else (h * fadeFraction / h)
            val f = frac.coerceAtMost(0.4f)
            shader = if (fadeOrientation == HORIZONTAL) {
                LinearGradient(
                    0f, 0f, w.toFloat(), 0f,
                    buildColors(fadeStart, fadeEnd),
                    buildPositions(f, fadeStart, fadeEnd),
                    Shader.TileMode.CLAMP
                )
            } else {
                LinearGradient(
                    0f, 0f, 0f, h.toFloat(),
                    buildColors(fadeStart, fadeEnd),
                    buildPositions(f, fadeStart, fadeEnd),
                    Shader.TileMode.CLAMP
                )
            }
            shaderKey = key
        }
        fadePaint.shader = shader
        fadePaint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), fadePaint)
        fadePaint.xfermode = null
        canvas.restoreToCount(sc)
    }

    /** 当前滚动位置与最大可滚动距离（水平/垂直） */
    private fun scrollState(): Pair<Int, Int> {
        var scroll = 0
        var max = 0
        for (i in 0 until childCount) {
            val sv = getChildAt(i)
            if (fadeOrientation == HORIZONTAL) {
                scroll += sv.scrollX
                val contentW = (sv as? android.view.ViewGroup)?.getChildAt(0)?.width ?: sv.width
                max = maxOf(max, contentW - sv.width)
            } else {
                scroll += sv.scrollY
                val contentH = (sv as? android.view.ViewGroup)?.getChildAt(0)?.height ?: sv.height
                max = maxOf(max, contentH - sv.height)
            }
        }
        return scroll to max
    }

    /** 4 段色：两端各自独立渐隐 */
    private fun buildColors(fadeStart: Boolean, fadeEnd: Boolean): IntArray = when {
        fadeStart && fadeEnd -> intArrayOf(TRANSPARENT, BLACK_MASK, BLACK_MASK, TRANSPARENT)
        fadeStart -> intArrayOf(TRANSPARENT, BLACK_MASK, BLACK_MASK, BLACK_MASK)
        else -> intArrayOf(BLACK_MASK, BLACK_MASK, BLACK_MASK, TRANSPARENT)
    }

    private fun buildPositions(f: Float, fadeStart: Boolean, fadeEnd: Boolean): FloatArray = when {
        fadeStart && fadeEnd -> floatArrayOf(0f, f, 1f - f, 1f)
        fadeStart -> floatArrayOf(0f, f, 1f - f, 1f)
        else -> floatArrayOf(0f, f, 1f - f, 1f)
    }

}
