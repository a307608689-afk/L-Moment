package com.lmcamera.app.glass

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 照片场景状态（路线一核心桥）：View 层写、Compose 玻璃层读。
 *
 * - [bitmap]/[matrix] 由 ZoomableImageView 在换图与每次手势矩阵变化时写入
 *   （matrix 是 imgPreview 局部坐标下的绘制矩阵，含缩放/平移）；
 * - [offsetX]/[offsetY] = imgPreview 在 ComposeView 坐标系中的偏移（px），
 *   由 MainActivity 在布局后回填；
 * - 玻璃通过库的 CanvasBackdrop 直接绘制这张照片——**这等价于 Inkvol 的
 *   rememberLayerBackdrop 录制内容**，只是内容源换成 View 侧实时位图，100% 走库的
 *   vibrancy/blur/lens/highlight 原管线。
 */
class PhotoScene {
    @Volatile var bitmap: Bitmap? = null
    @Volatile var matrix: Matrix? = null
    @Volatile var offsetX: Int = 0
    @Volatile var offsetY: Int = 0
    /** 预览区底色（ARGB） */
    @Volatile var bgColor: Int = 0xFF000000.toInt()

    /**
     * Compose 可观察版本号：PhotoBackdrop.drawBackdrop 在绘制作用域内读取它，
     * 库的 observeReads 机制据此失效绘制缓存——照片/矩阵更新即时反映到玻璃里。
     * 任何字段变更后由宿主 `bump()`。
     */
    var version by androidx.compose.runtime.mutableStateOf(0)

    /** 通知 Compose 侧内容已变更（触发玻璃重录 backdrop） */
    fun bump() {
        version++
    }
}
