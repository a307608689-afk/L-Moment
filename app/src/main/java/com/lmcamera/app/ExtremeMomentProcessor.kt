package com.lmcamera.app

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.codex.lmapp.LegendaryPostProcessor
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import com.codex.lmapp.ExportMark
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * 「极致一瞬」处理任务单例：脱 Activity 生命周期，UI 通过监听器观察。
 *
 * 固定处理链（单张、不可调；色彩档位由 [ExtremeColors] 决定，开始时锁定）：
 *   RAW 相机空间解码 + DCP 桥接 + 目标机前段（M9Frontend，target = profile.target）
 *   → 光晕（仅 Halation，profile.halation）
 *   → 快速超分 x2
 *   → 影调曲线（profile.tone）+ 额外色彩（profile.extraTone）
 *   → 轻暗角 + 轻颗粒（profile.vignette / profile.grain）
 *   → 纯 SDR 输出 + EXIF 回填 + 自动保存（styleTag = profile.exportTag）
 *
 * 四段进度（总进度权重）：
 *   DECODE 0-6% / CAMERA（前段）6-70% / 光晕 70-75% / 超分+影调+暗角+颗粒+保存 75-100%
 *
 * 处理期间 Activity 强退不会中断（executor 独立），结果仍会自动保存入相册。
 */
object ExtremeMomentProcessor {

    enum class Stage { DECODE, CAMERA, OPTICS, SUPER_RES }

    sealed class State {
        object Idle : State()
        data class Running(val stage: Stage, val stageProgress: Int, val totalProgress: Int) : State()
        data class Done(
            val width: Int, val height: Int, val jpeg: ByteArray,
            val savedName: String?, val elapsedMs: Long
        ) : State()
        data class Failed(val message: String) : State()
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(State) -> Unit>()

    @Volatile
    var state: State = State.Idle
        private set

    fun addListener(l: (State) -> Unit) {
        listeners.add(l)
        l(state)
    }

    fun removeListener(l: (State) -> Unit) {
        listeners.remove(l)
    }

    private fun setState(s: State) {
        state = s
        mainHandler.post { listeners.forEach { it(s) } }
    }

    /** UI 消费完 Done/Failed 后归位 */
    fun consume() {
        if (state is State.Done || state is State.Failed) setState(State.Idle)
    }

    private fun report(stage: Stage, stageProgress: Int) {
        val p = stageProgress.coerceIn(0, 100)
        val total = when (stage) {
            Stage.DECODE -> p * 6 / 100
            Stage.CAMERA -> 6 + p * 64 / 100
            Stage.OPTICS -> 70 + p * 5 / 100
            Stage.SUPER_RES -> 75 + p * 25 / 100
        }
        setState(State.Running(stage, p, total))
    }

