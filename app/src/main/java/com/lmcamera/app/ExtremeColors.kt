package com.lmcamera.app

import android.content.Context
import android.graphics.Bitmap
import com.codex.lmapp.LegendaryPostProcessor

/**
 * 「极致一瞬」色彩档位注册表（docs/极致一瞬.md §6）。
 *
 * 每套色彩 = 一个 [ExtremeColorProfile]：DCP 目标机 + 影调曲线 + 光学参数的一整套精调组合，
 * 与正常模式滤镜列表（ColorEngine.Style）**完全独立**、互不影响。
 *
 * 扩档：新增一个 Profile 追加进 [ALL] 即可——拨盘/读数/计数器自动发现，无 UI 改动。
 * 调优入口全在 Profile 一处；逐张对拍用 BatchTestActivity `--es mode extreme --es color <id>`。
 *
 * 经典档（CLASSIC）= 2026-11-30 现有成片链的逐值搬入（docs/极致一瞬.md §3），输出零回归。
 */
object ExtremeColors {

    // ------------------------------------------------------------------
    // 档位定义
    // ------------------------------------------------------------------

    /** 「经典」：L-经典 前段（DCP → M9）+ S 影调 + 轻暗角 + 轻颗粒（即当前唯一正式档位）。 */
    val CLASSIC: ExtremeColorProfile = ExtremeColorProfile(
        id = "classic",
        name = "经典",
        hdr = true,
        code = "CLASSIC",
        body = "M9",
        desc = "单反 CCD 味",
        swatch = 0xFFE20612.toInt(),
        target = "m9",
        tone = m9Tone(),
        vignette = 0.22f,
        grain = 0.035f,
        halation = ExtremeHalation(
            strength = 0.30f,
            low = 200f,
            high = 250f,
            warmR = 1.00f,
            warmG = 0.82f,
            warmB = 0.66f,
        ),
        extraTone = ExtremeExtraTone.NONE,
        exportTag = "L_CLASSIC",
    )

    /**
     * 「鲜艳」：完美 M9 原链（相机直出 + StyleTrans + ColorFix + 暖调），
     * **不做任何后处理**（无光晕/影调/暗角/颗粒），只保留超分与 HDR。
     * 解码亮度跟随设置（thr = null）。
     */
    val PERFECT_M9: ExtremeColorProfile = ExtremeColorProfile(
        id = "perfect_m9",
        name = "鲜艳",
        code = "PERFECT",
        body = "M9",
        desc = "机内 M9 原色",
        swatch = 0xFFB8860B.toInt(),
        frontend = ExtremeFrontend.DIRECT_STYLETRANS,
        thr = null,          // 跟随设置里的「RAW 解码亮度」
        hdr = true,          // 只保留超分 + HDR
        target = "",
        tone = identityTone(),   // 恒等曲线：不做任何影调
        vignette = 0f,
        grain = 0f,
        halation = ExtremeHalation(
            strength = 0f,       // 关光晕
            low = 200f,
            high = 250f,
            warmR = 1.00f,
            warmG = 0.82f,
            warmB = 0.66f,
        ),
        extraTone = ExtremeExtraTone.NONE,
        exportTag = "PERFECT_M9",
    )

    /** 「GR III」：DCP → GR III + 青绿街拍（只留软肩；青绿/降饱和风格由校准后的
     *  风格 LUT（styleLut）承担——校准前的特征色会被分段白平衡当「偏色」吃掉）。 */
    val GR3: ExtremeColorProfile = ExtremeColorProfile(
        id = "gr3",
        name = "青绿",
        hdr = true,
        code = "GR",
        body = "GR",
        desc = "青绿街拍",
        swatch = 0xFF2FBFA0.toInt(),
        frontend = ExtremeFrontend.DCP,
        target = "gr3",
        // 只留软肩：青绿/降饱和/暗部青影由 styleLut 在校准后做，这里只压高光
        tone = m9Tone(shadow = 0f, mid = 0f, shoulder = -0.12f),
        vignette = 0.15f,
        grain = 0.04f,
        halation = ExtremeHalation(
            strength = 0.18f,   // 28mm 小光圈，光晕弱
            low = 200f,
            high = 250f,
            warmR = 1.00f,
            warmG = 0.86f,
            warmB = 0.72f,
        ),
        extraTone = ExtremeExtraTone.NONE,
        styleLut = "lut_gr3.bin",
        exportTag = "GR3",
    )

