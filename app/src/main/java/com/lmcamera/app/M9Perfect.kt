package com.lmcamera.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.codex.lmapp.LegendaryPostProcessor
import com.codex.lmapp.MadridLegendary
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 「完美档」两条路径：
 *
 * 1) [runFull]（RAW 完整管线，二期）——OffLineM9 全链：
 *    DNG → 前段（AE 重测光 → TMC/CC/tdl13/gamma152/cv122）→ StyleTrans high → 真 ColorFix
 *    → LeicaFilter（lux×CCT 四角 LUT + CvStyle 暗角）→ JPEG95 + EXIF。
 * 2) [run]（JPEG 后段，一期）——StyleTrans high + 真 ColorFix + 暖调 LUT。
 *
 * 几何协议与网络前后处理逐行对齐 `m9/styletrans.py`：
 *   竖图转横 → fit 4096x3072 → 中心 pad(镜像) 到最小 4:3 画布 → 缩 1024x768 → pad48
 *   → net(rgb 1x3x864x1120 + mask 全 0) → 裁 1024x768 → 放大回画布
 *   → ColorFix 544 分块(step 512, 中心 512 保留, margin 16; 输入 6ch = [styled(3), orig(3)])
 *   → 裁回 → 缩回原尺寸 → 转回竖图。
 */
object M9Perfect {

    private const val TAG = "M9PERFECT"
    private const val MODEL_COLORFIX = "m9fb_colorfix.onnx"

    private const val W4K = 4096
    private const val H4K = 3072
    private const val NW = 1024
    private const val NH = 768
    private const val PAD = 48

    // ColorFix 分块协议（与 m9/styletrans.py 完全一致）
    private const val TILE = 544
    private const val STEP = 512
    private const val MARGIN = 16
    private const val BATCH = 2

    @Volatile private var cfSession: OrtSession? = null

    // ---------------------------------------------------------------- 二期：RAW 完整管线

    /**
     * 完整 OffLineM9 管线（RAW 输入）。
     *
     * @param dng       原始 DNG 字节（线性域取数与 AE 重测光用）
     * @param exifFrom  输出 EXIF 模板（通常是导入时归一后的 JPEG 字节）
     * @return 处理后 JPEG；任何失败返回 null（调用方回落到一期后段或提示失败）
     */
    fun runFull(app: Context, dng: ByteArray, exifFrom: ByteArray,
                onProgress: ((Int) -> Unit)? = null,
                camera: String = "auto", useDcp: Boolean = true): ByteArray? {
        return try {
            val t0 = System.currentTimeMillis()
            onProgress?.invoke(3)

            val fe = M9Frontend.b2y(app, dng, camera = camera, useDcp = useDcp) ?: run {
                DiagLog.w(TAG, "前段不可用，回落一期后段")
                return null
            }
            onProgress?.invoke(38)

            // 后段输入用「相机直出 sRGB」：M9 前段输出是准确的中性渲染（蓝调场景偏冷紫），
            // 与 StyleTrans 的输入域（17U 相机直出）不一致，硬接会把画面推成冷紫。
            // 前段只保留 lux/cct/zoom 供 LeicaFilter 使用。
            val direct = RawDecoder.nativeDecodeWithThr(dng, SettingsStore.rawThr(app))
            direct?.let { a ->
                if (a.size > 3) {
                    val w0 = a[0]; val h0 = a[1]; val total = w0 * h0
                    val step = Math.max(1, total / 50000)
                    var r = 0L; var g = 0L; var b = 0L; var n = 0L
                    var i = 0
                    while (i < total) {
                        val c = a[2 + i]
                        r += ((c shr 16) and 0xFF).toLong()
                        g += ((c shr 8) and 0xFF).toLong()
                        b += (c and 0xFF).toLong()
                        n++
                        i += step
                    }
                    if (n > 0) DiagLog.w(TAG, "direct ${w0}x$h0 均值 R=${r / n} G=${g / n} B=${b / n}")
                }
            }
            val src = if (direct != null && direct.size >= 3 && direct[0] > 0 && direct[1] > 0) {
                Bitmap.createBitmap(direct, 2, direct[0], direct[0], direct[1],
                    Bitmap.Config.ARGB_8888)
            } else {
                Bitmap.createBitmap(fe.argb, fe.w, fe.h, Bitmap.Config.ARGB_8888)
            }
            val styled = styledFixed(app, src, 38, 60, 92, onProgress) ?: return null

            // 暖调 LUT（与 JPG 后段一致）
            val warmed = LegendaryPostProcessor.applyWarmLutBitmapBin(
                app, styled, "lm_filter_param_m9_snapshot.bin",
                0.6f, -0.95f, 0.3f) ?: styled
            if (warmed !== styled) styled.recycle()

            // 与 JPG 后段对齐：只做暖调，不做 LeicaFilter。
            // （LeicaFilter 的暗角随 zoom 放大，tele 下会把整幅压成深蓝，且 JPG 路径从未用它。）
            onProgress?.invoke(93)
            val outBmp = warmed

            val encoded = JpegEnc.encode(outBmp)
            outBmp.recycle()
            val out = MadridLegendary.copyExif(exifFrom, encoded)
            onProgress?.invoke(100)
            DiagLog.w(TAG, "完整管线完成 ${fe.w}x${fe.h} ${out.size}B, " +
                    "${System.currentTimeMillis() - t0}ms")
            out
        } catch (t: Throwable) {
            DiagLog.e(TAG, "完整管线失败", t)
            null
        }
    }

