package com.lmcamera.app.glass

import androidx.compose.ui.unit.dp
import com.kyant.backdrop.isRenderEffectSupported
import com.kyant.backdrop.isRuntimeShaderSupported
import com.kyant.shapes.Capsule
import com.kyant.shapes.RoundedCornerStyle

/**
 * 玻璃材质规格 —— **照搬 Inkvol `GlassTokens.kt` 对应定义，未做修改**
 * （package 改为本工程；仅保留 GlassSurface 所需部分，数值逐字一致）。
 */

/** 玻璃材质分级：全档（模糊 + 折射 + 着色）/ 轻档（仅模糊 + 着色）/ 关闭（自绘降级） */
enum class GlassTier { Full, Lite, None }

/** 描边模式：高光（Full 档默认）/ 细描边（内侧列表块用） */
enum class GlassEdge { Highlight, Outline }

/**
 * 平台能力分档（照抄）：真模糊依赖 RenderEffect（API 31+），折射依赖 RuntimeShader（API 33+）。
 */
object GlassCapabilities {
    val blurSupported: Boolean by lazy {
        runCatching { isRenderEffectSupported() }.getOrDefault(false)
    }

    val refractionSupported: Boolean by lazy {
        runCatching { isRuntimeShaderSupported() }.getOrDefault(false)
    }
}

/** 动效参数（照抄 Inkvol GlassMotion，仅取本工程用到的子集，数值一致） */
object GlassMotion {
    const val HIDE_MS = 220
    const val SHOW_MS = 260
    const val SELECT_MS = 260

    const val OVERLAY_ENTER_MS = 220
    const val OVERLAY_EXIT_MS = 170

    const val PANEL_RISE_DP = 40f
    const val PANEL_FALL_DP = 24f

    /** 按压回弹比例 */
    const val PRESS_SCALE = 0.94f
}

/** 连续曲率胶囊（iOS 26 观感的来源），照抄 Inkvol GlassBottomBar.kt:153 */
val GlassCapsuleShape = Capsule(RoundedCornerStyle.Continuous)

/** 底栏/胶囊基础几何（照抄 Inkvol GlassDimens 中本工程用到的项） */
object GlassDimens {
    /** 底栏高度（无文字，仅图标居中） */
    val BarHeight = 56.dp

    /** 底栏左右外边距 */
    val BarHorizontalMargin = 24.dp

    /** 分页胶囊行高度 */
    val PageBarHeight = 40.dp

    /** 小圆钮直径 */
    val FabSize = 44.dp
}
