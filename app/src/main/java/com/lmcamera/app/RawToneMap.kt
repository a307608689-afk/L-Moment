package com.lmcamera.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow

/**
 * RAW 线性域亮度映射：服务「提亮 / 强力提亮 / 智能」三档，标准档不进入本类。
 *
 * 智能档（V1，2026-11-30）不预设强度：用同一套预览分位匹配，按每张图的
 * 「RAW 中位亮度 vs 内嵌预览中位亮度」在 [SMART_S_MIN]..[SMART_S_MAX] 之间现算，
 * 并叠加高光余量 / 极暗夜景两道保护。详见 docs/智能RAW解码亮度.md。
 *
 * 两条路径，优先走【预览引导分位匹配】，失败回落【自适应软肩曲线】（旧行为）：
 *
 * 1) 预览引导（默认）：DNG 内嵌的厂商预览是「原生观感」的亮度基准。
 *    把我们的线性亮度直方图按分位搬成预览的亮度直方图，得到一条单调曲线，
 *    再按亮度比例缩放 RGB（保色相）。极限大光比场景（逆光/夜景）下，
 *    厂商的多帧合成会同时抬暗部、压高光，任何「全局增益」都追不上；
 *    分位匹配直接对齐亮度分布，暗部与整体亮度都能贴住相册预览。
 *    强度：提亮档 0.55、强力提亮档 1.0；智能档按图现算（0.55~0.95）。
 *
 * 2) 回退（无内嵌预览 / 预览解析失败）：旧的自适应软肩曲线
 *    g = clamp(E / pct(Y, Q), 1, 6)，软肩 T0=0.75 / CAP=0.98，BT.709 编码。
 */
object RawToneMap {

    private const val T0 = 0.75f
    private const val CAP = 0.98f
    private const val BINS = 4096
    private const val G_MAX = 6.0f
    private const val LUT_SIZE = 65536

    /** 预览引导：分位采样区间与数量 */
    private const val Q_LO = 0.15f
    private const val Q_HI = 99.85f
    private const val Q_N = 512
    /** 增益上限（暗部极深处防爆） */
    private const val GAIN_MAX = 64f
    /** 预览用于统计的最大像素数（超采样后统计，直方图精度足够） */
    private const val PREVIEW_MAX_PIXELS = 2_000_000

    /**
     * 伪 RAW（JPG/HEIF）直通档。
     *
     * 语义：`paramsOf(3) == null` → [mapInPlace] 首行即 `return false`，**完全跳过** RAW 提亮曲线
     * 与内嵌预览分位匹配（这两项对已成片没有意义：分位匹配的输入与目标同源，比值恒等）。
     * 管线随后只在 16-bit 线性域套 [ToneCurve] 七档，这正是伪 RAW 想要的部分。
     *
     * 刻意不让 [isEnabled] 包含 3：`decodeRaw` 用它决定是否走「线性解码 + 软肩曲线」，
     * 伪 RAW 不应把 RAW 分支带偏。
     */
    const val PSEUDO_LEVEL = 3

    /**
     * 智能档（V1，2026-11-30）：不预设强度，按每张图的「RAW 中位亮度 vs 内嵌预览中位亮度」
     * 在 [SMART_S_MIN]..[SMART_S_MAX] 之间现算；解码/渲染链与提亮、强力完全同源。
     *
     * 必须避开 [PSEUDO_LEVEL]（3 是 JPG/HEIF 伪 RAW 的内部哨兵）。
     * 只写入 SettingsStore 的 raw_thr_level:<MODEL>，不新增 key、不进 .lmc 备份。
     */
    const val SMART_LEVEL = 4

    /** 智能强度下限 = 提亮档固定强度（保证智能不会比提亮更暗） */
    private const val SMART_S_MIN = 0.55f
    /** 智能强度上限（强力提亮仍是最激进的手动档） */
    private const val SMART_S_MAX = 0.95f
    /** 高光 / 夜景保护后的强度上限 */
    private const val SMART_S_GUARD = 0.85f
    /** need 的分母下限，避免预览很暗时把微小差值放大成极端强度 */
    private const val SMART_PV_FLOOR = 0.15f
    /** RAW 99.9% 分位超过该值视为高光余量吃紧 */
    private const val SMART_HIGHLIGHT_P999 = 0.90f
    /** RAW 中位 sRGB 低于该值视为极暗夜景 */
    private const val SMART_NIGHT_MED = 0.10f

