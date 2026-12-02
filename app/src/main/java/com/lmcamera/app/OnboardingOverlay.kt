package com.lmcamera.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.min
import kotlin.random.Random

/**
 * 首次启动「显影仪式」新手指引（整合使用须知）。
 *
 * 屏序（非线性动画统一走 Overshoot 交错入场 + 颗粒显影转场）：
 * 0 使用须知（暗房卡，不可跳过）→ 1 欢迎（显影开场）→ 2 操作指引（骨架示意，
 * 高亮环逐区巡游）→ 3 特色功能（AI 调色上滑 / 极致一瞬快门双卡）→ 4 收尾
 * （「开始使用」落盘标记，整层向上过片卷走）。
 *
 * 纯 View 体系自绘，无 XML 资源；一次性标记在收尾屏统一落盘
 * （disclaimer_shown + onboarding_shown，见 MainActivity.maybeShowOnboarding）。
 */
object OnboardingOverlay {

    // 暗房固定色板：仪式层不随深浅色主题变化，保证「显影」氛围恒定
    private const val BG = 0xFF0B0B0D.toInt()
    private const val CARD = 0xF2202024.toInt()
    private const val RED = 0xFFFF3B30.toInt()
    private const val WHITE = 0xFFECECEE.toInt()
    private const val SUB = 0xFF9A9AA0.toInt()
    private const val DIM = 0xFF5A5A5E.toInt()

    private const val SCREEN_COUNT = 5
    private const val TAG_STAG = "stag"
    private const val TAG_ROOT = "onboarding_root"

    /** 使用须知：与旧 maybeShowDisclaimer 文案逐字一致（合规文案不改写） */
    private const val DISCLAIMER_TEXT =
        "本应用由个人开发者免费制作与分享，仅供个人学习、交流与非商业使用；" +
            "请勿有偿转发、捆绑销售或用于任何商业用途。\n\n" +
            "应用内的色彩风格、处理算法与神经网络模型均整理自社区公开资料，" +
            "开发者仅作整合与调用，并非其作者，亦不持有相关权利，权利归原作者所有；" +
            "对其效果不作任何承诺。请勿将处理结果用于冒充特定机型的原始直出照片。\n\n" +
            "本应用仅供学习研究，如内容涉及您的权益，请联系我移除。" +
            "请仅处理您拥有合法权益的图片；AI 增强可能生成原图中不存在的细节，" +
            "重要用途请自行甄别，使用本应用产生的结果由您自行承担。"

    private var noise: Bitmap? = null

    fun show(activity: android.app.Activity, onFinish: () -> Unit) {
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        if (root.findViewWithTag<View>(TAG_ROOT) != null) return   // 防重复挂载

        val ctx = activity
        val overlay = FrameLayout(ctx).apply {
            setBackgroundColor(BG)
            isClickable = true
            isFocusable = true
            tag = TAG_ROOT
        }

        // 颗粒纹理层（显影转场的「噪点」来源，平时全透明）
        val grain = makeGrainView(ctx)
        grain.alpha = 0f
        overlay.addView(grain, FrameLayout.LayoutParams(MATCH, MATCH))

        // 屏幕内容容器
        val content = FrameLayout(ctx)
        overlay.addView(content, FrameLayout.LayoutParams(MATCH, MATCH))

        // 页点指示
        val dots = makeDots(ctx, SCREEN_COUNT)
        overlay.addView(
            dots,
            FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { bottomMargin = dp(ctx, 26f) }
        )

        // 指引期间统一导航栏底色（手势条区域与暗房黑一致），结束/移除时还原
        val savedNavColor = activity.window.navigationBarColor
        activity.window.navigationBarColor = BG

        // 跳过钮（屏 1~3 可见；使用须知与收尾屏隐藏）。
        // 点击经 goToRef 晚绑定：跳过钮需先于 goTo 声明（goTo 内要改它的可见性）
        var goToRef: ((Int) -> Unit)? = null
        val skip = TextView(ctx).apply {
            text = "跳过"
            textSize = 14f
            setTextColor(SUB)
            val p = dp(ctx, 14f)
            setPadding(p, dp(ctx, 40f), p, p)
            setOnClickListener { goToRef?.invoke(SCREEN_COUNT - 1) }
        }
        overlay.addView(skip, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END))

        var index = -1
        var current: View? = null
        var transitioning = false