    /** 「GR 黑白」：DCP → GR III + 高对比黑白（applyGrBwTone 内部已含颗粒，grain 必须 0）。 */
    val GRBW: ExtremeColorProfile = ExtremeColorProfile(
        id = "grbw",
        name = "黑白",
        hdr = true,
        code = "GR·BW",
        body = "GR",
        desc = "高对比黑白",
        swatch = 0xFFE8E8EA.toInt(),
        frontend = ExtremeFrontend.DCP,
        target = "gr3",
        tone = m9Tone(shadow = 0f, mid = 0f, shoulder = -0.10f),
        vignette = 0.20f,
        grain = 0f,   // applyGrBwTone 已含颗粒，避免双重叠加
        halation = ExtremeHalation(
            strength = 0.15f,
            low = 200f,
            high = 250f,
            warmR = 1.00f,
            warmG = 0.90f,
            warmB = 0.80f,
        ),
        extraTone = ExtremeExtraTone.GR_BW,
        exportTag = "GRBW",
    )

    /** 档位注册表（拨盘展示顺序 = 本列表顺序；序号/计数自动派生）。 */
    private val ALL: List<ExtremeColorProfile> =
        listOf(CLASSIC, PERFECT_M9, GR3, GRBW)

    /** 拨盘展示列表。 */
    fun all(): List<ExtremeColorProfile> = ALL

    /** id → Profile；未知值（旧持久化/降级）回落经典。 */
    fun byId(id: String?): ExtremeColorProfile =
        ALL.firstOrNull { it.id == id } ?: CLASSIC

    /** 当前持久化选择的档位。 */
    fun selected(context: Context): ExtremeColorProfile {
        val id = SettingsStore.extremeColorId(context)
        return ALL.firstOrNull { it.id == id } ?: CLASSIC
    }

    /** 档位序号（0 起）。 */
    fun indexOf(profile: ExtremeColorProfile): Int =
        ALL.indexOf(profile).coerceAtLeast(0)

    /** 两位序号文本（"01"）。 */
    fun numberLabel(profile: ExtremeColorProfile): String =
        "%02d".format(indexOf(profile) + 1)

    // ------------------------------------------------------------------
    // 额外色彩步骤（extraTone，影调曲线之后、暗角之前执行）
    // ------------------------------------------------------------------

    /**
     * 就地/替换式套用 Profile 的额外色彩步骤。
     *
     * 契约：**不回收输入**；返回值可能 === 输入（就地修改，要求输入可写）——
     * 调用方按 `if (out !== input) input.recycle()` 处理。
     */
    fun applyExtraTone(app: Context, bmp: Bitmap, profile: ExtremeColorProfile): Bitmap {
        if (bmp.width < 2 || bmp.height < 2) return bmp
        val src = if (bmp.isMutable) bmp else bmp.copy(Bitmap.Config.ARGB_8888, true)
        return when (profile.extraTone) {
            ExtremeExtraTone.NONE -> src
            // 预留分支（当前 ALL 内无档位使用；接入新档位时按需调参）
            ExtremeExtraTone.WARM_LUT ->
                LegendaryPostProcessor.applyWarmLutBitmapBin(
                    app, src, "lm_filter_param_m9_snapshot.bin", 0.6f, 0f, 0.3f) ?: src
            // GR 影调函数会回收输入，而本函数契约是「不回收输入」→ 先复制一份给它
            ExtremeExtraTone.GR_COLOR -> ColorEngine.applyGrTone(
                src.copy(Bitmap.Config.ARGB_8888, true))
            ExtremeExtraTone.GR_BW -> ColorEngine.applyGrBwTone(
                src.copy(Bitmap.Config.ARGB_8888, true))
        }
    }

    // ------------------------------------------------------------------
    // 经典档影调曲线（ExtremeMomentProcessor.M9_TONE 原公式逐字搬入）
    // ------------------------------------------------------------------

    /** 恒等曲线（鲜艳档：不做任何影调）。 */
    private fun identityTone(): FloatArray = FloatArray(1024) { i -> i.toFloat() / 1023f }