    // ---------------------------------------------------------------- 一期：JPEG 后段

    /**
     * 后段管线（JPEG 输入）：StyleTrans high → 真 ColorFix → 暖调 LUT(LeicaFilter snapshot bin)。
     *
     * @param warmBin 暖调 LUT bin 资产名（M9/M9P 用 m9 snapshot，M10R 用 m10r snapshot）
     * @param onProgress 阶段式进度 0..100
     */
    fun run(
        app: Context,
        jpeg: ByteArray,
        denoise: Float = 0.6f,
        ev: Float = -0.95f,
        warmth: Float = 0.3f,
        warmBin: String = "lm_filter_param_m9_snapshot.bin",
        onProgress: ((Int) -> Unit)? = null,
    ): ByteArray? {
        return try {
            val t0 = System.currentTimeMillis()
            onProgress?.invoke(3)

            val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
            val styled = styledFixed(app, src, 10, 50, 94, onProgress) ?: return null

            // ---- 暖调 LUT（Bitmap 直入直出，无 JPEG 中间代）----
            val warmed = LegendaryPostProcessor.applyWarmLutBitmapBin(
                app, styled, warmBin, denoise, ev, warmth)
            val outBmp = warmed ?: styled
            val encoded = JpegEnc.encode(outBmp)
            if (outBmp !== styled) styled.recycle()
            outBmp.recycle()
            val out = MadridLegendary.copyExif(jpeg, encoded)
            onProgress?.invoke(100)

            DiagLog.w(TAG, "完美档完成 ${out.size}B, ${System.currentTimeMillis() - t0}ms")
            out
        } catch (t: Throwable) {
            DiagLog.e(TAG, "完美档失败", t)
            null
        }
    }

    // ---------------------------------------------------------------- 共用：StyleTrans + 真 ColorFix

