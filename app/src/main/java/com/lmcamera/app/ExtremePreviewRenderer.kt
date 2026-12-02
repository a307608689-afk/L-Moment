package com.lmcamera.app

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.codex.lmapp.LegendaryPostProcessor
import android.os.Handler
import android.os.Looper
import java.util.LinkedHashMap
import java.util.concurrent.Executors

/**
 * 「极致一瞬」预览渲染器（docs/极致一瞬.md §6.4）。
 *
 * 统一「导入预览」与「切色重显影」两条链：
 *  - **前段 base**：`M9Frontend.b2y(half=true)` 的位图（未套影调/暗角），按 target 缓存 ≤[BASE_MAX] 套；
 *    同 target 切色只重跑 tone/extra/vignette（~100-200ms），不同 target 才重跑 b2y（~3s，显影态兜住等待）。
 *  - **单线程 latest-wins**：新请求令旧请求结果作废（generation 守卫），杜绝并发跑 M9Frontend；
 *    进行中的任务不会被强杀（native 解码不可中断），只是结果被丢弃。
 *  - **回调全部主线程**；失败回调 null（调用方据此回退上一档并还原持久化）。
 *
 * 像素口径：预览 = base.copy → applyTone(profile.tone) → extraTone → applyVignette(profile.vignette)，
 * 与成片链 §1 的后三步逐像素同源（预览不跑光晕/超分/颗粒）。经典档输出与 2026-11-30 版预览逐位一致。
 *
 * 生命周期（MainActivity 持有单例）：
 *  - [onNewSource]：导入新 RAW 时调用（换源清 base/raw 缓存）；
 *  - [clear]：关闭极致一瞬覆盖层时调用（gen++ 使在途结果作废 + 清缓存）；
 *  - [shutdown]：Activity onDestroy 时调用。
 */
class ExtremePreviewRenderer(private val app: Context) {