    /** 1024 点单调曲线（经典档原公式；测试档用轻量变体）。 */
    private fun m9Tone(shadow: Float = -0.05f, mid: Float = 0.02f,
                       shoulder: Float = -0.08f): FloatArray = FloatArray(1024) { i ->
        val x = i.toFloat() / 1023f
        var y = x
        // 暗部轻压（-0.05；-0.13 会把 x=0.1 压到 0.02，暗部全黑）
        val d = 1f - x
        y -= shadow * d * d * d
        // 中间轻提
        y += mid * Math.sin(Math.PI * x.toDouble()).toFloat()
        // 软肩：90% 以上平滑压缩
        if (x > 0.9f) {
            val t = (x - 0.9f) / 0.1f
            y += shoulder * t * t
        }
        y.coerceIn(0f, 1f)
    }
}

/**
 * 光晕（Halation）规格：高光蒙版区间 + 叠加强度 + 暖色配比。
 * 经典档默认值 = OpticsCoat 原 HALATION_* 常量。
 */
data class ExtremeHalation(
    val strength: Float,
    val low: Float,
    val high: Float,
    val warmR: Float,
    val warmG: Float,
    val warmB: Float,
)

/** 色彩前段类型：DCP 二次映射，或相机直出 + StyleTrans。 */
enum class ExtremeFrontend {
    /** 源机 DCP → 目标机 DCP（经典 / GR 系）。 */
    DCP,

    /** 相机直出 sRGB → StyleTrans + ColorFix + 暖调（完美 M9）。 */
    DIRECT_STYLETRANS,
}

/** 额外色彩步骤（影调曲线之后、暗角之前）。 */
enum class ExtremeExtraTone {
    /** 无（经典档）。 */
    NONE,

    /** M9 暖调 LUT（lm_filter_param_m9_snapshot.bin，0.6/0/0.3）。 */
    WARM_LUT,

    /** GR III 青绿街拍影调（ColorEngine.applyGrTone）。 */
    GR_COLOR,

    /** GR 高对比黑白（ColorEngine.applyGrBwTone）。 */
    GR_BW,
}

/**
 * 一套极致一瞬色彩档位 = DCP 目标机 + 影调曲线 + 光学参数的完整精调组合。
 *
 * @property id        持久化键（SettingsStore.extreme_color）
 * @property name      中文名（拨盘/读数）
 * @property code      英文代号（拨盘/顶部副标题/仪式读数）
 * @property body      机身/目标机标记（读数区第三行，如 M9）
 * @property desc      一行风味描述
 * @property swatch    色卡点（拨盘圆环内点）
 * @property target    M9Frontend.b2y 的 DCP 目标机（"m9"/"gr3"/…）
 * @property tone      1024 点影调 LUT（逐通道查表）
 * @property vignette  轻暗角强度（applyVignette strength）
 * @property grain     轻颗粒强度（applyGrain amount）
 * @property halation  光晕规格
 * @property extraTone 额外色彩步骤
 * @property exportTag 文件名色彩段（ExportNamer styleTag）
 */
data class ExtremeColorProfile(
    val id: String,
    val name: String,
    val code: String,
    val body: String,
    val desc: String,
    val swatch: Int,
    /** 前段类型：DCP 二次映射 / 相机直出 + StyleTrans。 */
    val frontend: ExtremeFrontend = ExtremeFrontend.DCP,
    /** 直出解码的 auto_bright_thr；null = 跟随设置里的「RAW 解码亮度」。 */
    val thr: Float? = null,
    /** 是否做 RAW 真 HDR 合成（需额外解码 16bit 线性亮度）。 */
    val hdr: Boolean = false,
    val target: String,
    val tone: FloatArray,
    val vignette: Float,
    val grain: Float,
    val halation: ExtremeHalation,
    val extraTone: ExtremeExtraTone,
    /** 风格 LUT（assets 引用，如 "lut_gr3.bin"）：在 5.8 校准之后施加，
     *  承担色相/饱和度风格特征（校准前的特征色会被分段白平衡抵消）。null = 无。 */
    val styleLut: String? = null,
    val exportTag: String,
) {
    /** 黑白档（GR_BW）：alignExposure 须跳过分段白平衡，否则灰度图被基准色温差重新上色。 */
    val isBw: Boolean get() = extraTone == ExtremeExtraTone.GR_BW
}