    /**
     * styled（StyleTrans 1024×768）+ 真 ColorFix 全分辨率。输入任意尺寸 Bitmap（原样，内部摆正），
     * 返回**已摆正、未暖调**的同尺寸 ARGB Bitmap。失败返回 null。
     *
     * @param pNet 网络前进度、pDone 网络后（ColorFix 起点）、pEnd 完成前
     */
    internal fun styledFixed(app: Context, src: Bitmap, pNet: Int, pDone: Int, pEnd: Int,
                            onProgress: ((Int) -> Unit)?): Bitmap? {
        val st = M9OrtFallback.styletransSession(app) ?: return null
        val cf = colorfixSession(app) ?: return null
        val env = OrtEnvironment.getEnvironment()

        val portrait = src.height > src.width
        val landscape = if (portrait) M9OrtFallback.rotate(src, -90f) else src
        if (landscape !== src) src.recycle()

        // fit 4096x3072（只缩不放大）→ 最小 4:3 画布 → 中心 pad 镜像
        val fitted = M9OrtFallback.fit(landscape)
        if (fitted !== landscape) landscape.recycle()
        val fw = fitted.width
        val fh = fitted.height
        val canvas = M9OrtFallback.canvasOf(fw, fh)
        val cw = canvas[0]
        val ch = canvas[1]
        val big = M9OrtFallback.padMirror(fitted, cw, ch)
        if (big !== fitted) fitted.recycle()
        val left = (cw - fw) / 2
        val top = (ch - fh) / 2

        // ---- StyleTrans 网络（1024x768 + pad48）----
        val small = Bitmap.createScaledBitmap(big, NW, NH, true)
        val rgbp = M9OrtFallback.padMirror(small, NW + PAD * 2, NH + PAD * 2)
        small.recycle()
        val inW = NW + PAD * 2
        val inH = NH + PAD * 2
        val inPx = IntArray(inW * inH)
        rgbp.getPixels(inPx, 0, inW, 0, 0, inW, inH)
        rgbp.recycle()
        onProgress?.invoke(pNet)

        val plane = inW * inH
        val rgbFb = ByteBuffer.allocateDirect(4 * plane * 3)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        val rowBuf = FloatArray(plane)
        for (c in 0 until 3) {
            var p = 0
            for (y in 0 until inH) {
                val row = y * inW
                for (x in 0 until inW) {
                    val px = inPx[row + x]
                    rowBuf[p++] = (((px shr (16 - c * 8)) and 0xFF) - 128) / 127.5f
                }
            }
            rgbFb.put(rowBuf)
        }
        rgbFb.rewind()
        inPx.fill(0)
        val maskFb = ByteBuffer.allocateDirect(4 * plane)
            .order(ByteOrder.nativeOrder()).asFloatBuffer() // mask 全 0（humanseg 不移植）

        // StyleTrans 单次 501 GFLOP，是完美档里最贵的一步：先试 GPU，失败或判负走 ORT。
        // 与降级链共用同一份模型与同一份标定结论（GpuNet 按 model.id 存判定）。
        var stGpuOut: FloatArray? = null
        val stUseGpu = GpuNet.isEnabled(app) &&
                GpuNet.prepare(app, GpuNet.Model.STYLETRANS,
                    arrayOf(intArrayOf(3, inH, inW), intArrayOf(1, inH, inW)))
        if (stUseGpu) {
            rgbFb.rewind()
            maskFb.rewind()
            val tg = System.currentTimeMillis()
            stGpuOut = GpuNet.run(GpuNet.Model.STYLETRANS, arrayOf(rgbFb, maskFb),
                intArrayOf(3, 1), intArrayOf(inH, inH), intArrayOf(inW, inW))
            val gpuMs = System.currentTimeMillis() - tg
            if (stGpuOut != null && GpuNet.needsProbe(app, GpuNet.Model.STYLETRANS)) {
                val tc = System.currentTimeMillis()
                val cpuOut = runCatching {
                    M9OrtFallback.runOrtStyletrans(st, env, rgbFb, maskFb, inH, inW)
                }.getOrNull()
                val cpuMs = System.currentTimeMillis() - tc
                if (cpuOut != null &&
                        !GpuNet.reportProbe(app, GpuNet.Model.STYLETRANS, gpuMs, cpuMs)) {
                    stGpuOut = cpuOut     // 判负：用刚算出的 CPU 结果
                }
            }
            if (stGpuOut == null) DiagLog.w(TAG, "styletrans 走 CPU 兜底：${GpuNet.lastError}")
        }
        val stOut: java.nio.FloatBuffer = stGpuOut?.let { java.nio.FloatBuffer.wrap(it) }
            ?: java.nio.FloatBuffer.wrap(
                M9OrtFallback.runOrtStyletrans(st, env, rgbFb, maskFb, inH, inW)
                    ?: return null)

        // stPx：与后段全分辨率合成的 outPx 区分开，避免同名冲突
        val stPx = IntArray(NW * NH)
        for (y in 0 until NH) {
            var o = y * NW
            val iR = (PAD + y) * inW + PAD
            val iG = plane + (PAD + y) * inW + PAD
            val iB = plane * 2 + (PAD + y) * inW + PAD
            for (x in 0 until NW) {
                val r = (stOut.get(iR + x) * 127.5f + 128f).toInt().coerceIn(0, 255)
                val g = (stOut.get(iG + x) * 127.5f + 128f).toInt().coerceIn(0, 255)
                val b = (stOut.get(iB + x) * 127.5f + 128f).toInt().coerceIn(0, 255)
                stPx[o + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val styledBmp = Bitmap.createBitmap(NW, NH, Bitmap.Config.ARGB_8888)
        styledBmp.setPixels(stPx, 0, NW, 0, 0, NW, NH)
        onProgress?.invoke(pDone)

        // ---- 放大回画布，取像素数组（Bitmap 与数组不同时驻留，降峰值）----
        val styledUp = Bitmap.createScaledBitmap(styledBmp, cw, ch, true)
        styledBmp.recycle()
        val styledPx = IntArray(cw * ch)
        styledUp.getPixels(styledPx, 0, cw, 0, 0, cw, ch)
        styledUp.recycle()
        val bigPx = IntArray(cw * ch)
        big.getPixels(bigPx, 0, cw, 0, 0, cw, ch)
        big.recycle()

        // ---- 真 ColorFix（544 分块）----
        val fixed = colorfix(app, env, cf, bigPx, cw, ch, styledPx, pDone, pEnd, onProgress)
        bigPx.fill(0)
        styledPx.fill(0)

        // ---- 裁回 fitted 窗口 → 缩回原尺寸 → 转回竖图 ----
        val outPx = IntArray(fw * fh)
        for (y in 0 until fh) {
            System.arraycopy(fixed, (top + y) * cw + left, outPx, y * fw, fw)
        }
        fixed.fill(0)
        var crop = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        crop.setPixels(outPx, 0, fw, 0, 0, fw, fh)
        outPx.fill(0)
        if (fw != landscape.width || fh != landscape.height) {
            val back = Bitmap.createScaledBitmap(crop, landscape.width, landscape.height, true)
            crop.recycle()
            crop = back
        }
        landscape.recycle()

        val finalBmp = if (portrait) M9OrtFallback.rotateMutable(crop, 90f) else crop
        if (finalBmp !== crop) crop.recycle()
        return finalBmp
    }

    /**
     * ColorFix：544 分块 U-Net，输入 6 通道 [styled(3), orig(3)]，值域 [-1,1]，输出同尺寸 [-1,1]；
     * step 512 / 中心 512 保留 / margin 16。与 m9/styletrans.py 一致。
     */
    private fun colorfix(
        app: Context,
        env: OrtEnvironment,
        sess: OrtSession,
        origPx: IntArray,
        w: Int,
        h: Int,
        styledPx: IntArray,
        pFrom: Int,
        pTo: Int,
        onProgress: ((Int) -> Unit)?,
    ): IntArray {
        val out = IntArray(w * h)

        var nx = 0
        var ny = 0
        var y = 0
        while (y < h) { ny++; y += STEP }
        var x = 0
        while (x < w) { nx++; x += STEP }
        val count = nx * ny
        val ty = IntArray(count); val tx = IntArray(count)
        val tys = IntArray(count); val txs = IntArray(count)
        val tth = IntArray(count); val ttw = IntArray(count)
        // 中心保留窗口（对应 styletrans.py 的 places）：min(STEP, H-y) / min(STEP, W-x)，供读回阶段使用
        val tkh = IntArray(count); val tkw = IntArray(count)
        var k = 0
        y = 0
        while (y < h) {
            x = 0
            while (x < w) {
                ty[k] = y; tx[k] = x
                tys[k] = Math.max(y - MARGIN, 0)
                txs[k] = Math.max(x - MARGIN, 0)
                tth[k] = Math.min(y + STEP + MARGIN, h) - tys[k]
                ttw[k] = Math.min(x + STEP + MARGIN, w) - txs[k]
                tkh[k] = Math.min(STEP, h - y)
                tkw[k] = Math.min(STEP, w - x)
                k++
                x += STEP
            }
            y += STEP
        }

        val tilePlane = TILE * TILE
        val buf = ByteBuffer.allocateDirect(4 * BATCH * 6 * tilePlane)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()

        // GPU 通道（设置页开关，默认开）：一次一块（batch=1），失败该块回落 ORT。
        // var：首次标定判负后，本张图剩下的块立即改走 CPU。
        var useGpu = GpuNet.isEnabled(app) &&
                GpuNet.prepare(app, GpuNet.Model.COLORFIX, arrayOf(intArrayOf(6, TILE, TILE)))
        val tAll = System.currentTimeMillis()
        var gpuTiles = 0
        var cpuTiles = 0
        var fallbackLogged = false

        var start = 0
        var done = 0
        val span = Math.max(1, pTo - pFrom)
        while (start < count) {
            val n = if (useGpu) 1 else Math.min(BATCH, count - start)
            for (i in 0 until n) {
                val j = start + i
                val oy = MARGIN - (ty[j] - tys[j])
                val ox = MARGIN - (tx[j] - txs[j])
                val th = tth[j]
                val tw = ttw[j]
                val sy = tys[j]
                val sx = txs[j]
                val base = i * 6 * tilePlane
                for (row in 0 until th) {
                    val srow = (sy + row) * w + sx
                    val drow = base + (oy + row) * TILE + ox
                    for (col in 0 until tw) {
                        val sp = styledPx[srow + col]
                        val op = origPx[srow + col]
                        val d = drow + col
                        buf.put(d, (((sp shr 16) and 0xFF) - 128) / 127.5f)
                        buf.put(d + tilePlane, (((sp shr 8) and 0xFF) - 128) / 127.5f)
                        buf.put(d + 2 * tilePlane, ((sp and 0xFF) - 128) / 127.5f)
                        buf.put(d + 3 * tilePlane, (((op shr 16) and 0xFF) - 128) / 127.5f)
                        buf.put(d + 4 * tilePlane, (((op shr 8) and 0xFF) - 128) / 127.5f)
                        buf.put(d + 5 * tilePlane, ((op and 0xFF) - 128) / 127.5f)
                    }
                }
            }

            // 先试 GPU，失败或判负回落 ORT（同一份输入缓冲，零额外拷贝）
            var gpuOut: FloatArray? = null
            if (useGpu) {
                buf.rewind()
                val tg = System.currentTimeMillis()
                gpuOut = GpuNet.run(GpuNet.Model.COLORFIX, arrayOf(buf),
                    intArrayOf(6), intArrayOf(TILE), intArrayOf(TILE))
                val gpuMs = System.currentTimeMillis() - tg
                if (gpuOut != null) {
                    gpuTiles++
                    // 本机首次使用：同块再跑一次 CPU，判掉「能跑但更慢」的机型
                    if (GpuNet.needsProbe(app, GpuNet.Model.COLORFIX)) {
                        val tc = System.currentTimeMillis()
                        // 标定只是锦上添花，它自身任何异常都不能连累导出
                        val cpuOut = runCatching { ortColorfix(env, sess, buf, n) }.getOrNull()
                        val cpuMs = System.currentTimeMillis() - tc
                        if (cpuOut != null &&
                                !GpuNet.reportProbe(app, GpuNet.Model.COLORFIX, gpuMs, cpuMs)) {
                            gpuOut = cpuOut     // 判负：直接用刚算出的 CPU 结果，不白算
                            cpuTiles++
                            useGpu = false      // 本张图剩下的块不必再试 GPU
                        }
                    }
                } else {
                    if (!fallbackLogged) {
                        fallbackLogged = true
                        DiagLog.w(TAG, "colorfix 走 CPU 兜底：${GpuNet.lastError}")
                    }
                    cpuTiles++
                }
            } else {
                cpuTiles++
            }
            // ORT 也失败时按原语义抛异常（上层报"完美档失败"），不交半成品出去
            val ob: FloatArray = gpuOut ?: (ortColorfix(env, sess, buf, n)
                ?: error("colorfix 推理失败"))
            for (i in 0 until n) {
                val j = start + i
                // 读回尺寸必须用中心保留窗口：tth/ttw 含 16px margin 外扩，
                // 内部片（tys/txs 已内缩 16）会多读 16 行/列，越过 544x544 平面导致越界
                val th = tkh[j]
                val tw = tkw[j]
                val base = i * 3 * tilePlane
                for (row in 0 until th) {
                    val drow = (ty[j] + row) * w + tx[j]
                    val srow = base + (MARGIN + row) * TILE + MARGIN
                    for (col in 0 until tw) {
                        val si = srow + col
                        val r = (ob[si] * 127.5f + 128f).toInt().coerceIn(0, 255)
                        val g = (ob[si + tilePlane] * 127.5f + 128f).toInt().coerceIn(0, 255)
                        val b = (ob[si + 2 * tilePlane] * 127.5f + 128f).toInt().coerceIn(0, 255)
                        out[drow + col] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
            }
            start += n
            done += n
            onProgress?.invoke(pFrom + done * span / count)
        }
        // 每次处理只留一行汇总（长按日志可见），逐块打点会把诊断环冲掉
        if (GpuInferConfig.LOG && gpuTiles > 0) {
            DiagLog.w(TAG, "colorfix tiles=$count gpu=$gpuTiles cpu=$cpuTiles " +
                    "${System.currentTimeMillis() - tAll}ms")
        }
        return out
    }

    /**
     * ORT 参考路径：输出整块拷进 FloatArray，好让 GPU / ORT 两条分支共用同一段读出代码。
     *
     * 注意输入必须是**限长视图**：`buf` 按 BATCH 分配，而 GPU 路径一次只喂 1 块，
     * ORT 要求 `remaining()` 与形状元素数严格相等（多一个都抛 OrtException）。
     */
    private fun ortColorfix(
        env: OrtEnvironment,
        sess: OrtSession,
        buf: java.nio.FloatBuffer,
        n: Int
    ): FloatArray? {
        // 线程亲和性批：ORT 推理段绑大核
        val aff = CpuAffinity.bind()
        try {
            val need = n * 6 * TILE * TILE
            val view = buf.duplicate()
            view.position(0)
            view.limit(minOf(need, view.capacity()))
            var arr: FloatArray? = null
            OnnxTensor.createTensor(env, view,
                longArrayOf(n.toLong(), 6, TILE.toLong(), TILE.toLong())).use { tIn ->
                sess.run(mapOf("x" to tIn)).use { res ->
                    val fb = (res[0] as OnnxTensor).floatBuffer
                    val a = FloatArray(fb.remaining())
                    fb.get(a)
                    arr = a
                }
            }
            return arr
        } finally {
            CpuAffinity.restore(aff)
        }
    }

    private fun colorfixSession(app: Context): OrtSession? {
        cfSession?.let { return it }
        synchronized(this) {
            cfSession?.let { return it }
            val e = OrtEnvironment.getEnvironment()
            val bytes = app.assets.open(MODEL_COLORFIX).use { it.readBytes() }
            val opt = OrtSession.SessionOptions()
            opt.setIntraOpNumThreads(OrtThreads.pick())
            val s = e.createSession(bytes, opt)
            cfSession = s
            DiagLog.w(TAG, "ColorFix session 就绪 (${bytes.size / 1048576}MB, 线程 ${OrtThreads.pick()})")
            return s
        }
    }

    /** 内存紧张时释放 ColorFix 会话（下次使用自动重建）。 */
    fun release() {
        synchronized(this) {
            try { cfSession?.close() } catch (_: Throwable) {}
            cfSession = null
        }
    }
}
