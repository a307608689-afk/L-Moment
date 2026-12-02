package com.lmcamera.app

import android.content.Context
import com.codex.lmapp.ExportMark
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * 超分任务单例：脱离 Activity 生命周期，由前台服务驱动，UI 通过监听器观察。
 * 状态机 Idle / Running(progress) / Done / Failed；Done/Failed 需 UI consume() 归位。
 */
object SuperResTask {

    sealed class State {
        object Idle : State()
        /** perfect/fast 随状态带出：Activity 重建后回放 Running 时 UI 仍能显示正确的任务名 */
        data class Running(val progress: Int, val perfect: Boolean = false,
                           val fast: Boolean = false) : State()
        /**
         * 任务产物。**任务身份必须在状态里**——Activity 的 srStartedPerfect/srStartedBytes
         * 在页面重建（退出后点通知回来、系统回收）后会归零，Done 回放时无法再判定
         * 「这是完美档还是超分档」「结果属于哪张图」，曾导致完美成片被当成超分成片
         * 塞进空界面并 selectCard(0)。
         */
        data class Done(val width: Int, val height: Int, val jpeg: ByteArray,
                        val elapsedMs: Long, val savedName: String? = null,
                        val perfect: Boolean = false,
                        val style: ColorEngine.Style? = null,
                        val inputSize: Int = 0,
                        val inputHash: Int = 0) : State()
        data class Failed(val message: String, val perfect: Boolean = false) : State()
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(State) -> Unit>()

    @Volatile
    var state: State = State.Idle
        private set

    /** 待处理输入（Activity 写入、服务读取，避免 Intent 携带大字节超 Binder 限制） */
    @Volatile
    var pendingInput: ByteArray? = null

    /** 源图文件名（「原图名_色彩」档文件名 token 用；Activity 写入，无则该段回落） */
    @Volatile
    var pendingSourceName: String? = null

    /** 超分前先合成的色彩（原分辨率套用，避免 SR 后在 48MP 上跑原生滤镜链崩溃） */
    @Volatile
    var pendingStyle: ColorEngine.Style? = null

    /** true=快速模型（SPAN INT8） */
    @Volatile
    var pendingFast: Boolean = false

    /** true=「完美」档：OffLineM9 后段全量（不套色、不放大；PERFECT_M9 完成即自动保存） */
    @Volatile
    var pendingPerfect: Boolean = false

    /** 完美档所用风格（决定暖调 bin / M9+ 激进后推 / M10R 暗角） */
    @Volatile
    var pendingPerfectStyle: ColorEngine.Style? = null

    /** 完美档 RAW 源（非空则走 OffLineM9 完整管线；由任务线程重读，避免常驻大字节） */
    @Volatile
    var pendingPerfectDngUri: android.net.Uri? = null

    /** 导入图自带的 HDR 增益图（导出时回嵌 UltraHDR） */
    @Volatile
    var pendingHdr: HdrGainMap.HdrData? = null

    /**
     * HDR 输出开关快照（主界面「HDR」按钮）。
     * 仅在 [pendingHdr] 为 null（源图无增益图）时生效：按设置档位从成品 SDR 合成。
     */
    @Volatile
    var pendingHdrBoost: Boolean = false

    /** 亮度档（±10，0=不调） */
    @Volatile
    var pendingBrightLevel: Int = 0

    /** 曝光档（±10，0=不调）：在原分辨率、套色之后烘焙，超分输入即带调整，48MP 端零额外开销 */
    @Volatile
    var pendingExposure: Int = 0

    /** 高光档（±10，0=不调） */
    @Volatile
    var pendingHighlightLevel: Int = 0

    /** 阴影档（±10，0=不调）：与曝光/黑色阶组合一次烘焙（先曝光后阴影再黑色阶） */
    @Volatile
    var pendingShadowLevel: Int = 0

    /** 黑色阶档（±10，0=不调） */
    @Volatile
    var pendingBlackLevel: Int = 0

    /** 饱和度档（±10，0=不调） */
    @Volatile
    var pendingSatLevel: Int = 0

    /** 对比度档（±10，0=不调） */
    @Volatile
    var pendingContrastLevel: Int = 0

    /** 柔光档（±10，0=不调；正=Orton 柔雾，负=清晰化） */
    @Volatile
    var pendingGlowLevel: Int = 0