        fun finish() {
            onFinish()
            activity.window.navigationBarColor = savedNavColor
            overlay.animate()
                .translationY(-overlay.height.toFloat())
                .alpha(0f)
                .setDuration(360L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction { (overlay.parent as? ViewGroup)?.removeView(overlay) }
                .start()
        }

        fun goTo(next: Int) {
            if (next == index || transitioning) return
            // 转场防抖：切换后 ~380ms 内忽略再次翻页（双击/连点最多推进一屏）
            transitioning = true
            overlay.postDelayed({ transitioning = false }, 380L)
            val forward = next > index
            val old = current
            index = next
            updateDots(dots, index)
            skip.visibility =
                if (index in 1..(SCREEN_COUNT - 2)) View.VISIBLE else View.GONE

            val newView = buildScreen(ctx, index, ::goTo, ::finish)
            newView.alpha = 0f
            content.addView(newView, FrameLayout.LayoutParams(MATCH, MATCH))
            current = newView

            old?.animate()
                ?.alpha(0f)
                ?.translationX(dpF(ctx, if (forward) -60f else 60f))
                ?.setDuration(200L)
                ?.setInterpolator(DecelerateInterpolator())
                ?.withEndAction { content.removeView(old) }
                ?.start()

            // 显影转场：颗粒闪现 + 新屏交错浮入
            grain.alpha = 0.6f
            grain.animate().alpha(0f).setDuration(520L).setStartDelay(60L).start()
            newView.animate().alpha(1f).setDuration(240L).setStartDelay(140L)
                .setInterpolator(DecelerateInterpolator()).start()
            newView.post { staggerIn(newView) }
        }

        goToRef = ::goTo
        goTo(0)
        root.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    /** 指引覆盖层是否在挂载（供 MainActivity.applyGlassSkin 跳过指引期间的导航栏写入） */
    fun isActive(activity: android.app.Activity): Boolean =
        activity.findViewById<ViewGroup>(android.R.id.content)
            .findViewWithTag<View>(TAG_ROOT) != null

    // ---------------------------------------------------------------- 屏内容

    private fun buildScreen(c: Context, idx: Int, goTo: (Int) -> Unit, finish: () -> Unit): View =
        when (idx) {
            0 -> disclaimerScreen(c, goTo)
            1 -> withNextButton(c, welcomeScreen(c)) { goTo(2) }
            2 -> withNextButton(c, guideScreen(c)) { goTo(3) }
            3 -> withNextButton(c, featuresScreen(c)) { goTo(4) }
            else -> finalScreen(c, finish)
        }

    /** 屏 0：使用须知（暗房卡 + 滚动正文 + 确认钮，唯一不可跳过的屏） */
    private fun disclaimerScreen(c: Context, goTo: (Int) -> Unit): View {
        val col = column(c)
        col.addView(title(c, "使用须知", RED, 20f, bold = true))
        col.addView(gap(c, 6f))
        col.addView(sub(c, "在使用之前，请先读完这几行", 13f))
        col.addView(gap(c, 16f))
        val card = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(c, CARD, 20f)
            setPadding(dp(c, 20f), dp(c, 18f), dp(c, 20f), dp(c, 18f))
            addView(
                TextView(c).apply {
                    text = DISCLAIMER_TEXT
                    setTextColor(SUB)
                    textSize = 13f
                    setLineSpacing(dp(c, 3f).toFloat(), 1f)
                }
            )
        }
        col.addView(
            ScrollView(c).apply { addView(card) },
            LinearLayout.LayoutParams(MATCH, 0, 1f).apply { bottomMargin = dp(c, 20f) }
        )
        col.addView(pillButton(c, "我已知晓，继续") { goTo(1) })
        return col
    }

    /** 屏 1：欢迎（显影开场——名字浮现 + 红色暗房线生长） */
    private fun welcomeScreen(c: Context): View {
        val col = column(c, centerV = true)
        col.addView(title(c, "L-Moment", WHITE, 34f, bold = true))
        val bar = View(c).apply { setBackgroundColor(RED) }
        bar.scaleX = 0f
        col.addView(bar, LinearLayout.LayoutParams(dp(c, 44f), dp(c, 3f)).apply { topMargin = dp(c, 16f) })
        col.post {
            bar.animate().scaleX(1f).setDuration(520L).setStartDelay(320L)
                .setInterpolator(DecelerateInterpolator()).start()
        }
        col.addView(gap(c, 16f))
        col.addView(sub(c, "把照片，调成胶片的样子", 15f))
        return col
    }

