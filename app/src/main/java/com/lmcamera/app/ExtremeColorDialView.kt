package com.lmcamera.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 「极致一瞬」底部胶片舱拨盘（docs/极致一瞬.md §6.1）。
 *
 * 结构：左 62% 胶片区（固定片门 + 可滑动胶片条，齿孔随片走），右 38% 机身读数区
 * （代号 / 名称·风味 / 机身·DCP + FRAME 计数窗）。选中格停在片门内带信号红描边。
 *
 * 交互：点选不同格 → 进位动画 → [onSelect]；点选当前格 → 装卷确认脉冲 → [onConfirmCurrent]；
 * N>1 支持横向拖动（松手吸附最近格、两端橡皮筋）。
 * 禁用态：[setDialEnabled] false → 整体 35% 透明且不可点（显影/导入/导出期间）。
 */
class ExtremeColorDialView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private val ACCENT = 0xFFFF3B30.toInt()
        private const val SWITCH_MS = 300L
    }

    var onSelect: ((ExtremeColorProfile) -> Unit)? = null
    var onConfirmCurrent: (() -> Unit)? = null

    private var profiles: List<ExtremeColorProfile> = emptyList()
    private var selectedIndex = 0
    private var userEnabled = true

    // ---- 动画状态 ----
    private var stripOffset = 0f        // 胶片位移（进位动画，px）
    private var dragOffset = 0f         // 拖动位移（px）
    private var gateFlash = 0f          // 片门闪光 0..1
    private var counterShake = 0f       // 计数窗轻震（px）
    private var counterFrom = "01"
    private var counterTo = "01"
    private var counterRoll = 1f        // 1 = 稳定显示 counterTo

    private var stripAnim: ValueAnimator? = null
    private var flashAnim: ValueAnimator? = null
    private var rollAnim: ValueAnimator? = null
    private var shakeAnim: ValueAnimator? = null
    private var alphaAnim: ValueAnimator? = null

    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    // 胶片区左右渐隐（shader 按 View 宽度缓存，宽度不变不重建）
    private var fadeShaderWidth = -1

    private val fadeRightPaint = Paint()

    // ---- 画笔 ----
    private val bandPaint = Paint().apply { color = 0x80000000.toInt() }


    private val sprocketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x1FFFFFFF.toInt() }
    private val frameFillSelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x24FFFFFF.toInt() }
    private val frameStrokeSelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(1.2f); color = ACCENT
    }
    private val frameStrokeIdlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(1f); color = 0x1FFFFFFF
    }
    /** 未选格凹槽质感：上内侧阴影 + 下内侧微高光（替代灰底卡片，做出凹进片位的一线立体）。 */
    private val frameGrooveShadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(1f); color = 0x40000000
    }
    private val frameGrooveLightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(1f); color = 0x0DFFFFFF
    }
    private val swatchRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(1f); color = 0x66FFFFFF.toInt()
    }
    private val swatchFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gateStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(1.2f); color = ACCENT
    }
    private val gateFlashFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gateFlashStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = dp(1.6f)
    }
    private val trianglePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT }

    private val codeBigPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        color = 0xFFFFFFFF.toInt(); letterSpacing = 0.14f
    }
    private val descPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        color = 0xFFB0B0B6.toInt()
    }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE; color = 0xFF7A7A82.toInt(); letterSpacing = 0.08f
    }
    private val frameLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE; color = 0xFF5A5A62.toInt(); letterSpacing = 0.2f
    }
    private val counterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD); color = ACCENT
    }
    private val frameNamePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        color = 0xFFE8E8EA.toInt()
    }
    private val frameCodePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE; color = 0xFF9A9AA0.toInt(); letterSpacing = 0.16f
    }
    private val truncateBuf = StringBuilder()

    init {
        isClickable = true
        isFocusable = true
    }

    // ------------------------------------------------------------------
    // 外部接口
    // ------------------------------------------------------------------

    fun setProfiles(list: List<ExtremeColorProfile>, selectedId: String) {
        profiles = list
        selectedIndex = list.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
        counterFrom = counterText(selectedIndex)
        counterTo = counterFrom
        counterRoll = 1f
        updateContentDescription()
        invalidate()
    }

    /** 当前选中档位。 */
    fun currentProfile(): ExtremeColorProfile? = profiles.getOrNull(selectedIndex)

    /** 同步外部状态（切色成功确认 / 失败回退）。 */
    fun setSelected(id: String, animate: Boolean) {
        val idx = profiles.indexOfFirst { it.id == id }
        if (idx < 0 || idx == selectedIndex) return
        val old = selectedIndex
        selectedIndex = idx
        if (animate) {
            val sd = signedDelta(old, idx, profiles.size)
            startSwitchAnim(old, idx, fromOffset = sd * step(), haptic = false)
        } else {
            stripOffset = 0f
            counterFrom = counterText(idx); counterTo = counterFrom; counterRoll = 1f
        }
        updateContentDescription()
        invalidate()
    }

    /** 禁用态：显影/导入/导出期间 35% 透明不可点。 */
    fun setDialEnabled(enabled: Boolean) {
        if (userEnabled == enabled) return
        userEnabled = enabled
        isClickable = enabled
        alphaAnim?.cancel()
        alphaAnim = ValueAnimator.ofFloat(alpha, if (enabled) 1f else 0.35f).apply {
            duration = 150
            addUpdateListener { alpha = it.animatedValue as Float }
            start()
        }
    }

    /** 「装卷确认」脉冲：点当前格（N=1 或重复点选）。 */
    fun playConfirm() {
        startGateFlash()
        shakeAnim?.cancel()
        shakeAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                counterShake = sin(it.animatedFraction * Math.PI * 3).toFloat() * dp(1.5f)
                invalidate()
            }
            start()
        }
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    /** 进入覆盖层时的开机闪（片门闪光 + 计数轮 00→当前）。 */
    fun playBoot() {
        startGateFlash()
        startCounterRoll("00", counterText(selectedIndex))
    }

    fun cancelAnimators() {
        listOf(stripAnim, flashAnim, rollAnim, shakeAnim, alphaAnim).forEach { it?.cancel() }
        stripOffset = 0f; dragOffset = 0f; gateFlash = 0f; counterShake = 0f; counterRoll = 1f
    }

    // ------------------------------------------------------------------
    // 选择与动画
    // ------------------------------------------------------------------

    private fun counterText(idx: Int): String = "%02d".format(idx + 1)

    private fun startSwitchAnim(old: Int, new: Int, fromOffset: Float, haptic: Boolean) {
        stripAnim?.cancel()
        stripOffset = fromOffset
        stripAnim = ValueAnimator.ofFloat(fromOffset, 0f).apply {
            duration = SWITCH_MS
            interpolator = OvershootInterpolator(1.1f)
            addUpdateListener { stripOffset = it.animatedValue as Float; invalidate() }
            start()
        }
        startGateFlash()
        startCounterRoll(counterText(old), counterText(new))
        if (haptic) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun startGateFlash() {
        flashAnim?.cancel()
        flashAnim = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { gateFlash = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun startCounterRoll(from: String, to: String) {
        if (from == to) return
        counterFrom = from
        counterTo = to
        rollAnim?.cancel()
        rollAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { counterRoll = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun commitSelection(old: Int, new: Int, fromOffset: Float) {
        selectedIndex = new
        startSwitchAnim(old, new, fromOffset, haptic = true)
        onSelect?.invoke(profiles[new])
        updateContentDescription()
    }

    // ------------------------------------------------------------------
    // 触摸
    // ------------------------------------------------------------------

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!userEnabled || profiles.isEmpty()) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y
                dragging = false
                dragOffset = 0f
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                if (!dragging && abs(dx) > touchSlop && profiles.size > 1) dragging = true
                if (dragging) {
                    dragOffset = dx      // 环形胶片无端点，不做橡皮筋
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    val off = dragOffset
                    dragOffset = 0f
                    val n = profiles.size
                    val steps = (-off / step()).roundToInt()
                    val target = wrapIndex(selectedIndex + steps, n)
                    if (event.actionMasked == MotionEvent.ACTION_CANCEL || steps == 0) {
                        animateStrip(off)
                    } else {
                        val sd = signedDelta(selectedIndex, target, n)
                        commitSelection(selectedIndex, target, sd * step() + off)
                    }
                } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                    val idx = hitFrame(event.x, event.y)
                    if (idx >= 0) {
                        if (idx == selectedIndex) {
                            playConfirm()
                            onConfirmCurrent?.invoke()
                        } else {
                            val n = profiles.size
                            commitSelection(selectedIndex, idx,
                                signedDelta(selectedIndex, idx, n) * step())
                        }
                    }
                }
                dragging = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun animateStrip(from: Float) {
        stripAnim?.cancel()
        stripOffset = from
        stripAnim = ValueAnimator.ofFloat(from, 0f).apply {
            duration = SWITCH_MS
            interpolator = OvershootInterpolator(1.1f)
            addUpdateListener { stripOffset = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    /** 命中检测（与绘制同源：环形槽位，取最近的一张）。 */
    private fun hitFrame(x: Float, y: Float): Int {
        if (y < 0f || y > height) return -1
        val m = metrics()
        val n = profiles.size
        if (n == 0) return -1
        val offset = stripOffset + dragOffset
        val half = m.frameW / 2 + dp(4f)
        var best = -1
        var bestDist = Float.MAX_VALUE
        fun consider(idx: Int, sd: Int) {
            val cx = m.gateCx + sd * m.step + offset
            val d = abs(x - cx)
            if (d <= half && d < bestDist) {
                best = idx
                bestDist = d
            }
        }
        if (n == 2) {
            consider(selectedIndex, 0)
            val other = (selectedIndex + 1) % 2
            consider(other, -1)
            consider(other, 1)
        } else {
            for (i in 0 until n) consider(i, signedDelta(selectedIndex, i, n))
        }
        return best
    }

    // ------------------------------------------------------------------
    // 绘制
    // ------------------------------------------------------------------

    private class Metrics(
        val padL: Float, val separatorX: Float, val gateCx: Float,
        val frameW: Float, val frameH: Float, val step: Float,
    )

    private fun metrics(): Metrics {
        // 左边界贴着 View 左缘：首格左缘与下方「导入 RAW」按钮左缘对齐
        val padL = 0f
        val contentW = width - dp(22f)
        val separatorX = contentW * 0.62f
        val gap = dp(8f)
        val stripW = separatorX - padL
        // 3 卡 + 2 间隙 + 右侧 10dp 余量；窄屏自动缩卡
        val fitW = (stripW - dp(10f) - 2 * gap) / 3f
        val frameW = minOf(dp(66f), fitW).coerceAtLeast(dp(40f))
        // 片门定在首格贴边后的位置：左卡 left = 0
        val gateCx = 1.5f * frameW + gap
        return Metrics(padL, separatorX, gateCx, frameW, dp(46f), frameW + gap)
    }

    /** 环形序号差：结果落在 (-n/2, n/2]，用于绘制/动画的最短路径。 */
    private fun signedDelta(from: Int, to: Int, n: Int): Int {
        if (n <= 1) return 0
        var d = (to - from) % n
        if (d < 0) d += n
        if (d * 2 > n) d -= n
        return d
    }

    private fun wrapIndex(i: Int, n: Int): Int = ((i % n) + n) % n

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || profiles.isEmpty()) return
        val m = metrics()
        val cy = h / 2f

        canvas.drawRect(0f, 0f, w, h, bandPaint)

        // 胶片区（裁剪）：环形胶片——选中卡居中，左右邻按最短路径排布，首尾相接
        val save = canvas.save()
        canvas.clipRect(m.padL, 0f, m.separatorX, h)
        val offset = stripOffset + dragOffset
        val n = profiles.size
        val visibleIdx = ArrayList<Int>(3)
        val centers = ArrayList<Float>(3)
        val slot = { idx: Int, sd: Int ->
            val cx = m.gateCx + sd * m.step + offset
            if (cx + m.frameW / 2 >= m.padL - dp(4f) && cx - m.frameW / 2 <= m.separatorX + dp(4f)) {
                visibleIdx.add(idx)
                centers.add(cx)
            }
        }
        if (n == 2) {
            // 两档时环形两侧都是同一张邻卡，左右各画一份
            slot(selectedIndex, 0)
            val other = (selectedIndex + 1) % 2
            slot(other, -1)
            slot(other, 1)
        } else {
            for (i in 0 until n) slot(i, signedDelta(selectedIndex, i, n))
        }
        val frameRects = ArrayList<RectF>(centers.size)
        for (cx in centers) {
            frameRects.add(RectF(cx - m.frameW / 2, cy - m.frameH / 2,
                cx + m.frameW / 2, cy + m.frameH / 2))
        }
        // 齿孔只画在胶片可见范围（首格左缘 ~ 末格右缘），空白区不留漂浮竖条
        var rangeLeft = Float.MAX_VALUE
        var rangeRight = -Float.MAX_VALUE
        for (r in frameRects) {
            if (r.left < rangeLeft) rangeLeft = r.left
            if (r.right > rangeRight) rangeRight = r.right
        }
        if (frameRects.isNotEmpty()) {
            drawSprockets(canvas, h, m.padL, m.separatorX, frameRects,
                (rangeLeft + dp(8f)).coerceAtLeast(m.padL),
                (rangeRight - dp(8f)).coerceAtMost(m.separatorX))
        }
        for (k in visibleIdx.indices) {
            drawFrame(canvas, profiles[visibleIdx[k]], centers[k], cy,
                visibleIdx[k] == selectedIndex, m)
        }
        // 右侧边缘渐隐：拖动中的卡片淡入暗盒，不再有刀切直线
        drawEdgeFades(canvas, m.separatorX, h)
        canvas.restoreToCount(save)

        drawGate(canvas, m.gateCx, cy, m.frameW, m.frameH)
        drawReadout(canvas, w, m.separatorX, cy)
    }

    /**
     * 齿孔只在片边：
     *  - 色格画面区不穿孔（真实胶片齿孔不穿画面，也避免透明卡片透出“刻度纹”）；
     *  - 只在 [rangeLeft, rangeRight]（首格到末格的胶片范围）内绘制，
     *    片头/片尾空白区不出现漂浮的齿孔小竖条。
     */
    private fun drawSprockets(canvas: Canvas, h: Float, padL: Float, separatorX: Float,
                              frames: List<RectF>, rangeLeft: Float, rangeRight: Float) {
        val spacing = dp(13f)
        val holeW = dp(2f)
        val holeH = dp(5f)
        if (rangeRight - rangeLeft < holeW) return
        val offset = stripOffset + dragOffset
        val shift = ((offset % spacing) + spacing) % spacing
        var x = padL - spacing + shift
        val rect = RectF()
        while (x < separatorX + spacing) {
            val inRange = x >= rangeLeft && x + holeW <= rangeRight
            rect.set(x, dp(4f), x + holeW, dp(4f) + holeH)
            if (inRange && !intersectsAny(rect, frames)) {
                canvas.drawRoundRect(rect, dp(1f), dp(1f), sprocketPaint)
            }
            rect.set(x, h - dp(9f), x + holeW, h - dp(9f) + holeH)
            if (inRange && !intersectsAny(rect, frames)) {
                canvas.drawRoundRect(rect, dp(1f), dp(1f), sprocketPaint)
            }
            x += spacing
        }
    }

    private fun intersectsAny(r: RectF, frames: List<RectF>): Boolean {
        for (f in frames) if (RectF.intersects(f, r)) return true
        return false
    }

    /** 胶片条右侧 ~12dp 的黑→透明渐变（画在卡片之上、裁切之内）；左缘贴边不渐隐。 */
    private fun drawEdgeFades(canvas: Canvas, right: Float, h: Float) {
        val fadeW = dp(12f)
        if (fadeShaderWidth != width) {
            fadeShaderWidth = width
            fadeRightPaint.shader = LinearGradient(right - fadeW, 0f, right, 0f,
                0x00000000, 0xFF000000.toInt(), Shader.TileMode.CLAMP)
        }
        // 左缘与按钮对齐、首格贴边，不做左侧渐隐（否则会把首格压暗）
        canvas.drawRect(right - fadeW, 0f, right, h, fadeRightPaint)
    }

    private fun drawFrame(canvas: Canvas, p: ExtremeColorProfile, cx: Float, cy: Float,
                          selected: Boolean, m: Metrics) {
        val left = cx - m.frameW / 2
        val top = cy - m.frameH / 2
        val rect = RectF(left, top, left + m.frameW, top + m.frameH)
        if (selected) {
            canvas.drawRoundRect(rect, dp(3f), dp(3f), frameFillSelPaint)
            canvas.drawRoundRect(rect, dp(3f), dp(3f), frameStrokeSelPaint)
        } else {
            // 无灰底：全透明 + 1dp 白 12% 细边 + 上阴影/下高光凹槽（格子"凹进"机身而非贴片）
            canvas.drawRoundRect(rect, dp(3f), dp(3f), frameStrokeIdlePaint)
            canvas.drawLine(left + dp(4f), top + dp(1.5f),
                left + m.frameW - dp(4f), top + dp(1.5f), frameGrooveShadePaint)
            canvas.drawLine(left + dp(4f), rect.bottom - dp(1.5f),
                left + m.frameW - dp(4f), rect.bottom - dp(1.5f), frameGrooveLightPaint)
        }
        // 色卡圆环 + 名称/代号，整体居中（66dp 窄卡：中文名 10sp / 代号 7.5sp）
        val swR = dp(6f)
        val maxTextW = m.frameW - dp(12f) - dp(6f) - dp(12f)
        frameNamePaint.textSize = sp(10f)
        frameCodePaint.textSize = sp(7.5f)
        val nameText = truncate(frameNamePaint, p.name, maxTextW)
        val codeText = truncate(frameCodePaint, p.code, maxTextW)
        val textW = maxOf(frameNamePaint.measureText(nameText),
            frameCodePaint.measureText(codeText))
        val blockW = dp(12f) + dp(6f) + textW
        val blockLeft = cx - blockW / 2f
        val swCx = blockLeft + dp(6f)
        val textX = blockLeft + dp(18f)
        swatchFillPaint.color = p.swatch
        canvas.drawCircle(swCx, cy, swR, swatchFillPaint)
        val ringA = swatchRingPaint.alpha
        swatchRingPaint.alpha = if (selected) 0x66 else 0x33
        canvas.drawCircle(swCx, cy, swR, swatchRingPaint)
        swatchRingPaint.alpha = ringA
        val nameA = frameNamePaint.alpha
        val codeA = frameCodePaint.alpha
        if (!selected) {
            frameNamePaint.alpha = 200   // 中文色名白 78%
            frameCodePaint.alpha = 96    // 英文代号 35%
        }
        canvas.drawText(nameText, textX, cy - dp(2f), frameNamePaint)
        canvas.drawText(codeText, textX, cy + dp(12f), frameCodePaint)
        frameNamePaint.alpha = nameA
        frameCodePaint.alpha = codeA
    }

    private fun drawGate(canvas: Canvas, gateCx: Float, cy: Float, frameW: Float, frameH: Float) {
        val left = gateCx - frameW / 2
        val top = cy - frameH / 2
        val rect = RectF(left, top, left + frameW, top + frameH)
        if (gateFlash > 0.01f) {
            val fa = gateFlashFillPaint.alpha
            gateFlashFillPaint.color = 0xFFFFFFFF.toInt()
            gateFlashFillPaint.alpha = (0.25f * gateFlash * 255).toInt()
            canvas.drawRoundRect(rect, dp(3f), dp(3f), gateFlashFillPaint)
            gateFlashFillPaint.alpha = fa
            val sa = gateFlashStrokePaint.alpha
            gateFlashStrokePaint.color = 0xFFFFFFFF.toInt()
            gateFlashStrokePaint.alpha = (0.6f * gateFlash * 255).toInt()
            canvas.drawRoundRect(rect, dp(3f), dp(3f), gateFlashStrokePaint)
            gateFlashStrokePaint.alpha = sa
        }
        canvas.drawRoundRect(rect, dp(3f), dp(3f), gateStrokePaint)
        // 上缘红三角
        val triW = dp(8f)
        val triH = dp(4f)
        val triTop = top - dp(6f)
        val path = Path()
        path.moveTo(gateCx - triW / 2, triTop)
        path.lineTo(gateCx + triW / 2, triTop)
        path.lineTo(gateCx, triTop + triH)
        path.close()
        canvas.drawPath(path, trianglePaint)
    }

    private fun drawReadout(canvas: Canvas, w: Float, separatorX: Float, cy: Float) {
        val p = profiles.getOrNull(selectedIndex) ?: return
        val readoutX = separatorX + dp(14f)
        val right = w - dp(22f)
        val areaW = right - readoutX
        if (areaW <= dp(60f)) return

        // 计数窗（右对齐纵排：FRAME + 01/01，滚动/轻震）
        counterPaint.textSize = sp(10f)
        frameLabelPaint.textSize = sp(7f)
        val counterText = "${counterText(selectedIndex)} / ${"%02d".format(profiles.size)}"
        val counterW = counterPaint.measureText(counterText)
        val roll = dp(12f)
        val counterCy = cy + dp(16f)
        val frameLabel = "FRAME"
        canvas.drawText(frameLabel, right - frameLabelPaint.measureText(frameLabel),
            cy - dp(10f), frameLabelPaint)
        val counterLeft = right - counterW
        val save = canvas.save()
        canvas.clipRect(counterLeft - dp(4f), counterCy - roll, right, counterCy + roll)
        if (counterRoll >= 1f) {
            canvas.drawText(counterText, counterLeft + counterShake, counterCy, counterPaint)
        } else {
            val pr = counterRoll
            val a = counterPaint.alpha
            counterPaint.alpha = ((1f - pr) * 255).toInt()
            canvas.drawText(counterFrom, counterLeft + counterShake, counterCy - pr * roll, counterPaint)
            counterPaint.alpha = (pr * 255).toInt()
            canvas.drawText(counterTo, counterLeft + counterShake, counterCy + (1f - pr) * roll, counterPaint)
            counterPaint.alpha = a
        }
        canvas.restoreToCount(save)

        // 左列：代号 / 名称·风味 / 机身·DCP（窄屏自动隐藏第三行）
        val textMax = areaW - counterW - dp(16f)
        if (textMax <= dp(40f)) return
        codeBigPaint.textSize = sp(13f)
        descPaint.textSize = sp(10f)
        val showBody = areaW >= dp(150f)
        bodyPaint.textSize = sp(8.5f)
        val codeH = codeBigPaint.fontMetrics.bottom - codeBigPaint.fontMetrics.top
        val descH = descPaint.fontMetrics.bottom - descPaint.fontMetrics.top
        val bodyH = if (showBody) bodyPaint.fontMetrics.bottom - bodyPaint.fontMetrics.top else 0f
        val gap = dp(3f)
        val blockH = codeH + gap + descH + (if (showBody) gap + bodyH else 0f)
        var y = cy - blockH / 2
        canvas.drawText(truncate(codeBigPaint, p.code, textMax),
            readoutX, y - codeBigPaint.fontMetrics.top, codeBigPaint)
        y += codeH + gap
        canvas.drawText(truncate(descPaint, "${p.name} · ${p.desc}", textMax),
            readoutX, y - descPaint.fontMetrics.top, descPaint)
        if (showBody) {
            y += descH + gap
            canvas.drawText(truncate(bodyPaint, "${p.body} · DCP", textMax),
                readoutX, y - bodyPaint.fontMetrics.top, bodyPaint)
        }
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private fun step(): Float = metrics().step

    private fun truncate(paint: Paint, text: String, maxW: Float): String {
        if (paint.measureText(text) <= maxW) return text
        truncateBuf.setLength(0)
        truncateBuf.append(text)
        while (truncateBuf.length > 1 && paint.measureText(truncateBuf.toString()) > maxW) {
            truncateBuf.setLength(truncateBuf.length - 1)
        }
        return truncateBuf.toString()
    }

    private fun updateContentDescription() {
        val p = profiles.getOrNull(selectedIndex) ?: return
        contentDescription = "色彩拨盘：当前${p.name}（${p.code}），共 ${profiles.size} 套"
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private fun sp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    override fun onDetachedFromWindow() {
        cancelAnimators()
        super.onDetachedFromWindow()
    }
}
