package com.lmcamera.app.dcp

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Adobe Standard DCP 紧凑参数（DCP1），纯 Kotlin 解析。
 *
 * 只承载色彩域：ForwardMatrix（双光源）+ ProfileHueSatMap（双光源）。
 * LookTable 在正逆链中对称抵消、ToneCurve 交给上层影调链，均不入库。
 *
 * 文件布局（小端）：
 * ```
 * "DCP1" | ver u8 | modelLen u8 | model | profileLen u8 | profile
 * illum1 u16 | illum2 u16 | fm1 f32[9] | fm2 f32[9] | dims u16[3]
 * hsm1 i16[h*s*v*3] | hsm2 i16[...] | hueScale f32 | mulScale f32
 * ```
 *
 * HSM 语义与 DNG 规范一致：hue 为单位「度」的加性修正，sat/val 为乘性缩放，
 * 作用于 ProPhoto 线性 RGB 的 HSV（h∈[0,6)、s∈[0,1]、v=max(r,g,b)）。
 */
class DcpProfile private constructor(
    val model: String,
    val profileName: String,
    private val illum1: Int,
    private val illum2: Int,
    private val cm1: FloatArray,
    private val cm2: FloatArray,
    private val fm1: FloatArray,
    private val fm2: FloatArray,
    private val hd: Int,
    private val sd: Int,
    private val vd: Int,
    private val hsm1: ShortArray,
    private val hsm2: ShortArray,
    private val hueScale: Float,
    private val mulScale: Float,
) {

    /** 相机（D50 白平衡后）线性 RGB → ProPhoto D50。 */
    fun forward(cam: FloatArray, cct: Double): FloatArray {
        val w = illumWeight(cct)
        val fm = lerp(fm1, fm2, w)
        val xyz = FloatArray(3)
        for (i in 0 until 3) {
            xyz[i] = fm[i * 3] * cam[0] + fm[i * 3 + 1] * cam[1] + fm[i * 3 + 2] * cam[2]
        }
        val pro = FloatArray(3)
        for (i in 0 until 3) {
            pro[i] = XYZ_TO_PROPHOTO[i][0] * xyz[0] +
                    XYZ_TO_PROPHOTO[i][1] * xyz[1] +
                    XYZ_TO_PROPHOTO[i][2] * xyz[2]
        }
        return hsd(pro, w)
    }

    /** ProPhoto D50 → 相机（D50 白平衡后）线性 RGB。HSV 空间阻尼迭代求逆。 */
    fun inverse(target: FloatArray, cct: Double, iters: Int = 40, alpha: Float = 0.5f): FloatArray {
        val hsv = rgbToHsv(target) ?: return target.copyOf()
        val w = illumWeight(cct)
        val ht = hsv[0]
        val st = hsv[1]
        val vt = hsv[2]
        var h = ht
        var s = st
        var v = vt
        repeat(iters) {
            val d = deltaAt(h, s, w)
            var hn = (ht - d[0] * 6f / 360f) % 6f
            if (hn < 0f) hn += 6f
            var diff = hn - h
            if (diff > 3f) diff -= 6f
            if (diff < -3f) diff += 6f
            h = ((h + alpha * diff) % 6f + 6f) % 6f
            if (d[1] > 1e-6f) s += alpha * (st / d[1] - s)
            if (d[2] > 1e-6f) v += alpha * (vt / d[2] - v)
        }
        return hsvToRgb(h, s, v)
    }

    /** 相机 RGB 绕行 PCS 的纯矩阵反解（不含 HSM），供需要原始相机空间的调用方使用。 */
    fun proToCamera(pro: FloatArray, cct: Double): FloatArray {
        val xyz = FloatArray(3)
        for (i in 0 until 3) {
            xyz[i] = PROPHOTO_TO_XYZ[i][0] * pro[0] +
                    PROPHOTO_TO_XYZ[i][1] * pro[1] +
                    PROPHOTO_TO_XYZ[i][2] * pro[2]
        }
        val w = illumWeight(cct)
        val fm = lerp(fm1, fm2, w)
        return solve3(fm, xyz)
    }

    /** 插值后的 ForwardMatrix（行优先 3×3，语义 `XYZ = FM · cam`）。 */
    fun forwardMatrix(cct: Double): FloatArray {
        return lerp(fm1, fm2, illumWeight(cct))
    }

    /** 插值后的 ColorMatrix（行优先 3×3，语义 `cam = CM · XYZ`）。 */
    fun colorMatrix(cct: Double): FloatArray {
        return lerp(cm1, cm2, illumWeight(cct))
    }

    /**
     * 源机 DCP 在给定 CCT 下的中性点（相机 RGB，G=1），对应作者 `dcp.py` 的 `n50`。
     * 语义：D50 白点在相机空间的原像，作为 `user_wb` 的倒数使用。
     */
    fun n50(cct: Double = 5003.0): FloatArray {
        val cm = lerp(cm1, cm2, illumWeight(cct))
        val n = FloatArray(3) { i ->
            cm[i * 3] * 0.96422f + cm[i * 3 + 1] + cm[i * 3 + 2] * 0.82521f
        }
        val g = if (n[1] > 1e-6f) n[1] else 1f
        return floatArrayOf(n[0] / g, 1f, n[2] / g)
    }

    /** cct 白点在相机空间的响应（ColorMatrix），对应作者 `n_at`。 */
    fun nAt(cct: Double): FloatArray {
        val cm = lerp(cm1, cm2, illumWeight(cct))
        val xyz = cctToXyz(cct)
        val n = FloatArray(3) { i ->
            cm[i * 3] * xyz[0] + cm[i * 3 + 1] * xyz[1] + cm[i * 3 + 2] * xyz[2]
        }
        val g = if (n[1] > 1e-6f) n[1] else 1f
        return floatArrayOf(n[0] / g, 1f, n[2] / g)
    }

    private fun hsd(rgb: FloatArray, w: Float): FloatArray {
        if (hd <= 0 || hsm1.isEmpty()) return rgb
        val hsv = rgbToHsv(rgb) ?: return rgb
        val d = deltaAt(hsv[0], hsv[1], w)
        val h = ((hsv[0] + d[0] * 6f / 360f) % 6f + 6f) % 6f
        return hsvToRgb(h, hsv[1] * d[1], hsv[2] * d[2])
    }

    private fun deltaAt(h: Float, s: Float, w: Float): FloatArray {
        if (hd <= 0 || hsm1.isEmpty()) return ZERO3
        val hs = h * hd / 6f
        val ss = s * sd
        var h0 = hs.toInt()
        var s0 = ss.toInt()
        if (h0 < 0) h0 = 0
        if (h0 > hd - 1) h0 = hd - 1
        if (s0 < 0) s0 = 0
        if (s0 > sd - 1) s0 = sd - 1
        val h1 = (h0 + 1) % hd
        val s1 = if (s0 + 1 < sd) s0 + 1 else sd - 1
        val fh = hs - h0
        val fs = ss - s0
        val out = FloatArray(3)
        for (k in 0 until 3) {
            val a = hsmAt(h0, s0, k, w)
            val b = hsmAt(h1, s0, k, w)
            val c = hsmAt(h0, s1, k, w)
            val d = hsmAt(h1, s1, k, w)
            out[k] = (1f - fh) * (1f - fs) * a + fh * (1f - fs) * b +
                    (1f - fh) * fs * c + fh * fs * d
        }
        return out
    }

    private fun hsmAt(hi: Int, si: Int, k: Int, w: Float): Float {
        val idx = (hi * sd + si) * 3 + k
        val v1 = if (idx < hsm1.size) hsm1[idx].toFloat() else 0f
        val v2 = if (idx < hsm2.size) hsm2[idx].toFloat() else v1
        val q = v1 * (1f - w) + v2 * w
        val scale = if (k == 0) hueScale else mulScale
        return if (scale > 0f) q / scale else 0f
    }

    private fun illumWeight(cct: Double): Float {
        if (fm2.isEmpty()) return 0f
        val c1 = ILLUM_CCT[illum1] ?: 6504.0
        val c2 = ILLUM_CCT[illum2] ?: c1
        if (c2 == c1) return 0f
        // 按色温倒数插值（对齐作者 _w）：w=0 对应 illum1，w=1 对应 illum2
        val w = (1.0 / cct - 1.0 / c1) / (1.0 / c2 - 1.0 / c1)
        return w.coerceIn(0.0, 1.0).toFloat()
    }

    companion object {
        private val ZERO3 = FloatArray(3)

        private val ILLUM_CCT = mapOf(
            17 to 2856.0, 21 to 6504.0, 20 to 5503.0, 22 to 7504.0, 23 to 5003.0,
            1 to 5500.0, 2 to 4200.0, 3 to 2856.0, 10 to 6500.0, 11 to 7500.0,
            12 to 6400.0, 13 to 5000.0, 14 to 4150.0, 15 to 3450.0, 18 to 4874.0,
            19 to 6774.0, 24 to 3200.0,
        )

        private val PROPHOTO_TO_XYZ = arrayOf(
            floatArrayOf(0.7977f, 0.1352f, 0.0313f),
            floatArrayOf(0.2880f, 0.7119f, 0.0001f),
            floatArrayOf(0.0000f, 0.0000f, 0.8249f),
        )

        private val XYZ_TO_PROPHOTO = arrayOf(
            floatArrayOf(1.3459433f, -0.2556075f, -0.0511118f),
            floatArrayOf(-0.5445989f, 1.5081673f, 0.0205351f),
            floatArrayOf(0.0000000f, 0.0000000f, 1.2118128f),
        )

        fun load(context: Context, asset: String): DcpProfile? = try {
            context.assets.open(asset).use { parse(it.readBytes()) }
        } catch (t: Throwable) {
            null
        }

        fun parse(bytes: ByteArray): DcpProfile? {
            if (bytes.size < 16) return null
            return try {
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val magic = ByteArray(4)
                bb.get(magic)
                if (String(magic, Charsets.US_ASCII) != "DCP1") return null
                bb.get() // version
                val ml = bb.get().toInt() and 0xFF
                val model = readStr(bb, ml)
                val pl = bb.get().toInt() and 0xFF
                val profile = readStr(bb, pl)
                val illum1 = bb.short.toInt() and 0xFFFF
                val illum2 = bb.short.toInt() and 0xFFFF
                val cm1 = FloatArray(9) { bb.float }
                val cm2 = FloatArray(9) { bb.float }
                val fm1 = FloatArray(9) { bb.float }
                val fm2 = FloatArray(9) { bb.float }
                val hd = bb.short.toInt() and 0xFFFF
                val sd = bb.short.toInt() and 0xFFFF
                val vd = bb.short.toInt() and 0xFFFF
                val n = hd * sd * vd * 3
                val hsm1 = ShortArray(n) { bb.short }
                val hsm2 = ShortArray(n) { bb.short }
                val hueScale = bb.float
                val mulScale = bb.float
                DcpProfile(model, profile, illum1, illum2, cm1, cm2, fm1, fm2, hd, sd, vd,
                    hsm1, hsm2, hueScale, mulScale)
            } catch (t: Throwable) {
                null
            }
        }

        private fun readStr(bb: ByteBuffer, len: Int): String {
            if (len <= 0) return ""
            val b = ByteArray(len)
            bb.get(b)
            return String(b, Charsets.UTF_8)
        }

        private fun lerp(a: FloatArray, b: FloatArray, w: Float): FloatArray {
            if (b.isEmpty() || w <= 0f) return a
            val out = FloatArray(a.size)
            for (i in a.indices) out[i] = a[i] * (1f - w) + b[i] * w
            return out
        }

        /** CIE 色温 → XYZ（Y=1）：<4000K 用 Planckian，其余用 D-series。 */
        fun cctToXyz(cct: Double): FloatArray {
            val t = cct.coerceIn(1667.0, 25000.0)
            val x: Double
            val y: Double
            if (t < 4000.0) {
                x = -0.2661239e9 / (t * t * t) - 0.2343589e6 / (t * t) + 0.8776956e3 / t + 0.179910
                y = if (t <= 2222.0) {
                    -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
                } else {
                    -0.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
                }
            } else {
                x = if (t <= 7000.0) {
                    -4.6070e9 / (t * t * t) + 2.9678e6 / (t * t) + 0.09911e3 / t + 0.244063
                } else {
                    -2.0064e9 / (t * t * t) + 1.9018e6 / (t * t) + 0.24748e3 / t + 0.237040
                }
                y = -3.000 * x * x + 2.870 * x - 0.275
            }
            return floatArrayOf((x / y).toFloat(), 1f, ((1.0 - x - y) / y).toFloat())
        }

        private fun solve3(m: FloatArray, v: FloatArray): FloatArray {
            val a = m[0]
            val b = m[1]
            val c = m[2]
            val d = m[3]
            val e = m[4]
            val f = m[5]
            val g = m[6]
            val h = m[7]
            val i = m[8]
            val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
            if (det == 0f) return floatArrayOf(0f, 0f, 0f)
            val inv = 1f / det
            return floatArrayOf(
                ((e * i - f * h) * v[0] + (c * h - b * i) * v[1] + (b * f - c * e) * v[2]) * inv,
                ((f * g - d * i) * v[0] + (a * i - c * g) * v[1] + (c * d - a * f) * v[2]) * inv,
                ((d * h - e * g) * v[0] + (b * g - a * h) * v[1] + (a * e - b * d) * v[2]) * inv,
            )
        }

        private fun rgbToHsv(rgb: FloatArray): FloatArray? {
            val r = rgb[0]
            val g = rgb[1]
            val b = rgb[2]
            val mx = maxOf(r, maxOf(g, b))
            val mn = minOf(r, minOf(g, b))
            if (mx <= 0f || mn < 0f) return null
            val d = mx - mn
            val s = if (mx > 0f) d / mx else 0f
            val h = when {
                d == 0f -> 0f
                mx == r -> ((g - b) / d + 6f) % 6f
                mx == g -> (b - r) / d + 2f
                else -> (r - g) / d + 4f
            }
            return floatArrayOf(h, s, mx)
        }

        private fun hsvToRgb(h0: Float, s: Float, v: Float): FloatArray {
            val h = ((h0 % 6f) + 6f) % 6f
            val i = h.toInt()
            val f = h - i
            val p = v * (1f - s)
            val q = v * (1f - s * f)
            val t = v * (1f - s * (1f - f))
            return when (i) {
                0 -> floatArrayOf(v, t, p)
                1 -> floatArrayOf(q, v, p)
                2 -> floatArrayOf(p, v, t)
                3 -> floatArrayOf(p, q, v)
                4 -> floatArrayOf(t, p, v)
                else -> floatArrayOf(v, p, q)
            }
        }
    }
}
