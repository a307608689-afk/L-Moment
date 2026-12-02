package com.lmcamera.app

/**
 * 玻璃动效参数集中定义（UI 翻新 B0 底座）。
 *
 * 数值 1:1 移植 Inkvol `GlassMotion`（Local comics 设计规范），避免各处硬编码时长：
 * - chrome 显 260 / 隐 220 / 选中 260
 * - 覆盖层（弹窗类）进 220 / 出 170；面板上浮 40dp / 退场下落 24dp
 * - 按压缩放 0.94（按下 90ms / 回弹 150ms，View 体系对 Inkvol spring 的近似）
 */
object GlassMotion {

    // ---- chrome 显隐 ----
    const val SHOW_MS = 260L
    const val HIDE_MS = 220L
    const val SELECT_MS = 260L

    // ---- 覆盖层（弹窗类）进出场 ----
    const val OVERLAY_ENTER_MS = 220L
    const val OVERLAY_EXIT_MS = 170L

    /** 面板进场起始位移（不做整页滑入，模态感要弱） */
    const val PANEL_RISE_DP = 40f

    /** 面板退场位移（退得快） */
    const val PANEL_FALL_DP = 24f

    // ---- 按压缩放（规范 §1 路线 2） ----
    const val PRESS_SCALE = 0.94f
    const val PRESS_DOWN_MS = 90L
    const val PRESS_UP_MS = 150L
}
