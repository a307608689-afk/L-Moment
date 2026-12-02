package com.lmcamera.app

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 新 UI 通用弹窗（用户定稿：替换 MaterialAlertDialog 老样式）。
 *
 * 视觉：实色圆角卡（surface + 细描边）+ token 文字 + 确认按钮红底白字 + 取消按钮文字色；
 * 背景轻微 dim（0.25）区分弹窗与页面；窗口背景透明（状态栏区不露白/黑）。
 */
object LmDialog {

    /** 快捷入口：LmDialog.builder(activity) 等价 LmDialog.Builder(activity) */
    fun builder(activity: Activity) = Builder(activity)

    class Builder(private val activity: Activity) {
        private var title: String = ""
        private var message: CharSequence? = null
        private var customView: View? = null
        private var cancelable: Boolean = true
        private var cancelText: String = "取消"
        private var onCancel: (() -> Unit)? = null
        private var neutralText: String? = null
        private var onNeutral: (() -> Unit)? = null
        private var items: List<String>? = null
        private var onItem: ((Int) -> Unit)? = null
        private var confirmText: String? = null
        private var onConfirm: (() -> Boolean)? = null
        /** 自定义内容区固定高度（px）；0 = 随内容自适应（日志/长文本滚动区用） */
        private var contentHeightPx: Int = 0
        /** 窗口最大宽度（dp）；0 = 不限（仅屏幕留白），平板横屏防拉成巨宽卡 */
        private var maxWindowWidthDp: Int = 0

        fun title(t: String) = apply { title = t }
        fun message(m: CharSequence) = apply { message = m }
        fun view(v: View) = apply { customView = v }
        fun cancelable(b: Boolean) = apply { cancelable = b }
        fun negative(text: String = "取消", cb: (() -> Unit)? = null) =
            apply { cancelText = text; onCancel = cb }

        /**
         * 中立按钮（排在取消左侧）：次级文字色，**点击不自动关闭**——
         * 供「清空」这类需要刷新弹窗内容的动作自行处理，需要关闭就在回调里没有入口，
         * 由调用方决定是否再次 show。
         */
        fun neutral(text: String, cb: (() -> Unit)? = null) =
            apply { neutralText = text; onNeutral = cb }

        /** 自定义内容区固定高度（dp）：超出内部自行滚动（日志弹窗 55% 屏高） */
        fun contentHeightDp(v: Int) = apply { contentHeightPx = v }

        /** 窗口最大宽度（dp）：平板横屏弹窗不铺满（Inkvol 口径 400dp 级） */
        fun maxWindowWidthDp(v: Int) = apply { maxWindowWidthDp = v }

        /** 列表项弹窗（替代 setItems）：点击任意项后自动关闭 */
        fun items(list: Array<out String>, cb: (Int) -> Unit) =
            apply { items = list.toList(); onItem = cb }

        /** 确认回调返回 false = 不关闭弹窗（输入校验场景用） */
        fun positive(text: String, cb: (() -> Boolean)? = null) =
            apply { confirmText = text; onConfirm = cb }

        fun show(): Dialog {
            fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

            val dialog = Dialog(activity)
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.setCancelable(cancelable)

            val root = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = GlassDrawable.solid(
                    activity, LmTheme.surface(activity), 16f, LmTheme.glassOutline(activity)
                )
                setPadding(dp(24), dp(20), dp(24), dp(16))
            }

            if (title.isNotEmpty()) {
                root.addView(TextView(activity).apply {
                    text = title
                    textSize = 17f
                    setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                    setTextColor(LmTheme.textPrimary(activity))
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) })
            }

            message?.let { m ->
                root.addView(TextView(activity).apply {
                    text = m
                    textSize = 14f
                    setTextColor(LmTheme.textSecondary(activity))
                    setLineSpacing(dp(3).toFloat(), 1f)
                }, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(16) })
            }

            customView?.let { v ->
                root.addView(v, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    if (contentHeightPx > 0) contentHeightPx else ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) })
            }

            // 列表项弹窗：逐行渲染（点击关闭 + 回调下标）
            items?.let { list ->
                list.forEachIndexed { idx, label ->
                    root.addView(TextView(activity).apply {
                        text = label
                        textSize = 15f
                        setTextColor(LmTheme.textPrimary(activity))
                        setPadding(dp(6), dp(13), dp(6), dp(13))
                        setOnClickListener {
                            dialog.dismiss()
                            onItem?.invoke(idx)
                        }
                    }, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ))
                }
            }

            // 按钮行：中立（次级文字钮，点了不关）+ 取消（文字钮）+ 确认（主题色实底胶囊）
            // —— 列表项弹窗不显示按钮行
            if (items == null && (neutralText != null || cancelText.isNotEmpty() || confirmText != null)) {
                val btnRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                }
                neutralText?.let { nt ->
                    btnRow.addView(TextView(activity).apply {
                        text = nt
                        textSize = 14f
                        setTextColor(LmTheme.textSecondary(activity))
                        gravity = Gravity.CENTER
                        setPadding(dp(14), dp(9), dp(14), dp(9))
                        setOnClickListener { onNeutral?.invoke() }
                    }, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(10) })
                }
                if (cancelText.isNotEmpty()) {
                    btnRow.addView(TextView(activity).apply {
                        text = cancelText
                        textSize = 14f
                        setTextColor(LmTheme.textSecondary(activity))
                        gravity = Gravity.CENTER
                        setPadding(dp(14), dp(9), dp(14), dp(9))
                        setOnClickListener {
                            dialog.dismiss()
                            onCancel?.invoke()
                        }
                    }, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(10) })
                }
                confirmText?.let { ct ->
                    btnRow.addView(TextView(activity).apply {
                        text = ct
                        textSize = 14f
                        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                        setTextColor(Color.WHITE)
                        gravity = Gravity.CENTER
                        background = GlassDrawable.solid(activity, LmTheme.primaryOn(activity), 20f)
                        setPadding(dp(16), dp(9), dp(16), dp(9))
                        setOnClickListener {
                            // 回调返回 false = 校验未通过，保持弹窗打开（输入校验场景）
                            val close = onConfirm?.invoke() ?: true
                            if (close) dialog.dismiss()
                        }
                    })
                }
                root.addView(btnRow, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) })
            }

            dialog.setContentView(root)
            dialog.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setDimAmount(0.25f)
                val screenW = activity.resources.displayMetrics.widthPixels
                val w = if (maxWindowWidthDp > 0)
                    minOf(screenW - dp(48), dp(maxWindowWidthDp)) else screenW - dp(48)
                setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT)
                setGravity(Gravity.CENTER)
            }
            dialog.show()
            return dialog
        }
    }
}