    companion object {
        /** base 缓存上限（套）；每套 = b2y 半分辨率 ARGB（2048×1536 ≈ 12.6MB）。 */
        // 3 = 极致一瞬全部 base 键（m9 / gr3 / __direct）恰好放满，切色不再互相逐出重跑 b2y
        private const val BASE_MAX = 3

        /** RAW 字节缓存上限（>此值不缓存，防低内存设备压力；只缓存当前 RAW 一条）。 */
        private const val RAW_CACHE_MAX_BYTES = 64L * 1024 * 1024
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var generation = 0

    @Volatile
    private var closed = false

    /** target → 前段 base 位图（LRU accessOrder；仅 executor 线程读写）。 */
    private val baseCache = LinkedHashMap<String, Bitmap>(BASE_MAX, 1.0f, true)

    private var rawUri: Uri? = null
    private var rawBytes: ByteArray? = null

    /**
     * 请求一张按 [profile] 渲染的预览。完成后主线程回调 [onDone]；
     * 结果位图由调用方负责展示与回收；被更新请求/关闭作废的结果在回调前就地回收。
     */
    fun request(uri: Uri, profile: ExtremeColorProfile, onDone: (Bitmap?) -> Unit) {
        if (closed) return
        val gen = ++generation
        executor.execute {
            val bmp = try {
                renderLocked(uri, profile)
            } catch (t: Throwable) {
                DiagLog.w("ExtremePreview", "预览渲染失败 color=${profile.id}", t)
                null
            }
            main.post {
                if (closed || gen != generation) {
                    bmp?.recycle()
                    return@post
                }
                onDone(bmp)
            }
        }
    }

    /** 导入新 RAW：源变了，base/raw 缓存全部失效（在 executor 线程串行执行，与在途任务互斥）。 */
    fun onNewSource(uri: Uri) {
        if (closed) return
        val gen = ++generation
        executor.execute {
            if (rawUri == uri) {
                // 同一张 RAW 重试导入：保留缓存，只作废在途结果
                return@execute
            }
            recycleBasesLocked()
            rawUri = null
            rawBytes = null
            DiagLog.i("ExtremePreview", "换源清缓存 gen=$gen")
        }
    }

    /**
     * 后台预热其余档的 base（排在本请求之后执行，不打断在途渲染）。
     * 预热后拨盘切色只需 tone/暗角/校准（~100-300ms），不再各付一次前段。
     * 全部走 [ensureBaseLocked]：已缓存的档瞬时跳过，重复调用无副作用。
     *
     * 逐档独立入队（2026-12-01）：用户拨盘点击（request）可插队到两档预热之间，
     * 不被整段预热阻塞；DIRECT 档（鲜艳，全分辨率解码+StyleTrans 数秒）由调用方排在
     * DCP 档之后殿后。
     */
    fun prewarm(uri: Uri, profiles: List<ExtremeColorProfile>) {
        if (closed) return
        for (p in profiles) {
            executor.execute {
                if (closed) return@execute
                val t0 = System.currentTimeMillis()
                val bmp = runCatching { ensureBaseLocked(uri, p) }.getOrNull()
                val ms = System.currentTimeMillis() - t0
                // 已缓存时 ensureBase 瞬回（<20ms），只有真正新建才值得一条日志
                if (bmp != null && ms > 50) {
                    DiagLog.i("ExtremePreview",
                        "预热[${p.target}] 耗时 ${ms}ms（新建）")
                }
            }
        }
        executor.execute {
            DiagLog.i("ExtremePreview", "预热完成 targets=" +
                profiles.joinToString { it.target.ifEmpty { "__direct" } })
        }
    }

    /** 关闭极致一瞬覆盖层：作废在途结果 + 清全部缓存（executor 线程串行）。 */
    fun clear() {
        if (closed) return
        val gen = ++generation
        executor.execute {
            recycleBasesLocked()
            rawUri = null
            rawBytes = null
            DiagLog.i("ExtremePreview", "关闭清缓存 gen=$gen")
        }
    }

    /** Activity 销毁：之后一切请求忽略；在途任务的位图由其回调守卫回收。 */
    fun shutdown() {
        if (closed) return
        closed = true
        generation++
        executor.shutdown()
    }

    // ------------------------------------------------------------------
    // 内部（全部 executor 线程）
    // ------------------------------------------------------------------

    private fun renderLocked(uri: Uri, profile: ExtremeColorProfile): Bitmap? {
        val t0 = System.currentTimeMillis()
        val bytes = readBytesLocked(uri) ?: return null
        val base = ensureBaseLocked(uri, profile) ?: return null

        // base 不可动（要复用），影调/暗角链在副本上跑（与导入链逐位一致）
        val work = base.copy(Bitmap.Config.ARGB_8888, true)
        val toned = ExtremeMomentProcessor.applyTone(work, profile.tone)        // 回收 work
        val extra = ExtremeColors.applyExtraTone(app, toned, profile)
        if (extra !== toned) toned.recycle()
        val out = ExtremeMomentProcessor.applyVignette(extra, profile.vignette) // 回收 extra
        // 与成片同观感：套曝光/白平衡校准 + 直方图匹配（DCP 框架统一收口）；
        // 黑白档跳过分段白平衡（与成片 profile.isBw 同口径）
        val calibrated = ColorEngine.alignExposure(app, out, bytes, uri.toString(), profile.isBw)
        DiagLog.i("ExtremePreview", "色彩[${profile.id}] 预览完成 ${calibrated.width}x${calibrated.height} " +
            "耗时 ${System.currentTimeMillis() - t0}ms baseCached=${baseCache.size}")
        return calibrated
    }

    /**
     * 取/建 base（仅 executor 线程）：DCP 档 b2y 半分辨率（needLuma=false——预览不做 HDR
     * 合成，亮度抽取白付一次全图扫描），直出档解码+StyleTrans+暖调；结果入 baseCache。
     */
    private fun ensureBaseLocked(uri: Uri, profile: ExtremeColorProfile): Bitmap? {
        val bytes = readBytesLocked(uri) ?: return null
        // 缓存键：DCP 档按 target，直出+StyleTrans 档固定一个键（与 target 无关）
        val cacheKey = when (profile.frontend) {
            ExtremeFrontend.DCP -> profile.target
            ExtremeFrontend.DIRECT_STYLETRANS -> "__direct"
        }
        baseCache[cacheKey]?.let { return it }
        val base = when (profile.frontend) {
            ExtremeFrontend.DCP -> {
                val fe = M9Frontend.b2y(app, bytes, camera = "auto",
                    useDcp = true, target = profile.target, half = true, fastPreview = true,
                    previewCacheKey = uri.toString(), needLuma = false)
                    ?: return null
                Bitmap.createBitmap(fe.argb, fe.w, fe.h, Bitmap.Config.ARGB_8888)
            }
            ExtremeFrontend.DIRECT_STYLETRANS -> {
                // 相机直出 + StyleTrans + 暖调（与成片同源）
                val thr = profile.thr ?: SettingsStore.rawThr(app)
                val direct = RawDecoder.nativeDecodeWithThr(bytes, thr)
                val bmp: Bitmap = if (direct != null && direct.size >= 3 &&
                    direct[0] > 0 && direct[1] > 0) {
                    Bitmap.createBitmap(direct, 2, direct[0], direct[0], direct[1],
                        Bitmap.Config.ARGB_8888)
                } else return null
                val styled = M9Perfect.styledFixed(app, bmp, 38, 60, 92, null)
                    ?: return null
                if (styled !== bmp) bmp.recycle()
                val warmed = LegendaryPostProcessor.applyWarmLutBitmapBin(
                    app, styled, "lm_filter_param_m9_snapshot.bin", 0.6f, -0.95f, 0.3f)
                    ?: styled
                if (warmed !== styled) styled.recycle()
                warmed
            }
        }
        baseCache[cacheKey] = base
        evictBaseLocked()
        return base
    }

    private fun readBytesLocked(uri: Uri): ByteArray? {
        val cached = rawBytes
        if (cached != null && rawUri == uri) return cached
        val bytes = app.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        rawUri = uri
        rawBytes = if (bytes.size <= RAW_CACHE_MAX_BYTES) bytes else null
        return bytes
    }

    /** accessOrder=true：迭代器首项即最少访问项，逐出并回收。 */
    private fun evictBaseLocked() {
        while (baseCache.size > BASE_MAX) {
            val eldestKey = baseCache.entries.iterator().next().key
            val eldest = baseCache.remove(eldestKey)
            eldest?.recycle()
            DiagLog.i("ExtremePreview", "base 缓存逐出 target=$eldestKey")
        }
    }

    private fun recycleBasesLocked() {
        for (b in baseCache.values) {
            try { b.recycle() } catch (_: Throwable) {}
        }
        baseCache.clear()
    }
}
