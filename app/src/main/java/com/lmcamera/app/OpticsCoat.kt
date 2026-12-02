package com.lmcamera.app

import android.graphics.Bitmap

/**
 * 光学四件套：模拟真实镜头成像的四个物理特征，纯 Kotlin 实现，在超分前的原分辨率工作图上执行。
 *
 *  ① halation        高光晕（胶片/老镜头球差的高光弥散，暖调）——「光学味」头号来源
 *  ② microContrast   微反差（中频 unsharp，中心细节立体）——「好镜头锐而不生」
 *  ③ vignette        光学暗角（进光量自然衰减）
 *  ④ edgeFalloff     边缘像场衰减（中心锐、边缘解析力自然下降）
 *
 * 设计原则：全部为低频/中频、克制强度，叠加后呈现「看不见的镜头」而非「看得见的滤镜」。
 * 所有参数为固定预设（极致一瞬一键出片，不暴露滑杆）。
 *
 * 顺序：光晕 → 微反差 → 暗角 → 边缘衰减（暗角压边收尾，边缘柔化最后）。
 */
object OpticsCoat {

    // ---- 强度常量（克制；真机可微调）----
    private const val HALATION_STRENGTH = 0.30f   // 光晕叠加强度（温和）
    private const val HALATION_LOW = 200f          // 高光蒙版起点（8bit）
    private const val HALATION_HIGH = 250f
    private const val HALATION_WARM_R = 1.00f      // 暖色配比：红最强
    private const val HALATION_WARM_G = 0.82f
    private const val HALATION_WARM_B = 0.66f

    // Pro-Mist / Orton 柔光（主体受光面柔化 + 高光溢出）
    private const val ORTON_STRENGTH = 0.06f   // 柔光进一步削弱（0.10 仍偏明显）

    private const val MICRO_CONTRAST = 0.22f       // 微反差强度

    private const val VIGNETTE_STRENGTH = 0.26f    // 暗角最大压暗比例

    private const val EDGE_FALLOFF = 0.62f         // 边缘最大混合模糊比例
    private const val EDGE_START = 0.55f           // 边缘权重起点（归一化半径²）

    // ---- 胶片颗粒（B 方案：亮度相关 + 彩色 + 无重复 + 有机尺寸）----
    private const val GRAIN_DENSITY = 0.16f        // 颗粒强度预设（预览传 0.6×）
    private const val GRAIN_AMP_MAX = 64f          // density=1 时暗部最大幅度（8bit 级）

    /**
     * 依次应用四件套，就地写入位图并返回（若输入不可变则返回一份可变副本）。
     * 调用方若传 immutable Bitmap，请使用返回值并自行回收输入。
     */
    fun apply(src: Bitmap, withOrton: Boolean = true, withHalation: Boolean = true): Bitmap {
        val w = src.width
        val h = src.height
        if (w < 3 || h < 3) return src
        val target = if (src.isMutable) src else src.copy(Bitmap.Config.ARGB_8888, true)
        val px = IntArray(w * h)
        target.getPixels(px, 0, w, 0, 0, w, h)
        val scratch = IntArray(w * h)
        if (withHalation) halation(px, w, h,
            HALATION_STRENGTH, HALATION_LOW, HALATION_HIGH,
            HALATION_WARM_R, HALATION_WARM_G, HALATION_WARM_B)
        microContrast(px, w, h, scratch)
        vignette(px, w, h)
        edgeFalloff(px, w, h, scratch)
        if (withOrton) ortonGlow(px, w, h, ORTON_STRENGTH)
        target.setPixels(px, 0, w, 0, 0, w, h)
        return target
    }