    /**
     * 档位 → (Q 分位, 额外增益)。标准档返回 null，调用方应走原 thr 路径。
     * 智能档无内嵌预览时回退「提亮」同款参数（不新增未验证的自动曝光路径）。
     */
    private fun paramsOf(level: Int): FloatArray? = when (level) {
        1 -> floatArrayOf(98f, 1.0f)
        2 -> floatArrayOf(97f, 1.1f)
        SMART_LEVEL -> floatArrayOf(98f, 1.0f)
        else -> null
    }

    /** 该档位是否允许内嵌预览引导（智能档也走，实际强度在 buildPreviewGain 内算） */
    private fun previewGuideEnabled(level: Int): Boolean =
        level == 1 || level == 2 || level == SMART_LEVEL

    fun isEnabled(level: Int): Boolean = paramsOf(level) != null

    /**
     * 对 [RawDecoder.nativeDecodeLinearSrgb] 的输出套曲线，编码为 ARGB。
     *
     * @param buf direct ByteBuffer：前 8 字节 int w/h，随后 w*h*3 个 u16（本机字节序）
     * @return int[] { w, h, ARGB... }，与 [RawDecoder.nativeDecodeWithThr] 同格式；异常返回 null
     */
    fun render(buf: ByteBuffer, level: Int): IntArray? = render(buf, level, null)

