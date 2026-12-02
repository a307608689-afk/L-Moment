package com.lmcamera.app

import android.content.Context
import android.graphics.Bitmap

/**
 * 完美 M9 的轻量预览（方案 C）：M9 前段 + LeicaFilter，跳过 StyleTrans/ColorFix。
 *
 * 用于主界面选中「完美 M9」时的预览，以及极致一瞬导入后的预览。
 * 输入必须是 RAW（DNG）；没有 RAW 时调用方退化到 L-M9 的 JPEG 链。
 */
object M9Preview {

    /**
     * @param dng   原始 DNG 字节
     * @param maxDim 预览长边上限（1600 足够，越小越快）
     * @return 已套 LeicaFilter 的 Bitmap；失败 null
     */
    fun renderArgb(app: Context, dng: ByteArray, camera: String = "auto",
                   maxDim: Int = 1600, target: String = "17u",
                   half: Boolean = false, applyFilter: Boolean = true,
                   cacheKey: String? = null, fastPreview: Boolean = false,
                   needLuma: Boolean = false): Bitmap? {
        return try {
            val fe = M9Frontend.b2y(app, dng, camera = camera,
                useDcp = true, target = target, half = half, previewCacheKey = cacheKey,
                fastPreview = fastPreview, needLuma = needLuma)
                ?: return null
            var bmp = Bitmap.createBitmap(fe.argb, fe.w, fe.h, Bitmap.Config.ARGB_8888)
            if (maxOf(bmp.width, bmp.height) > maxDim) {
                val scale = maxDim.toFloat() / maxOf(bmp.width, bmp.height)
                val scaled = Bitmap.createScaledBitmap(
                    bmp,
                    (bmp.width * scale).toInt().coerceAtLeast(1),
                    (bmp.height * scale).toInt().coerceAtLeast(1),
                    true
                )
                bmp.recycle()
                bmp = scaled
            }
            if (!applyFilter) return bmp
            val w = bmp.width
            val h = bmp.height
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            bmp.recycle()
            // cct 用 D50 基准：无 AWB 的 DNG 会算出 2128K，暗角会据此把画面压成深蓝
            val filtered = M9ParamFilter.applyArgb(app, px, w, h,
                fe.luxIndex, 5003.0, fe.zoom, "common", true)
            px.fill(0)
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            out.setPixels(filtered, 0, w, 0, 0, w, h)
            out
        } catch (t: Throwable) {
            DiagLog.w("M9Preview", "预览失败：${t.message}")
            null
        }
    }

    /** 便捷：返回 JPEG 字节（缩略图/预览链路需要字节时用）。 */
    fun renderJpeg(app: Context, dng: ByteArray, camera: String = "auto",
                   maxDim: Int = 1600, quality: Int = 90): ByteArray? {
        val bmp = renderArgb(app, dng, camera, maxDim) ?: return null
        return try {
            ImageUtils.toJpeg(bmp, quality).also { bmp.recycle() }
        } catch (t: Throwable) {
            bmp.recycle()
            null
        }
    }
}