    /**
     * 只施加光晕（Halation），供「完美 M9 + 超分」链使用。
     * 微反差/暗角/边缘/柔光/颗粒均不参与：暗角交给 LeicaFilter 的 CvStyle，避免双重叠加。
     *
     * 参数化供极致一瞬色彩档位（ExtremeColors）逐档调参；缺省值 = 原 HALATION_* 常量（零回归）。
     */
    fun applyHalation(
        src: Bitmap,
        strength: Float = HALATION_STRENGTH,
        low: Float = HALATION_LOW,
        high: Float = HALATION_HIGH,
        warmR: Float = HALATION_WARM_R,
        warmG: Float = HALATION_WARM_G,
        warmB: Float = HALATION_WARM_B,
    ): Bitmap {
        val w = src.width
        val h = src.height
        if (w < 3 || h < 3) return src
        val target = if (src.isMutable) src else src.copy(Bitmap.Config.ARGB_8888, true)
        val px = IntArray(w * h)
        target.getPixels(px, 0, w, 0, 0, w, h)
        halation(px, w, h, strength, low, high, warmR, warmG, warmB)
        target.setPixels(px, 0, w, 0, 0, w, h)
        return target
    }

    /**
     * 柔光（Orton）单独施加（就地）：供**超分后**调用。
     * 柔光与超分方向相反（一个抹高频、一个建高频），放超分前会被吞掉。
     */
    fun softGlow(bmp: Bitmap, strength: Float = ORTON_STRENGTH): Bitmap {
        val w = bmp.width
        val h = bmp.height
        if (w < 3 || h < 3 || !bmp.isMutable) return bmp
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        ortonGlow(px, w, h, strength)
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp
    }

    /**
     * 高光恢复（就地）：补偿 SPAN 超分对高光的压缩。
     * 数据依据：同一张 RAW，预览（无超分）p90/p95/p99 = 159/188/233，
     * 成片（SPAN 超分后）= 144/162/189 → 高光被压 15/26/44 级。
     * 用「亮度权重 × 乘性增益」把高光段拉回，保色相（RGB 同乘）。
     *
     * 亮度自适应：亮场景本身高光高、超分压得少，固定增益会过曝（实测 0048 场景 p99 +51），
     * 故按平均亮度衰减强度（暗场景全强度，很亮场景几乎不恢复）。
     */
    fun highlightRecover(bmp: Bitmap): Bitmap {
        val w = bmp.width
        val h = bmp.height
        if (w < 3 || h < 3 || !bmp.isMutable) return bmp
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)

        var sum = 0f
        for (p in px) {
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            sum += r * 0.299f + g * 0.587f + b * 0.114f
        }
        val meanLum = sum / px.size / 255f
        val strength = (1f - (meanLum - 0.35f) * 1.5f).coerceIn(0f, 1f)
        val maxGain = 0.13f * strength   // 04 版：高光 0.13（同 02）+ 亮度自适应
        if (maxGain <= 0.001f) return bmp

