package com.lmcamera.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.OverScroller
import kotlin.math.roundToInt

/**
 * 可捏合缩放的预览图（相册级手感）：
 * - 单一 Matrix 状态（base=fitCenter 基准 + zoom=手势矩阵），缩放/平移/钳制互不打架
 * - 捏合以双指焦点为锚点；双指平移、单指拖动、松手惯性 fling
 * - 双击动画式放大/复位；长按对比原图（回调交由宿主换图）
 * - 手势期间挂硬件层，避免大位图逐帧重绘的迟滞感
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : androidx.appcompat.widget.AppCompatImageView(context, attrs) {

    /** 长按进入对比原图（宿主换 bitmap）；松手自动回调 [onCompareExit] */
    var onCompareEnter: (() -> Unit)? = null
    var onCompareExit: (() -> Unit)? = null
    private var comparing = false

    /** 显示位图变化回调（玻璃模糊底图快照触发用；任意 setImageBitmap/ImageDrawable 路径单点覆盖） */
    var onBitmapChanged: ((Bitmap?) -> Unit)? = null
    private var lastReportedBitmap: Bitmap? = null

    /**
     * 放大态变化回调（用户定稿 2026-11-30）：进入/退出放大态时触发（去重），
     * 宿主按此显隐叠在照片上的小件（色彩小字放大时隐藏）。
     */
    var onZoomStateChanged: ((Boolean) -> Unit)? = null
    private var lastZoomed = false

    /**
     * 绘制矩阵变化回调（路线一：照片实时矩阵供 Compose 玻璃 backdrop 重绘）。
     * 每次手势/缩放/平移后触发，回调里传的是当前 drawMatrix 的**副本**。
     */
    var onDrawMatrixChanged: ((Matrix) -> Unit)? = null

    var maxScale = 6f
    var doubleTapScale = 2f

    /**
     * 底部让位（px，用户定稿 01）：未放大时 Fit 基准只在「高度 − 该值」的干净区域内居中，
     * 照片任何比例都不会伸到底部功能键下面；放大后解除限制，内容可越界被玻璃盖住。
     */
    var fitInsetBottom: Int = 0
        set(value) {
            if (field == value) return
            field = value
            updateBaseMatrix(resetZoom = false)
        }

    /**
     * 顶部让位（px，用户定稿 2026-11-27 状态栏沉浸）：未放大时 Fit 在
     * 「fitInsetTop .. 高度 − fitInsetBottom」的干净区内居中（照片不进状态栏区）；
     * **放大后顶部钳制放开到屏幕顶**——照片可拖进状态栏区域（透明沉浸）。
     */
    var fitInsetTop: Int = 0
        set(value) {
            if (field == value) return
            field = value
            updateBaseMatrix(resetZoom = false)
        }

    /**
     * Fit 让位的额外底部（px，用户定稿 2026-11-30 色彩小字避让）：只计入**未放大 Fit/居中**
     * 的干净区下界（照片初始态让出小字位置，小字落进照片下方空白），**不影响放大钳制下界**
     * ——放大后照片仍可盖到 fitInsetBottom（功能区上缘），覆盖已隐藏的小字区。
     * 放大态下本值变化不重算 baseMatrix（避免放大显示突变），缩回未放大时再生效。
     */
    var extraFitInsetBottom: Int = 0
        set(value) {
            if (field == value) return
            field = value
            if (!isZoomed()) updateBaseMatrix(resetZoom = false)
        }

    private val mValues = FloatArray(9)
    private val baseMatrix = Matrix()      // fitCenter：位图适配视图
    private val zoomMatrix = Matrix()      // 用户手势
    private val drawMatrix = Matrix()
    private var minScale = 1f

    private val scroller = OverScroller(context)
    private var flingRunning = false
    private var flingLastX = 0
    private var flingLastY = 0
    private val flingStep = object : Runnable {
        override fun run() { advanceFling() }
    }

    private var lastX = 0f
    private var lastY = 0f
    private var zoomAnimator: ValueAnimator? = null

    private val scaleDetector by lazy {
        ScaleGestureDetector(context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                    if (drawable == null) return false
                    cancelAnimations()
                    setLayerType(View.LAYER_TYPE_HARDWARE, null)
                    return true
                }

                override fun onScaleEnd(d: ScaleGestureDetector) {
                    setLayerType(View.LAYER_TYPE_NONE, null)
                    // 手势结束：一次性钳制（捏合过程中不钳制，避免与缩放锚点打架导致上下抖动）
                    applyMatrix()
                }

                override fun onScale(d: ScaleGestureDetector): Boolean {
                    var f = d.scaleFactor
                    if (!f.isFinite() || f <= 0f) return true
                    // 目标总缩放越界时把因子折回边界：锚点仍生效，倍率不越界
                    val cur = currentScale() * f
                    if (cur > maxScale) f *= maxScale / cur
                    else if (cur < minScale) f *= minScale / cur
                    if (!f.isFinite() || f <= 0f) return true
                    // 以焦点为锚：postScale 天然包含双指平移（焦点移动带动内容）
                    zoomMatrix.postScale(f, f, d.focusX, d.focusY)
                    applyMatrix(clamp = false)
                    return true
                }
            })
    }

    private val gestureDetector by lazy {
        GestureDetector(context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                    if (scaleDetector.isInProgress || drawable == null) return false
                    zoomMatrix.postTranslate(-dx, -dy)
                    applyMatrix()
                    return true
                }

                override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                    if (scaleDetector.isInProgress || drawable == null) return false
                    zoomMatrix.getValues(mValues)
                    flingLastX = mValues[Matrix.MTRANS_X].roundToInt()
                    flingLastY = mValues[Matrix.MTRANS_Y].roundToInt()
                    scroller.fling(
                        flingLastX, flingLastY,
                        -vx.roundToInt(), -vy.roundToInt(),
                        -1_000_000, 1_000_000, -1_000_000, 1_000_000
                    )
                    flingRunning = true
                    postOnAnimation(flingStep)
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (drawable == null) return true
                    val zoomed = currentScale() > minScale * 1.05f
                    animateTo(
                        if (zoomed) Matrix().apply { reset() }
                        else Matrix().apply { postScale(doubleTapScale, doubleTapScale, e.x, e.y) }
                    )
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    // GestureDetector 不感知 POINTER_DOWN，捏合开始瞬间不可触发对比
                    if (scaleDetector.isInProgress) return
                    if (drawable != null && !comparing) {
                        comparing = true
                        onCompareEnter?.invoke()
                    }
                }
            })
    }

    init {
        scaleType = ScaleType.MATRIX
    }

    // ---- 对外 ----

    /** 复位缩放/平移（换图、切滤镜时调用） */
    fun resetZoom() {
        cancelAnimations()
        zoomMatrix.reset()
        applyMatrix()
    }

    /**
     * 是否处于 fit 初始态（未放大）。宿主用它门控全屏手势（如下滑唤出分类列表），
     * 避免放大态下「拖图平移」与手势判定打架——放大后的一律当拖图处理。
     */
    val isAtFitScale: Boolean
        get() {
            drawMatrix.set(baseMatrix)
            drawMatrix.postConcat(zoomMatrix)
            drawMatrix.getValues(mValues)
            return mValues[Matrix.MSCALE_X] <= minScale * 1.05f
        }

    // ---- 位图与尺寸变化：重建基准矩阵（fitCenter）----

    override fun setImageBitmap(bm: Bitmap?) {
        val prev = drawable
        val sameSize = bm != null && prev != null &&
            prev.intrinsicWidth == bm.width && prev.intrinsicHeight == bm.height
        super.setImageBitmap(bm)
        // 同尺寸换图（滤镜/对比切换）保留缩放状态；新图（尺寸变化）自动复位
        updateBaseMatrix(resetZoom = !sameSize)
        reportBitmapChanged()
    }

    override fun setImageDrawable(d: Drawable?) {
        val prev = drawable
        val sameSize = d != null && prev != null &&
            prev.intrinsicWidth == d.intrinsicWidth && prev.intrinsicHeight == d.intrinsicHeight
        super.setImageDrawable(d)
        updateBaseMatrix(resetZoom = !sameSize)
        reportBitmapChanged()
    }

    private fun reportBitmapChanged() {
        val bm = (drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
        if (bm !== lastReportedBitmap) {
            lastReportedBitmap = bm
            onBitmapChanged?.invoke(bm)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateBaseMatrix(resetZoom = false)
    }

    private fun updateBaseMatrix(resetZoom: Boolean) {
        val d = drawable ?: return
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (dw <= 0f || dh <= 0f || width <= 0 || height <= 0) return
        baseMatrix.reset()
        // 01：Fit 只在「顶部/底部让位后」的干净区域内计算与居中（未放大不进功能键区/状态栏区）；
        // 2026-11-30：额外让出 extraFitInsetBottom（色彩小字条），小字不压照片
        val availTop = fitInsetTop
        val availH = (height - fitInsetBottom - extraFitInsetBottom - fitInsetTop).coerceAtLeast(1)
        val s = minOf(width / dw, availH / dh)
        baseMatrix.setScale(s, s)
        baseMatrix.postTranslate((width - dw * s) / 2f, availTop + (availH - dh * s) / 2f)
        minScale = s
        if (resetZoom) zoomMatrix.reset()
        applyMatrix()
    }

    // ---- 触摸 ----

    @Deprecated("Deprecated in Java")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true)
                flingRunning = false
                removeCallbacks(flingStep)
                lastX = event.x; lastY = event.y
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // 捏合中抬一指：重置单指平移基准，防跳变
                lastX = event.x; lastY = event.y
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                lastX = event.x; lastY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (scaleDetector.isInProgress) return true
                // 单指平移交给 GestureDetector.onScroll；此处只兜底双指未缩放时的平移
                if (event.pointerCount >= 2) {
                    zoomMatrix.postTranslate(event.x - lastX, event.y - lastY)
                    lastX = event.x; lastY = event.y
                    applyMatrix()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (comparing) {
                    comparing = false
                    onCompareExit?.invoke()
                }
            }
        }
        return true
    }

    // ---- 矩阵应用与边界钳制 ----

    /** @return true 表示发生了边界修正（fling 据此停止） */
    private fun applyMatrix(clamp: Boolean = true): Boolean {
        drawMatrix.set(baseMatrix)
        drawMatrix.postConcat(zoomMatrix)
        var clamped = false
        val d = drawable
        if (clamp && d != null && width > 0 && height > 0) {
            val rect = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
            drawMatrix.mapRect(rect)
            val vw = width.toFloat(); val vh = height.toFloat()
            val dx = when {
                rect.width() >= vw ->
                    if (rect.left > 0f) -rect.left
                    else if (rect.right < vw) vw - rect.right
                    else 0f
                else -> (vw - rect.width()) / 2f - rect.left
            }
            // 01/02（用户定稿 2026-11-26 + 2026-11-27 状态栏沉浸）：
            // 底部钳制在「功能键区上缘」不越界；顶部未放大钳制在状态栏下缘（fitInsetTop）、
            // **放大后放开到屏幕顶**——照片可拖进透明状态栏区域。
            // 注意：放大判定用缩放倍数而非「照片高 vs 可用高」——横图/矮照片放大后高度
            // 仍小于可用高，会误走居中分支被锁在状态栏下（用户反馈 bug）。
            val availTop = fitInsetTop.toFloat()
            // 放大钳制下界 = 功能区上缘（fitInsetBottom，不变）；未放大居中下界再让出
            // extraFitInsetBottom（色彩小字条）——小字避让只影响初始 Fit，不影响放大态。
            val clampBottom = vh - fitInsetBottom.toFloat()
            val fitBottom = vh - (fitInsetBottom + extraFitInsetBottom).toFloat()
            val availH = (fitBottom - availTop).coerceAtLeast(1f)
            val zoomed = currentScale() > minScale * 1.05f
            val dy = if (!zoomed) {
                // 未放大：居中于干净区（状态栏下缘 ~ 小字条上缘）
                availTop + (availH - rect.height()) / 2f - rect.top
            } else {
                // 放大：统一区间钳制——照片顶的活动范围 =
                // [min(0, 底贴功能区时), max(0, 底贴功能区时)]：
                // - 高照片（≥可用高）：区间为 [负值, 0]，可拖出屏幕顶（状态栏穿透），
                //   底部越界部分被实色 chrome 盖住；
                // - 矮照片（<可用高）：区间为 [0, 正值]，在全屏与功能区之间自由拖动，
                //   不露上下空白。此前按方向分段的写法会把矮照片锁死在顶部造成抖动。
                val minTop = kotlin.math.min(0f, clampBottom - rect.height())
                val maxTop = kotlin.math.max(0f, clampBottom - rect.height())
                when {
                    rect.top > maxTop -> maxTop - rect.top
                    rect.top < minTop -> minTop - rect.top
                    else -> 0f
                }
            }
            if (dx != 0f || dy != 0f) {
                drawMatrix.postTranslate(dx, dy)
                zoomMatrix.postTranslate(dx, dy)
                clamped = true
            }
        }
        imageMatrix = drawMatrix
        // 路线一：把实时矩阵副本推给 Compose 玻璃 backdrop（照片实时透过玻璃）
        onDrawMatrixChanged?.let { cb ->
            val copy = Matrix(drawMatrix)
            cb(copy)
        }
        // 放大态变化通知（去重；宿主按此显隐叠在照片上的小件）
        val zoomedNow = isZoomed()
        if (zoomedNow != lastZoomed) {
            lastZoomed = zoomedNow
            onZoomStateChanged?.invoke(zoomedNow)
        }
        return clamped
    }

    private fun currentScale(): Float {
        drawMatrix.getValues(mValues)
        return mValues[Matrix.MSCALE_X]
    }

    /** 当前是否处于放大态（供照片↔功能区/状态栏渐变过渡显隐用） */
    fun isZoomed(): Boolean = currentScale() > minScale * 1.05f

    // ---- 惯性 ----

    private fun advanceFling() {
        if (!flingRunning) return
        if (scroller.computeScrollOffset()) {
            val tx = scroller.currX
            val ty = scroller.currY
            zoomMatrix.postTranslate((tx - flingLastX).toFloat(), (ty - flingLastY).toFloat())
            flingLastX = tx; flingLastY = ty
            if (applyMatrix()) {          // 触到边界：停
                scroller.forceFinished(true)
                flingRunning = false
            } else {
                postOnAnimation(flingStep)
            }
        } else {
            flingRunning = false
        }
    }

    // ---- 双击动画 ----

    /** 把 zoomMatrix 动画过渡到目标矩阵（值线性插值，同旋向下观感平滑） */
    private fun animateTo(end: Matrix) {
        cancelAnimations()
        val start = Matrix(zoomMatrix)
        val a = FloatArray(9); val b = FloatArray(9)
        start.getValues(a); end.getValues(b)
        zoomAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                val out = FloatArray(9)
                for (i in 0..8) out[i] = a[i] + (b[i] - a[i]) * v
                zoomMatrix.setValues(out)
                applyMatrix()
            }
            start()
        }
    }

    private fun cancelAnimations() {
        zoomAnimator?.cancel(); zoomAnimator = null
        scroller.forceFinished(true)
        flingRunning = false
        removeCallbacks(flingStep)
    }

    override fun onDetachedFromWindow() {
        cancelAnimations()
        setLayerType(View.LAYER_TYPE_NONE, null)
        super.onDetachedFromWindow()
    }
}
