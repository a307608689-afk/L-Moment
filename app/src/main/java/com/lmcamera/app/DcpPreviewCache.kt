package com.lmcamera.app

import android.graphics.Bitmap

/**
 * DCP 风格「成品预览」缓存（L-经典 / L-Q3 / GR III / GR 黑白 共用）。
 *
 * 背景：renderLClassicPreview 每次点击全链重跑（AE → DCP 桥接 → 逐像素 chain →
 * 影调 → alignExposure），全缓存热也要 ~2-3s；且导入后的预热线程与缩略图任务
 * 会重复渲染同一 target，点击还排在单线程 executor 队列后面。
 *
 * 设计：
 *  - 键 = `uri|target|bw|rawThr`，换图自然失效；thr 影响对齐基准（CalibCache 同口径）；
 *  - 值 = JPEG 字节（1600px ≈ 1-2MB，LRU 8 条 ≈ 十几 MB），命中时解码出新位图，
 *    所有权归调用方（可随意 recycle），与缓存解耦；
 *  - getOrRender 按 key 加锁双检：同一 target 的预热渲染/缩略图/点击共享一次渲染
 *    （后来的调用在锁上等结果），消除导入后风暴里的重复渲染；
 *  - 仅后台线程调用（executor / 预热线程），不涉及主线程。
 */
object DcpPreviewCache {

    private const val MAX = 8

    private val map = LinkedHashMap<String, ByteArray>(MAX, 0.75f, true)
    private val locks = HashMap<String, Any>()

    private fun lockFor(key: String): Any = synchronized(locks) {
        // 锁对象与缓存同生命周期即可；条目极小，超过 64 组就整体清一次防无限增长
        if (locks.size > 64) locks.clear()
        locks.getOrPut(key) { Any() }
    }

    fun get(key: String): ByteArray? = synchronized(map) { map[key] }

    private fun put(key: String, jpg: ByteArray) {
        synchronized(map) {
            map[key] = jpg
            while (map.size > MAX) {
                val eldest = map.entries.iterator()
                eldest.next()
                eldest.remove()
            }
        }
    }

    /** 键内渲染互斥：命中直接解码返回；未命中渲染一次、入缓存、返回位图（归调用方所有）。 */
    fun getOrRender(key: String, render: () -> Bitmap?): Bitmap? {
        get(key)?.let { return decode(it) }
        synchronized(lockFor(key)) {
            get(key)?.let { return decode(it) }
            val bmp = render() ?: return null
            val jpg = runCatching { ImageUtils.toJpeg(bmp, 90) }.getOrNull()
            if (jpg != null) put(key, jpg)
            return bmp
        }
    }

    private fun decode(jpg: ByteArray): Bitmap? =
        runCatching { ImageUtils.fromJpeg(jpg) }.getOrNull()

    fun clear() {
        synchronized(map) { map.clear() }
    }
}
