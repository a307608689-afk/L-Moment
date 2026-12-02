package com.lmcamera.app

import android.content.Context
import com.lmcamera.app.dcp.DcpBridge
import com.lmcamera.app.dcp.DcpLibrary
import com.lmcamera.app.dcp.DcpProfile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * OffLineM9 RAW 前段（B2Y「ForRGB」之前）——移植自 `m9/frontend.py` + `m9/ae.py`。
 *
 * 17U 链路：AllinOne(RAW16 → 线性 RGB16, BLC/LSC/WB) → B2Y ForRGB(LTM/CC/2D-LUT/gamma/CV)。
 * 离线取舍：DNG 已由相机完成合成与降噪，这里从 LibRaw 线性 RGB 起步；AE 在本图线性数据上重测光。
 *
 * 逐像素链（固定 trigger 下表值全部预先取好，只在像素上做算术）：
 *   lin × gain → LTM 全局曲线（TMC/GTM 的 Y 比例增益）→ CC 矩阵 → tdl13(HSV 2D LUT)
 *   → gamma152 → cv122(→ BT.601 full 反变换) → clip [0,1]
 *
 * 只支持主摄（camera="main"）；tele/normal 表未接。
 */
object M9Frontend {

    private const val TAG = "M9FE"
    private const val ROWS_PER_BLOCK = 64
    private const val LEGEND_CCT = 5003.0
    private const val LUMA_MAX_DIM = 2048

    class Result(
        val argb: IntArray,
        val w: Int,
        val h: Int,
        val luxIndex: Double,
        val cct: Double,
        val zoom: Double,
        val ae: M9Ae.AEResult,
        val make: String,
        val model: String,
        /** 16bit 线性亮度（HDR 增益图用；仅在开启线性曲线时非空）。 */
        val luma: RawToneMap.Luma16?
    )

    // ---- 色彩常量 ----

    private val SRGB_TO_XYZ = arrayOf(
        doubleArrayOf(0.4124564, 0.3575761, 0.1804375),
        doubleArrayOf(0.2126729, 0.7151522, 0.0721750),
        doubleArrayOf(0.0193339, 0.1191920, 0.9503041)
    )
    private val XYZ_D50 = doubleArrayOf(0.96422, 1.0, 0.82521)

    private val ILLUM_CCT = mapOf(
        17 to 2856.0, 21 to 6504.0, 20 to 5503.0, 22 to 7504.0, 23 to 5003.0, 1 to 5500.0,
        2 to 4200.0, 3 to 2856.0, 10 to 6500.0, 11 to 7500.0, 12 to 6400.0, 13 to 5000.0,
        14 to 4150.0, 15 to 3450.0, 18 to 4874.0, 19 to 6774.0, 24 to 3200.0
    )

    /** 是否是可处理 RAW（DNG 必需 ColorMatrix1）。 */
    fun isSupported(dng: ByteArray): Boolean {
        val t = DngTags(dng)
        return t.ok() && t.doubles(DngTags.COLOR_MATRIX1)?.size == 9
    }

    /**
     * 自动判断镜头档：等效焦距 ≥60mm 走 tele，其余走主摄
     * （<20mm 超广静默退化主摄，20–60mm 含 46mm 裁切归主摄）。
     * 显式传入 "main"/"tele" 时直接采用。
     */
    private fun resolveCamera(tags: DngTags, request: String): String {
        if (request == "main" || request == "tele") return request
        val f35 = tags.value(DngTags.FOCAL_35MM, 0.0)
        if (f35 > 0.0) return if (f35 >= 60.0) "tele" else "main"
        val fl = tags.value(DngTags.FOCAL_LENGTH, 0.0)
        return if (fl >= 10.0) "tele" else "main"
    }