        for (i in px.indices) {
            val p = px[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val lum = (r * 0.299f + g * 0.587f + b * 0.114f) / 255f
            val wgt = smoothstep(0.35f, 0.80f, lum)
            if (wgt <= 0.001f) continue
            val gain = 1f + wgt * maxGain
            val nr = (r * gain).toInt().coerceIn(0, 255)
            val ng = (g * gain).toInt().coerceIn(0, 255)
            val nb = (b * gain).toInt().coerceIn(0, 255)
            px[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp
    }

    /**
     * 胶片颗粒（对齐小米云端徕卡一瞬样张实测）：
     *  - **单色**：三通道共用同一个噪声值（样张 RGB 高频相关 0.97~1.00）；
     *  - **分布**：暗部弱、中亮部最强、极亮略降（样张实测亮部 > 暗部）；
     *  - **尺寸**：1px 逐像素哈希（无周期重复）；
     *  - **强度**：默认让亮部 std≈5、暗部≈1.5、整体≈3（8bit 级）。
     *
     * 就地写入并返回；density 为强度（预览建议传 0.6×）。
     */
    fun grain(bmp: Bitmap, density: Float = GRAIN_DENSITY): Bitmap {
        val w = bmp.width
        val h = bmp.height
        if (w < 2 || h < 2) return bmp
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val ampK = density * GRAIN_AMP_MAX
        for (y in 0 until h) {
            val rowBase = y * w
            for (x in 0 until w) {
                val i = rowBase + x
                val p = px[i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val lum = (r * 0.299f + g * 0.587f + b * 0.114f) / 255f
                // 与样张对齐：暗部弱（纯黑归零）、中亮部全强、极亮略降
                val toneW = smoothstep(0.02f, 0.30f, lum) *
                        (1f - 0.5f * smoothstep(0.85f, 1.0f, lum))
                val amt = toneW * ampK
                if (amt <= 0.01f) continue
                val n = hashSigned(x, y, 1)   // 单色颗粒：三通道共用
                val nr = (r + n * amt).toInt().coerceIn(0, 255)
                val ng = (g + n * amt).toInt().coerceIn(0, 255)
                val nb = (b + n * amt).toInt().coerceIn(0, 255)
                px[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp
    }

    // ------------------------------------------------------------------
    // ① 高光晕 Halation
    //    提取高光蒙版 → 降采样大半径模糊 → 上采样叠加暖光
    // ------------------------------------------------------------------
    private fun halation(
        px: IntArray, w: Int, h: Int,
        strength: Float, low: Float, high: Float,
        warmR: Float, warmG: Float, warmB: Float,
    ) {
        val ds = 4
        val hw = (w + ds - 1) / ds
        val hh = (h + ds - 1) / ds
        if (hw < 2 || hh < 2) return
        val mask = FloatArray(hw * hh)
        // 降采样高光蒙版（步进采样，光晕为大范围弥散，无需块内最大）
        for (y in 0 until hh) {
            val sy = minOf(y * ds, h - 1)
            val row = sy * w
            for (x in 0 until hw) {
                val sx = minOf(x * ds, w - 1)
                val p = px[row + sx]
                val lum = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
                mask[y * hw + x] = smoothstep(low, high, lum.toFloat())
            }
        }
        // 大半径模糊（半径按长边 1/40，在降采样图上 /4）
        val r = maxOf(2, maxOf(w, h) / 40 / ds)
        boxBlurFloat(mask, hw, hh, r)
        // 上采样 + 叠加暖光
        for (y in 0 until h) {
            val fy = y.toFloat() / ds
            for (x in 0 until w) {
                val g = sampleBilinear(mask, hw, hh, x.toFloat() / ds, fy)
                if (g <= 0.002f) continue
                val add = g * strength * 255f
                val i = y * w + x
                val p = px[i]
                val r0 = (p shr 16) and 0xFF
                val g0 = (p shr 8) and 0xFF
                val b0 = p and 0xFF
                // headroom 限制：单通道最多推到 255 的 85%（≈217），
                // 避免天空/白墙这类大面积高光被光晕顶成死白（保留高光细节）
                val cap = 255f * 0.85f
                val nr = (r0 + minOf(add * warmR, (cap - r0).coerceAtLeast(0f))).toInt().coerceIn(0, 255)
                val ng = (g0 + minOf(add * warmG, (cap - g0).coerceAtLeast(0f))).toInt().coerceIn(0, 255)
                val nb = (b0 + minOf(add * warmB, (cap - b0).coerceAtLeast(0f))).toInt().coerceIn(0, 255)
                px[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
    }

    // ------------------------------------------------------------------
    // ② 微反差 Micro-contrast：中小半径 unsharp mask
    // ------------------------------------------------------------------
    private fun microContrast(px: IntArray, w: Int, h: Int, scratch: IntArray) {
        val r = maxOf(2, minOf(w, h) / 400)
        System.arraycopy(px, 0, scratch, 0, px.size)
        boxBlur(scratch, w, h, r)
        val s = MICRO_CONTRAST
        for (i in px.indices) {
            val p = px[i]
            val b = scratch[i]
            val r0 = (p shr 16) and 0xFF
            val g0 = (p shr 8) and 0xFF
            val b0 = p and 0xFF
            val br = (b shr 16) and 0xFF
            val bg = (b shr 8) and 0xFF
            val bb = b and 0xFF
            val nr = (r0 + (r0 - br) * s).toInt().coerceIn(0, 255)
            val ng = (g0 + (g0 - bg) * s).toInt().coerceIn(0, 255)
            val nb = (b0 + (b0 - bb) * s).toInt().coerceIn(0, 255)
            px[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
        }
    }

    // ------------------------------------------------------------------
    // ③ 光学暗角 Vignette：径向二次衰减（中心 1 → 边缘 1-strength）
    // ------------------------------------------------------------------
    private fun vignette(px: IntArray, w: Int, h: Int) {
        val cx = w / 2f
        val cy = h / 2f
        val maxD2 = cx * cx + cy * cy
        if (maxD2 <= 0f) return
        val s = VIGNETTE_STRENGTH
        for (y in 0 until h) {
            val dy = y - cy
            val dy2 = dy * dy
            val row = y * w
            for (x in 0 until w) {
                val dx = x - cx
                val d2 = (dx * dx + dy2) / maxD2
                val k = 1f - s * d2
                if (k >= 0.9999f) continue
                val i = row + x
                val p = px[i]
                val r0 = (p shr 16) and 0xFF
                val g0 = (p shr 8) and 0xFF
                val b0 = p and 0xFF
                val nr = (r0 * k).toInt().coerceIn(0, 255)
                val ng = (g0 * k).toInt().coerceIn(0, 255)
                val nb = (b0 * k).toInt().coerceIn(0, 255)
                px[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
    }

    // ------------------------------------------------------------------
    // ④ 边缘像场衰减 Edge falloff：中心锐、边缘解析力自然下降
    //    轻度模糊副本，按归一化半径² 的 smoothstep 权重与原图混合
    // ------------------------------------------------------------------
    private fun edgeFalloff(px: IntArray, w: Int, h: Int, scratch: IntArray) {
        val r = maxOf(1, minOf(w, h) / 800)
        System.arraycopy(px, 0, scratch, 0, px.size)
        boxBlur(scratch, w, h, r)
        val cx = w / 2f
        val cy = h / 2f
        val maxD2 = cx * cx + cy * cy
        if (maxD2 <= 0f) return
        for (y in 0 until h) {
            val dy = y - cy
            val dy2 = dy * dy
            val row = y * w
            for (x in 0 until w) {
                val dx = x - cx
                val d2 = (dx * dx + dy2) / maxD2
                val ew = smoothstep(EDGE_START, 1.0f, d2) * EDGE_FALLOFF
                if (ew <= 0.002f) continue
                val i = row + x
                val p = px[i]
                val b = scratch[i]
                val r0 = (p shr 16) and 0xFF
                val g0 = (p shr 8) and 0xFF
                val b0 = p and 0xFF
                val br = (b shr 16) and 0xFF
                val bg = (b shr 8) and 0xFF
                val bb = b and 0xFF
                val nr = (r0 * (1f - ew) + br * ew).toInt().coerceIn(0, 255)
                val ng = (g0 * (1f - ew) + bg * ew).toInt().coerceIn(0, 255)
                val nb = (b0 * (1f - ew) + bb * ew).toInt().coerceIn(0, 255)
                px[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
    }

    // ------------------------------------------------------------------
    // ⑤ Pro-Mist / Orton 柔光（主体受光面柔化 + 高光溢出）
    //    降采样 1/4 → 模糊 → 上采样 · screen 混合（强度克制）
    // ------------------------------------------------------------------
    private fun ortonGlow(px: IntArray, w: Int, h: Int, strength: Float) {
        if (strength <= 0f) return
        val ds = 4
        val hw = (w + ds - 1) / ds
        val hh = (h + ds - 1) / ds
        if (hw < 2 || hh < 2) return
        val small = IntArray(hw * hh)
        for (y in 0 until hh) {
            for (x in 0 until hw) {
                var sr = 0; var sg = 0; var sb = 0; var cnt = 0
                for (dy in 0 until ds) {
                    val sy = y * ds + dy
                    if (sy >= h) break
                    for (dx in 0 until ds) {
                        val sx = x * ds + dx
                        if (sx >= w) break
                        val p = px[sy * w + sx]
                        sr += (p shr 16) and 0xFF
                        sg += (p shr 8) and 0xFF
                        sb += p and 0xFF
                        cnt++
                    }
                }
                if (cnt == 0) cnt = 1
                small[y * hw + x] = (0xFF shl 24) or ((sr / cnt) shl 16) or ((sg / cnt) shl 8) or (sb / cnt)
            }
        }
        val r = maxOf(2, maxOf(w, h) / 40 / ds)
        boxBlur(small, hw, hh, r)
        for (y in 0 until h) {
            val fy = y.toFloat() / ds
            for (x in 0 until w) {
                val b = sampleBilinearInt(small, hw, hh, x.toFloat() / ds, fy)
                val p = px[y * w + x]
                val ar = (p shr 16) and 0xFF
                val ag = (p shr 8) and 0xFF
                val ab = p and 0xFF
                val br = minOf(255, ((b shr 16) and 0xFF) * 11 / 10)
                val bg = minOf(255, ((b shr 8) and 0xFF) * 11 / 10)
                val bb = minOf(255, (b and 0xFF) * 11 / 10)
                val sr = 255 - (255 - ar) * (255 - br) / 255
                val sg = 255 - (255 - ag) * (255 - bg) / 255
                val sb = 255 - (255 - ab) * (255 - bb) / 255
                val nr = (ar + strength * (sr - ar)).toInt().coerceIn(0, 255)
                val ng = (ag + strength * (sg - ag)).toInt().coerceIn(0, 255)
                val nb = (ab + strength * (sb - ab)).toInt().coerceIn(0, 255)
                px[y * w + x] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
    }

    private fun sampleBilinearInt(a: IntArray, w: Int, h: Int, fx: Float, fy: Float): Int {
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
        val rr = bilin((p00 shr 16) and 0xFF, (p10 shr 16) and 0xFF, (p01 shr 16) and 0xFF, (p11 shr 16) and 0xFF, tx, ty)
        val gg = bilin((p00 shr 8) and 0xFF, (p10 shr 8) and 0xFF, (p01 shr 8) and 0xFF, (p11 shr 8) and 0xFF, tx, ty)
        val bb = bilin(p00 and 0xFF, p10 and 0xFF, p01 and 0xFF, p11 and 0xFF, tx, ty)
        return (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
    }

    private fun bilin(v00: Int, v10: Int, v01: Int, v11: Int, tx: Float, ty: Float): Int {
        val top = v00 + (v10 - v00) * tx
        val bot = v01 + (v11 - v01) * tx
        return (top + (bot - top) * ty).toInt().coerceIn(0, 255)
    }

    // ------------------------------------------------------------------
    // 工具：分离式盒模糊（就地，O(n) 滑动窗，边缘 clamp）
    // ------------------------------------------------------------------
    private fun boxBlur(px: IntArray, w: Int, h: Int, r: Int) {
        if (r <= 0 || w <= 0 || h <= 0) return
        val n = 2 * r + 1
        val tmp = IntArray(px.size)
        // 滑动窗口最后一步会读到 buf[x + n]（x=w-1 时最远到 w+2r），长度需 +1 防越界
        val buf = IntArray(maxOf(w, h) + 2 * r + 1)
        // 水平：px -> tmp
        for (y in 0 until h) {
            val row = y * w
            for (k in 0 until r) buf[k] = px[row]
            for (x in 0 until w) buf[r + x] = px[row + x]
            for (k in 0 until r) buf[r + w + k] = px[row + w - 1]
            var sr = 0; var sg = 0; var sb = 0
            for (k in 0 until n) {
                val p = buf[k]
                sr += (p shr 16) and 0xFF; sg += (p shr 8) and 0xFF; sb += p and 0xFF
            }
            for (x in 0 until w) {
                tmp[row + x] = (0xFF shl 24) or ((sr / n) shl 16) or ((sg / n) shl 8) or (sb / n)
                val outP = buf[x]
                val inP = buf[x + n]
                sr += ((inP shr 16) and 0xFF) - ((outP shr 16) and 0xFF)
                sg += ((inP shr 8) and 0xFF) - ((outP shr 8) and 0xFF)
                sb += (inP and 0xFF) - (outP and 0xFF)
            }
        }
        // 垂直：tmp -> px
        for (x in 0 until w) {
            for (k in 0 until r) buf[k] = tmp[k * w + x]
            for (y in 0 until h) buf[r + y] = tmp[y * w + x]
            for (k in 0 until r) buf[r + h + k] = tmp[(h - 1) * w + x]
            var sr = 0; var sg = 0; var sb = 0
            for (k in 0 until n) {
                val p = buf[k]
                sr += (p shr 16) and 0xFF; sg += (p shr 8) and 0xFF; sb += p and 0xFF
            }
            for (y in 0 until h) {
                px[y * w + x] = (0xFF shl 24) or ((sr / n) shl 16) or ((sg / n) shl 8) or (sb / n)
                val outP = buf[y]
                val inP = buf[y + n]
                sr += ((inP shr 16) and 0xFF) - ((outP shr 16) and 0xFF)
                sg += ((inP shr 8) and 0xFF) - ((outP shr 8) and 0xFF)
                sb += (inP and 0xFF) - (outP and 0xFF)
            }
        }
    }

    // float 版分离盒模糊（光晕蒙版用）
    private fun boxBlurFloat(a: FloatArray, w: Int, h: Int, r: Int) {
        if (r <= 0 || w <= 0 || h <= 0) return
        val n = 2 * r + 1
        val tmp = FloatArray(a.size)
        val buf = FloatArray(maxOf(w, h) + 2 * r + 1)
        for (y in 0 until h) {
            val row = y * w
            for (k in 0 until r) buf[k] = a[row]
            for (x in 0 until w) buf[r + x] = a[row + x]
            for (k in 0 until r) buf[r + w + k] = a[row + w - 1]
            var s = 0f
            for (k in 0 until n) s += buf[k]
            for (x in 0 until w) {
                tmp[row + x] = s / n
                s += buf[x + n] - buf[x]
            }
        }
        for (x in 0 until w) {
            for (k in 0 until r) buf[k] = tmp[k * w + x]
            for (y in 0 until h) buf[r + y] = tmp[y * w + x]
            for (k in 0 until r) buf[r + h + k] = tmp[(h - 1) * w + x]
            var s = 0f
            for (k in 0 until n) s += buf[k]
            for (y in 0 until h) {
                a[y * w + x] = s / n
                s += buf[y + n] - buf[y]
            }
        }
    }

    private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    // ---- 颗粒辅助 ----

    /** 整数哈希 → [-1, 1)，同一 (x,y,seed) 恒定（无周期表、无重复图案）。 */
    private fun hashSigned(x: Int, y: Int, seed: Int): Float {
        var h = x * 374761393 + y * 668265263 + seed * 1274126177
        h = (h xor (h ushr 13)) * 1103515245
        h = h xor (h ushr 16)
        return h / 2147483648f
    }

    private fun sampleBilinear(a: FloatArray, w: Int, h: Int, fx: Float, fy: Float): Float {
        val x0 = fx.toInt().coerceIn(0, w - 1)
        val y0 = fy.toInt().coerceIn(0, h - 1)
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val tx = fx - x0
        val ty = fy - y0
        val v00 = a[y0 * w + x0]
        val v10 = a[y0 * w + x1]
        val v01 = a[y1 * w + x0]
        val v11 = a[y1 * w + x1]
        return (v00 * (1f - tx) + v10 * tx) * (1f - ty) + (v01 * (1f - tx) + v11 * tx) * ty
    }
}