    /** 屏 2：操作指引（四步直列，迷你按钮 glyph 映射真实底栏，去骨架示意） */
    private fun guideScreen(c: Context): View {
        val col = column(c, centerV = true)
        col.addView(title(c, "四步，完成一次调色", WHITE, 20f, bold = true))
        col.addView(gap(c, 26f))
        val steps = arrayOf(
            arrayOf("1", "导入照片", "点底部「导入」，选一张图"),
            arrayOf("2", "选色彩", "点一张色彩卡，风格立刻换"),
            arrayOf("3", "微调（可选）", "点「调节」，滑杆细修光影"),
            arrayOf("4", "导出", "点「导出」，成片存进相册")
        )
        steps.forEachIndexed { i, s ->
            col.addView(
                stepRow(c, s[0], s[1], s[2], i),
                LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(c, 18f) }
            )
        }
        return col
    }

    /** 单个步骤行：红色圆号徽章 + 标题/说明 + 迷你按钮 glyph */
    private fun stepRow(c: Context, num: String, t: String, d: String, idx: Int): View {
        val badge = TextView(c).apply {
            text = num
            setTextColor(android.graphics.Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(RED) }
        }
        val textCol = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                TextView(c).apply {
                    text = t
                    setTextColor(WHITE)
                    textSize = 15f
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                }
            )
            addView(gap(c, 2f))
            addView(TextView(c).apply { text = d; setTextColor(SUB); textSize = 13f })
        }
        return LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(badge, LinearLayout.LayoutParams(dp(c, 28f), dp(c, 28f)))
            addView(gapH(c, 14f))
            addView(textCol, LinearLayout.LayoutParams(0, WRAP, 1f))
            val glyphLp = LinearLayout.LayoutParams(
                if (idx == 1) dp(c, 40f) else WRAP,
                if (idx == 1) dp(c, 26f) else WRAP
            ).apply { marginStart = dp(c, 10f) }
            addView(miniGlyph(c, idx), glyphLp)
        }
    }

    /** 迷你按钮 glyph：导入/调节/导出 = 红描边迷你胶囊（映射真实底栏）；选色彩 = 渐变小色卡 */
    private fun miniGlyph(c: Context, idx: Int): View =
        if (idx == 1) {
            View(c).apply {
                background = GradientDrawable().apply {
                    orientation = GradientDrawable.Orientation.TL_BR
                    colors = intArrayOf(RED, 0xFFFF8A3D.toInt())
                    cornerRadius = dp(c, 7f).toFloat()
                }
            }
        } else {
            TextView(c).apply {
                text = when (idx) {
                    0 -> "导入"
                    2 -> "调节"
                    else -> "导出"
                }
                setTextColor(RED)
                textSize = 11f
                val p = dp(c, 10f)
                setPadding(p, dp(c, 5f), p, dp(c, 5f))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(c, 999f).toFloat()
                    setColor(0x14FF3B30.toInt())
                    setStroke(dp(c, 1f), RED)
                }
            }
        }

    /** 横向间隔件（列内水平排布用） */
    private fun gapH(c: Context, wDp: Float): View = View(c).apply {
        layoutParams = LinearLayout.LayoutParams(dp(c, wDp), 1)
    }

    /** 屏 3：特色功能（AI 调色 / 极致一瞬 双卡，各带循环微演示） */
    private fun featuresScreen(c: Context): View {
        val col = column(c, centerV = true)
        col.addView(title(c, "两个招牌功能", WHITE, 20f, bold = true))
        col.addView(gap(c, 6f))
        col.addView(sub(c, "认识它们，玩法立刻多一倍", 14f))
        col.addView(gap(c, 22f))
        col.addView(
            featureCard(c, "AI 调色", "一句话说出想要的感觉，或上传参考图，AI 帮你调到满意", SwipeUpDotView(c)),
            LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(c, 14f) }
        )
        col.addView(
            featureCard(c, "极致一瞬", "双指左滑，推开暗房的门：拨盘装卷选色，按下快门，静候一瞬显影", TwoFingerSwipeView(c)),
            LinearLayout.LayoutParams(MATCH, WRAP)
        )
        return col
    }

    private fun featureCard(c: Context, t: String, d: String, anim: View): View {
        val inner = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(anim, LinearLayout.LayoutParams(dp(c, 64f), dp(c, 64f)))
            addView(gap(c, 10f))
            addView(title(c, t, WHITE, 16f, bold = true))
            addView(gap(c, 4f))
            addView(sub(c, d, 13f))
        }
        return LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(c, CARD, 20f)
            setPadding(dp(c, 20f), dp(c, 20f), dp(c, 20f), dp(c, 20f))
            addView(inner)
        }
    }

    /** 屏 4：收尾（落盘标记 + 过片退场） */
    private fun finalScreen(c: Context, finish: () -> Unit): View {
        val col = column(c, centerV = true)
        col.addView(title(c, "一切就绪", WHITE, 26f, bold = true))
        col.addView(gap(c, 8f))
        col.addView(sub(c, "导入第一张照片，开始你的显影", 14f))
        col.addView(gap(c, 30f))
        col.addView(pillButton(c, "开始使用") { finish() })
        return col
    }

    /** 屏 1~3 底部「下一页」显式按钮：钉底居中（与两端确认钮同形），取代轻触任意位置翻页 */
    private fun withNextButton(c: Context, content: View, next: () -> Unit): View =
        FrameLayout(c).apply {
            addView(content, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(
                pillButton(c, "下一页", next),
                FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                    .apply { bottomMargin = dp(c, 72f) }
            )
        }

    // ---------------------------------------------------------------- 动画

    /** 非线性交错入场：子元素逐个 Overshoot 浮入（过冲回弹） */
    private fun staggerIn(screen: View) {
        val col = screen.findViewWithTag<ViewGroup>(TAG_STAG) ?: return
        for (i in 0 until col.childCount) {
            val v = col.getChildAt(i)
            v.alpha = 0f
            v.translationY = dpF(v.context, 30f)
            v.animate().alpha(1f).translationY(0f)
                .setDuration(420L).setStartDelay(90L * i)
                .setInterpolator(OvershootInterpolator(1.1f)).start()
        }
    }

    // ---------------------------------------------------------------- 通用件

    private fun makeGrainView(c: Context): View = object : View(c) {
        private val paint = Paint().apply {
            shader = BitmapShader(grainBitmap(), Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        }
        override fun onDraw(canvas: Canvas) {
            canvas.drawPaint(paint)
        }
    }

    /** 256×256 灰阶噪点（固定种子，进程内只生成一次） */
    private fun grainBitmap(): Bitmap {
        noise?.let { return it }
        val b = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        val px = IntArray(256 * 256)
        val r = Random(20261202)
        for (i in px.indices) {
            val v = 120 + r.nextInt(60)
            val a = r.nextInt(36)
            px[i] = (a shl 24) or (v shl 16) or (v shl 8) or v
        }
        b.setPixels(px, 0, 256, 0, 0, 256, 256)
        noise = b
        return b
    }

    private fun makeDots(c: Context, n: Int): LinearLayout {
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        for (i in 0 until n) {
            val d = View(c)
            d.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(DIM) }
            row.addView(
                d,
                LinearLayout.LayoutParams(dp(c, 6f), dp(c, 6f)).apply {
                    marginStart = dp(c, 4f); marginEnd = dp(c, 4f); gravity = Gravity.CENTER_VERTICAL
                }
            )
        }
        return row
    }

    private fun updateDots(row: LinearLayout, idx: Int) {
        for (i in 0 until row.childCount) {
            (row.getChildAt(i).background as? GradientDrawable)
                ?.setColor(if (i == idx) RED else DIM)
        }
    }

    /** 红色胶囊主按钮：无 ripple，按压缩放 0.94（规范 §1 路线 2） */
    private fun pillButton(c: Context, text: String, onClick: () -> Unit): TextView =
        TextView(c).apply {
            this.text = text
            setTextColor(android.graphics.Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            val p = dp(c, 20f)
            setPadding(p, dp(c, 14f), p, dp(c, 14f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(c, 28f).toFloat()
                setColor(RED)
            }
            setOnClickListener { onClick() }
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN ->
                        v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(80L).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                }
                false
            }
        }

    private fun column(c: Context, centerV: Boolean = false): LinearLayout =
        LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (centerV) Gravity.CENTER else Gravity.CENTER_HORIZONTAL
            tag = TAG_STAG
            setPadding(dp(c, 32f), dp(c, 64f), dp(c, 32f), dp(c, 88f))
        }

    private fun title(c: Context, t: String, color: Int, size: Float, bold: Boolean = false): TextView =
        TextView(c).apply {
            text = t
            setTextColor(color)
            textSize = size
            gravity = Gravity.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, if (bold) Typeface.BOLD else Typeface.NORMAL)
        }

    private fun sub(c: Context, t: String, size: Float): TextView =
        TextView(c).apply {
            text = t
            setTextColor(SUB)
            textSize = size
            gravity = Gravity.CENTER
        }

    private fun gap(c: Context, hDp: Float): View = View(c).apply {
        layoutParams = LinearLayout.LayoutParams(WRAP, dp(c, hDp))
    }

    private fun roundRect(c: Context, color: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(c, radiusDp).toFloat()
            setColor(color)
        }

    private fun dp(c: Context, v: Float): Int =
        (v * c.resources.displayMetrics.density + 0.5f).toInt()

    private fun dpF(c: Context, v: Float): Float = v * c.resources.displayMetrics.density

    private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    // ---------------------------------------------------------------- 自绘动画件

    /** 屏 3 AI 卡微演示：一颗「手指」点从卡底向上滑入面板，带拖尾循环 */
    private class SwipeUpDotView(c: Context) : View(c) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var t = 0f
        private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1400L
            repeatCount = ValueAnimator.INFINITE
            interpolator = DecelerateInterpolator()
            addUpdateListener { t = it.animatedValue as Float; invalidate() }
        }

        override fun onAttachedToWindow() { super.onAttachedToWindow(); anim.start() }
        override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }

        override fun onDraw(canvas: Canvas) {
            val d = resources.displayMetrics.density
            val cx = width / 2f
            val y0 = height - 8 * d
            val y1 = 12 * d
            val y = y0 - (y0 - y1) * t

            // 顶部目标环（AI 面板入口）
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f * d
            paint.color = RED
            paint.alpha = ((0.35f + 0.65f * t) * 255f).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, y1, 8 * d, paint)

            // 手指点 + 拖尾
            paint.style = Paint.Style.FILL
            paint.color = WHITE
            for (i in 1..4) {
                val ty = y + i * 6 * d
                if (ty >= y0) break
                paint.alpha = (90 / i).coerceIn(0, 255)
                canvas.drawCircle(cx, ty, (3f - i * 0.4f) * d, paint)
            }
            paint.alpha = ((1f - 0.4f * t) * 255f).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, y, 5f * d, paint)
        }
    }

    /**
     * 屏 3 极致一瞬卡微演示：双指左滑（真实入口手势的 1:1 预演）。
     * 两颗「手指点」间距恒定、同步左移（与 trackTwoFingerLeftSwipe 判定同一语义：
     * 恰两指 / 间距不变 / 整体左移），带拖尾与左向箭头，循环。
     */
    private class TwoFingerSwipeView(c: Context) : View(c) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var t = 0f
        private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1400L
            repeatCount = ValueAnimator.INFINITE
            interpolator = DecelerateInterpolator()
            addUpdateListener { t = it.animatedValue as Float; invalidate() }
        }

        override fun onAttachedToWindow() { super.onAttachedToWindow(); anim.start() }
        override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }

        override fun onDraw(canvas: Canvas) {
            val d = resources.displayMetrics.density
            val cy = height / 2f
            val span = 14f * d
            val x1 = (width - 22f * d) - (width - 38f * d) * t   // 左指 x（右端 → 左端）
            val x2 = x1 + span                                   // 右指 x，间距恒定

            // 左向箭头（进度渐显）
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.2f * d
            paint.strokeCap = Paint.Cap.ROUND
            paint.color = RED
            paint.alpha = (t * 255f).toInt().coerceIn(0, 255)
            val ax = 4f * d
            canvas.drawLine(ax + 4f * d, cy - 5f * d, ax, cy, paint)
            canvas.drawLine(ax, cy, ax + 4f * d, cy + 5f * d, paint)

            // 手指点 + 拖尾（拖尾在右侧 = 运动反方向）
            paint.style = Paint.Style.FILL
            paint.color = WHITE
            for (i in 1..3) {
                paint.alpha = (70 / i).coerceIn(0, 255)
                val r = (3.5f - i * 0.6f) * d
                canvas.drawCircle(x1 + i * 6f * d, cy, r, paint)
                canvas.drawCircle(x2 + i * 6f * d, cy, r, paint)
            }
            paint.alpha = 255
            canvas.drawCircle(x1, cy, 5f * d, paint)
            canvas.drawCircle(x2, cy, 5f * d, paint)
        }
    }
}