    /**
     * @param ev 曝光补偿（档），作用于 AE 的 short 曝光
     * @return 显示参考 RGB（ARGB 像素，B2Y 输出）；失败 null
     */
    fun b2y(app: Context, dng: ByteArray, ev: Double = 0.0, camera: String = "auto",
            useDcp: Boolean = true, dumpPrefix: String? = null,
            target: String = "17u", half: Boolean = false,
            previewCacheKey: String? = null,
            fastPreview: Boolean = false,
            needLuma: Boolean = true): Result? {
        return try {
            val t0 = System.currentTimeMillis()
            M9Tuning.init(app)
            M9Ae.init(app)

            val tags = DngTags(dng)
            if (!tags.ok()) {
                DiagLog.e(TAG, "DNG 标签解析失败", null)
                return null
            }
            val cam = resolveCamera(tags, camera)
            val tag = if (cam == "tele") "tele" else "m9"
            val cm1 = mat3(tags.doubles(DngTags.COLOR_MATRIX1)) ?: run {
                DiagLog.e(TAG, "缺少 ColorMatrix1", null)
                return null
            }
            val cm2 = mat3(tags.doubles(DngTags.COLOR_MATRIX2))

            // AsShotNeutral：缺失时退化为全 1（与 OffLineM9 的 rawpy 回退同语义）
            var neutral = tags.doubles(DngTags.AS_SHOT_NEUTRAL)
            if (neutral == null || neutral.size < 3) neutral = doubleArrayOf(1.0, 1.0, 1.0)
            val nn = doubleArrayOf(neutral[0] / neutral[1], 1.0, neutral[2] / neutral[1])

            val sceneCct = solveCct(cm1, cm2, tags, nn)

            // 源机/目标机 DCP（提前取：mul 需要源机 DCP 的 D50 中性点）
            val dngModel = tags.string(DngTags.MODEL)
            val f35 = tags.value(DngTags.FOCAL_35MM, 0.0)
            val srcDcp = if (useDcp) DcpLibrary.source(app, dngModel, f35) else null
            val dstDcp = if (useDcp) {
                when (target) {
                    "m9" -> DcpLibrary.targetM9(app)
                    "gr3" -> DcpLibrary.targetGr3(app)
                    "q3" -> DcpLibrary.targetQ3(app)
                    else -> DcpLibrary.target(app, cam)
                }
            } else null

            // 白平衡：
            //  - 完美 M9：锁 D50（mul = 1/n50，与后段 StyleTrans 的输入域匹配）
            //  - L-经典：优先用相机实测的 AnalogBalance（场景 AWB），否则回落锁 D50
            val sceneTarget = target == "m9" || target == "gr3" || target == "q3"
            val ab = if (sceneTarget) tags.doubles(DngTags.ANALOG_BALANCE) else null
            val mul = if (ab != null && ab.size >= 3 &&
                (Math.abs(ab[0] - 1.0) > 1e-3 || Math.abs(ab[2] - 1.0) > 1e-3)) {
                // 场景 AWB：mul = 1/(n50 · AnalogBalance)
                // n50 是源机对 D50 的响应，AnalogBalance 是相机实测增益，两者相乘才是场景白点
                val n50 = srcDcp?.n50(LEGEND_CCT)?.let {
                    doubleArrayOf(it[0].toDouble(), 1.0, it[2].toDouble())
                } ?: run {
                    val nRaw = mulVec3(cmAt(cm1, cm2, tags, LEGEND_CCT), XYZ_D50)
                    doubleArrayOf(nRaw[0] / nRaw[1], 1.0, nRaw[2] / nRaw[1])
                }
                doubleArrayOf(1.0 / (n50[0] * ab[0]), 1.0, 1.0 / (n50[2] * ab[2]))
            } else {
                val nWb = srcDcp?.n50(LEGEND_CCT)?.let { n ->
                    doubleArrayOf(n[0].toDouble(), 1.0, n[2].toDouble())
                } ?: run {
                    val nRaw = mulVec3(cmAt(cm1, cm2, tags, LEGEND_CCT), XYZ_D50)
                    doubleArrayOf(nRaw[0] / nRaw[1], 1.0, nRaw[2] / nRaw[1])
                }
                doubleArrayOf(1.0 / nWb[0], 1.0 / nWb[1], 1.0 / nWb[2])
            }

            // ---- 线性解码（16bit，相机色彩空间，已应用 mul）----
            // 预览缓存：同一 URI + 同一白平衡 + 半分辨率，多个 DCP 风格共用一次解码。
            // 成片（cacheKey==null）不经过缓存，结果与未加缓存前逐字节相同。
            // 2026-12-01 改为 getOrDecode 同 key 单飞（持锁解码）：并发调用共享一次解码，
            // 杜绝「双线程同 key 各自解码→put 覆盖」的旧值泄漏/使用中释放；
            // 缓存内所有缓冲统一为 native 所有权（malloc），LRU 逐出时 nativeFreeLinear 释放合法。
            val cacheKey = if (previewCacheKey != null && half) {
                "$previewCacheKey|${mul.contentHashCode()}|$half"
            } else null
            val buf: ByteBuffer
            val ownedBuf: Boolean
            if (cacheKey != null) {
                buf = PreviewLinearCache.getOrDecode(cacheKey) {
                    decodeLinearDownsampled(dng, mul, half, fastPreview)
                } ?: return null
                ownedBuf = false
            } else {
                buf = decodeLinearDownsampled(dng, mul, half, fastPreview) ?: return null
                ownedBuf = true
            }
            try {
                val bb = buf.duplicate().order(ByteOrder.nativeOrder())
                val w = bb.getInt(0)
                val h = bb.getInt(4)
                if (w <= 0 || h <= 0) return null
                if (dumpPrefix != null) {
                    val b0 = buf.duplicate().order(ByteOrder.nativeOrder()); b0.rewind()
                    val arr = ByteArray(b0.remaining()); b0.get(arr)
                    java.io.File("${dumpPrefix}_buf.bin").writeBytes(arr)
                }

                val info = tags
                val ev100 = ev100(info)
                val lux = if (ev100 != 0.0) luxIndexFromEv(ev100) else 300.0
                // 调校表用场景色温（作者 cc_m9 的 k=info.cct）；桥接单独锁 D50
                val cct = sceneCct

                // ---- DCP 域桥接：源机相机 RGB → 17U 原生传感器空间 ----
                var dcpLut: FloatArray? = null
                var dcpLutN = 0
                if (useDcp) {
                    DiagLog.w(TAG, "DCP 诊断 model=「$dngModel」 f35=${"%.1f".format(f35)} " +
                            "cam=$cam src=${srcDcp?.model ?: "null"} dst=${dstDcp?.model ?: "null"}")
                    if (srcDcp != null && dstDcp != null) {
                        dcpLut = DcpBridge.buildChromaLut(srcDcp, dstDcp, LEGEND_CCT,
                            DcpBridge.DEFAULT_SIZE)
                        dcpLutN = DcpBridge.DEFAULT_SIZE
                        DiagLog.w(TAG, "DCP 桥接就绪「$dngModel」→ 17U/$cam")
                    } else {
                        DiagLog.w(TAG, "DCP 缺配置（src=${srcDcp != null} dst=${dstDcp != null}）")
                        // L-经典 必须有色准档案：缺源机 DCP 时明确「不支持」，
                        // 不静默降级成 17U 风味（否则用户以为 L-经典 就是这个味道）
                        if (sceneTarget) return null
                    }
                }

                val ae = M9Ae.meter(bb, w, h, lux, tag)
                val gain = ae.expShort * Math.pow(2.0, ev)
                // HDR 线性亮度：在 chain 之前从原始缓冲抽取（chain 只读，不改写缓冲）。
                // 只有不走 HDR 的链路才跳过——省一次全像素扫描（~1–2s）
                val luma = if (needLuma) RawToneMap.renderLinearLuma(buf, LUMA_MAX_DIM) else null

                // CC：M9 目标机只做 cam2srgb；17U 目标机走 CC_m9 / rel·cam2srgb
                val dcpDst = dstDcp
                val nativeSensor = dcpDst != null && dcpLut != null
                val m9Target = sceneTarget && nativeSensor
                val ccM9 = M9Tuning.ccMatrix(tag, ae.adrcGain, 0.0, lux, cct)
                val m = if (m9Target) {
                    // L-经典：DCP 已把像素映射到 M9 相机 RGB，这里只做 cam→线性 sRGB
                    // （不叠 17U 的 cc15，那是另一台相机的响应）
                    cam2SrgbOf(dcpDst!!)
                } else if (nativeSensor) {
                    // 作者 cc_m9(native_sensor=True)：输入已是 17U 相机 RGB，直接 CC_m9
                    mat3f(ccM9)
                } else {
                    // cam2srgb：diag(1/n) 施加后的相机空间 → 线性 sRGB
                    val srgb2cam = mul3(diagMul(mul, cmAt(cm1, cm2, tags, LEGEND_CCT)), SRGB_TO_XYZ)
                    for (i in 0 until 3) {
                        val s = srgb2cam[i][0] + srgb2cam[i][1] + srgb2cam[i][2]
                        for (j in 0 until 3) srgb2cam[i][j] /= s
                    }
                    val ccNormal = M9Tuning.ccMatrix(if (cam == "tele") "tele_normal" else "normal",
                        ae.adrcGain, 0.0, lux, cct)
                    DiagLog.w(TAG, "CC[${if (cam == "tele") "tele_normal" else "normal"}] " +
                            ccNormal.joinToString(",") { "%.4f".format(it) })
                    val rel = mul3(mat3f(ccM9), inv3(mat3f(ccNormal)))
                    mul3(rel, inv3(srgb2cam))
                }
                DiagLog.w(TAG, "CC[$tag] " + ccM9.joinToString(",") { "%.4f".format(it) })

                // L-经典 不参与 17U 的任何调校表：tdl 恒等、gamma 用 sRGB、cv 跳过
                val tdl = if (m9Target) Pair(FloatArray(24 * 16), FloatArray(24 * 16))
                    else M9Tuning.tdlTables(tag, ae.adrcGain, 0.0, lux, cct)
                val glut = if (m9Target) SRGB_GAMMA_LUT
                    else M9Tuning.gammaLut(tag, ae.adrcGain, 1.0, lux, cct)
                val cvp = if (m9Target) FloatArray(0)
                    else M9Tuning.cvParams(tag, ae.adrcGain, 1.0, 0.0, lux, cct)
                val gtm = if (m9Target) FloatArray(0)
                    else M9Tuning.tmcLut(ae.adrcGain, lux, 4096, tag)
                DiagLog.w(TAG, "cvp=" + cvp.joinToString(",") { "%.3f".format(it) })
                if (gtm.isNotEmpty()) {
                    DiagLog.w(TAG, "gtm min=%.4f max=%.4f mean=%.4f".format(
                        gtm.min(), gtm.max(), gtm.average().toFloat()))
                }
                if (dcpLut != null) {
                    var kMin = Float.MAX_VALUE
                    var kMax = -Float.MAX_VALUE
                    var ki = 2
                    while (ki < dcpLut.size) {
                        val k = dcpLut[ki]
                        if (k < kMin) kMin = k
                        if (k > kMax) kMax = k
                        ki += 3
                    }
                    DiagLog.w(TAG, "dcpLut k min=%.4f max=%.4f".format(kMin, kMax))
                }

                if (dumpPrefix != null) {
                    val js = org.json.JSONObject()
                        .put("w", w).put("h", h).put("gain", gain).put("lux", lux).put("cct", cct)
                        .put("tag", tag).put("cam", cam).put("adrc", ae.adrcGain).put("expShort", ae.expShort)
                        .put("dcpLutN", dcpLutN)
                    js.put("m", org.json.JSONArray(m.flatMap { it.toList() }))
                    js.put("gtm", org.json.JSONArray(gtm.toList()))
                    js.put("hue", org.json.JSONArray(tdl.first.toList()))
                    js.put("sat", org.json.JSONArray(tdl.second.toList()))
                    js.put("glut", org.json.JSONArray(glut.toList()))
                    js.put("cvp", org.json.JSONArray(cvp.toList()))
                    if (dcpLut != null) js.put("dcpLut", org.json.JSONArray(dcpLut!!.toList()))
                    java.io.File("${dumpPrefix}_params.json").writeText(js.toString())
                }
                val argb = chain(bb, w, h, gain, m, tdl.first, tdl.second, glut, cvp, gtm,
                    dcpLut, dcpLutN, simple = m9Target)

                // LeicaFilter 暗角按变焦倍率：tele 固定 4.0（连续光学段），其余 1.0
                val zoom = if (cam == "tele") 4.0 else 1.0
                DiagLog.w(TAG, "前段完成 ${w}x$h lux=${lux.toInt()} sceneCct=${sceneCct.toInt()} cct=${cct.toInt()} " +
                        "EV100=${"%.2f".format(ev100)} base=${ae.baseTarget} mid=${ae.midTarget} " +
                        "expShort=${"%.3f".format(ae.expShort)} adrc=${"%.3f".format(ae.adrcGain)} " +
                        "${System.currentTimeMillis() - t0}ms")
                Result(argb, w, h, lux, cct, zoom, ae, tags.string(DngTags.MAKE), tags.string(DngTags.MODEL), luma)
            } finally {
                if (ownedBuf) RawDecoder.nativeFreeLinear(buf)
            }
        } catch (t: Throwable) {
            DiagLog.e(TAG, "前段失败", t)
            null
        }
    }