    /** 新维度（色温/色调/黑白/颗粒/暗角）：随任务快照带入，烘焙时与预览同序 */
    @Volatile
    var pendingExtras: AdjustOps.Extras = AdjustOps.Extras()

    /** 完美 M9 自动保存（与 UI 解耦；命名口径与极致一瞬一致）。 */
    private fun savePerfect(app: Context, sourceName: String?, jpeg: ByteArray,
                            style: ColorEngine.Style): String? {
        return try {
            val now = System.currentTimeMillis()
            val timeNow = !SettingsStore.exportTimeOriginal(app)
            val takenAt = if (timeNow) now else ExifTimes.readTakenAtEpoch(jpeg) ?: now
            val fmt = SettingsStore.exportNameFormat(app)
            val deviceModel = ExportMark.resolveDeviceModel(jpeg, SettingsStore.deviceInfoModeCode(app))
            val name = ExportNamer.buildName(
                app, fmt,
                styleTag = style.id,
                takenAt = takenAt,
                origName = sourceName,
                deviceModel = deviceModel,
                modeTag = "perfect"
            )
            val uri = ExportSave.save(app, jpeg, name, takenAt, timeNow)
            if (uri == null) {
                DiagLog.w("Perfect", "自动保存失败（权限/存储异常）")
                null
            } else {
                DiagLog.i("Perfect", "已自动保存 $name")
                name
            }
        } catch (t: Throwable) {
            DiagLog.e("Perfect", "自动保存异常", t)
            null
        }
    }

    fun addListener(l: (State) -> Unit) {
        listeners.add(l)
        l(state) // 立即回放当前态（Activity 重建/回前台恢复）
    }

    fun removeListener(l: (State) -> Unit) {
        listeners.remove(l)
    }

    private fun setState(s: State) {
        state = s
        mainHandler.post { listeners.forEach { it(s) } }
    }