    /**
     * 启动处理。rawUri 必须指向一个 RAW 文件（调用方已做扩展名校验）。
     * 单飞：Running 期间再次调用直接忽略。
     *
     * @param colorId 色彩档位 id（[ExtremeColors]）；null = 用持久化选择。
     *                开始时锁定 Profile，处理中不受后续切换影响（拨盘此时已禁用）。
     */
    fun start(context: Context, rawUri: Uri, colorId: String? = null) {
        if (state is State.Running) return
        val app = context.applicationContext
        val profile = ExtremeColors.byId(colorId ?: SettingsStore.extremeColorId(app))
        setState(State.Running(Stage.DECODE, 0, 0))
        // 前台服务保活：切后台/息屏也能跑完（复用 SuperResService 的极致一瞬模式）
        try {
            androidx.core.content.ContextCompat.startForegroundService(
                app,
                android.content.Intent(app, SuperResService::class.java)
                    .setAction(SuperResService.ACTION_EXTREME)
            )
        } catch (t: Throwable) {
            DiagLog.w("Extreme", "前台服务启动失败（转无保护处理）：${t.message}")
        }
        val t0 = SystemClock.elapsedRealtime()
        executor.execute {
            var styled: Bitmap? = null
            var halo: Bitmap? = null
            var srOut: Bitmap? = null
            var luma: RawToneMap.Luma16? = null
            try {
                // ---------- 1) RAW 读取 ----------
                report(Stage.DECODE, 5)
                val rawBytes = app.contentResolver.openInputStream(rawUri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("无法读取 RAW 文件")
                report(Stage.DECODE, 100)

                // ---------- 2) 色彩前段（DCP 二次映射 / 直出+StyleTrans 两种）----------
                report(Stage.CAMERA, 2)
                val tFe = SystemClock.elapsedRealtime()
                styled = when (profile.frontend) {
                    ExtremeFrontend.DCP -> {
                        val fe = M9Frontend.b2y(app, rawBytes, camera = "auto",
                            useDcp = true, target = profile.target)
                            ?: throw IllegalStateException(
                                "当前机型暂无「${profile.name}」所需的色彩档案（DCP），暂不支持精确还原")
                        DiagLog.i("Extreme",
                            "色彩[${profile.id}] DCP 前段完成 ${fe.w}x${fe.h} 耗时 ${SystemClock.elapsedRealtime() - tFe}ms")
                        // b2y 已顺带抽出 16bit 线性亮度，直接用于 HDR
                        if (profile.hdr) luma = fe.luma
                        Bitmap.createBitmap(fe.argb, fe.w, fe.h, Bitmap.Config.ARGB_8888)
                    }
                    ExtremeFrontend.DIRECT_STYLETRANS -> {
                        // 相机直出 sRGB → StyleTrans + ColorFix + 暖调（完美 M9）
                        // thr：浓郁档固定标准 0.01（提亮档会把白天高光顶满）；其余档跟随设置
                        val thr = profile.thr ?: SettingsStore.rawThr(app)
                        val direct = RawDecoder.nativeDecodeWithThr(rawBytes, thr)
                        val base: Bitmap = if (direct != null && direct.size >= 3 &&
                            direct[0] > 0 && direct[1] > 0) {
                            Bitmap.createBitmap(direct, 2, direct[0], direct[0], direct[1],
                                Bitmap.Config.ARGB_8888)
                        } else throw IllegalStateException("完美 M9 解码失败")
                        val styledBg = M9Perfect.styledFixed(app, base, 38, 60, 92, null)
                            ?: throw IllegalStateException("完美 M9 后段失败")
                        if (styledBg !== base) base.recycle()
                        val warmed = LegendaryPostProcessor.applyWarmLutBitmapBin(
                            app, styledBg, "lm_filter_param_m9_snapshot.bin", 0.6f, -0.95f, 0.3f)
                            ?: styledBg
                        if (warmed !== styledBg) styledBg.recycle()
                        DiagLog.i("Extreme",
                            "色彩[${profile.id}] 直出+StyleTrans 完成 ${warmed.width}x${warmed.height} 耗时 ${SystemClock.elapsedRealtime() - tFe}ms")
                        // HDR 需要 16bit 线性亮度：额外解码一次（半分辨率，约 2–3s）
                        if (profile.hdr) {
                            try {
                                val lin = RawDecoder.nativeDecodeLinear(rawBytes, null, true, false)
                                if (lin != null) {
                                    luma = RawToneMap.renderLinearLuma(lin, 1024)
                                    DiagLog.i("Extreme", "HDR luma 提取完成")
                                }
                            } catch (t: Throwable) {
                                DiagLog.w("Extreme", "HDR luma 提取失败：${t.message}")
                            }
                        }
                        warmed
                    }
                }
                report(Stage.CAMERA, 100)

                // ---------- 4) 光晕（仅 Halation，profile.halation；暗角在 5.6 独立完成）----------
                report(Stage.OPTICS, 10)
                halo = OpticsCoat.applyHalation(
                    styled,
                    profile.halation.strength, profile.halation.low, profile.halation.high,
                    profile.halation.warmR, profile.halation.warmG, profile.halation.warmB)
                if (halo !== styled) styled.recycle()
                styled = null
                report(Stage.OPTICS, 100)

                // ---------- 5) 快速超分 x2 ----------
                report(Stage.SUPER_RES, 0)
                val tSr = SystemClock.elapsedRealtime()
                val srInput = if (maxOf(halo.width, halo.height) > SuperRes.MAX_INPUT_EDGE) {
                    val scaled = scaleBitmap(halo, SuperRes.MAX_INPUT_EDGE)
                    if (scaled !== halo) halo.recycle()
                    scaled
                } else halo
                val sr = SuperRes.upscale(app, srInput, true) { p -> report(Stage.SUPER_RES, p * 80 / 100) }
                srOut = sr
                if (srInput !== sr) try { srInput.recycle() } catch (_: Throwable) {}
                halo = null
                DiagLog.i("Extreme", "快速超分完成 ${sr.width}x${sr.height} 耗时 ${SystemClock.elapsedRealtime() - tSr}ms")
                report(Stage.SUPER_RES, 82)

                // ---------- 5.5) 色彩影调（超分后：SPAN 吃正常亮度输入，S 曲线不会被超分二次压暗）----------
                val tTone = SystemClock.elapsedRealtime()
                val toned = applyTone(sr, profile.tone)   // 回收 sr
                srOut = toned
                DiagLog.i("Extreme", "色彩[${profile.id}] 影调完成 ${toned.width}x${toned.height} 耗时 ${SystemClock.elapsedRealtime() - tTone}ms")

                // 额外色彩步骤（经典档 NONE 直通；契约：返回值 !== 输入时输入已被本函数保留，需调用方回收）
                val extra = ExtremeColors.applyExtraTone(app, toned, profile)
                if (extra !== toned) toned.recycle()
                srOut = extra

                // ---------- 5.6) 轻暗角 + 轻颗粒（逐档参数；经典档 = 原 L-经典 数值，不复用 17U 的 bin）----------
                val vig = applyVignette(extra, profile.vignette)
                srOut = vig
                val grained = applyGrain(vig, profile.grain)
                srOut = grained
                DiagLog.i("Extreme", "暗角+颗粒完成 ${grained.width}x${grained.height}")

                // ---------- 5.8) 曝光/白平衡校准 + 直方图匹配（与正常模式 DCP 框架一致）----------
                // DCP 还原的是目标相机响应的绝对亮度，与厂商 ISP 观感天然有偏差；对齐后不再偏暗
                // 黑白档（GRBW）跳过分段白平衡（灰度图上施加 R/B 增益=按基准色温差重新上色）
                val leveled = ColorEngine.alignExposure(app, grained, rawBytes,
                    rawUri.toString() + "|" + profile.id, profile.isBw)
                srOut = leveled

                // ---------- 5.9) 风格 LUT（校准之后施加；GR3 档青绿签名的载体）----------
                // 色相/饱和度风格特征若在校准前施加，会被分段白平衡当「偏色」修正掉
                // （2026-12-01 定罪：极致 GR3 与 L-经典 无差的根因之一）；失败保持原样。
                if (profile.styleLut != null) {
                    val ok = com.codex.lmapp.AlexaLut.applyInPlace(app, leveled, profile.styleLut)
                    DiagLog.i("Extreme",
                        "色彩[${profile.id}] 风格LUT ${profile.styleLut} " +
                                if (ok) "完成" else "加载失败（跳过）")
                }

                // ---------- 6) 输出 ----------
                // M9ParamFilter 的 bin 是为「StyleTrans 提亮后的图」调的（暖调 LUT + 强暗角），
                // 套在偏暗的 L-经典 上会把画面压死，故不用它；暗角/颗粒由上面两步独立完成。
                val sw = leveled.width
                val sh = leveled.height
                val plain = ImageUtils.toJpeg(leveled, 95)
                leveled.recycle()
                srOut = null

                // ---------- 7) EXIF 回填（源 DNG）----------
                val srJpeg = try {
                    ExifTransplant.copy(app, rawBytes, plain, "1")
                } catch (t: Throwable) {
                    DiagLog.w("Extreme", "EXIF 回填失败：${t.message}")
                    plain
                }
                report(Stage.SUPER_RES, 90)

                // ---------- 8) RAW 真 HDR 合成 + 回嵌 ----------
                val finalJpeg = buildHdr(app, luma, srJpeg, profile)
                report(Stage.SUPER_RES, 97)

                // ---------- 9) 自动保存 ----------
                val savedName = save(app, rawUri, finalJpeg, profile)
                val elapsed = SystemClock.elapsedRealtime() - t0
                DiagLog.i("Extreme", "处理完成 ${sw}x$sh ${finalJpeg.size}B 总耗时 ${elapsed}ms 保存=$savedName")
                setState(State.Done(sw, sh, finalJpeg, savedName, elapsed))
            } catch (e: Throwable) {
                DiagLog.e("Extreme", "处理失败", e)
                try {
                    val sw = java.io.StringWriter()
                    e.printStackTrace(java.io.PrintWriter(sw))
                    java.io.File(app.cacheDir, "extreme_error.txt").writeText(sw.toString())
                } catch (_: Throwable) {}
                setState(State.Failed(e.message?.takeLast(140) ?: (e.javaClass.simpleName + " 处理失败")))
            } finally {
                try { styled?.recycle() } catch (_: Throwable) {}
                try { halo?.recycle() } catch (_: Throwable) {}
                try { srOut?.recycle() } catch (_: Throwable) {}
            }
        }
    }

    // ------------------------------------------------------------------
    // 色彩影调：逐通道查表（LUT 来自 ExtremeColorProfile.tone）
    // ------------------------------------------------------------------

    /**
     * 逐通道查表套影调曲线，返回新 Bitmap 并**回收输入**（与 applyVignette/applyGrain 同契约）。
     */
    internal fun applyTone(src: Bitmap, lut: FloatArray): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val n = lut.size - 1
        for (i in px.indices) {
            val c = px[i]
            val r = lut[(c shr 16 and 0xFF) * n / 255]
            val g = lut[(c shr 8 and 0xFF) * n / 255]
            val b = lut[(c and 0xFF) * n / 255]
            px[i] = (c and 0xFF000000.toInt()) or
                    ((r * 255f + 0.5f).toInt() shl 16) or
                    ((g * 255f + 0.5f).toInt() shl 8) or
                    (b * 255f + 0.5f).toInt()
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        src.recycle()
        return out
    }

    /** 兼容包装（BatchTest 探针/旧调用点）：经典档影调曲线。 */
    internal fun applyM9Tone(src: Bitmap): Bitmap = applyTone(src, ExtremeColors.CLASSIC.tone)

    // （旧 M9_TONE 常量与私有 applyM9Tone 已上移 ExtremeColors.CLASSIC.tone / applyTone）

    /**
     * 轻暗角（M9 35mm 镜头近似）：中心 1.0，边缘乘 `1 - strength`。
     * `strength = 0.22` ≈ 边缘 −0.35EV，比 17U 的 bin 暗角轻得多。
     */
    internal fun applyVignette(src: Bitmap, strength: Float = 0.22f): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val cx = (w - 1) * 0.5f
        val cy = (h - 1) * 0.5f
        val maxR2 = cx * cx + cy * cy
        for (y in 0 until h) {
            val dy = y - cy
            val row = y * w
            for (x in 0 until w) {
                val dx = x - cx
                val r2 = (dx * dx + dy * dy) / maxR2
                val g = 1f - strength * r2
                val c = px[row + x]
                val r = ((c shr 16) and 0xFF) * g + 0.5f
                val gg = ((c shr 8) and 0xFF) * g + 0.5f
                val b = (c and 0xFF) * g + 0.5f
                px[row + x] = (c and 0xFF000000.toInt()) or
                        (r.toInt().coerceIn(0, 255) shl 16) or
                        (gg.toInt().coerceIn(0, 255) shl 8) or
                        b.toInt().coerceIn(0, 255)
            }
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        src.recycle()
        return out
    }

    /**
     * 轻颗粒（M9 ISO160 级）：单色高斯噪声，暗部强、亮部弱，不做彩色噪点。
     * `amount = 0.035` ≈ 暗部 ±2 灰阶，肉眼可见但不脏。
     */
    internal fun applyGrain(src: Bitmap, amount: Float = 0.035f): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val rnd = java.util.Random(0x9E3779B9L)
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val y = (r * 0.299f + g * 0.587f + b * 0.114f) / 255f
            val k = amount * (0.35f + 0.65f * (1f - y))
            val n = (rnd.nextFloat() + rnd.nextFloat() + rnd.nextFloat() - 1.5f) * 16f * k
            px[i] = (c and 0xFF000000.toInt()) or
                    ((r + n).toInt().coerceIn(0, 255) shl 16) or
                    ((g + n).toInt().coerceIn(0, 255) shl 8) or
                    (b + n).toInt().coerceIn(0, 255)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        src.recycle()
        return out
    }

