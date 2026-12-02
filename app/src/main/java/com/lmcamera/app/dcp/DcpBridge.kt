package com.lmcamera.app.dcp

/**
 * 双 DCP 域桥接：源机相机 RGB → ProPhoto D50 PCS → 目标机相机 RGB。
 *
 * 关键事实（PC 已验证）：
 *  - `DcpProfile.forward/inverse` 都是**严格 scale-invariant**（HSM 只依赖色度，val_scale 与亮度无关）；
 *  - 因此桥接只需 2D 色度 LUT：输入 (r,g,b) 归一到 (r/s, g/s)，输出 (r'/s', g'/s', s'/s)。
 *  - 128×128 实测中位 0.004 ΔE、max 0.23；64×64 中位 0.014、max 0.59。
 *
 * 注意：`DcpProfile.inverse` 返回的是 **ProPhoto 空间原像**，必须再经
 * `proToCamera` 做矩阵反解才是目标机相机 RGB。
 */
object DcpBridge {

    /** 默认色度 LUT 边长（64 约 49 KB，128 约 196 KB）。 */
    const val DEFAULT_SIZE = 64

    /** 单点桥接（不含 LUT），用于校验与小样本。 */
    fun convert(cam: FloatArray, src: DcpProfile, dst: DcpProfile, cct: Double,
                iters: Int = 40): FloatArray {
        // 亮度归一化（作者 _eval_chrom_lut 的 pre/post）：
        // 输入是 D50 白平衡，先转到 cct 白平衡，桥接后再转回 D50
        val pre = div3(src.n50(), src.nAt(cct))
        val post = div3(dst.nAt(cct), dst.n50())
        val pro = src.forward(mulVec(pre, cam), cct)
        val inv = dst.inverse(pro, cct, iters = iters)
        return mulVec(post, dst.proToCamera(inv, cct))
    }

    /** 逐元素乘（pre/post 是逐通道缩放向量，不是 3×3 矩阵）。 */
    private fun mulVec(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
        a[0] * b[0], a[1] * b[1], a[2] * b[2],
    )

    private fun div3(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
        if (b[0] > 1e-6f) a[0] / b[0] else 1f,
        if (b[1] > 1e-6f) a[1] / b[1] else 1f,
        if (b[2] > 1e-6f) a[2] / b[2] else 1f,
    )

    /**
     * 构建源→目标的 2D 色度 LUT。
     *
     * 布局：`lut[(gIndex * n + rIndex) * 3 + k]`，k=0 为 r'/s'、k=1 为 g'/s'、k=2 为 s'/s。
     * 越界/不可逆色度点回填恒等（cr, cg, 1），避免污染邻近插值。
     */
    /** 桥接 LUT 缓存：键 = 源机|目标机|尺寸（同一对 DCP 结果逐字节相同），省 1–2s/次。 */
    private val lutCache = LinkedHashMap<String, FloatArray>(16, 0.75f, true)

    fun buildChromaLut(src: DcpProfile, dst: DcpProfile, cct: Double,
                       n: Int = DEFAULT_SIZE, iters: Int = 40): FloatArray {
        val key = "${src.model}|${dst.model}|$n"
        synchronized(lutCache) { lutCache[key]?.let { return it } }
        val lut = buildChromaLutUncached(src, dst, cct, n, iters)
        synchronized(lutCache) {
            lutCache[key] = lut
            while (lutCache.size > 16) {
                val eldest = lutCache.entries.iterator()
                eldest.next()
                eldest.remove()
            }
        }
        return lut
    }

    private fun buildChromaLutUncached(src: DcpProfile, dst: DcpProfile, cct: Double,
                                       n: Int = DEFAULT_SIZE, iters: Int = 40): FloatArray {
        val lut = FloatArray(n * n * 3)
        var idx = 0
        for (gi in 0 until n) {
            val cg = gi.toFloat() / (n - 1)
            for (ri in 0 until n) {
                val cr = ri.toFloat() / (n - 1)
                val cb = 1f - cr - cg
                if (cb < 0f) {
                    lut[idx++] = cr
                    lut[idx++] = cg
                    lut[idx++] = 1f
                    continue
                }
                val out = convert(floatArrayOf(cr, cg, cb), src, dst, cct, iters)
                val k = out[0] + out[1] + out[2]
                if (k <= 1e-6f || out[0] < 0f || out[1] < 0f || out[2] < 0f) {
                    lut[idx++] = cr
                    lut[idx++] = cg
                    lut[idx++] = 1f
                } else {
                    lut[idx++] = out[0] / k
                    lut[idx++] = out[1] / k
                    lut[idx++] = k
                }
            }
        }
        return lut
    }

    /**
     * 色度 LUT 查表，结果写入 [out]（长度 3，调用方复用）。
     * 输入超界按色度钳制，缩放按原亮度还原。
     */
    fun applyChromaLut(lut: FloatArray, n: Int, r: Float, g: Float, b: Float, out: FloatArray) {
        val s = r + g + b
        if (s <= 1e-9f) {
            out[0] = r
            out[1] = g
            out[2] = b
            return
        }
        val cr = (r / s).coerceIn(0f, 1f)
        val cg = (g / s).coerceIn(0f, 1f)
        val m = n - 1
        val fr = cr * m
        val fg = cg * m
        val r0 = if (fr >= m) m - 1 else fr.toInt()
        val g0 = if (fg >= m) m - 1 else fg.toInt()
        val dr = fr - r0
        val dg = fg - g0
        val i00 = (g0 * n + r0) * 3
        val i10 = i00 + 3
        val i01 = ((g0 + 1) * n + r0) * 3
        val i11 = i01 + 3
        val c0r = lut[i00] * (1f - dr) + lut[i10] * dr
        val c0g = lut[i00 + 1] * (1f - dr) + lut[i10 + 1] * dr
        val c0k = lut[i00 + 2] * (1f - dr) + lut[i10 + 2] * dr
        val c1r = lut[i01] * (1f - dr) + lut[i11] * dr
        val c1g = lut[i01 + 1] * (1f - dr) + lut[i11 + 1] * dr
        val c1k = lut[i01 + 2] * (1f - dr) + lut[i11 + 2] * dr
        val oR = c0r * (1f - dg) + c1r * dg
        val oG = c0g * (1f - dg) + c1g * dg
        val oK = (c0k * (1f - dg) + c1k * dg) * s
        out[0] = oR * oK
        out[1] = oG * oK
        out[2] = (1f - oR - oG) * oK
    }

    /** 便捷重载：分配并返回结果（仅供非热路径）。 */
    fun applyChromaLut(lut: FloatArray, n: Int, r: Float, g: Float, b: Float): FloatArray {
        val out = FloatArray(3)
        applyChromaLut(lut, n, r, g, b, out)
        return out
    }
}