    // ---- 逐块像素链 ----

    /** sRGB 标准编码曲线（L-经典/M9 用；17U 走 gamma152 查表）。 */
    private val SRGB_GAMMA_LUT: FloatArray = FloatArray(1024) { i ->
        val v = i.toFloat() / 1023f
        if (v <= 0.0031308f) 12.92f * v
        else (1.055 * Math.pow(v.toDouble(), 1.0 / 2.4) - 0.055).toFloat()
    }

    private fun chain(bb: ByteBuffer, w: Int, h: Int, gain: Double,
                      m: Array<DoubleArray>, hueTab: FloatArray, satTab: FloatArray,
                      glut: FloatArray, cvp: FloatArray, gtm: FloatArray,
                      lut: FloatArray?, lutN: Int, simple: Boolean = false): IntArray {
        val out = IntArray(w * h)
        val stride = w * 3 * 2
        val rows = Math.min(ROWS_PER_BLOCK, h)

        // 块处理：原 while 循环体逐字搬入（块内数组局部，块间无共享写，可安全并行）
        fun processBlock(y0: Int, y1: Int, first: Boolean) {
            val cnt = (y1 - y0) * w
            val cap = cnt
            val rp = FloatArray(cap)
            val gp = FloatArray(cap)
            val bp = FloatArray(cap)

            // 1) 读入 → DCP 桥接（可选）→ 曝光增益
            var p = 0
            val lutOut = FloatArray(3)
            for (y in y0 until y1) {
                var o = 8 + y * stride   // 前 8 字节是 w/h 头，像素从 offset 8 开始
                for (x in 0 until w) {
                    var rr = (bb.getShort(o).toInt() and 0xFFFF) / 65535f
                    var gg = (bb.getShort(o + 2).toInt() and 0xFFFF) / 65535f
                    var bv = (bb.getShort(o + 4).toInt() and 0xFFFF) / 65535f
                    if (lut != null) {
                        DcpBridge.applyChromaLut(lut, lutN, rr, gg, bv, lutOut)
                        rr = lutOut[0]
                        gg = lutOut[1]
                        bv = lutOut[2]
                    }
                    rp[p] = (rr * gain).toFloat()
                    gp[p] = (gg * gain).toFloat()
                    bp[p] = (bv * gain).toFloat()
                    p++
                    o += 6
                }
            }
            if (first) logStats("1read", rp, gp, bp, cnt)

            // 2) LTM：全局 GTM 曲线作为 Y 比例增益（simple/M9 跳过）
            if (!simple) {
                val gtmN = gtm.size
                for (i in 0 until cnt) {
                    val r = rp[i]; val g = gp[i]; val b = bp[i]
                    val yy = 0.299f * r + 0.587f * g + 0.114f * b
                    val yc = yy.coerceIn(0f, 1f)
                    val fc = yc * (gtmN - 1)
                    val i0 = Math.min(fc.toInt(), gtmN - 2)
                    val tf = fc - i0
                    val c = gtm[i0] + tf * (gtm[i0 + 1] - gtm[i0])
                    val gg = c / Math.max(yy, 1e-6f)
                    rp[i] = r * gg; gp[i] = g * gg; bp[i] = b * gg
                }
            }
            if (first) logStats("2gtm", rp, gp, bp, cnt)

            // 3) CC 矩阵（M = rel · cam2srgb，非负）
            for (i in 0 until cnt) {
                val r = rp[i]; val g = gp[i]; val b = bp[i]
                rp[i] = (m[0][0] * r + m[0][1] * g + m[0][2] * b).toFloat().coerceAtLeast(0f)
                gp[i] = (m[1][0] * r + m[1][1] * g + m[1][2] * b).toFloat().coerceAtLeast(0f)
                bp[i] = (m[2][0] * r + m[2][1] * g + m[2][2] * b).toFloat().coerceAtLeast(0f)
            }
            if (first) logStats("3cc", rp, gp, bp, cnt)

            // 4) tdl13：HSV 域的色相位移 + 饱和度增益
            for (i in 0 until cnt) {
                var r = rp[i]; var g = gp[i]; var b = bp[i]
                var mx = Math.max(r, Math.max(g, b))
                var mn = Math.min(r, Math.min(g, b))
                val scale = if (mx > 1e-6f) mx else 1e-6f
                var hh = 0f
                val d = mx - mn
                if (d > 1e-9f) {
                    hh = when {
                        mx == r -> 60f * (((g - b) / d) % 6f)
                        mx == g -> 60f * ((b - r) / d + 2f)
                        else -> 60f * ((r - g) / d + 4f)
                    }
                    if (hh < 0f) hh += 360f
                }
                val ss = d / scale

                val hi = hh / 15f
                val h0f = Math.floor(hi.toDouble()).toInt()
                var h0 = h0f % 24; if (h0 < 0) h0 += 24
                val h1 = (h0 + 1) % 24
                val fh = (hi - h0f).toFloat()
                val si = ss * 15f
                var s0 = Math.floor(si.toDouble()).toInt().coerceIn(0, 15)
                val s1 = (s0 + 1).coerceAtMost(15)
                val fs = (si - s0).coerceIn(0f, 1f)

                val hueShift = bil(hueTab, h0, h1, s0, s1, fh, fs)
                val satGain = bil(satTab, h0, h1, s0, s1, fh, fs)

                var hNew = (hh + hueShift) % 360f
                if (hNew < 0f) hNew += 360f
                val sNew = (ss * (1f + satGain)).coerceIn(0f, 1f)

                // HSV → RGB（V = scale）
                val c = sNew
                val hp = hNew / 60f
                val xx = c * (1f - Math.abs(hp % 2f - 1f))
                when (hp.toInt()) {
                    0 -> { r = c; g = xx; b = 0f }
                    1 -> { r = xx; g = c; b = 0f }
                    2 -> { r = 0f; g = c; b = xx }
                    3 -> { r = 0f; g = xx; b = c }
                    4 -> { r = xx; g = 0f; b = c }
                    else -> { r = c; g = 0f; b = xx }
                }
                val mm = 1f - c
                rp[i] = (r + mm) * scale
                gp[i] = (g + mm) * scale
                bp[i] = (b + mm) * scale
            }
            if (first) logStats("4tdl", rp, gp, bp, cnt)

            // 5) gamma152
            val gN = glut.size
            for (i in 0 until cnt) {
                rp[i] = lut1d(glut, gN, rp[i])
                gp[i] = lut1d(glut, gN, gp[i])
                bp[i] = lut1d(glut, gN, bp[i])
            }
            if (first) logStats("5gamma", rp, gp, bp, cnt)

            // 6) cv122 → BT.601 full 反变换（simple/M9 跳过：已是 sRGB）
            if (simple) {
                for (i in 0 until cnt) {
                    val ro = (rp[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                    val go = (gp[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                    val bo = (bp[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                    out[(y0 * w) + i] = (0xFF shl 24) or (ro shl 16) or (go shl 8) or bo
                }
            } else {
                for (i in 0 until cnt) {
                    val r = rp[i]; val g = gp[i]; val b = bp[i]
                    val yy = cvp[0] * r + cvp[1] * g + cvp[2] * b
                    val bg = b - g
                    val rg = r - g
                    val cbv = (bg + (if (bg >= 0f) cvp[6] else cvp[7]) * rg) * (if (bg + (if (bg >= 0f) cvp[6] else cvp[7]) * rg >= 0f) cvp[4] else cvp[5])
                    val crv = (rg + (if (rg >= 0f) cvp[10] else cvp[11]) * bg) * (if (rg + (if (rg >= 0f) cvp[10] else cvp[11]) * bg >= 0f) cvp[8] else cvp[9])
                    val rr = yy + 1.402f * crv
                    val gg = yy - 0.344136f * cbv - 0.714136f * crv
                    val bb2 = yy + 1.772f * cbv
                    val ro = (rr.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                    val go = (gg.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                    val bo = (bb2.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                    out[(y0 * w) + i] = (0xFF shl 24) or (ro shl 16) or (go shl 8) or bo
                }
            }
            if (first) {
                var rmn = 255; var rmx = 0
                var gmn = 255; var gmx = 0
                var bmn = 255; var bmx = 0
                for (i in 0 until cnt) {
                    val c = out[i]
                    val rv = (c shr 16) and 0xFF
                    val gv = (c shr 8) and 0xFF
                    val bv = c and 0xFF
                    if (rv < rmn) rmn = rv
                    if (rv > rmx) rmx = rv
                    if (gv < gmn) gmn = gv
                    if (gv > gmx) gmx = gv
                    if (bv < bmn) bmn = bv
                    if (bv > bmx) bmx = bv
                }
                DiagLog.w(TAG, "6cv R[$rmn,$rmx] G[$gmn,$gmx] B[$bmn,$bmx]")
            }
        }

        // ---- 多线程分块调度：4 核并行，像素处理 4–6s → 1.5–2.5s ----
        val nThreads = Math.min(4, Runtime.getRuntime().availableProcessors())
        if (nThreads <= 1 || h <= rows) {
            processBlock(0, h, true)
            return out
        }
        val blocks = ArrayList<Pair<Int, Int>>()
        var y0 = 0
        while (y0 < h) {
            blocks.add(Pair(y0, Math.min(y0 + rows, h)))
            y0 += rows
        }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(nThreads)
        try {
            val futures = blocks.mapIndexed { i, blk ->
                pool.submit { processBlock(blk.first, blk.second, i == 0) }
            }
            futures.forEach { it.get() }
        } finally {
            pool.shutdown()
        }
        return out
    }

    /**
     * 线性域 2x 盒降采样：w×h → w/2×h/2（奇数边丢末行/末列）。
     * 缓冲布局 = 8B 头(w,h int) + u16 RGB 交错（native 序）。
     * 用于 half_size 未生效的兜底：预览最终都缩到 1600px，2x 盒滤波观感无差，
     * chain/AE/后续整链像素量 ÷4。
     */
    /**
     * 线性解码 + half 兜底降采样（仅供 [PreviewLinearCache.getOrDecode] 的 decode lambda 与
     * 成片路径使用）。返回缓冲一律为 **native malloc 所有权**：
     * 进缓存（getOrDecode）后归缓存，未进缓存由调用方 nativeFreeLinear。
     *
     * half 兜底：部分机型/格式（15 Ultra tele 的 linear DNG）LibRaw half_size 不生效，
     * 解码仍回全分辨率 → 预览 chain/AE 全按 12.5MP 跑（实测比减半慢 ~4 倍）。
     * 这里在线性域做 2x 盒降采样（预览最终都缩到 1600px，观感无差），
     * 缓存也存降采样后的小缓冲（75MB→19MB/条）。
     * 降采样分配失败时保留全分辨率缓冲（nativeAllocLinear 不可用属极端场景）。
     *
     * @return null 仅表示解码失败；降采样失败不返回 null（回落原缓冲）
     */
    private fun decodeLinearDownsampled(dng: ByteArray, mul: DoubleArray,
                                        half: Boolean, fastPreview: Boolean): ByteBuffer? {
        val raw = RawDecoder.nativeDecodeLinear(dng, mul, half, fastPreview) ?: run {
            DiagLog.e(TAG, "线性解码失败", null)
            return null
        }
        if (half) {
            val bb0 = raw.duplicate().order(ByteOrder.nativeOrder())
            val w0 = bb0.getInt(0)
            val h0 = bb0.getInt(4)
            if (w0 > 2400 && h0 > 1800) {
                val small = downsampleLinear2x(raw, w0, h0)
                if (small != null) {
                    RawDecoder.nativeFreeLinear(raw)
                    DiagLog.i(TAG, "half 兜底降采样 ${w0}x$h0 -> ${w0 / 2}x${h0 / 2}")
                    return small
                }
                DiagLog.w(TAG, "half 兜底降采样分配失败，保留全分辨率缓冲")
            }
        }
        return raw
    }

    private fun downsampleLinear2x(src: ByteBuffer, w: Int, h: Int): ByteBuffer? {
        val ow = w / 2
        val oh = h / 2
        // 必须走 native malloc（nativeAllocLinear），与 nativeFreeLinear 同一所有权体系——
        // allocateDirect 的内存归 Java GC 管，进 PreviewLinearCache 后被逐出时
        // nativeFreeLinear 对它 free() = 非法释放（SIGABRT，2026-12-01 修复）
        val out = RawDecoder.nativeAllocLinear(8 + ow * oh * 3 * 2)
            ?.order(ByteOrder.nativeOrder()) ?: return null
        out.putInt(0, ow)
        out.putInt(4, oh)
        val s = src.duplicate().order(ByteOrder.nativeOrder())
        s.position(8)
        val sb = s.asShortBuffer()
        val rowA = ShortArray(w * 3)
        val rowB = ShortArray(w * 3)
        for (oy in 0 until oh) {
            sb.get(rowA)
            sb.get(rowB)
            var o = 8 + oy * ow * 3 * 2
            for (ox in 0 until ow) {
                val i0 = ox * 6
                for (c in 0 until 3) {
                    val v = ((rowA[i0 + c].toInt() and 0xFFFF) +
                            (rowA[i0 + c + 3].toInt() and 0xFFFF) +
                            (rowB[i0 + c].toInt() and 0xFFFF) +
                            (rowB[i0 + c + 3].toInt() and 0xFFFF) + 2) / 4
                    out.putShort(o, v.toShort())
                    o += 2
                }
            }
        }
        return out
    }

    /**
     * 灰色世界白平衡：按场景 R/G/B 中位数中性化（AsShotNeutral 缺失/为 1 时用）。
     * 采样约 10 万像素取三通道中位数，mul = [G/R, 1, G/B]。
     */
    private fun grayWorldMul(bb: ByteBuffer, w: Int, h: Int): DoubleArray {
        val total = w * h
        if (total <= 0) return doubleArrayOf(1.0, 1.0, 1.0)
        val sample = Math.max(1, total / 100000)
        val cap = total / sample + 1
        val r = FloatArray(cap)
        val g = FloatArray(cap)
        val b = FloatArray(cap)
        var n = 0
        var idx = 0
        val stride = w * 6
        for (y in 0 until h) {
            var o = 8 + y * stride
            for (x in 0 until w) {
                if (idx % sample == 0 && n < cap) {
                    r[n] = (bb.getShort(o).toInt() and 0xFFFF).toFloat()
                    g[n] = (bb.getShort(o + 2).toInt() and 0xFFFF).toFloat()
                    b[n] = (bb.getShort(o + 4).toInt() and 0xFFFF).toFloat()
                    n++
                }
                o += 6
                idx++
            }
        }
        if (n == 0) return doubleArrayOf(1.0, 1.0, 1.0)
        r.sort(0, n)
        g.sort(0, n)
        b.sort(0, n)
        val m = n / 2
        val rv = r[m]
        val gv = g[m]
        val bv = b[m]
        if (gv <= 1f) return doubleArrayOf(1.0, 1.0, 1.0)
        return doubleArrayOf((gv / rv).toDouble(), 1.0, (gv / bv).toDouble())
    }

    /** 诊断：统计一个块内 R/G/B 的 min/max，定位数据流在哪一步被压死。 */
    private fun logStats(stage: String, r: FloatArray, g: FloatArray, b: FloatArray, n: Int) {
        var rmn = Float.MAX_VALUE; var rmx = -Float.MAX_VALUE
        var gmn = Float.MAX_VALUE; var gmx = -Float.MAX_VALUE
        var bmn = Float.MAX_VALUE; var bmx = -Float.MAX_VALUE
        for (i in 0 until n) {
            val rv = r[i]; val gv = g[i]; val bv = b[i]
            if (rv < rmn) rmn = rv
            if (rv > rmx) rmx = rv
            if (gv < gmn) gmn = gv
            if (gv > gmx) gmx = gv
            if (bv < bmn) bmn = bv
            if (bv > bmx) bmx = bv
        }
        DiagLog.w(TAG, "$stage R[%.3f,%.3f] G[%.3f,%.3f] B[%.3f,%.3f]".format(
            rmn, rmx, gmn, gmx, bmn, bmx))
    }

    private fun lut1d(lut: FloatArray, n: Int, v: Float): Float {
        val x = (v.coerceIn(0f, 1f) * (n - 1))
        val i0 = Math.min(x.toInt(), n - 2)
        val t = x - i0
        return lut[i0] + t * (lut[i0 + 1] - lut[i0])
    }

    private fun bil(t: FloatArray, h0: Int, h1: Int, s0: Int, s1: Int, fh: Float, fs: Float): Float {
        val a = t[h0 * 16 + s0]; val b = t[h0 * 16 + s1]
        val c = t[h1 * 16 + s0]; val d = t[h1 * 16 + s1]
        return (1 - fh) * ((1 - fs) * a + fs * b) + fh * ((1 - fs) * c + fs * d)
    }

    // ---- DNG 色彩模型 ----

    private fun mat3(v: DoubleArray?): Array<DoubleArray>? {
        if (v == null || v.size < 9) return null
        return arrayOf(
            doubleArrayOf(v[0], v[1], v[2]),
            doubleArrayOf(v[3], v[4], v[5]),
            doubleArrayOf(v[6], v[7], v[8])
        )
    }

    private fun mat3f(v: FloatArray): Array<DoubleArray> = arrayOf(
        doubleArrayOf(v[0].toDouble(), v[1].toDouble(), v[2].toDouble()),
        doubleArrayOf(v[3].toDouble(), v[4].toDouble(), v[5].toDouble()),
        doubleArrayOf(v[6].toDouble(), v[7].toDouble(), v[8].toDouble())
    )

    /** 矩阵 × 列向量。 */
    private fun mulVec3(m: Array<DoubleArray>, v: DoubleArray): DoubleArray =
        doubleArrayOf(
            m[0][0] * v[0] + m[0][1] * v[1] + m[0][2] * v[2],
            m[1][0] * v[0] + m[1][1] * v[1] + m[1][2] * v[2],
            m[2][0] * v[0] + m[2][1] * v[1] + m[2][2] * v[2]
        )

    /** Bradford D65 → D50（sRGB 的 D65 白要转到 DCP 的 D50 参考白，否则中性点偏移、G 被压）。 */
    private val D65_TO_D50: Array<DoubleArray> = arrayOf(
        doubleArrayOf(1.0478112, 0.0228866, -0.0501270),
        doubleArrayOf(0.0295424, 0.9904844, -0.0170491),
        doubleArrayOf(-0.0092345, 0.0150436, 0.7521316),
    )

    /** 目标机 DCP 的「相机 RGB → 线性 sRGB」矩阵（L-经典用，不掺任何调校表）。 */
    private fun cam2SrgbOf(dst: DcpProfile): Array<DoubleArray> {
        val cm = dst.colorMatrix(LEGEND_CCT)
        // 输入 lin 已在解码阶段做过白平衡（user_mul），这里不能再乘 diag(1/n50)，
        // 否则是二次白平衡（B 被平方放大 → 偏紫/偏绿来回翻）
        val s2c = mul3(mat3f(cm), mul3(D65_TO_D50, SRGB_TO_XYZ))
        for (i in 0 until 3) {
            val s = s2c[i][0] + s2c[i][1] + s2c[i][2]
            if (s > 1e-12) for (j in 0 until 3) s2c[i][j] /= s
        }
        return inv3(s2c)
    }

    private fun cmAt(cm1: Array<DoubleArray>, cm2: Array<DoubleArray>?, tags: DngTags, cct: Double): Array<DoubleArray> {
        if (cm2 == null) return cm1
        val t1 = ILLUM_CCT[tags.value(DngTags.CALIB_ILLUM1, 21.0).toInt()] ?: 6504.0
        val t2 = ILLUM_CCT[tags.value(DngTags.CALIB_ILLUM2, 17.0).toInt()] ?: 2856.0
        val w = if (t1 != t2) ((1 / cct - 1 / t2) / (1 / t1 - 1 / t2)).coerceIn(0.0, 1.0) else 1.0
        val out = Array(3) { DoubleArray(3) }
        for (i in 0 until 3) for (j in 0 until 3) out[i][j] = w * cm1[i][j] + (1 - w) * cm2[i][j]
        return out
    }

    private fun solveCct(cm1: Array<DoubleArray>, cm2: Array<DoubleArray>?, tags: DngTags, neutral: DoubleArray): Double {
        if (cm2 == null) return 5000.0
        val t1 = ILLUM_CCT[tags.value(DngTags.CALIB_ILLUM1, 21.0).toInt()] ?: 6504.0
        val t2 = ILLUM_CCT[tags.value(DngTags.CALIB_ILLUM2, 17.0).toInt()] ?: 2856.0
        var cct = 5000.0
        for (iter in 0 until 30) {
            val w = if (t1 != t2) ((1 / cct - 1 / t2) / (1 / t1 - 1 / t2)).coerceIn(0.0, 1.0) else 1.0
            val cm = Array(3) { i -> DoubleArray(3) { j -> w * cm1[i][j] + (1 - w) * cm2[i][j] } }
            val xyz = solve3(cm, neutral) ?: return cct
            val s = xyz[0] + xyz[1] + xyz[2]
            if (s <= 1e-12) return cct
            val nx = xyz[0] / s
            val ny = xyz[1] / s
            val den = 0.1858 - ny
            if (Math.abs(den) < 1e-9) return cct
            val q = (nx - 0.3320) / den
            val newCct = 449 * q * q * q + 3525 * q * q + 6823.3 * q + 5520.33
            if (Math.abs(newCct - cct) < 1) return newCct
            cct = newCct.coerceIn(1500.0, 20000.0)
        }
        return cct
    }

    private fun ev100(tags: DngTags): Double {
        val et = tags.value(DngTags.EXPOSURE_TIME, 0.0)
        val fn = tags.value(DngTags.FNUMBER, 0.0)
        val iso = tags.value(DngTags.ISO, 0.0)
        if (et <= 0 || fn <= 0 || iso <= 0) return 0.0
        return Math.log(fn * fn / et) / Math.log(2.0) - Math.log(iso / 100.0) / Math.log(2.0)
    }

    /** Qualcomm lux index（+1 档 ≈ 1.03× 曝光），锚点 EV100 13 → 170。 */
    fun luxIndexFromEv(ev100: Double): Double = (474.9 - 23.45 * ev100).coerceIn(0.0, 999.0)

    // ---- 3x3 线性代数 ----

    private fun mul3(a: Array<DoubleArray>, b: Array<DoubleArray>): Array<DoubleArray> {
        val o = Array(3) { DoubleArray(3) }
        for (i in 0 until 3) for (j in 0 until 3) {
            var s = 0.0
            for (k in 0 until 3) s += a[i][k] * b[k][j]
            o[i][j] = s
        }
        return o
    }

    private fun diagMul(d: DoubleArray, m: Array<DoubleArray>): Array<DoubleArray> =
        Array(3) { i -> DoubleArray(3) { j -> d[i] * m[i][j] } }

    private fun inv3(m: Array<DoubleArray>): Array<DoubleArray> {
        val det = m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1]) -
                m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0]) +
                m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0])
        if (Math.abs(det) < 1e-12) return m
        val id = 1.0 / det
        return arrayOf(
            doubleArrayOf(
                (m[1][1] * m[2][2] - m[1][2] * m[2][1]) * id,
                (m[0][2] * m[2][1] - m[0][1] * m[2][2]) * id,
                (m[0][1] * m[1][2] - m[0][2] * m[1][1]) * id
            ),
            doubleArrayOf(
                (m[1][2] * m[2][0] - m[1][0] * m[2][2]) * id,
                (m[0][0] * m[2][2] - m[0][2] * m[2][0]) * id,
                (m[0][2] * m[1][0] - m[0][0] * m[1][2]) * id
            ),
            doubleArrayOf(
                (m[1][0] * m[2][1] - m[1][1] * m[2][0]) * id,
                (m[0][1] * m[2][0] - m[0][0] * m[2][1]) * id,
                (m[0][0] * m[1][1] - m[0][1] * m[1][0]) * id
            )
        )
    }

    /** 解 3x3 线性方程组 m·x = v（np.linalg.solve 等价）。 */
    private fun solve3(m: Array<DoubleArray>, v: DoubleArray): DoubleArray? {
        val a = Array(3) { i -> doubleArrayOf(m[i][0], m[i][1], m[i][2], v[i]) }
        for (c in 0 until 3) {
            var piv = c
            for (r in c + 1 until 3) if (Math.abs(a[r][c]) > Math.abs(a[piv][c])) piv = r
            if (Math.abs(a[piv][c]) < 1e-12) return null
            val tmp = a[c]; a[c] = a[piv]; a[piv] = tmp
            for (r in c + 1 until 3) {
                val f = a[r][c] / a[c][c]
                for (k in c until 4) a[r][k] -= f * a[c][k]
            }
        }
        val x = DoubleArray(3)
        for (r in 2 downTo 0) {
            var s = a[r][3]
            for (k in r + 1 until 3) s -= a[r][k] * x[k]
            x[r] = s / a[r][r]
        }
        return x
    }
}
