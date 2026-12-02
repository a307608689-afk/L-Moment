package com.lmcamera.app

import android.graphics.Bitmap

/**
 * 极致一瞬「极简」补偿层（只挂极致一瞬链，**不影响正常模式 L-M9**）。
 *
 * 设计转向（2026-11-27）：不再追求与官方数值一比一，改为**以 L-M9 原味为底，只加物理光学质感**。
 * 因此这里只做两件事，绝不重映射影调/色彩：
 *  ① 抬暗部：0 → 0.008（≈2 级），让暗部不死黑（胶片基底），其余亮度 1:1 不动；
 *  ② 饱和：绕灰轴 ×1.05（极轻提纯，防止过艳）。
 *
 * 质感交给 OpticsCoat：halation / 微反差 / 暗角 / 边缘衰减 / Orton 柔光 / 颗粒。
 */
object ExtremeTone {

    // 中间档（08）：SDR 比官方略透（p95→205），但不至于像 05 那样过曝
    private val TONE_POINTS = floatArrayOf(
        0.000f, 0.006f,
        0.031f, 0.025f,   // p25 →5
        0.150f, 0.135f,   // p50 →27~29
        0.300f, 0.280f,
        0.482f, 0.451f,   // p75 →115
        0.700f, 0.680f,
        0.796f, 0.804f,   // p95 →205
        0.900f, 0.910f,
        1.000f, 1.000f,
    )

    private val TONE_LUT = FloatArray(256).also { lut ->
        for (i in 0..255) lut[i] = evalPoints(TONE_POINTS, i / 255f)
    }

    private const val SAT_FACTOR = 0.92f   // 饱和（压暗后颜色变浓，降回官方水平）
    private const val SAT_LIMIT = 0.85f    // 高饱和限幅

    /** 就地处理并返回（要求 bitmap 可写）。 */
    fun apply(bmp: Bitmap): Bitmap {
        val w = bmp.width
        val h = bmp.height
        if (w < 2 || h < 2) return bmp
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)

        for (i in px.indices) {
            val p = px[i]
            var r = (p shr 16) and 0xFF
            var g = (p shr 8) and 0xFF
            var b = p and 0xFF

            // ① 影调：只抬暗部（加法，保色相）
            val lum = r * 0.299f + g * 0.587f + b * 0.114f
            val idx = lum.toInt().coerceIn(0, 255)
            val delta = TONE_LUT[idx] * 255f - lum
            if (delta != 0f) {
                r = (r + delta).toInt().coerceIn(0, 255)
                g = (g + delta).toInt().coerceIn(0, 255)
                b = (b + delta).toInt().coerceIn(0, 255)
            }

            // ② 降暖 + 降绿（对标用户：R−B 18→~10、G−B 13→~7）
            r = (r * 0.95f).toInt().coerceIn(0, 255)
            g = (g * 0.97f).toInt().coerceIn(0, 255)
            b = (b * 1.03f).toInt().coerceIn(0, 255)

            // ③ 高光降暖：让白色更白（官方白区 R−B +29，我们 +39.6 偏暖）
            val lumHi = (r * 0.299f + g * 0.587f + b * 0.114f) / 255f
            val wHi = smoothstep(0.55f, 0.85f, lumHi)
            if (wHi > 0.001f) {
                r = (r * (1f - 0.025f * wHi)).toInt().coerceIn(0, 255)
                b = (b * (1f + 0.03f * wHi)).toInt().coerceIn(0, 255)
            }

            // ④ 饱和：绕灰轴缩放，高饱和限幅
            val lum2 = r * 0.299f + g * 0.587f + b * 0.114f
            val satCur = (maxOf(r, g, b) - minOf(r, g, b)) / 255f
            if (satCur < SAT_LIMIT) {
                r = (lum2 + (r - lum2) * SAT_FACTOR).toInt().coerceIn(0, 255)
                g = (lum2 + (g - lum2) * SAT_FACTOR).toInt().coerceIn(0, 255)
                b = (lum2 + (b - lum2) * SAT_FACTOR).toInt().coerceIn(0, 255)
            }

            px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp
    }

    /** 平滑阶跃（0~1）。 */
    private fun smoothstep(a: Float, b: Float, x: Float): Float {
        if (a == b) return if (x >= b) 1f else 0f
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** 控制点线性插值求影调映射。 */
    private fun evalPoints(pts: FloatArray, x: Float): Float {
        var k = 0
        while (k < pts.size) {
            if (x <= pts[k]) {
                if (k == 0) return pts[1]
                val x0 = pts[k - 2]
                val y0 = pts[k - 1]
                val x1 = pts[k]
                val y1 = pts[k + 1]
                if (x1 <= x0) return y1
                return y0 + (y1 - y0) * (x - x0) / (x1 - x0)
            }
            k += 2
        }
        return pts[pts.size - 1]
    }
}
