package com.lmcamera.app

import java.nio.ByteBuffer
import java.util.LinkedHashMap

/**
 * 预览用的「线性解码缓存」：同一张 RAW + 同一白平衡只解一次，多个 DCP 风格共用。
 *
 * 边界（防成片被污染）：
 *  - **只缓存半分辨率**（`b2y(half=true)`，约 18MB/张）；
 *  - 键含 `uri + mul + half`，白平衡不同不会混用；
 *  - **成片路径（half=false）完全不经过这里**，结果与未加缓存前逐字节相同；
 *  - LRU 最多 2 张，逐出时 `nativeFreeLinear` 释放堆外内存。
 *
 * 所有权（2026-12-01 统一）：缓存内**所有**缓冲均为 native malloc 所有权——
 * 解码来自 nativeDecodeLinear，降采样来自 nativeAllocLinear（2026-12-01 修复：
 * 降采样曾用 allocateDirect，Java GC 所有的内存被 nativeFreeLinear 非法释放 → SIGABRT）。
 *
 * 并发（2026-12-01 改单飞）：`getOrDecode` 持锁完成「查缓存→解码→放入」——
 * 同 key 并发调用共享一次解码（1–3s 在锁内排队），杜绝此前
 * 「双线程同 key 各自解码 → put 覆盖 → 旧值泄漏/另一线程使用中」的竞态。
 */
object PreviewLinearCache {

    private const val MAX = 2

    private val map = object : LinkedHashMap<String, ByteBuffer>(MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteBuffer>?): Boolean {
            if (size > MAX) {
                eldest?.value?.let { runCatching { RawDecoder.nativeFreeLinear(it) } }
                return true
            }
            return false
        }
    }

    /**
     * 取缓存或解码（同 key 单飞）：命中直接返回（缓冲归缓存所有，调用方不得释放）；
     * 未命中在锁内解码并放入。解码 lambda 只允许返回 native 所有权缓冲（malloc）。
     */
    @Synchronized
    fun getOrDecode(key: String, decode: () -> ByteBuffer?): ByteBuffer? {
        map[key]?.let {
            DiagLog.i("LinCache", "HIT " + key.takeLast(24))
            return it
        }
        DiagLog.i("LinCache", "MISS " + key.takeLast(24))
        val buf = decode() ?: return null
        DiagLog.i("LinCache", "PUT " + key.takeLast(24))
        map[key] = buf   // removeEldestEntry 自动逐出最旧并释放
        return buf
    }

    @Synchronized
    fun clear() {
        map.values.forEach { runCatching { RawDecoder.nativeFreeLinear(it) } }
        map.clear()
    }
}

/**
 * 曝光校准基准缓存：按 `URI|档位` 缓存「基准亮度 CDF + R/B 中位」，
 * 避免每次点击风格都重新解码 40MB RAW（省 2–3s）。条目仅几百字节，可存 8 条。
 */
object CalibCache {

    private const val MAX = 8

    /** bands：[暗R,暗B,中R,中B,亮R,亮B,全图R,全图B]（样本不足的段记 0，对齐时回退全图档）。 */
    data class Entry(val cdf: FloatArray, val bands: FloatArray)

    private val map = object : LinkedHashMap<String, Entry>(MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > MAX
    }

    @Synchronized
    fun get(key: String): Entry? = map[key]

    @Synchronized
    fun put(key: String, cdf: FloatArray, bands: FloatArray) {
        map[key] = Entry(cdf.copyOf(), bands.copyOf())
    }
}