    // ------------------------------------------------------------------
    // HDR：有 16bit 线性亮度 → 真增益；否则裁掉残留二次图输出纯 SDR
    // ------------------------------------------------------------------
    /**
     * 极致一瞬：高光滚降由影调曲线（[ExtremeColorProfile.tone] 软肩）完成，不做 HDR 增益合成。
     * HDR 合成出来的高光是「合成感」，不是 CCD 的「化开感」，与单反味冲突。
     */
    private fun buildHdr(app: Context, luma: RawToneMap.Luma16?, sdrJpeg: ByteArray,
                         profile: ExtremeColorProfile): ByteArray {
        // 鲜艳档：做真 HDR 增益合成；其余档：纯 SDR（高光靠影调软肩）
        if (!profile.hdr || luma == null) return HdrGainMap.truncateToPrimary(sdrJpeg)
        val strength = SettingsStore.rawHdrStrength(SettingsStore.rawThrLevel(app))
        // 鲜艳档沿用 0.08；经典/青绿/黑白用 baseEv=0，保证 SDR 观感完全不变
        val baseEv = if (profile.id == "perfect_m9") 0.08f else 0f
        val data = HdrGainMap.synthFromLinear(luma, sdrJpeg, strength,
            baseEv = baseEv, midBoost = 0.8f)
        if (data == null) {
            DiagLog.w("Extreme", "HDR 合成返回 null → 纯 SDR")
            return HdrGainMap.truncateToPrimary(sdrJpeg)
        }
        val embedded = HdrGainMap.embed(sdrJpeg, data)
        val check = HdrGainMap.verify(embedded)
        DiagLog.i("Extreme", "HDR 回嵌 ${if (check.ok) "OK" else "FAIL"} ${check.brief}")
        return embedded
    }

