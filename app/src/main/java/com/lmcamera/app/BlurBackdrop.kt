package com.lmcamera.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.view.View
import java.lang.ref.WeakReference

/**
 * 玻璃模糊底图（UI 翻新方案 A）：主界面玻璃件的「透底」来源。
 *
 * 原理（iOS VisualEffectView 的单源简化版）：主界面玻璃背后只有预览画面这一块内容，
 * 把 floatStage 的当前渲染快照降到 64px 宽的小图做两轮盒模糊（视觉≈高斯），
 * 玻璃件绘制时按自己在 floatStage 坐标系内的位置偏移采样这张小图——
 * 实现「内容透过玻璃」的质感，无需 Compose backdrop 库，也无需 API 31 RenderEffect
 * （64px 级软件模糊耗时 <5ms，全 API 26+ 可用）。
 *
 * - 快照时排除注册的覆盖件（底栏 chrome/adjPanel/展开面板/scrim），避免玻璃「照出自己」；
 * - 无图/生成失败 → bitmap=null，玻璃件自动回退降级渐变（GlassTier.None 观感）；
 * - 位图更新后通知观察者 invalidate（只挂 floatStage 一个，子树整体重绘）；
 * - 缩放平移不跟随快照（模糊后差异不可辨），每次换图/预览刷新去抖 120ms 重拍一次。
 */
class BlurBackdrop(private val source: View) {

    /**
     * 照片场景快照（View 层预览的实时状态）。
     *
     * **关键修复**（用户「还是实色，不透」）：此前快照依赖 `source.draw(canvas)` 画整棵
     * View 树，而 01 定稿后照片默认让出功能键区（fitInsetBottom）——chrome 区域在快照里
     * 永远只有底色，玻璃透出来的必然是「实色」。改为直接按预览的**真实缩放矩阵**绘制
     * 照片（照片自然铺满整个舞台，含 chrome 区域），玻璃才能采样到「照片延伸部分」。
     */
    class PhotoSnapshot(
        val bitmap: Bitmap,
        val matrix: android.graphics.Matrix,
        val offsetX: Int,
        val offsetY: Int,
        val bgColor: Int,
    )