    fun start(context: Context) {
        val bytes = pendingInput ?: return
        if (state is State.Running) return
        // 任务身份快照：Done 回放时 Activity 可能已重建，Activity 侧字段（srStartedPerfect 等）
        // 不可信，归属判定一律以本快照为准
        val runPerfect = pendingPerfect
        val runStyle = pendingPerfectStyle
        val runFast = pendingFast
        val runDngUri = pendingPerfectDngUri
        setState(State.Running(0, runPerfect, runFast))
        val app = context.applicationContext
        val t0 = android.os.SystemClock.elapsedRealtime()
        executor.execute {
            var hi: Bitmap? = null
            val inputSize = bytes.size
            val inputHash = bytes.contentHashCode()
            try {
                // ---- 完美档：OffLineM9 后段全量（不套色、不放大，PERFECT_M9 完成即自动保存）----
                if (runPerfect) {
                    var pwork = bytes
                    val brL0 = pendingBrightLevel
                    val evL0 = pendingExposure
                    val hlL0 = pendingHighlightLevel
                    val shL0 = pendingShadowLevel
                    val blL0 = pendingBlackLevel
                    val saL0 = pendingSatLevel
                    val coL0 = pendingContrastLevel
                    val glL0 = pendingGlowLevel
                    if (brL0 != 0 || evL0 != 0 || hlL0 != 0 || shL0 != 0 || blL0 != 0 ||
                        saL0 != 0 || coL0 != 0 || glL0 != 0 || !pendingExtras.isNeutral
                    ) {
                        val tL = android.os.SystemClock.elapsedRealtime()
                        pwork = Shadows.applyStackToJpeg(pwork, brL0, evL0, hlL0, shL0, blL0, saL0, coL0, glL0, pendingExtras)
                        DiagLog.i("Perfect", "亮度 ${brL0}/曝光 ${evL0}/高光 ${hlL0}/阴影 ${shL0}/黑色阶 ${blL0}/饱和度 ${saL0}/对比度 ${coL0}/柔光 ${glL0} 已烘焙 耗时 ${android.os.SystemClock.elapsedRealtime() - tL}ms")
                    }
                    val style = runStyle ?: ColorEngine.Style.M9
                    val tP = android.os.SystemClock.elapsedRealtime()
                    // RAW 源：此处重读 DNG（不常驻内存），走 OffLineM9 完整管线；读失败自动回落后段
                    val dng = runDngUri?.let { u ->
                        try {
                            app.contentResolver.openInputStream(u)?.use { it.readBytes() }
                        } catch (t: Throwable) {
                            DiagLog.e("Perfect", "DNG 重读失败，回落后段", t)
                            null
                        }
                    }
                    if (dng != null) DiagLog.i("Perfect", "完整管线输入 DNG ${dng.size / 1048576}MB")
                    val out = ColorEngine.processPerfect(app, pwork, style, dng,
                        onProgress = { p -> setState(State.Running(p, perfect = true)) },
                        cacheKey = runDngUri?.toString())
                        ?: throw IllegalStateException("完美档处理失败")
                    DiagLog.i("Perfect", "完美档输出 ${style.label} ${out.size}B 耗时 ${android.os.SystemClock.elapsedRealtime() - tP}ms")
                    // 完美 M9：完成即自动保存（与当前 UI 解耦，用户可继续导入其它图）
                    val savedName = if (style == ColorEngine.Style.PERFECT_M9 ||
                        style == ColorEngine.Style.L_CLASSIC ||
                        style == ColorEngine.Style.GR3 ||
                        style == ColorEngine.Style.GRBW ||
                        style == ColorEngine.Style.L_Q3) {
                        savePerfect(app, pendingSourceName, out, style)
                    } else null
                    val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(out, 0, out.size, b)
                    setState(State.Done(b.outWidth, b.outHeight, out,
                        android.os.SystemClock.elapsedRealtime() - t0, savedName,
                        perfect = true, style = style,
                        inputSize = inputSize, inputHash = inputHash))
                    return@execute
                }

                // 先在原分辨率套用所选色彩（原生滤镜链的安全输入量级），SR 处理已着色图
                var work = bytes
                pendingStyle?.let { style ->
                    work = ColorEngine.process(app, bytes, style)
                }
                // 亮度+曝光+高光+阴影+黑色阶组合烘焙（原分辨率，套色之后、超分之前；单次 decode/encode，EXIF 回填）
                val brL = pendingBrightLevel
                val evL = pendingExposure
                val hlL = pendingHighlightLevel
                val shL = pendingShadowLevel
                val blL = pendingBlackLevel
                val saL = pendingSatLevel
                val coL = pendingContrastLevel
                val glL = pendingGlowLevel
                if (brL != 0 || evL != 0 || hlL != 0 || shL != 0 || blL != 0 ||
                    saL != 0 || coL != 0 || glL != 0 || !pendingExtras.isNeutral
                ) {
                    val tL = android.os.SystemClock.elapsedRealtime()
                    work = Shadows.applyStackToJpeg(work, brL, evL, hlL, shL, blL, saL, coL, glL, pendingExtras)
                    DiagLog.i("SuperRes", "亮度 ${brL}/曝光 ${evL}/高光 ${hlL}/阴影 ${shL}/黑色阶 ${blL}/饱和度 ${saL}/对比度 ${coL}/柔光 ${glL} 已烘焙 耗时 ${android.os.SystemClock.elapsedRealtime() - tL}ms")
                }

                val decoded = ImageUtils.fromJpeg(work) ?: throw IllegalStateException("解码失败")
                val input = if (maxOf(decoded.width, decoded.height) > SuperRes.MAX_INPUT_EDGE) {
                    val scaled = scaleBitmap(decoded, SuperRes.MAX_INPUT_EDGE)
                    if (scaled !== decoded) decoded.recycle()
                    scaled
                } else decoded

                val result = SuperRes.upscale(app, input, runFast) { p ->
                    setState(State.Running(p, fast = runFast))
                }
                input.recycle()
                hi = result

                // 回填源 EXIF（机型/拍摄参数/GPS）：toJpeg 从 Bitmap 重编码会整段丢失
                val workBytes = com.codex.lmapp.MadridLegendary.copyExif(
                    work, ImageUtils.toJpeg(result, 95))
                // 自动导出：写入相机标记并按导出命名规则入库（与手动导出产物一致）
                val marked = try {
                    ExportMark.mark(
                        workBytes,
                        SettingsStore.badgeEnabled(app),
                        SettingsStore.deviceInfoModeCode(app)
                    )
                } catch (t: Throwable) {
                    DiagLog.e("SuperRes", "mark failed, export unmarked", t)
                    workBytes
                }
                // HDR 回嵌：徽章之后装配（徽章链会移除 XMP/MPF，不能放它前面）；
                // 未回嵌则裁掉 EOI 之后的残留二次图（增益图与超分后的主图尺寸必然不匹配）
                // C3 增益图重标定：套色后的 SDR 已不是原图，旧增益图的分母失配 → 按新 SDR 重算
                // （用超分前的工作版 SDR 作为新 SDR：色调与成品一致，尺寸小、解码便宜）
                // 源增益图（按新 SDR 重标定）> HDR 开关合成（对超分前的工作版 SDR：
                // 色调与成品一致、尺寸小、解码便宜）> 无
                val hdrSrc = if (pendingHdr != null) {
                    if (work !== bytes) HdrGainMap.rebakeJpeg(bytes, work, pendingHdr!!) ?: pendingHdr
                    else pendingHdr
                } else if (pendingHdrBoost) {
                    val d = HdrGainMap.synth(work, SettingsStore.hdrBoostLevel(app))
                    DiagLog.i(
                        "SuperRes",
                        if (d != null) "HDR 合成成功 增益图 ${d.gainmapJpeg.size}B 区间[${d.minLog2},${d.maxLog2}]"
                        else "HDR 合成跳过（高光不足或异常）→ 按纯 SDR 导出"
                    )
                    d
                } else null
                val exported = if (hdrSrc != null) HdrGainMap.embed(marked, hdrSrc)
                    else HdrGainMap.truncateToPrimary(marked)
                // 装配结果自检（detail 里的比例/容器结构进 DiagLog）
                HdrGainMap.verify(exported)
                val styleId = pendingStyle?.id ?: "orig"
                // 色彩段口径与主界面统一：自定义色彩用显示名，内置/无色彩用 styleId
                val nameTag = pendingStyle?.id?.let { CustomStyleStore.byId(it)?.name }
                    ?.let { ExportNamer.sanitizeTag(it) } ?: styleId
                val now = System.currentTimeMillis()
                val timeNow = !SettingsStore.exportTimeOriginal(app)
                val takenAt = if (timeNow) now else ExifTimes.readTakenAtEpoch(exported) ?: now
                val fmt = SettingsStore.exportNameFormat(app)
                val name = if (fmt == ExportNamer.FMT_LEGACY) {
                    ExportNamer.buildName(app, fmt, styleTag = nameTag, takenAt = now)
                } else {
                    ExportNamer.buildName(
                        app, fmt,
                        styleTag = nameTag,
                        takenAt = takenAt,
                        origName = pendingSourceName,
                        deviceModel = ExportMark.resolveDeviceModel(exported, SettingsStore.deviceInfoModeCode(app)),
                    )
                }
                ExportSave.save(app, exported, name, takenAt, timeNow)
                setState(State.Done(result.width, result.height, exported,
                    android.os.SystemClock.elapsedRealtime() - t0,
                    perfect = false, inputSize = inputSize, inputHash = inputHash))
            } catch (e: Throwable) {
                hi?.recycle()
                DiagLog.e("SuperRes", "SR failed", e)
                try {
                    val sw = java.io.StringWriter()
                    e.printStackTrace(java.io.PrintWriter(sw))
                    java.io.File(app.cacheDir, "sr_error.txt").writeText(sw.toString())
                } catch (_: Throwable) {}
                setState(State.Failed(e.message?.takeLast(140) ?: (e.javaClass.simpleName + " 内存不足"),
                    perfect = runPerfect))
            }
        }
    }

    /** UI 消费完 Done/Failed 后归位 */
    fun consume() {
        if (state is State.Done || state is State.Failed) setState(State.Idle)
    }

    private fun scaleBitmap(src: Bitmap, maxDim: Int): Bitmap {
        val scale = maxDim.toFloat() / maxOf(src.width, src.height)
        if (scale >= 1f) return src
        return Bitmap.createScaledBitmap(
            src,
            (src.width * scale).toInt().coerceAtLeast(1),
            (src.height * scale).toInt().coerceAtLeast(1),
            true
        )
    }

    // 私有 saveNamed 已收编到 ExportSave（ExportNamer.kt），入库逻辑全工程单点。
}