    // ------------------------------------------------------------------
    // 自动保存（与主界面/超分链统一命名与入库口径）
    // ------------------------------------------------------------------
    private fun save(app: Context, rawUri: Uri, jpeg: ByteArray, profile: ExtremeColorProfile): String? {
        val now = System.currentTimeMillis()
        val timeNow = !SettingsStore.exportTimeOriginal(app)
        val takenAt = if (timeNow) now else ExifTimes.readTakenAtEpoch(jpeg) ?: now
        val fmt = SettingsStore.exportNameFormat(app)
        val origName = queryDisplayName(app, rawUri)
        val deviceModel = ExportMark.resolveDeviceModel(jpeg, SettingsStore.deviceInfoModeCode(app))
        val name = ExportNamer.buildName(
            app, fmt,
            styleTag = profile.exportTag,
            takenAt = takenAt,
            origName = origName,
            deviceModel = deviceModel,
            modeTag = "extreme"
        )
        val uri = ExportSave.save(app, jpeg, name, takenAt, timeNow)
        if (uri == null) DiagLog.w("Extreme", "自动保存失败（相册权限或存储异常）")
        return if (uri != null) name else null
    }

    private fun queryDisplayName(app: Context, uri: Uri): String? {
        return try {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (t: Throwable) {
            null
        }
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
}
