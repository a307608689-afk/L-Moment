package com.lmcamera.app

import android.graphics.Bitmap

/**
 * 全局玻璃底座快照（T8「全局都要」）：主界面模糊底图的进程级单点出口。
 *
 * BlurBackdrop 每次重生成后写入；设置页选择弹层 / AI 抽屉 / 模型色彩页等
 * 独立窗口或独立 Activity 的玻璃面从这里取图铺底（放大 centerCrop + 平面 tint），
 * 实现「玻璃下永远有画面」的全局一致性。
 */
object GlassBackdrop {
    @Volatile
    var bitmap: Bitmap? = null
}
