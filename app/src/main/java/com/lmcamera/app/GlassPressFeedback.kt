package com.lmcamera.app

import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * 玻璃按压缩放反馈（UI 翻新 B0 底座，设计规范 §1 路线 2）。
 *
 * 规范条款「点击反馈几何一致性」的合规路线之二：**无波纹 + 按压缩放**——
 * 反馈不依赖组件形状（缩放天然贴合任意形状），规避 Material ripple 按矩形 bounds
 * 展开导致玻璃圆钮出现方形波纹的问题。
 *
 * 参数：按压缩到 [GlassMotion.PRESS_SCALE]（0.94），按下 ~90ms / 回弹 ~150ms（Inkvol PRESS_SCALE 口径）。
 *
 * 用法：`GlassPressFeedback.attach(view)` —— 内部 OnTouchListener 一律返回 false，
 * 不拦截事件，原 clickable/onClick 行为完全不变。挂了本反馈的控件**不要再挂 ripple**
 * （Android 默认 clickable 前景 ripple 需以 `android:stateListAnimator`/foreground=null 或
 * 不设 background ripple 为前提；本工程新组件一律无 ripple 背景）。
 */
object GlassPressFeedback {

    /** 给单个 View 挂按压缩放（不影响点击） */
    fun attach(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> scale(v, GlassMotion.PRESS_SCALE, GlassMotion.PRESS_DOWN_MS)
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL,
                -> scale(v, 1f, GlassMotion.PRESS_UP_MS)
            }
            false // 不消费：click/longClick 照常
        }
    }

    /** 递归给整个树挂按压缩放（用于整卡/整行一键玻璃化；会覆盖子 View 已有 OnTouchListener，慎用于有自定义触摸逻辑的容器） */
    fun attachTree(group: android.view.ViewGroup) {
        attach(group)
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child is android.view.ViewGroup) attachTree(child) else attach(child)
        }
    }

    private fun scale(v: View, target: Float, durationMs: Long) {
        v.animate()
            .scaleX(target)
            .scaleY(target)
            .setDuration(durationMs)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }
}
