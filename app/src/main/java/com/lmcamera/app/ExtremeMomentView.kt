package com.lmcamera.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.LayoutInflater
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * 「极致一瞬」全屏覆盖层：纯黑取景器 + 悬浮 HUD + 导入/快门按钮 + 四段显影进度。
 *
 * 入口/退出动画由 MainActivity 触发（translationX 平移）；本类负责内部状态机与仪式感细节：
 *  - L1 保底：取景框四角 + 中心对焦框（onDraw）、快门闪白、标题/底栏浮现
 *  - L2 光圈叶片：进入时 ApertureView 开合（可摘）
 *
 * 状态：IDLE（待导入）→ READY（已导入）→ PROCESSING（显影中）→ DONE（已保存）/ FAILED。
 */
class ExtremeMomentView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        /** 极致一瞬固定信号红（相机身份，不随 App 主题色；状态/进度/刻度高亮统一）。 */
        private val ACCENT = 0xFFFF3B30.toInt()
    }

    interface Callback {
        fun onImportUri(uri: Uri)
        fun onPickFromFile()
        fun onRequestPermission()
        fun onClose()

        /** 用户点选了新色彩档（此时 UI 已进入换卷流程）；Activity 发起预览重显影并回传结果。 */
        fun onColorSelected(profile: ExtremeColorProfile)
    }

    var callback: Callback? = null

    private lateinit var preview: ImageView
    private lateinit var emptyView: View
    private lateinit var aperture: ApertureView
    private lateinit var statusView: TextView
    private lateinit var progressBlock: View
    private lateinit var progressBar: ProgressBar
    private lateinit var percentView: TextView
    private lateinit var importBtn: TextView
    private lateinit var shutter: View
    private lateinit var shutterCore: View
    private lateinit var topBar: View
    private lateinit var bottom: View
    private lateinit var meter: View
    private lateinit var subtitleView: TextView
    private lateinit var colorDial: ExtremeColorDialView
    private lateinit var switchOverlay: ExtremeSwitchOverlay
    private lateinit var gallery: RawGalleryView
    private lateinit var importProgress: View
    private lateinit var scanBox: View
    private lateinit var scanLine: View
    private val markTexts = ArrayList<TextView>()
    private val markBars = ArrayList<View>()
    private var scanAnimator: ObjectAnimator? = null
    private val stageViews = ArrayList<TextView>()

    private var rawUri: Uri? = null
    private var previewBitmap: Bitmap? = null
    private var neutralPreview: Bitmap? = null
    private var showingNeutral = false
    private var processing = false

    // ---- 色彩切换状态机 ----
    private var currentProfile: ExtremeColorProfile = ExtremeColors.CLASSIC
    private var previousProfile: ExtremeColorProfile = ExtremeColors.CLASSIC
    private var pendingProfile: ExtremeColorProfile? = null
    private var changing = false           // 换卷/显影流程进行中（拨盘与快门/导入禁用）
    private var pendingPreview: Bitmap? = null

    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        color = 0x59FFFFFF
    }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
        color = 0x73FFFFFF
    }

    private val stateListener: (ExtremeMomentProcessor.State) -> Unit = { onProcessorState(it) }

    init {
        LayoutInflater.from(context).inflate(R.layout.view_extreme_moment, this, true)
        setWillNotDraw(false)
        preview = findViewById(R.id.extremePreview)
        emptyView = findViewById(R.id.extremeEmpty)
        aperture = findViewById(R.id.extremeAperture)
        statusView = findViewById(R.id.extremeStatus)
        progressBlock = findViewById(R.id.extremeProgressBlock)
        progressBar = findViewById(R.id.extremeProgressBar)
        percentView = findViewById(R.id.extremePercent)
        importBtn = findViewById(R.id.extremeImport)
        shutter = findViewById(R.id.extremeShutter)
        shutterCore = findViewById(R.id.extremeShutterCore)
        topBar = findViewById(R.id.extremeTopBar)
        bottom = findViewById(R.id.extremeBottom)
        meter = findViewById(R.id.extremeMeter)
        subtitleView = findViewById(R.id.extremeSubtitle)
        colorDial = findViewById(R.id.extremeColorDial)
        switchOverlay = findViewById(R.id.extremeSwitchOverlay)
        stageViews.add(findViewById(R.id.extremeStageDecode))
        stageViews.add(findViewById(R.id.extremeStageLm9))
        stageViews.add(findViewById(R.id.extremeStageOptics))
        stageViews.add(findViewById(R.id.extremeStageSr))

        importProgress = findViewById(R.id.extremeImportProgress)
        scanBox = findViewById(R.id.extremeScanBox)
        scanLine = findViewById(R.id.extremeScanLine)
        markTexts.add(findViewById(R.id.extremeMarkRead))
        markTexts.add(findViewById(R.id.extremeMarkColor))
        markTexts.add(findViewById(R.id.extremeMarkCoat))
        markBars.add(findViewById(R.id.extremeMarkReadBar))
        markBars.add(findViewById(R.id.extremeMarkColorBar))
        markBars.add(findViewById(R.id.extremeMarkCoatBar))

        // 色彩胶片舱（docs/极致一瞬.md §6）；debug 包追加联调测试档
        currentProfile = ExtremeColors.selected(context)
        applyColorIdentity(currentProfile, animate = false)
        colorDial.setProfiles(ExtremeColors.all(), currentProfile.id)
        colorDial.onSelect = { handleColorPicked(it) }
        colorDial.onConfirmCurrent = {
            if (!processing && !changing) switchOverlay.playModeOnly(currentProfile, 450L) {}
        }

        // RAW 相册（全屏暗色网格，addView 在后 = z 高于取景屏/底栏）
        gallery = RawGalleryView(context)
        gallery.visibility = View.GONE
        gallery.callback = object : RawGalleryView.Callback {
            override fun onPicked(uri: Uri) {
                gallery.hide()
                callback?.onImportUri(uri)
            }
            override fun onClose() { gallery.hide() }
            override fun onPickFromFile() {
                gallery.hide()
                callback?.onPickFromFile()
            }
            override fun onRequestPermission() { callback?.onRequestPermission() }
        }
        addView(gallery, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        importBtn.setOnClickListener { if (!processing) showGallery() }
        shutter.setOnClickListener { onShutterClick() }
        findViewById<View>(R.id.extremeClose).setOnClickListener { if (!changing) callback?.onClose() }
        GlassPressFeedback.attach(importBtn)
        GlassPressFeedback.attach(shutter)

        // 长按看原图（松手回 Camera+光学 预览）
        preview.isLongClickable = true
        preview.setOnLongClickListener {
            if (!processing && neutralPreview != null && !showingNeutral) {
                showingNeutral = true
                preview.setImageBitmap(neutralPreview)
                true
            } else false
        }
        preview.setOnTouchListener { _, e ->
            if ((e.action == MotionEvent.ACTION_UP || e.action == MotionEvent.ACTION_CANCEL) && showingNeutral) {
                showingNeutral = false
                previewBitmap?.let { preview.setImageBitmap(it) }
            }
            false
        }

        applyShutterEnabled(false)
        setStatus("RAW 待导入", false)

        // 系统栏避让：覆盖层全屏，顶部栏让出状态栏、底部按钮让出手势条
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            topBar.setPadding(
                topBar.paddingLeft,
                top + dp(18f).toInt(),
                topBar.paddingRight,
                topBar.paddingBottom
            )
            bottom.setPadding(
                bottom.paddingLeft,
                bottom.paddingTop,
                bottom.paddingRight,
                navBottom + dp(26f).toInt()
            )
            // 测光标尺（右上角装饰）：跟随状态栏下移，落到顶栏下方，避免与胶囊/关闭钮重叠
            (meter.layoutParams as? LayoutParams)?.let {
                it.topMargin = top + dp(72f).toInt()
                meter.layoutParams = it
            }
            insets
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ExtremeMomentProcessor.addListener(stateListener)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        ExtremeMomentProcessor.removeListener(stateListener)
        switchOverlay.abort()
        colorDial.cancelAnimators()
    }

    // ------------------------------------------------------------------
    // 外部接口
    // ------------------------------------------------------------------
    /** 导入完成：显示预览并进入 READY。 */
    fun onRawPicked(uri: Uri, styled: Bitmap?, neutral: Bitmap?) {
        hideImportProgress()
        rawUri = uri
        showingNeutral = false
        // 回收上一轮（与新图同对象时跳过，避免双重回收）
        previewBitmap?.takeIf { it !== styled && it !== neutral }?.recycle()
        neutralPreview?.takeIf { it !== styled && it !== neutral }?.recycle()
        previewBitmap = styled
        neutralPreview = if (neutral != null && neutral !== styled) neutral else null
        if (styled != null) {
            preview.alpha = 0f
            preview.setImageBitmap(styled)
            preview.animate().alpha(1f).setDuration(240).start()
            emptyView.visibility = View.GONE
            meter.visibility = View.GONE
        }
        colorDial.setDialEnabled(true)
        applyShutterEnabled(true)
        setStatus("就绪", false)
    }

    /** 导入失败提示（非 RAW / 解码失败）。 */
    fun showImportRejected(msg: String) {
        hideImportProgress()
        emptyView.visibility = View.VISIBLE
        emptyView.alpha = 1f          // 防换卷流程残留的淡出状态卡住空态文字
        colorDial.setDialEnabled(true)
        setStatus("RAW 待导入", false)
        toast(msg)
    }

    fun isProcessing(): Boolean = processing

    /** 换卷/显影流程是否进行中（返回键据此放行关闭、拨盘据此禁用）。 */
    fun isChanging(): Boolean = changing

    /** 当前色彩档（快门出片/导入预览的唯一真源）。 */
    fun currentProfile(): ExtremeColorProfile = currentProfile

    /** 当前已导入 RAW 的 uri（Activity 据此发起切色重显影）。 */
    fun currentRawUri(): Uri? = rawUri

    /** 导入中提示：显示扫描光带 + 三阶段刻度（读取 / 显色 / 镀膜）。 */
    fun showImportProgress() {
        colorDial.setDialEnabled(false)
        importProgress.visibility = View.VISIBLE
        importProgress.alpha = 1f
        emptyView.visibility = View.GONE
        setImportStage(0)
        scanAnimator?.cancel()
        scanLine.translationY = 0f
        val move = if (scanBox.height > 0) scanBox.height - dp(4f) else dp(116f)
        scanAnimator = ObjectAnimator.ofFloat(scanLine, "translationY", 0f, move).apply {
            duration = 1100
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    /** 导入阶段：0=读取 1=显色 2=镀膜。 */
    fun setImportStage(idx: Int) {
        for (i in markTexts.indices) {
            val c = when {
                i < idx -> 0xFFE8E8EA.toInt()
                i == idx -> ACCENT
                else -> 0xFF5A5A62.toInt()
            }
            markTexts[i].setTextColor(c)
            markBars[i].setBackgroundColor(c)
        }
    }

    private fun hideImportProgress() {
        scanAnimator?.cancel()
        scanAnimator = null
        if (importProgress.visibility != View.VISIBLE) return
        importProgress.animate().alpha(0f).setDuration(150).withEndAction {
            importProgress.visibility = View.GONE
            importProgress.alpha = 1f
        }.start()
    }

    /** 返回键分级：相册可见则先关相册并返回 true（消费返回键）。 */
    fun handleBack(): Boolean {
        if (gallery.visibility == View.VISIBLE) {
            gallery.hide()
            return true
        }
        return false
    }

    private fun showGallery() {
        if (gallery.visibility == View.VISIBLE) return
        gallery.show()
    }

    fun onGalleryPermissionResult(granted: Boolean) {
        gallery.onPermissionResult(granted)
    }

    // ------------------------------------------------------------------
    // 进入 / 退出动画
    // ------------------------------------------------------------------
    fun showEnterAnimation() {
        visibility = View.VISIBLE
        val w = if (width > 0) width.toFloat() else resources.displayMetrics.widthPixels.toFloat()
        translationX = w
        animate().translationX(0f).setDuration(320)
            .setInterpolator(DecelerateInterpolator(1.6f)).start()

        // 标题 / 底栏 / 测光标尺级联浮现（拨盘在底栏内随后单独落位 + 开机闪）
        val items = listOf(topBar, bottom, meter)
        items.forEachIndexed { i, v ->
            v.alpha = 0f
            v.translationY = dp(14f)
            v.animate().alpha(1f).translationY(0f).setStartDelay((60L + i * 45L))
                .setDuration(280).setInterpolator(DecelerateInterpolator()).start()
        }
        colorDial.alpha = 0f
        colorDial.translationY = dp(14f)
        colorDial.animate().alpha(1f).translationY(0f).setStartDelay(210L)
            .setDuration(280).setInterpolator(DecelerateInterpolator())
            .withEndAction { colorDial.playBoot() }.start()
        playAperture()
    }

    fun hideExitAnimation(onEnd: () -> Unit) {
        val w = if (width > 0) width.toFloat() else resources.displayMetrics.widthPixels.toFloat()
        animate().translationX(w).setDuration(260)
            .setInterpolator(DecelerateInterpolator()).withEndAction {
                visibility = View.GONE
                onEnd()
            }.start()
    }

    /** L2 光圈叶片开合（可摘）。 */
    private fun playAperture() {
        aperture.visibility = View.VISIBLE
        aperture.setOpenFraction(0f)
        aperture.alpha = 0f
        aperture.animate().alpha(1f).setDuration(140).start()
        // 开合期间隐去空态文字：否则叶片/六边形轮廓会压在「载入一张 RAW」上
        if (emptyView.visibility == View.VISIBLE) {
            emptyView.animate().cancel()
            emptyView.alpha = 0f
        }
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = 460
        anim.interpolator = DecelerateInterpolator(1.3f)
        anim.addUpdateListener { aperture.setOpenFraction(it.animatedValue as Float) }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                aperture.animate().alpha(0f).setDuration(200).withEndAction {
                    aperture.visibility = View.GONE
                    revealEmptyHint()
                }.start()
                // 兜底：alpha 动画被取消时也保证光圈收起、文字回来
                aperture.postDelayed({
                    if (aperture.visibility == View.VISIBLE) {
                        aperture.visibility = View.GONE
                        revealEmptyHint()
                    }
                }, 700L)
            }
        })
        anim.start()
    }

    /** 光圈收起后淡回空态引导文字。 */
    private fun revealEmptyHint() {
        if (emptyView.visibility != View.VISIBLE) return
        if (emptyView.alpha >= 0.99f) return
        emptyView.animate().alpha(1f).setDuration(240).start()
    }

    // ------------------------------------------------------------------
    // 快门与处理
    // ------------------------------------------------------------------
    private fun onShutterClick() {
        if (processing || changing) return
        val uri = rawUri ?: run { toast("请先导入一张 RAW"); return }
        processing = true
        applyShutterEnabled(false)
        importBtn.isEnabled = false
        colorDial.setDialEnabled(false)
        progressBlock.visibility = View.VISIBLE
        progressBar.progress = 0
        percentView.text = "0%"
        resetStageHighlight()
        setStatus("显影中", true)
        flashShutter()
        ExtremeMomentProcessor.start(context, uri, currentProfile.id)
    }

    private fun flashShutter() {
        val flash = View(context).apply {
            setBackgroundColor(Color.WHITE)
            alpha = 0f
        }
        addView(flash, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        flash.animate().alpha(0.9f).setDuration(55).withEndAction {
            flash.animate().alpha(0f).setDuration(190).withEndAction { removeView(flash) }.start()
        }.start()
    }

    private fun onProcessorState(s: ExtremeMomentProcessor.State) {
        when (s) {
            is ExtremeMomentProcessor.State.Idle -> {}
            is ExtremeMomentProcessor.State.Running -> {
                processing = true
                progressBlock.visibility = View.VISIBLE
                highlightStage(s.stage)
                progressBar.setProgress(s.totalProgress, true)
                percentView.text = "${s.totalProgress}%"
                setStatus("显影中 ${s.totalProgress}%", true)
                applyShutterEnabled(false)
            }
            is ExtremeMomentProcessor.State.Done -> {
                processing = false
                progressBlock.visibility = View.GONE
                setStatus("已保存", false)
                colorDial.setDialEnabled(true)
                decodeThumb(s.jpeg, 2048)?.let { bmp ->
                    val oldStyled = previewBitmap
                    val oldNeutral = neutralPreview
                    previewBitmap = bmp
                    neutralPreview = null
                    showingNeutral = false
                    if (oldStyled != null && oldStyled !== bmp && oldStyled !== oldNeutral) oldStyled.recycle()
                    if (oldNeutral != null && oldNeutral !== bmp && oldNeutral !== oldStyled) oldNeutral.recycle()
                    preview.alpha = 0f
                    preview.setImageBitmap(bmp)
                    preview.animate().alpha(1f).setDuration(400).start()
                    emptyView.visibility = View.GONE
                }
                applyShutterEnabled(true)
                importBtn.isEnabled = true
                ExtremeMomentProcessor.consume()
            }
            is ExtremeMomentProcessor.State.Failed -> {
                processing = false
                progressBlock.visibility = View.GONE
                setStatus("失败", false)
                toast(s.message)
                colorDial.setDialEnabled(true)
                applyShutterEnabled(rawUri != null)
                importBtn.isEnabled = true
                ExtremeMomentProcessor.consume()
            }
        }
    }

    private fun highlightStage(stage: ExtremeMomentProcessor.Stage) {
        val idx = stage.ordinal
        for (i in stageViews.indices) {
            stageViews[i].setTextColor(
                when {
                    i < idx -> 0xFF7BC96F.toInt()
                    i == idx -> ACCENT
                    else -> 0xFF5A5A62.toInt()
                }
            )
        }
    }

    private fun resetStageHighlight() {
        stageViews.forEach { it.setTextColor(0xFF5A5A62.toInt()) }
    }

    private fun applyShutterEnabled(enabled: Boolean) {
        shutterCore.alpha = if (enabled) 1f else 0.35f
        shutter.isEnabled = enabled
        shutter.isClickable = enabled
    }

    private fun setStatus(text: String, highlight: Boolean) {
        statusView.text = text
        statusView.setTextColor(if (highlight) ACCENT else 0xFFE8E8EA.toInt())
    }

    private fun toast(msg: String) {
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    private fun decodeThumb(jpeg: ByteArray, maxDim: Int): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            var sample = 1
            while (maxOf(opts.outWidth, opts.outHeight) / (sample * 2) >= maxDim) sample *= 2
            opts.inSampleSize = sample
            opts.inJustDecodeBounds = false
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        } catch (t: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------------
    // 色彩切换（docs/极致一瞬.md §6）
    // ------------------------------------------------------------------

    /** 拨盘点选 → 换卷流程（显影/导入/导出期间拨盘已禁用，这里只做兜底）。 */
    private fun handleColorPicked(profile: ExtremeColorProfile) {
        if (processing || changing) return
        if (profile.id == currentProfile.id) {
            // 装卷确认（N=1 或重复点选）：片门脉冲 + 中央读数，无快门帘
            fadeEmpty(false, 90L)
            colorDial.playConfirm()
            switchOverlay.playModeOnly(currentProfile, 450L) { fadeEmpty(true, 140L) }
            return
        }
        fadeEmpty(false, 90L)
        previousProfile = currentProfile
        pendingProfile = profile
        changing = true
        SettingsStore.setExtremeColorId(context, profile.id)   // 先持久化，失败回退时还原
        applyColorIdentity(profile, animate = true)
        colorDial.setDialEnabled(false)
        applyShutterEnabled(false)
        importBtn.isEnabled = false
        setStatus("换卷中", true)
        pendingPreview = null
        // 先发渲染请求（与进位动画并行），再起快门帘
        callback?.onColorSelected(profile)
        switchOverlay.beginSwitch(
            profile,
            hasRaw = rawUri != null,
            onCurtainClosed = { swapPendingPreview() },
            onFinished = { finishColorChange() },
        )
    }

    /** Activity 回传：新色彩预览就绪（主线程）。 */
    fun onColorPreviewReady(profile: ExtremeColorProfile, bmp: Bitmap) {
        if (!changing || pendingProfile?.id != profile.id) {
            bmp.recycle()
            return
        }
        pendingPreview = bmp
        switchOverlay.markPreviewReady()
    }

    /** Activity 回传：预览渲染失败（如 DCP 缺失）→ 帘幕收起、回退上一档。 */
    fun onColorPreviewFailed(profile: ExtremeColorProfile) {
        if (!changing || pendingProfile?.id != profile.id) return
        revertColorChange("当前机型暂无「${profile.name}」所需的色彩档案（DCP）")
    }

    /** 帘幕全闭瞬间换图（长按 neutral 对比保持不变）。 */
    private fun swapPendingPreview() {
        val bmp = pendingPreview ?: return
        val old = previewBitmap
        previewBitmap = bmp
        showingNeutral = false
        if (old != null && old !== bmp && old !== neutralPreview) old.recycle()
        preview.alpha = 1f
        preview.setImageBitmap(bmp)
    }

    private fun finishColorChange() {
        pendingProfile?.let { currentProfile = it }
        pendingProfile = null
        pendingPreview = null
        changing = false
        colorDial.setDialEnabled(true)
        applyShutterEnabled(rawUri != null)
        importBtn.isEnabled = true
        fadeEmpty(true, 140L)
        setStatus("就绪", false)
    }

    private fun revertColorChange(message: String) {
        switchOverlay.abort()
        pendingProfile = null
        pendingPreview?.recycle()
        pendingPreview = null
        currentProfile = previousProfile
        SettingsStore.setExtremeColorId(context, previousProfile.id)
        applyColorIdentity(previousProfile, animate = true)
        changing = false
        colorDial.setDialEnabled(true)
        applyShutterEnabled(rawUri != null)
        importBtn.isEnabled = true
        fadeEmpty(true, 140L)
        setStatus("色彩不可用", false)
        toast(message)
    }

    /** 无 RAW 时隐去/恢复空态引导文字（有 RAW 时 emptyView 已 GONE，直接跳过）。 */
    private fun fadeEmpty(visible: Boolean, dur: Long) {
        if (rawUri != null) return
        if (emptyView.visibility != View.VISIBLE) return
        emptyView.animate().alpha(if (visible) 1f else 0f).setDuration(dur).start()
    }

    /**
     * 顶部副标题 + 拨盘读数换档（副标题交叉淡入）。
     *
     * 副标题只承载「档位身份」：`CODE 卷号`（信号红），不再带机身小字后缀；
     * 机身/RAW/光学镀膜等语境文案由拨盘读数区、状态胶囊与空态引导承载。
     */
    private fun applyColorIdentity(p: ExtremeColorProfile, animate: Boolean) {
        colorDial.setSelected(p.id, animate)
        val text = "${p.code} ${ExtremeColors.numberLabel(p)}"
        if (!animate) {
            subtitleView.text = text
            return
        }
        subtitleView.animate().alpha(0f).setDuration(90).withEndAction {
            subtitleView.text = text
            subtitleView.animate().alpha(1f).setDuration(140).start()
        }.start()
    }

    // ------------------------------------------------------------------
    // HUD：空态取景框四角 + 中心对焦框
    // ------------------------------------------------------------------
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (emptyView.visibility != View.VISIBLE) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val pad = dp(26f)
        val len = dp(24f)
        // 四角
        canvas.drawLine(pad, pad, pad + len, pad, framePaint)
        canvas.drawLine(pad, pad, pad, pad + len, framePaint)
        canvas.drawLine(w - pad, pad, w - pad - len, pad, framePaint)
        canvas.drawLine(w - pad, pad, w - pad, pad + len, framePaint)
        canvas.drawLine(pad, h - pad, pad + len, h - pad, framePaint)
        canvas.drawLine(pad, h - pad, pad, h - pad - len, framePaint)
        canvas.drawLine(w - pad, h - pad, w - pad - len, h - pad, framePaint)
        canvas.drawLine(w - pad, h - pad, w - pad, h - pad - len, framePaint)
        // 中心对焦框 + 十字刻度
        val cx = w / 2f
        val cy = h / 2f
        val r = dp(58f)
        canvas.drawCircle(cx, cy, r, focusPaint)
        canvas.drawLine(cx - r - dp(10f), cy, cx - r - dp(3f), cy, focusPaint)
        canvas.drawLine(cx + r + dp(3f), cy, cx + r + dp(10f), cy, focusPaint)
        canvas.drawLine(cx, cy - r - dp(10f), cx, cy - r - dp(3f), focusPaint)
        canvas.drawLine(cx, cy + r + dp(3f), cx, cy + r + dp(10f), focusPaint)
    }
}