    /**
     * @param previewJpeg DNG 内嵌厂商预览（JPEG 字节）。非空且可解析时走分位匹配，
     *                    否则回落自适应软肩曲线。只取亮度直方图，不需要与 RAW 对齐。
     */
    fun render(buf: ByteBuffer, level: Int, previewJpeg: ByteArray?): IntArray? {
        val p = paramsOf(level) ?: return null
        // native 按本机字节序写入，ByteBuffer 默认大端，必须先切序再读头部与像素
        val bb = buf.order(ByteOrder.nativeOrder())
        val w = bb.getInt(0)
        val h = bb.getInt(4)
        if (w <= 0 || h <= 0) return null
        val total = w * h
        val stride = w * 3
        val sb = bb.asShortBuffer()
        val row = ShortArray(stride)

        // 1) 亮度直方图（BT.709 加权，与标定脚本同源；u16 右移 4 位落 4096 桶）
        val hist = IntArray(BINS)
        var base = 4
        for (y in 0 until h) {
            sb.position(base)
            sb.get(row, 0, stride)
            var i = 0
            while (i < stride) {
                val r = row[i].toInt() and 0xFFFF
                val g = row[i + 1].toInt() and 0xFFFF
                val b = row[i + 2].toInt() and 0xFFFF
                hist[((r * 77 + g * 150 + b * 29) shr 8) shr 4]++
                i += 3
            }
            base += stride
        }

        // 2) 优先：预览引导分位匹配（智能档的实际强度在 buildPreviewGain 内现算）
        if (previewJpeg != null && previewGuideEnabled(level)) {
            try {
                val plan = buildPreviewGain(hist, total, previewJpeg, level)
                if (plan != null) {
                    val out = applyGain(sb, w, h, plan.gain)
                    DiagLog.i("RawTone", "预览引导 level=$level s=${plan.strength} ${w}x$h")
                    return out
                }
            } catch (t: Throwable) {
                DiagLog.e("RawTone", "预览引导失败（level=$level），回落软肩曲线", t)
            }
        }

        // 3) 回退：Q 分位 → 归一化增益
        val target = (total.toLong() * p[0].toInt() / 100L).toInt()
        var acc = 0
        var bin = 0
        while (bin < BINS - 1) {
            acc += hist[bin]
            if (acc >= target) break
            bin++
        }
        val white = ((bin + 0.5f) * (65536f / BINS)).coerceAtLeast(1f)
        val gain = (p[1] * 65535f / white).coerceIn(1.0f, G_MAX)

        // 4) 16bit → 8bit 曲线表（软肩 + BT.709 编码，16bit 输入直接索引，末端只量化一次）
        val lut = IntArray(LUT_SIZE)
        val capSpan = CAP - T0
        for (v in 0 until LUT_SIZE) {
            val x = v * gain / 65535f
            val y = if (x <= T0) x else T0 + capSpan * (1f - exp(-(x - T0) / capSpan))
            lut[v] = (bt709Enc(y) * 255f + 0.5f).toInt().coerceIn(0, 255)
        }

        // 5) 逐行查表输出
        val out = IntArray(total + 2)
        out[0] = w
        out[1] = h
        base = 4
        var o = 2
        for (y in 0 until h) {
            sb.position(base)
            sb.get(row, 0, stride)
            var i = 0
            while (i < stride) {
                val r = lut[row[i].toInt() and 0xFFFF]
                val g = lut[row[i + 1].toInt() and 0xFFFF]
                val b = lut[row[i + 2].toInt() and 0xFFFF]
                out[o++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                i += 3
            }
            base += stride
        }
        return out
    }

    // ------------------------------------------------------------------
    // P2：曲线后线性 16-bit 窗口（五档叠加 / 预览基准降采样）
    // ------------------------------------------------------------------

    // 编码表：65536 用于无五档直编码（与旧版逐字节一致），1024 供 ToneCurve 插值
    private val srgb16: IntArray by lazy {
        IntArray(LUT_SIZE) { v -> (srgbEnc(v / 65535f) * 255f + 0.5f).toInt().coerceIn(0, 255) }
    }
    private val bt70916: IntArray by lazy {
        IntArray(LUT_SIZE) { v -> (bt709Enc(v / 65535f) * 255f + 0.5f).toInt().coerceIn(0, 255) }
    }
    private val bt709_1024: FloatArray by lazy {
        FloatArray(1025) { i -> bt709Enc(i / 1024f) }
    }

    /** 曲线映射后的 native u16 缓冲句柄（bb 由调用方 nativeFreeLinear） */
    class Mapped internal constructor(
        val bb: ByteBuffer, val sb: java.nio.ShortBuffer,
        val w: Int, val h: Int, val usedBt709: Boolean
    )

    /** 降采样后的线性 16-bit 小图（调档预览基准） */
    class Lin16 internal constructor(val data: ShortArray, val w: Int, val h: Int)

    /**
     * 降采样后的**线性亮度**基准（u16 单通道，BT.601 加权，与 [histogram] 同源）。
     *
     * 用途：RAW 真 HDR（V2）在导出末尾算 `g = log2((L_lin+off)/(L_sdr+off))`，
     * 需要一张与最终 SDR 同几何的低分辨率线性亮度图作为分子。
     */
    class Luma16 internal constructor(val data: ShortArray, val w: Int, val h: Int)

    /**
     * 抽一张低分辨率线性亮度图（box 平均降采样，线性域平均是正确的降采样）。
     *
     * **必须在 [renderWithBase] / [renderWithTone] / [mapLinear16] 之前调用**：
     * 这几步经 `mapInPlace` 原地把线性值改写成 SDR 亮度，之后取到的就不是原始线性数据了。
     *
     * 权重 `(r*77 + g*150 + b*29) shr 8` 与 [histogram] 完全一致 —— 分子（线性亮度）与
     * 分母（SDR 亮度）必须同一定义，否则比值会系统性偏移。
     *
     * @param maxDim 长边上限。建议 1024：约 1.5MB，与增益图同一量级
     * @return null = 缓冲非法或尺寸异常
     */
    fun renderLinearLuma(buf: ByteBuffer, maxDim: Int): Luma16? {
        val bb = buf.order(ByteOrder.nativeOrder())
        val w = bb.getInt(0)
        val h = bb.getInt(4)
        if (w <= 0 || h <= 0 || maxDim <= 0) return null
        val sb = bb.asShortBuffer()
        val scale = Math.max(w, h).toFloat() / maxDim
        val nw = if (scale <= 1f) w else Math.max(1, (w / scale).toInt())
        val nh = if (scale <= 1f) h else Math.max(1, (h / scale).toInt())
        val data = ShortArray(nw * nh)
        for (y in 0 until nh) {
            val y0 = (y.toLong() * h / nh).toInt()
            val y1 = Math.max(y0 + 1, ((y + 1).toLong() * h / nh).toInt())
            for (x in 0 until nw) {
                val x0 = (x.toLong() * w / nw).toInt()
                val x1 = Math.max(x0 + 1, ((x + 1).toLong() * w / nw).toInt())
                var sr = 0L
                var sg = 0L
                var sbv = 0L
                var n = 0L
                var sy = y0
                while (sy < y1) {
                    var i = 4 + (sy * w + x0) * 3
                    var sx = x0
                    while (sx < x1) {
                        sr += (sb.get(i).toInt() and 0xFFFF).toLong()
                        sg += (sb.get(i + 1).toInt() and 0xFFFF).toLong()
                        sbv += (sb.get(i + 2).toInt() and 0xFFFF).toLong()
                        n++
                        sx++
                        i += 3
                    }
                    sy++
                }
                val luma = if (n == 0L) 0L else (sr * 77 + sg * 150 + sbv * 29) / (n * 256)
                data[y * nw + x] = luma.coerceIn(0L, 65535L).toShort()
            }
        }
        return Luma16(data, nw, nh)
    }

    private class Prep(val sb: java.nio.ShortBuffer, val w: Int, val h: Int, val total: Int)

    private fun prepare(buf: ByteBuffer): Prep? {
        val bb = buf.order(ByteOrder.nativeOrder())
        val w = bb.getInt(0)
        val h = bb.getInt(4)
        if (w <= 0 || h <= 0) return null
        return Prep(bb.asShortBuffer(), w, h, w * h)
    }

    /**
     * 就地映射 native 缓冲（预览引导失败回落软肩）。
     * 返回 true = 走了 BT.709 回退路径（编码器须跟随）。
     */
    private fun mapInPlace(m: Prep, level: Int, previewJpeg: ByteArray?): Boolean {
        val p = paramsOf(level) ?: return false
        val hist = histogram(m.sb, m.w, m.h)
        if (previewJpeg != null && previewGuideEnabled(level)) {
            try {
                val plan = buildPreviewGain(hist, m.total, previewJpeg, level)
                if (plan != null) {
                    applyGainInPlace(m.sb, m.w, m.h, plan.gain, false)
                    DiagLog.i("RawTone", "预览引导 level=$level s=${plan.strength} ${m.w}x${m.h}")
                    return false
                }
            } catch (t: Throwable) {
                DiagLog.e("RawTone", "预览引导失败（level=$level），回落软肩曲线", t)
            }
        }
        val target = (m.total.toLong() * p[0].toInt() / 100L).toInt()
        var acc = 0
        var bin = 0
        while (bin < BINS - 1) {
            acc += hist[bin]
            if (acc >= target) break
            bin++
        }
        val white = ((bin + 0.5f) * (65536f / BINS)).coerceAtLeast(1f)
        val gain = (p[1] * 65535f / white).coerceIn(1.0f, GAIN_MAX)
        val uniform = FloatArray(BINS).also { it.fill(gain) }
        applyGainInPlace(m.sb, m.w, m.h, uniform, true)
        return true
    }

    /** 管线：准备 → 映射 → 编码。tone 非空且非全 0 时五档作用于线性 16-bit，末端一次量化。 */
    private fun pipeline(
        buf: ByteBuffer, level: Int, previewJpeg: ByteArray?, tone: ToneCurve.Params?
    ): IntArray? {
        val m = prepare(buf) ?: return null
        val usedBt709 = mapInPlace(m, level, previewJpeg)
        return if (tone == null || ToneCurve.isNeutral(tone)) {
            encodeDirect(m.sb, m.w, m.h, if (usedBt709) bt70916 else srgb16)
        } else {
            encodeWithTone(m.sb, m.w, m.h, tone, if (usedBt709) bt709_1024 else null)
        }
    }

    /** 曲线映射 + 五档叠加 → ARGB（{w,h,px...} 格式） */
    fun renderWithTone(
        buf: ByteBuffer, level: Int, previewJpeg: ByteArray?, tone: ToneCurve.Params
    ): IntArray? = pipeline(buf, level, previewJpeg, tone)

    /**
     * 组合入口：曲线映射 → 编码 ARGB → 同时产出降采样 16-bit 基准（一次解码三件事）。
     * [baseMaxDim] <=0 时不产基准（导出重放场景）。native 缓冲由本函数释放。
     */
    fun renderWithBase(
        buf: ByteBuffer, level: Int, previewJpeg: ByteArray?,
        tone: ToneCurve.Params?, baseMaxDim: Int
    ): Pair<IntArray, Lin16?>? {
        val m = prepare(buf) ?: return null
        val usedBt709 = mapInPlace(m, level, previewJpeg)
        val argb = if (tone == null || ToneCurve.isNeutral(tone)) {
            encodeDirect(m.sb, m.w, m.h, if (usedBt709) bt70916 else srgb16)
        } else {
            encodeWithTone(m.sb, m.w, m.h, tone, if (usedBt709) bt709_1024 else null)
        }
        val base = if (baseMaxDim > 0) downsample16(m.sb, m.w, m.h, baseMaxDim) else null
        return argb to base
    }

    /** 曲线映射后的 u16 句柄（供降采样基准；bb 由调用方 free） */
    fun mapLinear16(buf: ByteBuffer, level: Int, previewJpeg: ByteArray?): Mapped? {
        val m = prepare(buf) ?: return null
        val usedBt709 = mapInPlace(m, level, previewJpeg)
        return Mapped(buf, m.sb, m.w, m.h, usedBt709)
    }

    /** 亮度直方图（BT.709 加权，u16 右移 4 位落 4096 桶） */
    private fun histogram(sb: java.nio.ShortBuffer, w: Int, h: Int): IntArray {
        val hist = IntArray(BINS)
        val stride = w * 3
        val row = ShortArray(stride)
        var base = 4
        for (y in 0 until h) {
            sb.position(base)
            sb.get(row, 0, stride)
            var i = 0
            while (i < stride) {
                val r = row[i].toInt() and 0xFFFF
                val g = row[i + 1].toInt() and 0xFFFF
                val b = row[i + 2].toInt() and 0xFFFF
                hist[((r * 77 + g * 150 + b * 29) shr 8) shr 4]++
                i += 3
            }
            base += stride
        }
        return hist
    }

    /** 按桶增益就地缩放 RGB（保色相）；soft=true 叠加自适应软肩（线性域，回退路径专用） */
    private fun applyGainInPlace(
        sb: java.nio.ShortBuffer, w: Int, h: Int, gain: FloatArray, soft: Boolean
    ) {
        val stride = w * 3
        val row = ShortArray(stride)
        var base = 4
        for (y in 0 until h) {
            sb.position(base)
            sb.get(row, 0, stride)
            var i = 0
            while (i < stride) {
                val r = row[i].toInt() and 0xFFFF
                val g = row[i + 1].toInt() and 0xFFFF
                val b = row[i + 2].toInt() and 0xFFFF
                val gn = gain[((r * 77 + g * 150 + b * 29) shr 8) shr 4]
                var rr = r * gn
                var gg = g * gn
                var bbv = b * gn
                if (soft) {
                    rr = softShoulder(rr / 65535f) * 65535f
                    gg = softShoulder(gg / 65535f) * 65535f
                    bbv = softShoulder(bbv / 65535f) * 65535f
                }
                row[i] = clamp16(rr).toShort()
                row[i + 1] = clamp16(gg).toShort()
                row[i + 2] = clamp16(bbv).toShort()
                i += 3
            }
            sb.position(base)
            sb.put(row, 0, stride)
            base += stride
        }
    }

    /** 软肩：x<=T0 线性，之后 exp 压缩趋近 CAP（与旧 LUT 同一数学） */
    private fun softShoulder(x: Float): Float =
        if (x <= T0) x else T0 + (CAP - T0) * (1f - exp(-(x - T0) / (CAP - T0)))

    /** 映射后线性 u16 → ARGB（无五档：65536 表直查，无抖动，与旧版等价） */
    private fun encodeDirect(sb: java.nio.ShortBuffer, w: Int, h: Int, enc: IntArray): IntArray {
        val stride = w * 3
        val row = ShortArray(stride)
        val out = IntArray(w * h + 2)
        out[0] = w
        out[1] = h
        var base = 4
        var o = 2
        for (y in 0 until h) {
            sb.position(base)
            sb.get(row, 0, stride)
            var i = 0
            while (i < stride) {
                val r = enc[row[i].toInt() and 0xFFFF]
                val g = enc[row[i + 1].toInt() and 0xFFFF]
                val b = enc[row[i + 2].toInt() and 0xFFFF]
                out[o++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                i += 3
            }
            base += stride
        }
        return out
    }

    /** 映射后线性 u16 → ToneCurve 五档（色相保护+软限+TPDF 抖动）→ 一次量化 ARGB */
    private fun encodeWithTone(
        sb: java.nio.ShortBuffer, w: Int, h: Int, tone: ToneCurve.Params, enc1024: FloatArray?
    ): IntArray {
        val n = w * h * 3
        val lin = ShortArray(n)
        sb.position(4)
        sb.get(lin, 0, n)
        val px = IntArray(w * h)
        ToneCurve.applyLinear16ToArgb(lin, w, h, tone, px, enc1024)
        val out = IntArray(w * h + 2)
        out[0] = w
        out[1] = h
        System.arraycopy(px, 0, out, 2, w * h)
        return out
    }

    /** 16-bit 线性 box 降采样（线性域平均是正确的降采样）→ 调档预览基准。直接读 native 缓冲。 */
    fun downsample16(sb: java.nio.ShortBuffer, w: Int, h: Int, maxDim: Int): Lin16 {
        val scale = max(w, h).toFloat() / maxDim
        if (scale <= 1f) {
            val all = ShortArray(w * h * 3)
            sb.position(4)
            sb.get(all, 0, all.size)
            return Lin16(all, w, h)
        }
        val nw = (w / scale).toInt().coerceIn(1, w)
        val nh = (h / scale).toInt().coerceIn(1, h)
        val out = ShortArray(nw * nh * 3)
        for (y in 0 until nh) {
            val y0 = (y * h) / nh
            val y1 = ((y + 1) * h) / nh
            for (x in 0 until nw) {
                val x0 = (x * w) / nw
                val x1 = ((x + 1) * w) / nw
                var sr = 0L; var sg = 0L; var sbv = 0L; var n = 0L
                var sy = y0
                while (sy < y1) {
                    var sx = x0
                    var i = 4 + (sy * w + x0) * 3
                    while (sx < x1) {
                        sr += sb.get(i).toInt() and 0xFFFF
                        sg += sb.get(i + 1).toInt() and 0xFFFF
                        sbv += sb.get(i + 2).toInt() and 0xFFFF
                        n++
                        sx++; i += 3
                    }
                    sy++
                }
                val o = (y * nw + x) * 3
                out[o] = (sr / n).toInt().toShort()
                out[o + 1] = (sg / n).toInt().toShort()
                out[o + 2] = (sbv / n).toInt().toShort()
            }
        }
        return Lin16(out, nw, nh)
    }

    // ------------------------------------------------------------------
    // 预览引导分位匹配
    // ------------------------------------------------------------------

    /** 预览引导结果：按桶增益表 + 本次实际使用的混合强度（智能档用于日志/复核） */
    private class PreviewGain(val gain: FloatArray, val strength: Float)

    /**
     * 由「RAW 线性亮度分位」与「内嵌预览亮度分位」构造按桶的亮度增益表。
     * 曲线定义在 sRGB 域（与离线标定脚本一致），增益 = 目标线性亮度 / 当前线性亮度。
     *
     * 智能档（[SMART_LEVEL]）的强度在这里按图现算；其余档位用固定强度。
     * 这样 render()（BatchTest 调试）与 mapInPlace()（产品链）共用同一份判定，
     * 不会出现「调试量到的结果和真机不一致」。
     *
     * @return 增益表 + 实际强度；预览不可用时返回 null
     */
    private fun buildPreviewGain(hist: IntArray, total: Int, jpeg: ByteArray, level: Int): PreviewGain? {
        val phist = previewHistogram(jpeg) ?: return null
        val ptotal = phist.sum()
        if (ptotal <= 0) return null

        // RAW 累计分布（桶 → 累积像素数）
        val cum = LongArray(BINS)
        var acc = 0L
        for (i in 0 until BINS) {
            acc += hist[i]
            cum[i] = acc
        }
        val pcum = LongArray(256)
        var pacc = 0L
        for (i in 0 until 256) {
            pacc += phist[i]
            pcum[i] = pacc
        }

        val xi = FloatArray(Q_N)
        val yi = FloatArray(Q_N)
        for (k in 0 until Q_N) {
            val q = Q_LO + (Q_HI - Q_LO) * k / (Q_N - 1)
            val idx = lowerBound(cum, (total * q / 100.0).toLong())
            xi[k] = srgbEnc(((idx * 16 + 8).toFloat()) / 65535f) * 255f
            val pidx = lowerBound(pcum, (ptotal * q / 100.0).toLong())
            yi[k] = pidx + 0.5f
        }

        // 预览黑/白点保护：异常预览（近全黑/近全白）不参与引导
        if (yi[0] > 250f || yi[Q_N - 1] < 8f) {
            DiagLog.w("RawTone", "预览亮度异常（p0.15=${yi[0]} p99.85=${yi[Q_N - 1]}），跳过引导")
            return null
        }

        // 智能档：分位表已建好，按图现算混合强度（0.55~0.95，含高光/夜景保护）
        val strength = if (level == SMART_LEVEL) {
            smartStrengthOf(cum, total, pcum, ptotal)
        } else {
            fixedStrengthOf(level)
        }

        // 单调化 + 去重（同一 1/16 桶会给出相同 xi）
        var m = 0
        var lastY = -1f
        for (k in 0 until Q_N) {
            val yv = max(yi[k], lastY)
            lastY = yv
            if (m == 0 || xi[k] > xi[m - 1] + 1e-4f) {
                xi[m] = xi[k]
                yi[m] = yv
                m++
            } else {
                yi[m - 1] = yv
            }
        }

        val gain = FloatArray(BINS)
        for (i in 0 until BINS) {
            val yLin = ((i * 16 + 8).toFloat()) / 65535f
            val x = srgbEnc(yLin) * 255f
            var t = interp(x, xi, yi, m)
            if (strength < 1f) t = x + (t - x) * strength
            val yOut = srgbDec(t / 255f)
            gain[i] = (yOut / max(yLin, 1e-6f)).coerceIn(0.02f, GAIN_MAX)
        }
        return PreviewGain(gain, strength)
    }

    /** 1/2 档的固定强度（智能档不走这里） */
    private fun fixedStrengthOf(level: Int): Float = when (level) {
        1 -> 0.55f
        2 -> 1.0f
        else -> 0f
    }

    /**
     * 智能档强度：按「RAW 中位亮度」与「内嵌预览中位亮度」的差距决定往相册观感靠多少。
     *
     * - need 越大（RAW 越暗于预览）→ 强度越高；反之保持提亮的 0.55 下限。
     * - 高光余量吃紧（RAW 99.9% 分位 > 0.90）→ 收到 0.85，防削顶。
     * - 极暗夜景（RAW 中位 sRGB < 0.10）→ 收到 0.85，防暗部噪点被拉爆。
     * - 最终 clamp 到 [0.55, 0.95]：智能永远不会比提亮更暗，强力仍是最激进的手动档。
     *
     * 只用解码时已有的直方图，不额外解码；同一 RAW + 同一预览 → 确定性同一强度，
     * 因此导入与导出 16bit 重放天然同源。
     */
    private fun smartStrengthOf(cum: LongArray, total: Int, pcum: LongArray, ptotal: Int): Float {
        val rawMedBin = lowerBound(cum, total.toLong() / 2L)
        val rawMedLin = (rawMedBin * 16 + 8).toFloat() / 65535f
        val rawMedS = srgbEnc(rawMedLin)

        val pvMedBin = lowerBound(pcum, ptotal.toLong() / 2L)
        val pvMed = (pvMedBin + 0.5f) / 255f

        val p999Bin = lowerBound(cum, total.toLong() * 999L / 1000L)
        val rawP999 = (p999Bin * 16 + 8).toFloat() / 65535f

        val need = ((pvMed - rawMedS) / max(pvMed, SMART_PV_FLOOR)).coerceIn(0f, 1f)
        var s = SMART_S_MIN + (SMART_S_MAX - SMART_S_MIN) * need
        if (rawP999 > SMART_HIGHLIGHT_P999) s = s.coerceAtMost(SMART_S_GUARD)
        if (rawMedS < SMART_NIGHT_MED) s = s.coerceAtMost(SMART_S_GUARD)
        s = s.coerceIn(SMART_S_MIN, SMART_S_MAX)

        DiagLog.i(
            "RawTone",
            "smart rawMedS=${rawMedS} pvMed=${pvMed} p999=${rawP999} need=${need} s=${s}"
        )
        return s
    }

    /** 内嵌预览 → 256 桶亮度直方图（0.299/0.587/0.114，与 JPEG 灰度同源） */
    private fun previewHistogram(jpeg: ByteArray): IntArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while ((bounds.outWidth / sample).toLong() * (bounds.outHeight / sample) > PREVIEW_MAX_PIXELS) {
            sample = sample shl 1
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return null
        val hist = IntArray(256)
        try {
            val w = bmp.width
            val h = bmp.height
            if (w <= 0 || h <= 0) return null
            val px = IntArray(w)
            for (y in 0 until h) {
                bmp.getPixels(px, 0, w, 0, y, w, 1)
                for (i in 0 until w) {
                    val c = px[i]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    hist[(r * 77 + g * 150 + b * 29) shr 8]++
                }
            }
        } finally {
            bmp.recycle()
        }
        return hist
    }

    /** 按桶增益逐像素缩放 RGB（保色相），再统一编码 */
    private fun applyGain(sb: java.nio.ShortBuffer, w: Int, h: Int, gain: FloatArray): IntArray {
        val stride = w * 3
        val row = ShortArray(stride)
        val out = IntArray(w * h + 2)
        out[0] = w
        out[1] = h
        val enc = IntArray(LUT_SIZE)
        for (v in 0 until LUT_SIZE) {
            enc[v] = (srgbEnc(v / 65535f) * 255f + 0.5f).toInt().coerceIn(0, 255)
        }
        var base = 4
        var o = 2
        for (y in 0 until h) {
            sb.position(base)
            sb.get(row, 0, stride)
            var i = 0
            while (i < stride) {
                val r = row[i].toInt() and 0xFFFF
                val g = row[i + 1].toInt() and 0xFFFF
                val b = row[i + 2].toInt() and 0xFFFF
                val gn = gain[((r * 77 + g * 150 + b * 29) shr 8) shr 4]
                val rr = clamp16(r * gn)
                val gg = clamp16(g * gn)
                val bbv = clamp16(b * gn)
                out[o++] = (0xFF shl 24) or (enc[rr] shl 16) or (enc[gg] shl 8) or enc[bbv]
                i += 3
            }
            base += stride
        }
        return out
    }

    private fun clamp16(v: Float): Int {
        val i = (v + 0.5f).toInt()
        return if (i > 65535) 65535 else if (i < 0) 0 else i
    }

    /** 累计分布的 lower_bound：第一个 cum >= target 的下标 */
    private fun lowerBound(cum: LongArray, target: Long): Int {
        var lo = 0
        var hi = cum.size - 1
        while (lo < hi) {
            val mid = (lo + hi) shr 1
            if (cum[mid] < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** 分段线性插值；n 为有效点数，端点外取端点值 */
    private fun interp(x: Float, xs: FloatArray, ys: FloatArray, n: Int): Float {
        if (n <= 0) return x
        if (x <= xs[0]) return ys[0]
        if (x >= xs[n - 1]) return ys[n - 1]
        var lo = 0
        var hi = n - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) shr 1
            if (xs[mid] <= x) lo = mid else hi = mid
        }
        val dx = xs[hi] - xs[lo]
        if (dx <= 1e-6f) return ys[lo]
        val t = (x - xs[lo]) / dx
        return ys[lo] + (ys[hi] - ys[lo]) * t
    }

    private fun bt709Enc(y: Float): Float {
        val c = if (y <= 0f) 0f else y
        return if (c <= 0.018f) 4.5f * c else 1.099f * c.pow(0.45f) - 0.099f
    }

    /** sRGB 编码（与离线标定脚本一致） */
    private fun srgbEnc(x: Float): Float {
        val c = if (x <= 0f) 0f else if (x >= 1f) 1f else x
        return if (c <= 0.0031308f) c * 12.92f else 1.055f * c.pow(1f / 2.4f) - 0.055f
    }

    /** sRGB 解码 */
    private fun srgbDec(x: Float): Float {
        val c = if (x <= 0f) 0f else if (x >= 1f) 1f else x
        return if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }
}
