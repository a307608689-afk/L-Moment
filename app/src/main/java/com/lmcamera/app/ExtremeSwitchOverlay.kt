package com.lmcamera.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.os.SystemClock

/**
 * 「极致一瞬」换卷仪式层（docs/极致一瞬.md §6.2）。
 *
 * 全屏自绘覆盖：z 序在取景屏之上、顶栏/底栏之下（XML 中置于 extremeImportProgress 之后）。
 * 状态机（单次快门：显影态软压暗直入，换图那一下才动帘）：
 * DEVELOPING（旧预览压暗 + 读数/扫描线，等待新预览）
 * → CLOSING（帘闭换图，回调 [onCurtainClosed]）→ OPENING（帘开 + 曝光 bloom）
 * → READOUT（定影读数）→ 复位并回调 [onFinished]。
 *
 * 无 RAW 时走 [playModeOnly]（仅中央模式读数，无快门帘）。
 * [abort] 立即复位（切色失败回退用），不触发任何回调。
 * 可见期间 clickable=true：拦住取景屏上的误触；顶栏/底栏在其上层不受影响。
 */
class ExtremeSwitchOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private enum class Phase { IDLE, DEVELOPING, CLOSING, OPENING, READOUT }

    companion object {
        private val ACCENT = 0xFFFF3B30.toInt()
        private const val MIN_DEVELOP_VISIBLE_MS = 150L
        private const val READOUT_HOLD_MS = 650L
    }

    private var onCurtainClosed: (() -> Unit)? = null
    private var onFinished: (() -> Unit)? = null
    private var profile: ExtremeColorProfile? = null
    private var phase = Phase.IDLE
    private var ready = false
    private var developShownAt = 0L

    // ---- 绘制状态 ----
    private var closeFrac = 0f        // 0=帘全开 1=帘全闭
    private var scrimAlpha = 0f       // 显影态压暗 0..0.35
    private var developAlpha = 0f     // 显影读数块
    private var seamGlow = 0f         // 帘缝红光
    private var bloomAlpha = 0f       // 曝光 bloom 0..0.08
    private var readoutAlpha = 0f     // 定影/模式读数
    private var codeSpacing = 0.16f   // 定影读数字距（em）
    private var scanFrac = 0f         // 显影扫描线 0..1
    private var sweepFrac = 0f        // 进度扫光 0..1

    private val animators = ArrayList<ValueAnimator>()
    private val pending = ArrayList<Runnable>()

    private val slatPaint = Paint().apply { color = 0xFF08080A.toInt() }
    private val slatEdgePaint = Paint().apply { color = 0x33FFFFFF }
    private val slatRibPaint = Paint().apply { color = 0x08FFFFFF }
    private val seamSoftPaint = Paint().apply { color = ACCENT }
    private val seamPaint = Paint().apply { color = ACCENT }
    private val scrimPaint = Paint()
    private val bloomPaint = Paint()
    private val scanPaint = Paint().apply { color = ACCENT }
    private val trackPaint = Paint().apply { color = 0x33FFFFFF }
    private val sweepPaint = Paint().apply { color = ACCENT }
    private val developLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE; color = ACCENT; letterSpacing = 0.2f
    }
    private val codePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        color = 0xFFFFFFFF.toInt()
    }
    private val descPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        color = 0xFFB0B0B6.toInt()
    }

    // ------------------------------------------------------------------
    // 外部接口
    // ------------------------------------------------------------------

    fun isBusy(): Boolean = phase != Phase.IDLE

    /** 有 RAW 的完整换卷仪式。渲染请求由调用方在调用前发起（结果经 [markPreviewReady] 回灌）。 */
    fun beginSwitch(
        p: ExtremeColorProfile,
        hasRaw: Boolean,
        onCurtainClosed: () -> Unit,
        onFinished: () -> Unit,
    ) {
        this.profile = p
        this.onCurtainClosed = onCurtainClosed
        this.onFinished = onFinished
        if (!hasRaw) {
            playModeOnly(p, 600L, onFinished)
            return
        }
        show()
        ready = false
        // 软压暗直入显影态（单次快门：换图那一下才动帘，砍掉纯仪式性的第一帘）
        phase = Phase.DEVELOPING
        developShownAt = SystemClock.uptimeMillis()
        animateFloat(scrimAlpha, 0.35f, 150L) { scrimAlpha = it }
        animateFloat(developAlpha, 1f, 150L) { developAlpha = it }
        startLoops()
        maybeReveal()
    }

    /** 预览就绪（主线程调用）。 */
    fun markPreviewReady() {
        ready = true
        maybeReveal()
    }

    /** 无 RAW 的模式读数 / N=1 装卷确认（轻压暗 scrim，防与底图文字打架）。 */
    fun playModeOnly(p: ExtremeColorProfile, durationMs: Long, onFinished: () -> Unit) {
        this.profile = p
        this.onFinished = onFinished
        show()
        codeSpacing = 0.16f
        phase = Phase.READOUT
        animateFloat(scrimAlpha, 0.3f, 120L) { scrimAlpha = it }
        animateFloat(readoutAlpha, 1f, 140L) { readoutAlpha = it }
        postDelayed(durationMs) {
            animateFloat(readoutAlpha, 0f, 180L) { readoutAlpha = it }
            animateFloat(scrimAlpha, 0f, 200L,
                onEnd = {
                    reset()
                    this.onFinished?.invoke()
                }) { scrimAlpha = it }
        }
    }

    /** 立即复位（切色失败回退用），不触发任何回调。 */
    fun abort() {
        val cb = onFinished
        reset()
        cb // 丢弃，不回调
    }

    // ------------------------------------------------------------------
    // 状态机
    // ------------------------------------------------------------------

    private fun maybeReveal() {
        if (phase != Phase.DEVELOPING || !ready) return
        val elapsed = SystemClock.uptimeMillis() - developShownAt
        val delay = (MIN_DEVELOP_VISIBLE_MS - elapsed).coerceAtLeast(0L)
        postDelayed(delay) {
            if (phase == Phase.DEVELOPING && ready) startReveal()
        }
    }

    private fun startReveal() {
        stopLoops()
        animateFloat(developAlpha, 0f, 100L) { developAlpha = it }
        phase = Phase.CLOSING
        animateCurtain(0f, 1f, 110L) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onCurtainClosed?.invoke()
            phase = Phase.OPENING
            animateCurtain(1f, 0f, 190L) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                phase = Phase.READOUT
                animateFloat(bloomAlpha, 0.08f, 90L,
                    onEnd = { animateFloat(bloomAlpha, 0f, 140L) { bloomAlpha = it } }) { bloomAlpha = it }
                animateFloat(0.22f, 0.14f, 320L) { codeSpacing = it }
                animateFloat(readoutAlpha, 1f, 140L) { readoutAlpha = it }
                postDelayed(READOUT_HOLD_MS) {
                    animateFloat(readoutAlpha, 0f, 220L,
                        onEnd = {
                            reset()
                            onFinished?.invoke()
                        }) { readoutAlpha = it }
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 动画与复位
    // ------------------------------------------------------------------

    private fun show() {
        visibility = VISIBLE
        isClickable = true
        alpha = 1f
        closeFrac = 0f; scrimAlpha = 0f; developAlpha = 0f; seamGlow = 0f
        bloomAlpha = 0f; readoutAlpha = 0f; codeSpacing = 0.16f
        scanFrac = 0f; sweepFrac = 0f
        ready = false
        invalidate()
    }

    private fun reset() {
        cancelAll()
        visibility = GONE
        isClickable = false
        closeFrac = 0f; scrimAlpha = 0f; developAlpha = 0f; seamGlow = 0f
        bloomAlpha = 0f; readoutAlpha = 0f; scanFrac = 0f; sweepFrac = 0f
        phase = Phase.IDLE
        profile = null
        onCurtainClosed = null
        ready = false
    }

    /** 帘幕开合（from→to 为 closeFrac）。 */
    private fun animateCurtain(from: Float, to: Float, dur: Long, onEnd: (() -> Unit)? = null) {
        val a = ValueAnimator.ofFloat(from, to).apply {
            duration = dur
            interpolator = if (to > from) DecelerateInterpolator() else AccelerateDecelerateInterpolator()
            addUpdateListener { closeFrac = it.animatedValue as Float; invalidate() }
            onEnd?.let { cb -> addListener(onEndAnim(cb)) }
            start()
        }
        animators.add(a)
    }

    /** 单值动画：尾随 lambda = onUpdate；onEnd 用命名参数传。 */
    private fun animateFloat(from: Float, to: Float, dur: Long,
                             onEnd: (() -> Unit)? = null, onUpdate: (Float) -> Unit) {
        val a = ValueAnimator.ofFloat(from, to).apply {
            duration = dur
            interpolator = DecelerateInterpolator()
            addUpdateListener { onUpdate(it.animatedValue as Float); invalidate() }
            onEnd?.let { cb -> addListener(onEndAnim(cb)) }
            start()
        }
        animators.add(a)
    }

    private fun onEndAnim(cb: () -> Unit) = object : android.animation.Animator.AnimatorListener {
        override fun onAnimationStart(a: android.animation.Animator) {}
        override fun onAnimationEnd(a: android.animation.Animator) { cb() }
        override fun onAnimationCancel(a: android.animation.Animator) {}
        override fun onAnimationRepeat(a: android.animation.Animator) {}
    }

    private fun startLoops() {
        val scan = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1100L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { scanFrac = it.animatedValue as Float; invalidate() }
            start()
        }
        val sweep = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 900L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            addUpdateListener { sweepFrac = it.animatedValue as Float; invalidate() }
            start()
        }
        animators.add(scan)
        animators.add(sweep)
    }

    private fun stopLoops() {
        // 循环动画在 animators 里，统一由 cancelAll 停止；此处仅复位相位量
        scanFrac = 0f; sweepFrac = 0f
    }

    private fun cancelAll() {
        animators.forEach { it.cancel() }
        animators.clear()
        pending.forEach { removeCallbacks(it) }
        pending.clear()
    }

    private fun postDelayed(ms: Long, r: Runnable) {
        val wrapper = Runnable { pending.remove(r); r.run() }
        pending.add(wrapper)
        postDelayed(wrapper, ms)
    }

    // ------------------------------------------------------------------
    // 绘制
    // ------------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cy = h / 2f

        // 显影态压暗
        if (scrimAlpha > 0.001f) {
            scrimPaint.color = 0xFF000000.toInt()
            scrimPaint.alpha = (scrimAlpha * 255).toInt()
            canvas.drawRect(0f, 0f, w, h, scrimPaint)
        }

        // 焦平面快门帘（上下两片）
        if (closeFrac > 0.001f) {
            val seamHalf = dp(1f)
            val travel = (h / 2f) * (1f - closeFrac)
            val topBottom = cy - seamHalf - travel
            val bottomTop = cy + seamHalf + travel
            canvas.drawRect(0f, topBottom - h, w, topBottom, slatPaint)
            canvas.drawRect(0f, bottomTop, w, bottomTop + h, slatPaint)
            canvas.drawRect(0f, topBottom - dp(1f), w, topBottom, slatEdgePaint)
            canvas.drawRect(0f, bottomTop, w, bottomTop + dp(1f), slatEdgePaint)
            // 横向微肋纹
            var ribY = topBottom - dp(10f)
            while (ribY > 0f) {
                canvas.drawRect(0f, ribY, w, ribY + dp(1f), slatRibPaint)
                ribY -= dp(10f)
            }
            ribY = bottomTop + dp(10f)
            while (ribY < h) {
                canvas.drawRect(0f, ribY, w, ribY + dp(1f), slatRibPaint)
                ribY += dp(10f)
            }
        }

        // 帘缝红光（合拢瞬间）
        if (seamGlow > 0.01f) {
            seamSoftPaint.alpha = (seamGlow * 0.25f * 255).toInt()
            canvas.drawRect(0f, cy - dp(6f), w, cy + dp(6f), seamSoftPaint)
            seamPaint.alpha = (seamGlow * 0.9f * 255).toInt()
            canvas.drawRect(0f, cy - dp(1f), w, cy + dp(1f), seamPaint)
        }

        // 显影态读数（DEVELOPING + 代号/名称 + 进度扫光 + 扫描线）
        if (developAlpha > 0.01f) {
            val p = profile
            val a = developAlpha
            developLabelPaint.textSize = sp(9f)
            codePaint.textSize = sp(24f)
            descPaint.textSize = sp(12f)
            developLabelPaint.alpha = (a * 255).toInt()
            codePaint.alpha = (a * 255).toInt()
            descPaint.alpha = (a * 0.72f * 255).toInt()
            val label = "DEVELOPING"
            val lw = developLabelPaint.measureText(label)
            canvas.drawText(label, w / 2f - lw / 2f, cy - dp(30f), developLabelPaint)
            val code = p?.code ?: ""
            val cw = codePaint.measureText(code)
            canvas.drawText(code, w / 2f - cw / 2f, cy + dp(2f), codePaint)
            val desc = p?.let { "${it.name} · ${it.desc}" } ?: ""
            val dw = descPaint.measureText(desc)
            canvas.drawText(desc, w / 2f - dw / 2f, cy + dp(24f), descPaint)
            // 进度扫光条
            val trackW = dp(120f)
            val trackL = w / 2f - trackW / 2f
            val trackT = cy + dp(36f)
            trackPaint.alpha = (a * 0.35f * 255).toInt()
            canvas.drawRoundRect(trackL, trackT, trackL + trackW, trackT + dp(1.5f),
                dp(0.75f), dp(0.75f), trackPaint)
            val segW = dp(30f)
            val segL = trackL + sweepFrac * (trackW - segW)
            sweepPaint.alpha = (a * 0.9f * 255).toInt()
            canvas.drawRoundRect(segL, trackT, segL + segW, trackT + dp(1.5f),
                dp(0.75f), dp(0.75f), sweepPaint)
            // 显影扫描线（全屏上下往返）
            scanPaint.alpha = (a * 0.35f * 255).toInt()
            canvas.drawRect(0f, scanFrac * h - dp(0.75f), w, scanFrac * h + dp(0.75f), scanPaint)
        }

        // 定影/模式读数（代号 + 名称）
        if (readoutAlpha > 0.01f) {
            val p = profile
            val a = readoutAlpha
            codePaint.textSize = sp(24f)
            descPaint.textSize = sp(12f)
            codePaint.letterSpacing = codeSpacing
            codePaint.alpha = (a * 255).toInt()
            descPaint.alpha = (a * 0.72f * 255).toInt()
            val code = p?.code ?: ""
            val cw = codePaint.measureText(code)
            canvas.drawText(code, w / 2f - cw / 2f, cy - dp(4f), codePaint)
            val desc = p?.let { "${it.name} · ${it.desc}" } ?: ""
            val dw = descPaint.measureText(desc)
            canvas.drawText(desc, w / 2f - dw / 2f, cy + dp(22f), descPaint)
        }

        // 曝光 bloom
        if (bloomAlpha > 0.001f) {
            bloomPaint.color = 0xFFFFFFFF.toInt()
            bloomPaint.alpha = (bloomAlpha * 255).toInt()
            canvas.drawRect(0f, 0f, w, h, bloomPaint)
        }
    }

    override fun onDetachedFromWindow() {
        cancelAll()
        super.onDetachedFromWindow()
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private fun sp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
}
