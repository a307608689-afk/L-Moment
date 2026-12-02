package com.lmcamera.app

import android.graphics.Bitmap

/**
 * 极致一瞬「局部动态（LTM）」——模拟大底相机的宽容度，是「油润」的核心。
 *
 * 原理：把图拆成「明暗层 base」（保边平滑）与「细节层 detail」，只对 base 做
 * 「暗部提亮 + 高光软膝滚降」，细节层微幅增强后重组。结果 = 暗部和高光同时有层次、
 * 明暗过渡顺滑（润），边缘仍清晰。
 *
 * 为省内存，base 提取在 1/2 分辨率做（base 本就是大尺度信息，降采样不影响）。
 */
object LocalToneMap {

    private const val R = 8          // 导向滤波半径（全分辨率尺度）
    private const val EPS = 0.01f    // 正则
    private const val GAMMA = 1.08   // 暗部提亮（>1 暗部提）
    private const val KNEE = 1.25    // 高光软膝（>1 压高光、渐隐）
    private const val CLARITY = 1.10f // 细节增强
    private const val DS = 2         // 降采样倍数

    fun apply(bmp: Bitmap): Bitmap {
        val w = bmp.width
        val h = bmp.height
        if (w < 8 || h < 8) return bmp
        val n = w * h
        val px = IntArray(n)
        bmp.getPixels(px, 0, w, 0, 0, w, h)

        // 1) 亮度
        val y = FloatArray(n)
        for (i in 0 until n) {
            val r = (px[i] shr 16) and 0xFF
            val g = (px[i] shr 8) and 0xFF
            val b = px[i] and 0xFF
            y[i] = (r * 0.299f + g * 0.587f + b * 0.114f) / 255f
        }

        // 2) 降采样到 1/2（box 平均）
        val sw = (w + DS - 1) / DS
        val sh = (h + DS - 1) / DS
        val small = FloatArray(sw * sh)
        for (yy in 0 until sh) {
            for (xx in 0 until sw) {
                var sum = 0f
                var cnt = 0
                for (dy in 0 until DS) {
                    val sy = yy * DS + dy
                    if (sy >= h) break
                    for (dx in 0 until DS) {
                        val sx = xx * DS + dx
                        if (sx >= w) break
                        sum += y[sy * w + sx]
                        cnt++
                    }
                }
                small[yy * sw + xx] = sum / maxOf(cnt, 1)
            }
        }

        // 3) 导向滤波（自导向）在小图上提取 base
        val baseSmall = guidedFilterSelf(small, sw, sh, maxOf(1, R / DS), EPS)

        // 4) 上采样 base 回原图（双线性）
        val base = FloatArray(n)
        for (yy in 0 until h) {
            val fy = yy.toFloat() / DS
            for (xx in 0 until w) {
                base[yy * w + xx] = bilinearSample(baseSmall, sw, sh, xx.toFloat() / DS, fy)
            }
        }

        // 5) 局部对比压缩 + 细节增强 + 重组
        for (i in 0 until n) {
            var v = Math.pow(base[i].toDouble(), 1.0 / GAMMA).toFloat()       // 暗部提
            v = 1f - Math.pow((1f - v).toDouble(), KNEE).toFloat() // 高光软膝
            val detail = y[i] - base[i]
            val yn = v + detail * CLARITY
            val scale = if (y[i] > 0.004f) (yn / y[i]).coerceIn(0.3f, 3f) else 1f
            val p = px[i]
            var r = (p shr 16) and 0xFF
            var g = (p shr 8) and 0xFF
            var b = p and 0xFF
            r = (r * scale).toInt().coerceIn(0, 255)
            g = (g * scale).toInt().coerceIn(0, 255)
            b = (b * scale).toInt().coerceIn(0, 255)
            px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp
    }

    /** 自导向导向滤波（灰度）。 */
    private fun guidedFilterSelf(src: FloatArray, w: Int, h: Int, r: Int, eps: Float): FloatArray {
        val n = w * h
        val meanI = boxBlur(src, w, h, r)
        val sq = FloatArray(n)
        for (i in 0 until n) sq[i] = src[i] * src[i]
        val corrI = boxBlur(sq, w, h, r)
        // a = var / (var + eps)
        val a = corrI // 复用
        for (i in 0 until n) {
            val vr = corrI[i] - meanI[i] * meanI[i]
            a[i] = vr / (vr + eps)
        }
        // b = meanI * (1 - a)，复用 sq 作为 b
        val b = sq
        for (i in 0 until n) b[i] = meanI[i] * (1f - a[i])
        val meanA = boxBlur(a, w, h, r)
        val meanB = boxBlur(b, w, h, r)
        val out = FloatArray(n)
        for (i in 0 until n) out[i] = meanA[i] * src[i] + meanB[i]
        return out
    }

    /** 分离式 box blur（滑动窗，O(N)，边缘 clamp）。 */
    private fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(src.size)
        val out = FloatArray(src.size)
        val win = 2 * r + 1
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            for (x in -r..r) sum += src[row + x.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[row + x] = sum / win
                sum += src[row + (x + r + 1).coerceAtMost(w - 1)]
                sum -= src[row + (x - r).coerceAtLeast(0)]
            }
        }
        for (x in 0 until w) {
            var sum = 0f
            for (y in -r..r) sum += tmp[y.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                out[y * w + x] = sum / win
                sum += tmp[(y + r + 1).coerceAtMost(h - 1) * w + x]
                sum -= tmp[(y - r).coerceAtLeast(0) * w + x]
            }
        }
        return out
    }

    private fun bilinearSample(a: FloatArray, w: Int, h: Int, fx: Float, fy: Float): Float {
        val x0 = fx.toInt().coerceIn(0, w - 1)
        val y0 = fy.toInt().coerceIn(0, h - 1)
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val tx = fx - x0
        val ty = fy - y0
        val p00 = a[y0 * w + x0]
        val p10 = a[y0 * w + x1]
        val p01 = a[y1 * w + x0]
        val p11 = a[y1 * w + x1]
        val top = p00 + (p10 - p00) * tx
        val bot = p01 + (p11 - p01) * tx
        return top + (bot - top) * ty
    }
}