    /** 照片绘制来源；返回 null 时回退旧的整树快照逻辑 */
    var photoProvider: (() -> PhotoSnapshot?)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val watchers = mutableListOf<WeakReference<View>>()
    private val excludes = mutableListOf<WeakReference<View>>()
    private var pendingRun: Runnable? = null
    private val photoPaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)

    /** 模糊底图（覆盖 [source] 整个区域；null = 无内容，玻璃件走降级渐变） */
    var bitmap: Bitmap? = null
        private set

    /** 底图变化时需要重绘的 view（一般只挂 floatStage 根） */
    fun watch(v: View) {
        watchers.removeAll { it.get() == null }
        if (watchers.none { it.get() === v }) watchers.add(WeakReference(v))
    }

    /** 快照时排除的覆盖件（自身带玻璃/遮罩，不能出现在模糊底图里） */
    fun registerExclude(v: View) {
        excludes.removeAll { it.get() == null }
        if (excludes.none { it.get() === v }) excludes.add(WeakReference(v))
    }

    /** 预览内容变化后调用（去抖 120ms，任意线程安全：只投递主线程） */
    fun updateDebounced() {
        pendingRun?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { render() }
        pendingRun = r
        mainHandler.postDelayed(r, 120)
    }

    private fun render() {
        val next: Bitmap? = try {
            val snap = photoProvider?.invoke()
            if (source.width <= 0 || source.height <= 0) null
            else if (snap != null && !snap.bitmap.isRecycled) {
                // 直绘照片：底色 + 照片（真实缩放矩阵 + 预览偏移）→ 覆盖整个舞台含 chrome 区
                val targetW = (source.width / 3).coerceIn(320, 480)
                val scale = targetW.toFloat() / source.width
                val h = (source.height * scale).toInt().coerceIn(1, 1280)
                val small = Bitmap.createBitmap(targetW, h, Bitmap.Config.ARGB_8888)
                val c = Canvas(small)
                c.scale(scale, scale)
                c.drawColor(snap.bgColor)
                c.translate(snap.offsetX.toFloat(), snap.offsetY.toFloat())
                c.drawBitmap(snap.bitmap, snap.matrix, photoPaint)
                // API 31+ 由 GlassDrawable 的 GPU 管线做真模糊，这里保持清晰底图；
                // 低版本无 RenderEffect，仍走软件预糊
                if (android.os.Build.VERSION.SDK_INT < 31) boxBlur(small) else small
            } else {
                // 回退：整树快照（照片让位时 chrome 区域只能是底色，属已知边界）
                val targetW = (source.width / 3).coerceIn(320, 480)
                val scale = targetW.toFloat() / source.width
                val h = (source.height * scale).toInt().coerceIn(1, 1280)
                val small = Bitmap.createBitmap(targetW, h, Bitmap.Config.ARGB_8888)
                val c = Canvas(small)
                c.scale(scale, scale)
                // 排除件临时隐身（INVISIBLE 不参与 draw），防止玻璃底图「照出自己」
                val hidden = excludes.mapNotNull { it.get() }.filter { it.visibility == View.VISIBLE }
                hidden.forEach { it.visibility = View.INVISIBLE }
                try {
                    source.draw(c)
                } finally {
                    hidden.forEach { it.visibility = View.VISIBLE }
                }
                boxBlur(small)
            }
        } catch (t: Throwable) {
            bitmap   // 失败保留旧底图
        }
        if (next !== bitmap) bitmap = next
        GlassBackdrop.bitmap = bitmap   // 全局玻璃底座：设置弹层/AI 抽屉/模型页铺底取图
        watchers.removeAll { it.get() == null }
        watchers.forEach { it.get()?.invalidate() }
    }

    /** 两轮 separable 盒模糊（小图上观感≈高斯；r 随图宽自适应） */
    private fun boxBlur(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        // r 校准：底图 1/3 宽，w/32 × 放大 3 倍 ≈ 屏幕 12dp 模糊半径（Inkvol StrongBlur 口径）
        val r = (w / 32).coerceAtLeast(3)
        repeat(2) {
            boxAxis(px, w, h, r, horizontal = true)
            boxAxis(px, w, h, r, horizontal = false)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    /** 单方向盒模糊（滑动窗口累加和，O(n)） */
    private fun boxAxis(px: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val n = if (horizontal) w else h
        val stride = if (horizontal) 1 else w
        val lines = if (horizontal) h else w
        val div = 2 * r + 1
        val tmp = IntArray(n)
        for (line in 0 until lines) {
            val base = if (horizontal) line * w else line
            var sr = 0
            var sg = 0
            var sb = 0
            for (i in -r..r) {
                val idx = (i.coerceIn(0, n - 1)) * stride + base
                val c = px[idx]
                sr += (c shr 16) and 0xFF
                sg += (c shr 8) and 0xFF
                sb += c and 0xFF
            }
            for (x in 0 until n) {
                val srcC = px[base + x * stride]
                val a = srcC ushr 24
                tmp[x] = (a shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                val outIdx = ((x - r).coerceIn(0, n - 1)) * stride + base
                val inIdx = ((x + r + 1).coerceIn(0, n - 1)) * stride + base
                val oc = px[outIdx]
                val ic = px[inIdx]
                sr += ((ic shr 16) and 0xFF) - ((oc shr 16) and 0xFF)
                sg += ((ic shr 8) and 0xFF) - ((oc shr 8) and 0xFF)
                sb += (ic and 0xFF) - (oc and 0xFF)
            }
            for (x in 0 until n) px[base + x * stride] = tmp[x]
        }
    }
}
