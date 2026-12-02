package com.lmcamera.app

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color

/**
 * 全站唯一的主题供色入口（UI 翻新 B0 底座）。
 *
 * 深/浅两套色值 + 深浅色三档模式（跟随系统 / 手动开 / 手动关）。
 * 视觉口径 1:1 移植 Inkvol `GlassDefaults`（Local comics 设计规范）：
 * - 玻璃垫层：深色 = 黑 55%（fallback 渐变 top 72% / bottom 56%）；浅色 = surface 52%（top 86% / bottom 70%）
 * - 描边：深色 outline 22% / 浅色 outlineVariant 40%
 * - 选中浸染：primary 20%（浅）/ 24%（深）
 * - 面板垫层（背后明暗不可控时）：深 78% / 浅 86%
 *
 * 深浅色三档：
 * - [darkModePref] 返回原始档位（system/on/off）
 * - [isDark] 每次**实时解析**（mode + 当前 Configuration），不缓存——
 *   各界面在 onCreate / onResume / onConfigurationChanged 重新取色即可生效。
 */
object LmTheme {

    // ---------------- 三档模式 ----------------

    const val MODE_SYSTEM = "system"
    const val MODE_ON = "on"
    const val MODE_OFF = "off"

    private const val PREF_FILE = "lm_settings" // 与 SettingsStore 同文件
    private const val KEY_DARK_MODE = "dark_mode"

    fun darkModePref(c: Context): String =
        c.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .getString(KEY_DARK_MODE, MODE_SYSTEM) ?: MODE_SYSTEM

    fun setDarkModePref(c: Context, mode: String) {
        c.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_DARK_MODE, mode).apply()
    }

    /** 实时解析当前是否深色（无缓存；切档/转屏后由界面 onResume 重新取色生效） */
    fun isDark(c: Context): Boolean {
        return when (darkModePref(c)) {
            MODE_ON -> true
            MODE_OFF -> false
            else -> {
                val uiMode = c.applicationContext.resources.configuration.uiMode
                (uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            }
        }
    }

    // ---------------- 主题色（用户可换档） ----------------

    /**
     * 主题色档位：id / 名称 / 浅色 / 深色。全部目检定稿——
     * 选色规则：只收白字可读的中深饱和色（不做运行时亮度判定）；
     * 深色值单独目检（深底可见 + 配白字）。
     */
    data class ThemePreset(val id: String, val label: String, val light: Int, val dark: Int)

    val THEME_PRESETS = listOf(
        ThemePreset("red",    "徕卡红", 0xFFE20612.toInt(), 0xFFFF3B30.toInt()),
        ThemePreset("blue",   "经典蓝", 0xFF3173FF.toInt(), 0xFF6E9BFF.toInt()),
        ThemePreset("teal",   "青碧",   0xFF008C96.toInt(), 0xFF3DC3CD.toInt()),
        ThemePreset("green",  "松绿",   0xFF2E9E5B.toInt(), 0xFF5FC98A.toInt()),
        ThemePreset("violet", "紫藤",   0xFF7B5CFF.toInt(), 0xFFA78BFF.toInt()),
        ThemePreset("pink",   "玫粉",   0xFFE0447C.toInt(), 0xFFF578A8.toInt()),
        ThemePreset("slate",  "岩灰",   0xFF4A5568.toInt(), 0xFF8B98AB.toInt()),
        ThemePreset("amber",  "琥珀",   0xFFC25E00.toInt(), 0xFFD9740F.toInt())
    )

    private const val KEY_THEME_COLOR = "theme_color"

    /** 当前主题色档 id（缺省 red = 徕卡红），与 dark_mode 同文件 */
    fun themeColorPref(c: Context): String =
        c.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .getString(KEY_THEME_COLOR, "red") ?: "red"

    fun setThemeColorPref(c: Context, id: String) {
        c.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_THEME_COLOR, id).apply()
    }

    private fun themePreset(c: Context): ThemePreset =
        THEME_PRESETS.firstOrNull { it.id == themeColorPref(c) } ?: THEME_PRESETS.first()

    /** 主题色（选中态实底 / 强调文字 / 勾选）：浅色基准档 / 深色提亮档 */
    fun primaryOn(c: Context): Int =
        if (isDark(c)) themePreset(c).dark else themePreset(c).light

    fun selectedTint(c: Context): Int =
        if (isDark(c)) setColorAlpha(primaryOn(c), 0.24f) else setColorAlpha(primaryOn(c), 0.20f)

    /** 选中态（主题色底白字）：实底胶囊/圆角（仅最核心选择态用，避免大面积过亮） */
    fun selectedSolid(c: Context, radiusDp: Float): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = dp(c, radiusDp).toFloat()
            setColor(primaryOn(c))
        }

    /** 轻量选中态：主题色浸染底（20/24%）+ 调用方配同色文字——给次级选中项降亮度用 */
    fun selectedSoft(c: Context, radiusDp: Float): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = dp(c, radiusDp).toFloat()
            setColor(selectedTint(c))
        }

    // ---------------- 色值（全部实时按档解析） ----------------

    /** 页面底色（编辑器预览区外底色 / 设置页底 / 各页根底色） */
    fun bg(c: Context): Int = if (isDark(c)) Color.BLACK else Color.parseColor("#F2F4F7")

    /** 预览区底色（用户拍板：深=纯黑 / 浅=浅灰 #F2F4F7，照片边界清晰） */
    fun previewBg(c: Context): Int = bg(c)

    /** 抬升表面（卡片/弹窗底，比 bg 高一档） */
    fun surface(c: Context): Int = if (isDark(c)) Color.parseColor("#1A1A1E") else Color.WHITE

    /** 面板垫层：背后是照片/明暗不可控时的实档 tint（Inkvol readerPanelTint 口径） */
    fun panelTint(c: Context): Int =
        if (isDark(c)) Color.parseColor("#C7000000") else Color.parseColor("#DBFFFFFF")

    fun textPrimary(c: Context): Int =
        if (isDark(c)) Color.parseColor("#E8E8EA") else Color.parseColor("#1C1C1E")

    fun textSecondary(c: Context): Int =
        if (isDark(c)) Color.parseColor("#8E8E93") else Color.parseColor("#6C6C70")

    fun textTertiary(c: Context): Int =
        if (isDark(c)) Color.parseColor("#5A5A5E") else Color.parseColor("#98989D")

    /** 普通描边（非玻璃件） */
    fun outline(c: Context): Int =
        if (isDark(c)) Color.parseColor("#2E2E33") else Color.parseColor("#D9D9DE")

    /** 滑杆未填充轨道色（小米式：半透明灰，深白24% / 浅黑24%） */
    fun sliderTrack(c: Context): Int =
        if (isDark(c)) Color.parseColor("#3DFFFFFF") else Color.parseColor("#3D1C1C1E")

    // ---------------- 玻璃材质色（GlassSurface 降级路径口径） ----------------

    /** 玻璃渐变垫层 top（深 黑72% / 浅 白86%） */
    fun glassTintTop(c: Context): Int =
        if (isDark(c)) Color.parseColor("#B8000000") else Color.parseColor("#DBFFFFFF")

    /**
     * 真透底玻璃（Full 档）平面 tint：单色无渐变，严格对齐 Inkvol GlassDefaults.surfaceTint
     * （深 Black@55% / 浅 surface@52%）。仅 glassBlurred 消费；降级档仍用上面的渐变对。
     */
    fun glassTintFlat(c: Context): Int =
        if (isDark(c)) Color.parseColor("#8C000000") else Color.parseColor("#85FFFFFF")

    // ---- 设置页色板（用户定稿：与全 App 底色统一，转发主界面 token；暖调 Inkvol 色退役） ----

    /** 页面底：与主界面一致（深=纯黑 / 浅=#F2F4F7） */
    fun settingsBg(c: Context): Int = bg(c)

    /** 行卡底：与主界面卡片同源 surface */
    fun settingsCard(c: Context): Int = surface(c)

    /** 行卡描边：与主界面描边语言同源 */
    fun settingsCardOutline(c: Context): Int = glassOutline(c)

    /** 行标题：主界面主文字色 */
    fun settingsTitle(c: Context): Int = textPrimary(c)

    /** 副标题：主界面次级文字色 */
    fun settingsSub(c: Context): Int = textSecondary(c)

    /**
     * 全局玻璃底座面（T8）：模糊快照铺底（FILL 拉伸）+ Full 档平面 tint 分层背景。
     * 供独立窗口/独立 Activity（AI 抽屉/模型色彩页）整面铺底；无快照返回 null 走原实底。
     */
    fun glassSurfaceBg(c: Context): android.graphics.drawable.Drawable? =
        GlassBackdrop.bitmap?.takeIf { !it.isRecycled }?.let { bm ->
            val bd = android.graphics.drawable.BitmapDrawable(c.resources, bm).apply {
                gravity = android.view.Gravity.FILL
            }
            android.graphics.drawable.LayerDrawable(
                arrayOf(bd, android.graphics.drawable.ColorDrawable(glassTintFlat(c)))
            )
        }

    /** 玻璃渐变垫层 bottom（深 黑56% / 浅 白70%） */
    fun glassTintBottom(c: Context): Int =
        if (isDark(c)) Color.parseColor("#8F000000") else Color.parseColor("#B3FFFFFF")

    /** 玻璃描边（深 白22% 偏灰 / 浅 灰40%） */
    fun glassOutline(c: Context): Int =
        // None 档描边：Inkvol outlineColor 浅色 = outlineVariant 40%（灰），深色 = outline 22%
        if (isDark(c)) Color.parseColor("#38938F99") else Color.parseColor("#66C6C6C8")

    /** 面板级玻璃描边（比普通玻璃实一档，面板背后明暗不可控） */
    fun panelOutline(c: Context): Int =
        if (isDark(c)) Color.parseColor("#4D938F99") else Color.parseColor("#80C6C6C8")

    /** 顶部内高光（模拟玻璃厚度，两档同值，Inkvol innerGlowAlpha=0.08） */
    const val innerGlowAlpha = 0.08f

    // ---------------- 工具 ----------------

    /** 在保持 RGB 不变的前提下重设 alpha */
    fun setColorAlpha(color: Int, alpha: Float): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0f, 1f) * 255f).toInt() shl 24)

    /** dp → px */
    fun dp(c: Context, v: Float): Int = (v * c.resources.displayMetrics.density).toInt()

    /**
     * 各界面 onResume 统一调用的「重新上色」钩子（当前为空实现占位；
     * 界面侧自行在 onResume 里重取 LmTheme 各色并应用，见 B1-B4 各批）。
     */
    fun onResumed(c: Context) {
        // 预留：未来若加缓存/监听，在此统一失效
    }
}
