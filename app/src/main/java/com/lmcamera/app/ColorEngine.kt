package com.lmcamera.app

import android.content.Context
import android.graphics.Bitmap
import com.codex.lmapp.AlexaLut
import com.codex.lmapp.CustomLutPost
import com.codex.lmapp.Dither
import com.codex.lmapp.P9Post
import com.codex.lmapp.LegendaryPostProcessor
import com.codex.lmapp.MadridLegendary
import com.codex.lmapp.MadridShader
import com.codex.lmapp.StyleA

/**
 * L-Moment 滤镜引擎——统一入口。
 *
 * 处理链（带逐级降级）：
 *  - M3   : 完整链 applyOriginalFilter(LUT)+applyMonochrome(黑白) → 失败降级旧链 filter+grain
 *  - M9   : 完整链 applyStyle(styletrans 神经网络)+applyWarmOriginalFilter → 失败降级纯 LUT
 *  - M9P  : M9 同链但暖调 LUT 参数放大（更激进），降级每级保持激进语义
 *  - M10R : LUT(filter) + MadridShader 暗角/颗粒
 */
object ColorEngine {

    // ---- M9+ 后推参数（真机调参改这里）----
    // native 暖调 LUT 的 ev/warmth 实测不敏感（-0.95→-1.3 输出差异≈JPEG 噪声），
    // 激进档由 Java 侧 ColorMatrix 后推实现：M9 完整链结果上再拧一档。
    const val M9P_BOOST_SATURATION = 1.25f
    const val M9P_BOOST_CONTRAST = 1.10f
    const val M9P_BOOST_WARM = 0.04f   // R 增益 +warm，B 增益 -warm（轻微暖偏）

    /** A 路线参数资产（离线脚本导出）。 */
    const val STYLE_A_ASSET = "styleA_s0.bin"

    /**
     * [aiDesc] 是 **AI 目录专用的品牌锚定一句话**（空 = 回落 [desc]）：去品牌化把
     * UI 的 label/desc 全部中性化了，AI（LLM）无从知道「彩色经典」=徕卡一瞬、
     * 「P9 鲜艳」=华为 P9 徕卡模式——品牌词只经 styleCatalog 注入，UI 零改动。
     */
    enum class Style(val id: String, val label: String, val desc: String,
                     val aiDesc: String = "",
                     /** 仅 RAW 输入可见/可用（L-经典 依赖 DCP，JPEG 无相机线性数据）。 */
                     val rawOnly: Boolean = false) {
        M3("M3", "M3", "黑白经典", "徕卡黑白（monopan 式单色）"),
        M9("M9", "M9", "彩色经典", "徕卡 M9 · 彩色经典（经典徕卡彩色，CCD 味）"),
        // L-经典：源机 DCP → 徕卡 M9 目标机 DCP（二次映射），不叠 17U 调校表。
        // 参考酷安 @苯宝宝是个醚 的开源方案；仅 RAW 可用（JPEG 无相机线性数据）。
        L_CLASSIC("L_CLASSIC", "L-经典", "DCP",
            "徕卡 M9 相机 Adobe Standard 色彩（RAW 二次 DCP 映射，仅 RAW）", rawOnly = true),
        M9P("M9P", "M9+", "彩色经典·激进版", "徕卡 M9+ · 彩色经典激进版（更浓更冲）"),
        // 完美 M9：RAW 完整 OffLineM9 链（DCP 域桥接 + 按焦距自动选主摄/长焦）；
        // 无 DNG 时静默走 StyleTrans + ColorFix 后段。归 L-色彩，紧跟 M9+ 之后。
        // desc 留空：UI 小字只显示「完美 M9」，细节走 aiDesc 与设置页「DCP 校准」开关。
        PERFECT_M9("PERFECT_M9", "完美 M9", "",
            "17U 徕卡一瞬 M9 · RAW 完整链（DCP 色彩校准，按焦距自动选主摄/长焦）"),
        M10R("M10R", "M10-R", "暗角颗粒", "徕卡 M10-R · 暗角颗粒（德味街拍）"),
        // L-M9 / L-P9 / M9 蒸馏：M 系列其余档位。枚举顺序 = L-Moment 全量卡片顺序，
        // 此处与 FilterCategory.LM 的排列逐项一致（M10-R → L-M9 → L-P9 → M9 蒸馏）。
        LM9("LM9", "L-M9", "相机直出 · 光学味",
            "徕卡一瞬 · 相机直出味（17 Ultra 徕卡版 M9 档复刻，光学味浓郁，说「一瞬/光学味」就是它）"),
        LP9("LP9", "L-P9", "P9 鲜艳", "华为 P9 徕卡鲜艳模式（通透浓郁，风光人像皆宜）"),
        // M9「一体化蒸馏」微网（整个 M9 重链蒸馏成 0.64MB 学生网，全分辨率 512 分块直出）
        M9D("M9D", "M9 蒸馏", "一体化微网", "徕卡 M9 · 轻量直出版（与 M9 同观感的快速档）"),
        // L-Q3：源机 DCP → 徕卡 Q3 目标机 DCP（准确还原）+ 轻 S 曲线/饱和。
        // Q3 是徕卡里最鲜亮浓郁的一台；仅 RAW 可用。
        L_Q3("L_Q3", "L-Q3", "鲜亮浓郁 · 德味",
            "徕卡 Q3 相机 Adobe Standard 色彩（RAW 二次 DCP 映射，仅 RAW）", rawOnly = true),
        M4("M4", "ARRI 2049", "浓青橙 · 电影暗调",
            "银翼杀手 2049 浓青橙电影调（夜景/城市/电影感）"),
        // ARRI 家族：均为「assets 3D LUT 查表 + 颗粒/暗角」单链（arri_bake.py 解析式烘焙）
        A709("A709", "ARRI 709", "基础影视 · 干净中性",
            "ARRI 709 影视基准（中性电影直出，通用）"),
        REVEAL("REVEAL", "Reveal", "通透还原 · 柔和低反差",
            "ARRI Reveal 通透还原（柔和低反差，阴天/发灰画面）"),
        DUNE("DUNE", "Dune", "沙漠哑光 · 冷蓝砂橙",
            "《沙丘》电影调（哑光冷蓝砂橙，荒漠/硬质场景）"),
        LALALAND("LALALAND", "LaLaLand", "黄昏绚丽 · 霓虹饱和",
            "《爱乐之城》调（黄昏霓虹高饱和，城市夜景）"),
        JOKER("JOKER", "Joker", "绿调阴郁 · 低饱和",
            "《小丑》调（绿调阴郁低饱和，压抑氛围）"),
        // H 色彩家族：HNCS 式自然还原，LUT 查表 + 极轻颗粒/暗角（hassel_bake.py 解析式烘焙）
        HN("HN", "H·自然", "自然还原 · 通透",
            "哈苏 HNCS 自然还原（中正通透，万能基准）"),
        HB("HB", "H·蓝", "天空深青 · 层次",
            "哈苏蓝（天空深青，蓝天/海景/城市风光）"),
        HG("HG", "H·绿", "橄榄绿植 · 不荧光",
            "哈苏绿（橄榄绿植，森林/田园自然）"),
        HP("HP", "H·人像", "肤色金黄 · 柔调",
            "哈苏人像（肤色金润柔调，人像优先）"),
        HW("HW", "H·暖阳", "黄昏金调 · 浓郁",
            "哈苏暖阳（黄昏金调，日落/逆光）"),
        HS("HS", "H·灰", "低饱和 · 高级灰",
            "哈苏灰（低饱和高级灰，极简/影调向）"),
        HM("HM", "H·黑白", "平滑灰阶 · 干净",
            "哈苏黑白（平滑灰阶，人文黑白）"),
        HC("HC", "H·冷调", "青灰冷调 · 通透",
            "哈苏冷调（青灰通透，清冷氛围）"),
        M13("M13", "CCD·冷白", "冷白胶片",
            "CCD 数码冷白皮（清透人像，千禧年数码感）"),
        // CCD 家族：同一条 SepLUT 链路，差异只在 PortraitFilm.Profile（粉/暖为初值，待真机迭代）
        CCDP("CCDP", "CCD·粉", "粉白通透",
            "CCD 粉白（少女感人像，粉调清透）"),
        CCDW("CCDW", "CCD·暖", "暖黄胶片",
            "CCD 暖黄（复古数码柯达感，室内暖光）"),
        // F-胶片家族：均为「assets 3D LUT 查表 + 颗粒/暗角」单链（fuji_bake.py 解析式烘焙）
        FCHROME("FCHROME", "经典铬", "哑光纪实 · 低饱和硬调",
            "富士 Classic Chrome 哑光纪实（街拍低饱和硬调）"),
        FCNEG("FCNEG", "经典负片", "高对比 · 青影暖高",
            "富士 Classic Neg 经典负片（街头胶片高对比）"),
        FNN("FNN", "怀旧负片", "琥珀暖调 · 柔和褪色",
            "富士怀旧负片（琥珀褪色，旧照片氛围）"),
        FPNH("FPNH", "人像负片·高", "人像高对比 · 肤色优先",
            "富士 Pro Neg 人像（高对比肤色优先）"),
        FACROS("FACROS", "细腻黑白", "深黑细粒 · 平滑灰阶",
            "富士 Acros 黑白（深黑细粒，黑白风光）"),
        // K-胶片家族：同一套解析式烘焙（kodak_bake.py），65³（33³ 在 HSV 管线的
        // min 通道角落插值误差偏大）。命名走中性化口径：速度号即型号，不出现品牌。
        KP400("KP400", "K400", "人像奶油 · 暖柔",
            "柯达 Portra 400 人像奶油（肤色柔暖）"),
        KG200("KG200", "K200", "金黄怀旧 · 蓝天压暗",
            "柯达 Gold 金黄怀旧（复古暖调，蓝天压暗）"),
        KE100("KE100", "K100", "浓彩风光 · 锐利",
            "柯达 Ektar 浓彩风光（鲜艳锐利）"),
        KC64("KC64", "K64", "浓红反转 · 实黑",
            "柯达 Kodachrome 浓红反转（实黑，红色浓郁）"),
        // R 色彩家族：均为「assets 3D LUT 查表 + 颗粒/暗角」单链（ricoh_bake.py 解析式烘焙）。
        // 显示名走英文中性化口径（与 ARRI 家族同构），desc 保持中文
        // GR III：L-经典 通用框架（DCP 二次映射）的首个非徕卡目标机，归 R 色彩最前。
        // desc 不出现品牌名，只描述观感。
        GR3("GR3", "GR III", "青绿街拍 · DCP",
            "青绿街拍（低饱和、肤色偏白，日常/街拍）", rawOnly = true),
        // GR 黑白：复用 GR III 的 DCP，后段做高对比黑白（实黑冲白 + 粗颗粒）
        GRBW("GRBW", "GR 黑白", "高对比黑白 · DCP",
            "高对比黑白（实黑冲白、粗颗粒，街拍人文）", rawOnly = true),
        RPOS("RPOS", "Positive", "正片 · 浓彩反转",
            "理光正片（浓彩反转片，实黑高饱和）"),
        RBLEACH("RBLEACH", "Bleach", "漂白 · 银灰硬调",
            "理光漂白（银灰高对比，色相中性）"),
        RCROSS("RCROSS", "Cross", "交叉冲洗 · 青影黄绿",
            "理光交叉冲洗（青影黄绿，试验感）"),
        RRETRO("RRETRO", "Retro", "复古 · 暖黄褪色",
            "理光复古（暖黄褪色抬黑，怀旧）"),
        RHBW("RHBW", "HI-BW", "硬调黑白 · 实黑冲白",
            "理光高对比黑白（实黑冲白，粗颗粒街拍）"),
        // R 色彩家族第二批（凑十）：同一解析式烘焙链（ricoh_bake.py），黑白收口在
        // SOFT-BW + HI-BW 两档；Vivid/HARD-BW 经评审不做（与 LP9/HI-BW 生态位重叠）
        RSTD("RSTD", "Standard", "标准 · 直出基准",
            "理光标准直出（中性基准，万能）"),
        RSOFT("RSOFT", "SOFT-BW", "柔调黑白 · 亮调灰阶",
            "理光柔调黑白（亮调灰阶，柔和雾感）"),
        RNEG("RNEG", "Negative", "负片 · 色罩感柔调",
            "理光负片（色罩感柔调，橙黑青白）"),
        RSTREET("RSTREET", "STREET", "街拍 · 纪实硬调",
            "理光街拍纪实（硬调重颗粒，扫街）"),
        RCROSS2("RCROSS2", "Cross 2", "交叉冲洗 · 品黄变体",
            "理光交叉冲洗品黄变体（品调试验感）"),
        // A 路线：Lab 仿射 + 逐通道节点 LUT，参数由参考图闭式解出（无训练）
        SA("SA", "Style A", "闭式拟合 · 参考图直算");

        companion object {
            /** 仅「assets 3D LUT 查表」单链的风格：LUT 加载失败即输出原图。 */
            private val LUT_ONLY = setOf(M4, LP9, A709, REVEAL, DUNE, LALALAND, JOKER,
                FCHROME, FCNEG, FNN, FPNH, FACROS,
                KP400, KG200, KE100, KC64,
                HN, HB, HG, HP, HW, HS, HM, HC,
                RPOS, RBLEACH, RCROSS, RRETRO, RHBW,
                RSTD, RSOFT, RNEG, RSTREET, RCROSS2)

            /** CCD 家族（SepLUT 链路）：降级诊断走详情弹窗，其余档走 toast。 */
            private val CCD_FAMILY = setOf(M13, CCDP, CCDW)

            /**
             * UI 可见的内置色彩（单点真源：卡片列表、置顶区、缩略图预生成都从这里取）。
             *
             * Style A 暂时隐藏：实验性闭式拟合路线，不出现在任何分类与置顶里。
             * 枚举、处理链与 styleA_s0.bin 资产全部保留，分享码/备份/批量测试仍可按 id 解析；
             * 日后要恢复，删掉这里的过滤即可。
             */
            val UI_VISIBLE: List<Style> = values().filter { it != SA }

            fun fromId(id: String?): Style = values().firstOrNull { it.id == id } ?: M9

            fun isLutOnly(style: Style): Boolean = LUT_ONLY.contains(style)

            fun isCcd(style: Style): Boolean = CCD_FAMILY.contains(style)
        }
    }

    /**
     * 对 JPEG 字节应用指定风格，返回处理后 JPEG 字节。
     *
     * @param onFallback 完整链失败、走降级路径时回调（在处理线程触发，调用方自行切主线程）。
     */
    fun process(context: Context, jpeg: ByteArray, style: Style, onFallback: ((Style) -> Unit)? = null,
                allowCpuFallback: Boolean = true): ByteArray {
        val app = context.applicationContext
        // EXIF 方向归一（伴生 JPG 像素横存竖显）：全链路统一摆正像素 + Orientation 置 1，
        // 正常 JPG（Orientation 缺省/1）零开销直通
        val input = ImageUtils.normalizeExifOrientation(jpeg)
        return when (style) {
            Style.M3 -> processM3(app, input, onFallback)
            Style.M9 -> processM9(app, input, onFallback, allowCpuFallback)
            Style.M9P -> processM9Plus(app, input, onFallback, allowCpuFallback)
            Style.M10R -> processM10R(app, input, onFallback, allowCpuFallback)
            Style.M4 -> processM4(app, input, onFallback)
            Style.A709 -> processArri709(app, input, onFallback)
            Style.REVEAL -> processReveal(app, input, onFallback)
            Style.DUNE -> processDune(app, input, onFallback)
            Style.LALALAND -> processLaLaLand(app, input, onFallback)
            Style.JOKER -> processJoker(app, input, onFallback)
            // H 色彩家族：复用 ARRI 单链（assets LUT 查表 + 极轻颗粒/暗角），
            // 颗粒/暗角必须与 LutBandOps.recipeOf 逐项相同
            Style.HN -> processArriLut(app, input, Style.HN,
                AlexaLut.LUT_HASSEL_HN, 0.09f, 0.45f, onFallback)
            Style.HB -> processArriLut(app, input, Style.HB,
                AlexaLut.LUT_HASSEL_HB, 0.08f, 0.55f, onFallback)
            Style.HG -> processArriLut(app, input, Style.HG,
                AlexaLut.LUT_HASSEL_HG, 0.10f, 0.45f, onFallback)
            Style.HP -> processArriLut(app, input, Style.HP,
                AlexaLut.LUT_HASSEL_HP, 0.07f, 0.40f, onFallback)
            Style.HW -> processArriLut(app, input, Style.HW,
                AlexaLut.LUT_HASSEL_HW, 0.14f, 0.70f, onFallback)
            Style.HS -> processArriLut(app, input, Style.HS,
                AlexaLut.LUT_HASSEL_HS, 0.14f, 0.40f, onFallback)
            Style.HM -> processArriLut(app, input, Style.HM,
                AlexaLut.LUT_HASSEL_HM, 0.14f, 0.50f, onFallback)
            Style.HC -> processArriLut(app, input, Style.HC,
                AlexaLut.LUT_HASSEL_HC, 0.07f, 0.38f, onFallback)
            // CCD 家族三档：同一条 SepLUT 链路，差异只在 PortraitFilm.Profile
            Style.M13 -> processCcd(app, input, PortraitFilm.Profile.COOL, onFallback)
            Style.CCDP -> processCcd(app, input, PortraitFilm.Profile.PINK, onFallback)
            Style.CCDW -> processCcd(app, input, PortraitFilm.Profile.WARM, onFallback)
            Style.LP9 -> processLP9(app, input, onFallback)
            Style.LM9 -> processLM9(app, input, onFallback, allowCpuFallback)
            Style.M9D -> processM9D(app, input, onFallback)
            // L-经典：源机 DCP → 徕卡 M9 目标机（二次映射），仅 RAW
            Style.L_CLASSIC -> processLClassic(app, input, onFallback, null, "m9")
            Style.GR3 -> processLClassic(app, input, onFallback, null, "gr3")
            Style.GRBW -> processLClassic(app, input, onFallback, null, "gr3", true)
            Style.L_Q3 -> processLClassic(app, input, onFallback, null, "q3")
            // 完美 M9：JPG 无 DNG 时静默走后段（StyleTrans + ColorFix + 暖调）
            Style.PERFECT_M9 -> processPerfect(app, input, Style.PERFECT_M9,
                null, true, null) ?: input
            // F-胶片家族：复用 ARRI 单链（assets LUT 查表 + 颗粒/暗角），配方与 fuji_bake.py 对齐
            Style.FCHROME -> processArriLut(app, input, Style.FCHROME,
                AlexaLut.LUT_FUJI_CHROME, 0.14f, 0.55f, onFallback)
            Style.FCNEG -> processArriLut(app, input, Style.FCNEG,
                AlexaLut.LUT_FUJI_CNEG, 0.16f, 0.55f, onFallback)
            Style.FNN -> processArriLut(app, input, Style.FNN,
                AlexaLut.LUT_FUJI_NN, 0.12f, 0.45f, onFallback)
            Style.FPNH -> processArriLut(app, input, Style.FPNH,
                AlexaLut.LUT_FUJI_PNH, 0.10f, 0.40f, onFallback)
            Style.FACROS -> processArriLut(app, input, Style.FACROS,
                AlexaLut.LUT_FUJI_ACROS, 0.15f, 0.60f, onFallback)
            // K-胶片家族：复用 ARRI 单链（assets LUT 查表 + 颗粒/暗角），
            // 配方与 kodak_bake.py 对齐；颗粒/暗角必须与 LutBandOps.recipeOf 逐项相同
            Style.KP400 -> processArriLut(app, input, Style.KP400,
                AlexaLut.LUT_KODAK_400, 0.12f, 0.45f, onFallback)
            Style.KG200 -> processArriLut(app, input, Style.KG200,
                AlexaLut.LUT_KODAK_200, 0.20f, 0.55f, onFallback)
            Style.KE100 -> processArriLut(app, input, Style.KE100,
                AlexaLut.LUT_KODAK_100, 0.10f, 0.38f, onFallback)
            Style.KC64 -> processArriLut(app, input, Style.KC64,
                AlexaLut.LUT_KODAK_64, 0.13f, 0.50f, onFallback)
            // R 色彩家族：复用 ARRI 单链（assets LUT 查表 + 颗粒/暗角），
            // 配方与 ricoh_bake.py 对齐；颗粒/暗角必须与 LutBandOps.recipeOf 逐项相同
            Style.RPOS -> processArriLut(app, input, Style.RPOS,
                AlexaLut.LUT_R_POS, 0.10f, 0.45f, onFallback)
            Style.RBLEACH -> processArriLut(app, input, Style.RBLEACH,
                AlexaLut.LUT_R_BLEACH, 0.16f, 0.60f, onFallback)
            Style.RCROSS -> processArriLut(app, input, Style.RCROSS,
                AlexaLut.LUT_R_CROSS, 0.14f, 0.55f, onFallback)
            Style.RRETRO -> processArriLut(app, input, Style.RRETRO,
                AlexaLut.LUT_R_RETRO, 0.16f, 0.55f, onFallback)
            Style.RHBW -> processArriLut(app, input, Style.RHBW,
                AlexaLut.LUT_R_HBW, 0.22f, 0.70f, onFallback)
            Style.RSTD -> processArriLut(app, input, Style.RSTD,
                AlexaLut.LUT_R_STD, 0.08f, 0.35f, onFallback)
            Style.RSOFT -> processArriLut(app, input, Style.RSOFT,
                AlexaLut.LUT_R_SOFT, 0.12f, 0.30f, onFallback)
            Style.RNEG -> processArriLut(app, input, Style.RNEG,
                AlexaLut.LUT_R_NEG, 0.12f, 0.40f, onFallback)
            Style.RSTREET -> processArriLut(app, input, Style.RSTREET,
                AlexaLut.LUT_R_STREET, 0.25f, 0.90f, onFallback)
            Style.RCROSS2 -> processArriLut(app, input, Style.RCROSS2,
                AlexaLut.LUT_R_CROSS2, 0.14f, 0.55f, onFallback)
            Style.SA -> processSA(app, input, onFallback)
        }
    }

    /** A 路线：参数缺失/异常时 StyleA 原字节返回（同一引用），按降级语义上报。 */
    private fun processSA(app: Context, input: ByteArray,
                          onFallback: ((Style) -> Unit)?): ByteArray {
        val out = StyleA.process(app, input, STYLE_A_ASSET)
        if (out === input) {
            onFallback?.invoke(Style.SA)
        }
        return out
    }

    /**
     * 自定义色彩：对 JPEG 应用运行时烘焙的 3D LUT（filesDir/luts，[AlexaLut.FILE_PREFIX] 引用）。
     *
     * 与内置风格不同，自定义色彩不加颗粒/暗角——用户给的是参考图，不是预设风格。
     * 唯一例外是 [CustomLutPost]：参考图聚合后的 tone curve 高光段斜率可能 > 1，
     * LUT 在该输入域局部增益会把输入 1/255 级起伏放大成可见斑驳（太阳/天空高光带），
     * 故在高光 × 低饱和区把输出往其引导滤波低频拉回一档——它压制的是参考图里
     * 并不存在的噪声，不是参考本身的影调/色相。不触发时零开销直通。
     * LUT 缺失/损坏时返回原图并回调 [onFallback]。
     */
    fun processLut(context: Context, jpeg: ByteArray, lutRef: String, onFallback: (() -> Unit)? = null): ByteArray {
        val app = context.applicationContext
        val input = ImageUtils.normalizeExifOrientation(jpeg)
        val out = AlexaLut.process(app, input, lutRef, CustomLutPost.get())
        if (CustomLutPost.lastNote.isNotEmpty()) {
            DiagLog.i("LutPost", CustomLutPost.lastNote)
        }
        if (out === input) {
            DiagLog.w("Engine", "自定义 LUT 不可用: $lutRef，输出原图")
            onFallback?.invoke()
            return out
        }
        return out
    }

    private fun processM3(app: Context, jpeg: ByteArray, onFallback: ((Style) -> Unit)?): ByteArray {
        // 完整链：LUT + monopan 黑白
        LegendaryPostProcessor.processM3(app, jpeg)?.let {
            if (it !== jpeg) return M3Mono.ensure(it)
        }
        // 降级旧链（filter + grain）+ 同样兜底黑白
        DiagLog.w("Engine", "M3 完整链不可用，降级旧链")
        val out = MadridLegendary.process(app, jpeg, "M3")
        onFallback?.invoke(Style.M3)
        return M3Mono.ensure(out)
    }

    private fun processM9(app: Context, jpeg: ByteArray, onFallback: ((Style) -> Unit)?,
                          allowCpuFallback: Boolean): ByteArray {
        // 完整链：styletrans + warm LUT（少数机型可用）
        LegendaryPostProcessor.processM9(app, jpeg)?.let { return it }
        // 降级 1：QNN CPU 后端补丁链（libQnnCpu.so，与 SoC 品牌无关）
        if (allowCpuFallback) {
            M9CpuFallback.run(app, jpeg)?.let {
                DiagLog.w("Engine", "M9 完整链不可用，CPU 补丁链接管")
                return it
            }
        }
        // 降级 1.25：蒸馏微网（整条 M9 重链蒸馏成 0.65MB 学生网，全分辨率 512 分块直出）
        M9Distill.run(app, jpeg)?.let {
            DiagLog.w("Engine", "M9 蒸馏微网链接管")
            return it
        }
        // 降级 1.5：ORT 神经网络降级链（全机型真 M9，约 10~25s）
        // B1：蒸馏链因 OOM/时间预算/像素预算退场时跳过重链——重链内存峰值更高、耗时 2~5 倍，
        // 此时代价是用户多等 20s 甚至进程被杀，直落纯 LUT 才是正确降级。
        if (distillSkipHeavy()) {
            DiagLog.w("Engine", "M9 蒸馏链 ${M9Distill.lastFail}，跳过 ORT 重链")
        } else {
            M9OrtFallback.run(app, jpeg)?.let {
                DiagLog.w("Engine", "M9 ORT 降级链接管")
                return it
            }
        }
        // 降级 2：纯 LUT
        DiagLog.w("Engine", "M9 降级纯 LUT (allowCpuFallback=$allowCpuFallback)${cpuNote()}")
        onFallback?.invoke(Style.M9)
        return MadridLegendary.process(app, jpeg, "M9")
    }

    /**
     * B1 分发保障：蒸馏链退场后，是否应该跳过更重的 ORT 重链。
     *
     * OOM / TIMEOUT / BUDGET 说明「这台机器吃不下这一档」——重链的模型更大、内存峰值更高、
     * 耗时是蒸馏链的 2~5 倍，再往上试只会把用户等待从 ~5s 拉到 25s，中低端机上还会直接
     * OOM 掉进程。这类失败一律直落纯 LUT。
     *
     * OTHER（资产缺失、图结构异常等）与机器能力无关，仍按原链继续尝试。
     */
    private fun distillSkipHeavy(): Boolean = when (M9Distill.lastFail) {
        M9Distill.Fail.OOM, M9Distill.Fail.TIMEOUT, M9Distill.Fail.BUDGET -> true
        else -> false
    }

    /**
     * M9「一体化蒸馏」：0.64MB 学生网全分辨率 512 分块直出（取代 styletrans+ColorFix 两段重网络）。
     * 降级：蒸馏链失败 → ORT 重链（M9OrtFallback）→ 纯 LUT。
     */
    private fun processM9D(app: Context, jpeg: ByteArray, onFallback: ((Style) -> Unit)?): ByteArray {
        M9Distill.run(app, jpeg)?.let {
            DiagLog.w("Engine", "M9D 蒸馏微网链完成")
            return it
        }
        if (distillSkipHeavy()) {
            DiagLog.w("Engine", "M9D 蒸馏链 ${M9Distill.lastFail}，跳过 ORT 重链")
        } else {
            DiagLog.w("Engine", "M9D 蒸馏链不可用，回落 ORT 重链")
            M9OrtFallback.run(app, jpeg)?.let { return it }
        }
        DiagLog.w("Engine", "M9D 降级纯 LUT")
        onFallback?.invoke(Style.M9D)
        return MadridLegendary.process(app, jpeg, "M9")
    }

    /**
     * L-经典：源机 RAW → DCP 二次映射到徕卡 M9 → sRGB 直出。
     *
     * 不叠 17U 调校表（cc15/tdl/gamma152/cv122）、不叠 StyleTrans —— M9 的 DCP 就是最终色彩。
     * JPG（无相机线性数据）或 DCP 缺失时回落 M9D。
     */
    private fun processLClassic(app: Context, input: ByteArray,
                                onFallback: ((Style) -> Unit)?,
                                exifFrom: ByteArray? = null,
                                target: String = "m9",
                                bw: Boolean = false,
                                cacheKey: String? = null): ByteArray {
        // 正常模式 DCP 链不做 HDR 合成（高光靠影调软肩）→ 跳过 luma 抽取，省 1–2s
        val fe = M9Frontend.b2y(app, input, useDcp = true, target = target, needLuma = false)
        if (fe != null) {
            val bmp = android.graphics.Bitmap.createBitmap(fe.argb, fe.w, fe.h,
                android.graphics.Bitmap.Config.ARGB_8888)
            // M9：DCP 已给准确色彩，补轻暖调；
            // GR3：DCP 底色直通校准，风格 LUT 在校准后施加（见下）；
            // GRBW：同一份 GR DCP，后段转高对比黑白。
            val styled = when {
                bw -> applyGrBwTone(bmp)
                target == "gr3" -> bmp
                target == "q3" -> {
                    // 浓郁：DCP + S 曲线/饱和，再补一层暖调（蓝调场景下 0.6 太弱，拉到 0.9）
                    val toned = applyQ3Tone(bmp)
                    val warmed = LegendaryPostProcessor.applyWarmLutBitmapBin(
                        app, toned, "lm_filter_param_m9_snapshot.bin", 0.2f, 0f, 0.3f) ?: toned
                    if (warmed !== toned) toned.recycle()
                    warmed
                }
                else -> {
                    // L-经典：LUT 只取极轻的暖色倾向，亮度/色温以相机直出为准
                    val warmed = LegendaryPostProcessor.applyWarmLutBitmapBin(
                        app, bmp, "lm_filter_param_m9_snapshot.bin", 0.2f, 0f, 0.3f) ?: bmp
                    if (warmed !== bmp) bmp.recycle()
                    warmed
                }
            }
            // 曝光校准：把 DCP 还原的亮度对齐相册观感（L_p50）；黑白跳过白平衡（bw）
            val leveled = alignExposure(app, styled, input, cacheKey, bw)
            // GR3：风格 LUT 在校准之后施加——绿→青色相旋转/降饱和是风格特征，
            // 若在校准前施加会被分段白平衡当「偏色」吃掉（GR 签名消失的根因）
            // 注意 GRBW 的 target 也是 "gr3"，必须排除（灰度图套彩色 LUT = 重新上色）
            val finalBmp = if (target == "gr3" && !bw) applyGrStyle(app, leveled) else leveled
            val out = ImageUtils.toJpeg(finalBmp, 95)
            finalBmp.recycle()
            return MadridLegendary.copyExif(exifFrom ?: input, out)
        }
        DiagLog.w("Engine", "$target 前段不可用（非 RAW 或 DCP 缺失），回落 M9D")
        onFallback?.invoke(if (target == "gr3") Style.GR3 else Style.L_CLASSIC)
        return processM9D(app, input, null)
    }

    /**
     * GR III 影调：提亮 0.3EV、轻 S 曲线、降饱和 12%、
     * 阴影偏青（-R +B）、高光偏黄（+R +G -B）—— 青绿街拍、肤色偏白。
     */
    internal fun applyGrTone(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) {
            val c = px[i]
            var r = ((c shr 16) and 0xFF) / 255f
            var g = ((c shr 8) and 0xFF) / 255f
            var b = (c and 0xFF) / 255f
            r = (r * 1.05f).coerceAtMost(1f)
            g = (g * 1.05f).coerceAtMost(1f)
            b = (b * 1.05f).coerceAtMost(1f)
            r = (r - 0.05f * (1 - r) * (1 - r) * (1 - r)).coerceIn(0f, 1f)
            g = (g - 0.05f * (1 - g) * (1 - g) * (1 - g)).coerceIn(0f, 1f)
            b = (b - 0.05f * (1 - b) * (1 - b) * (1 - b)).coerceIn(0f, 1f)
            val y = 0.299f * r + 0.587f * g + 0.114f * b
            r = y + (r - y) * 0.88f
            g = y + (g - y) * 0.88f
            b = y + (b - y) * 0.88f
            val sh = 1f - y
            r -= 0.015f * sh
            b += 0.02f * sh
            r += 0.01f * y
            g += 0.01f * y
            b -= 0.01f * y
            px[i] = (c and 0xFF000000.toInt()) or
                    ((r.coerceIn(0f, 1f) * 255 + 0.5f).toInt() shl 16) or
                    ((g.coerceIn(0f, 1f) * 255 + 0.5f).toInt() shl 8) or
                    (b.coerceIn(0f, 1f) * 255 + 0.5f).toInt()
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        src.recycle()
        return out
    }

    /**
     * GR III 风格 LUT（lut_gr3.bin，65³ 解析式烘焙：绿→青色相旋转、全局降饱和 0.86、
     * 暗部青影、低饱和白肤）。**必须在校准（alignExposure）之后施加**——
     * 青绿/降饱和是风格特征，在校准前施加会被分段白平衡当「偏色」修正掉。
     * LUT 加载失败回落旧版 applyGrTone（保底不空转）。
     */
    internal fun applyGrStyle(app: Context, src: Bitmap): Bitmap {
        val out = com.codex.lmapp.AlexaLut.applyToBitmap(
            app, src, com.codex.lmapp.AlexaLut.LUT_GR3)
        if (out != null) {
            src.recycle()
            DiagLog.i("Engine", "GR3 风格 LUT 完成")
            return out
        }
        DiagLog.w("Engine", "lut_gr3.bin 加载失败，回落 GR 影调")
        return applyGrTone(src)
    }

    /** LAB L 的 50% 分位（专业亮度指标，不受 RGB 加权影响）。 */
    internal fun labLp50(bmp: Bitmap): Float = labLp(bmp, 50)

    /** LAB L 的指定分位。 */
    internal fun labLp(bmp: Bitmap, pct: Int): Float {
        val w = bmp.width
        val h = bmp.height
        val step = maxOf(1, maxOf(w, h) / 256)
        val ys = (0 until h step step).toList()
        val xs = (0 until w step step).toList()
        val vals = FloatArray(ys.size * xs.size)
        var k = 0
        for (y in ys) for (x in xs) {
            val c = bmp.getPixel(x, y)
            val r = ((c shr 16) and 0xFF) / 255f
            val g = ((c shr 8) and 0xFF) / 255f
            val b = (c and 0xFF) / 255f
            val fy = (0.2126f * r + 0.7152f * g + 0.0722f * b)
            vals[k++] = (116f * Math.cbrt(fy.toDouble()).toFloat() - 16f)
        }
        java.util.Arrays.sort(vals)
        return vals[((vals.size - 1) * pct.coerceIn(0, 100)) / 100]
    }

    /** 全局增益 + 白平衡校正（R/B 中位比对齐基准），用于把 DCP 还原对齐相册观感。 */
    internal fun autoLevelWb(src: Bitmap, gain: Float, gR: Float): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val gB = (1.0 / Math.sqrt(gR.toDouble())).toFloat()
        for (i in px.indices) {
            val c = px[i]
            val r = (((c shr 16) and 0xFF) * gain * gR).toInt().coerceIn(0, 255)
            val g = (((c shr 8) and 0xFF) * gain).toInt().coerceIn(0, 255)
            val b = ((c and 0xFF) * gain * gB).toInt().coerceIn(0, 255)
            px[i] = (c and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        src.recycle()
        return out
    }

    /**
     * 采样分段 R/B 通道中位（下采样，单趟）：返回
     * `[暗R,暗B,中R,中B,亮R,亮B,全图R,全图B]`；样本 <16 的段记 0（对齐时回退全图档）。
     * 分段界按 Rec.601 亮度：暗 <64、中 64..192、亮 >192。
     * [lumaMap] 非空时按「映射后的亮度」划段（用于校正前估计，保证与基准段语义一致）。
     *
     * **白点估计只认中性像素**（sat<0.15 且 mx≥16）：饱和像素（红墙/蓝天/绿叶）会把
     * 风格色偏计成「白平衡误差」，把 GR 档的青绿签名等特征色当偏色修掉。
     * 中性样本不足的段记 0 回退全图档；全图档也优先用中性样本（总数 <64 才退回全像素，
     * 兜底整幅无中性色的图，如纯色墙面特写）。基准图与当前图同口径，对称无偏。
     */
    private fun bandRB(bmp: Bitmap, lumaMap: FloatArray? = null): FloatArray {
        val w = bmp.width
        val h = bmp.height
        val step = maxOf(1, maxOf(w, h) / 128)
        val rs = Array(3) { ArrayList<Float>() }
        val bs = Array(3) { ArrayList<Float>() }
        val rsAll = ArrayList<Float>()
        val bsAll = ArrayList<Float>()
        val rsAllAny = ArrayList<Float>()
        val bsAllAny = ArrayList<Float>()
        for (y in 0 until h step step) for (x in 0 until w step step) {
            val c = bmp.getPixel(x, y)
            val r = ((c shr 16) and 0xFF).toFloat()
            val g = ((c shr 8) and 0xFF).toFloat()
            val b = (c and 0xFF).toFloat()
            val mx = maxOf(r, g, b)
            val mn = minOf(r, g, b)
            val neutral = (mx - mn) < 0.15f * mx && mx >= 16f
            val l0 = 0.299f * r + 0.587f * g + 0.114f * b
            val l = if (lumaMap != null) lumaMap[l0.toInt().coerceIn(0, 255)] else l0
            val band = when {
                l < 64f -> 0
                l <= 192f -> 1
                else -> 2
            }
            rsAllAny.add(r); bsAllAny.add(b)
            if (neutral) {
                rs[band].add(r); bs[band].add(b)
                rsAll.add(r); bsAll.add(b)
            }
        }
        val out = FloatArray(8)
        for (i in 0..2) {
            if (rs[i].size >= 16) {
                rs[i].sort(); bs[i].sort()
                out[i * 2] = rs[i][rs[i].size / 2]
                out[i * 2 + 1] = bs[i][bs[i].size / 2]
            }
        }
        if (rsAll.size >= 64) {
            rsAll.sort(); bsAll.sort()
            out[6] = rsAll[rsAll.size / 2]
            out[7] = bsAll[bsAll.size / 2]
        } else {
            // 整幅几乎没有中性色（纯色墙面/落日特写）：退回全像素口径，保底可估计
            rsAllAny.sort(); bsAllAny.sort()
            out[6] = rsAllAny[rsAllAny.size / 2]
            out[7] = bsAllAny[bsAllAny.size / 2]
        }
        return out
    }

    /**
     * 曝光 + 白平衡校准：
     *  亮度目标 = LibRaw 相册观感直出的 L_p50（厂商 ISP 的曝光策略）；
     *  白平衡目标 = 同一直出的 R/B 中位比——**按亮度分段估计**（暗部/中间/高光各一个修正比，
     *  段间 256 级线性插值平滑过渡）。单一全局比值无法兼顾「暗偏蓝、亮偏红」的分裂。
     *  修正比 f 钳位 [0.55, 2.00]（对称增益下单通道 ±√f ≈ ±41%，亮度中性）；通道增益 gR=√f、gB=1/√f（亮度中性，R/B 恰好命中 f，
     *  不再有旧版 gB=1/√gR 造成的 f×√f = 1.66 倍高光过冲）。
     * DCP 还原的是「相机响应」的绝对亮度与色温，与厂商 ISP 天然有偏差；这里对齐观感。
     *
     * @param bw 输入已是灰度图（GRBW）时传 true：灰度图 R=G=B，白平衡目标比恒为 1，
     *           若照常施加分段 R/B 增益会把基准图的色温差重新「画」回灰度图上
     *           （暖场景整体偏红棕、冷场景偏蓝，且按亮度分段不均匀）——
     *           故黑白只做亮度直方图匹配，白平衡增益恒 1。
     */
    internal fun alignExposure(app: Context, styled: Bitmap, dng: ByteArray,
                               cacheKey: String? = null, bw: Boolean = false): Bitmap {
        return try {
            // 基准 = 用户设置的「RAW 解码亮度」档位（App 对「相册观感」的定义，默认提亮）
            // 基准的 CDF/分段 RB 按 URI 缓存：同一张图多次点击不再重复解码（省 2–3s）
            val calibKey = cacheKey?.let { "$it|${SettingsStore.rawThr(app)}" }
            val calib = calibKey?.let { CalibCache.get(it) }
            val refCdf: FloatArray
            val refBands: FloatArray
            if (calib != null) {
                refCdf = calib.cdf
                refBands = calib.bands
            } else {
                val arr = RawDecoder.nativeDecodeWithThr(dng, SettingsStore.rawThr(app))
                val ref = if (arr != null && arr.size >= 3 && arr[0] > 0 && arr[1] > 0)
                    Bitmap.createBitmap(arr, 2, arr[0], arr[0], arr[1], Bitmap.Config.ARGB_8888)
                else null
                if (ref == null) return styled
                refBands = bandRB(ref)
                refCdf = lumaCdf(ref)
                if (calibKey != null) CalibCache.put(calibKey, refCdf, refBands)
                ref.recycle()
            }
            // 直方图匹配 LUT 先建：当前图的分段划桶要用「映射后的目标亮度」——
            // 校准会改变亮度，若按校正前亮度划段，暗部暖化像素会跨段迁移污染中间调统计。
            val curCdf = lumaCdf(styled)
            val lut = FloatArray(256)
            var j = 0
            for (i in 0 until 256) {
                val p = curCdf[i]
                while (j < 255 && refCdf[j] < p) j++
                lut[i] = i + 0.7f * (j - i)
            }
            val gRLut = FloatArray(256)
            val gBLut = FloatArray(256)
            if (bw) {
                // 黑白：跳过分段白平衡（增益恒 1），只做亮度直方图匹配
                java.util.Arrays.fill(gRLut, 1f)
                java.util.Arrays.fill(gBLut, 1f)
            } else {
                val curBands = bandRB(styled, lut)
                // 分段白平衡增益：f = 目标 R/B ÷ 当前 R/B；任一侧段样本不足回退全图档
                fun gains(mr: Float, mb: Float, cr: Float, cb: Float): Pair<Float, Float> {
                    val f = ((mr / maxOf(mb, 1f)) / maxOf(cr / maxOf(cb, 1f), 0.01f))
                        .coerceIn(0.55f, 2.00f)
                    val g = Math.sqrt(f.toDouble()).toFloat()
                    return Pair(g, 1f / g)
                }
                fun bandOrFull(b: Int): Pair<Float, Float> =
                    if (refBands[b * 2] > 0f && curBands[b * 2] > 0f)
                        gains(refBands[b * 2], refBands[b * 2 + 1], curBands[b * 2], curBands[b * 2 + 1])
                    else gains(refBands[6], refBands[7], curBands[6], curBands[7])
                val (gdR, gdB) = bandOrFull(0)
                val (gmR, gmB) = bandOrFull(1)
                val (ghR, ghB) = bandOrFull(2)
                fun mix(a: Pair<Float, Float>, b: Pair<Float, Float>, t: Float) =
                    Pair(a.first + (b.first - a.first) * t, a.second + (b.second - a.second) * t)
                // 锚点 luma 32/128/224 之间线性插值成 256 级增益表（段边界平滑过渡防色带）
                for (l in 0 until 256) {
                    val g = when {
                        l < 32 -> Pair(gdR, gdB)
                        l < 128 -> mix(Pair(gdR, gdB), Pair(gmR, gmB), (l - 32) / 96f)
                        l < 224 -> mix(Pair(gmR, gmB), Pair(ghR, ghB), (l - 128) / 96f)
                        else -> Pair(ghR, ghB)
                    }
                    gRLut[l] = g.first
                    gBLut[l] = g.second
                }
                DiagLog.i("Engine",
                    "直方图匹配完成 wbR 暗=%.2f 中=%.2f 亮=%.2f".format(gdR, gmR, ghR))
            }
            // 4) 逐像素按亮度查表，RGB 等比缩放（保持色度），白平衡最后叠加
            //    增益按「映射后的目标亮度」索引：段归属与估计阶段一致
            val w = styled.width
            val h = styled.height
            val px = IntArray(w * h)
            styled.getPixels(px, 0, w, 0, 0, w, h)
            for (i in px.indices) {
                val c = px[i]
                val r = ((c shr 16) and 0xFF).toFloat()
                val g = ((c shr 8) and 0xFF).toFloat()
                val b = (c and 0xFF).toFloat()
                val curL = 0.299f * r + 0.587f * g + 0.114f * b
                val outL = lut[curL.toInt().coerceIn(0, 255)]
                val k = if (curL > 0.5f) outL / curL else 1f
                val li = outL.toInt().coerceIn(0, 255)
                val nr = (r * k * gRLut[li]).toInt().coerceIn(0, 255)
                val ng = (g * k).toInt().coerceIn(0, 255)
                val nb = (b * k * gBLut[li]).toInt().coerceIn(0, 255)
                px[i] = (c and 0xFF000000.toInt()) or (nr shl 16) or (ng shl 8) or nb
            }
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            out.setPixels(px, 0, w, 0, 0, w, h)
            styled.recycle()
            out
        } catch (t: Throwable) {
            DiagLog.w("Engine", "直方图匹配失败（保持原亮度）: ${t.message}")
            styled
        }
    }

    /** 256 级 Rec.601 亮度直方图的累积分布（0..1）。 */
    private fun lumaCdf(bmp: Bitmap): FloatArray {
        val w = bmp.width
        val h = bmp.height
        val step = maxOf(1, maxOf(w, h) / 256)
        val hist = IntArray(256)
        var total = 0
        for (y in 0 until h step step) for (x in 0 until w step step) {
            val c = bmp.getPixel(x, y)
            val l = (0.299f * ((c shr 16) and 0xFF) +
                    0.587f * ((c shr 8) and 0xFF) +
                    0.114f * (c and 0xFF)).toInt().coerceIn(0, 255)
            hist[l]++
            total++
        }
        val cdf = FloatArray(256)
        var acc = 0
        for (i in 0 until 256) {
            acc += hist[i]
            cdf[i] = acc.toFloat() / maxOf(total, 1)
        }
        return cdf
    }

    /**
     * Q3 影调：轻 S 曲线（暗部 −0.04 / 中间 +0.03 / 软肩 −0.10）+ 饱和 +8%。
     * Q3 的 DCP 已给「饱和、暖」的底色，这里只补「鲜亮」的对比。
     */
    internal fun applyQ3Tone(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        fun curve(v: Float): Float {
            val d = 1f - v
            // 暗部轻压 + 中间调轻提（-0.04 会整体偏暗；+0.02 提亮但不灰）
            var y = v - 0.02f * d * d * d + 0.02f * Math.sin(Math.PI * v.toDouble()).toFloat()
            if (v > 0.9f) {
                val t = (v - 0.9f) / 0.1f
                y -= 0.10f * t * t
            }
            return y.coerceIn(0f, 1f)
        }
        for (i in px.indices) {
            val c = px[i]
            val r0 = ((c shr 16) and 0xFF) / 255f
            val g0 = ((c shr 8) and 0xFF) / 255f
            val b0 = (c and 0xFF) / 255f
            // 整体提亮（中档：R×1.18 / G×1.14 / B×1.12，蓝调场景 R 极低，靠增益抬"鲜"）
            var r = (curve(r0) * 1.18f).coerceAtMost(1f)
            var g = (curve(g0) * 1.14f).coerceAtMost(1f)
            var b = (curve(b0) * 1.12f).coerceAtMost(1f)
            // 饱和 +20%（Q3 的德味是"浓"，不是"亮"）
            val y = 0.299f * r + 0.587f * g + 0.114f * b
            r = (y + (r - y) * 1.20f).coerceIn(0f, 1f)
            g = (y + (g - y) * 1.20f).coerceIn(0f, 1f)
            b = (y + (b - y) * 1.20f).coerceIn(0f, 1f)
            px[i] = (c and 0xFF000000.toInt()) or
                    ((r * 255f + 0.5f).toInt() shl 16) or
                    ((g * 255f + 0.5f).toInt() shl 8) or
                    (b * 255f + 0.5f).toInt()
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        src.recycle()
        return out
    }

    /**
     * GR 黑白（Hi-Contrast B&W）：亮度灰度 + 硬 S（实黑冲白）+ 粗颗粒。
     * 灰度用 Rec.601 亮度，避免彩色噪点残留。
     */
    internal fun applyGrBwTone(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val rnd = java.util.Random(0x5EEDBEEFL)
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            var y = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            // 硬 S：暗部轻压（保留层次），高光冲白
            y = (y - 0.10f * (1 - y) * (1 - y) * (1 - y) + 0.08f * y * y).coerceIn(0f, 1f)
            // 粗颗粒（暗部强、亮部弱）
            val k = 0.05f * (0.4f + 0.6f * (1f - y))
            val n = (rnd.nextFloat() + rnd.nextFloat() + rnd.nextFloat() - 1.5f) * 24f * k
            val v = (y * 255f + n).toInt().coerceIn(0, 255)
            px[i] = (c and 0xFF000000.toInt()) or (v shl 16) or (v shl 8) or v
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        src.recycle()
        return out
    }

    /**
     * 「完美档」：OffLineM9 后段全量管线（StyleTrans high + 真 ColorFix + LeicaFilter），
     * 不套色——M9 色彩由 OffLineM9 管线自带，避免二次套色。
     *
     * 风格差异（与各自降级链口径一致）：
     *   M9  : m9 snapshot 暖调 LUT，默认参数 0.6 / −0.95 / 0.3
     *   M9+ : M9P_DENOISE/EV/WARMTH + Java 侧激进后推（保持"激进版"语义）
     *   M10R: 先过 M10R LUT(filter) → m10r snapshot 暖调 → MadridShader 暗角/颗粒 0.3
     *
     * @param onProgress 阶段进度 0..100（处理线程回调）
     * @return 处理后 JPEG；失败返回 null（调用方提示失败，不改图）
     */
    fun processPerfect(context: Context, jpeg: ByteArray, style: Style,
                       dng: ByteArray? = null,
                       useDcp: Boolean = true,
                       onProgress: ((Int) -> Unit)? = null,
                       cacheKey: String? = null): ByteArray? {
        val app = context.applicationContext
        // ---- L-经典：RAW → 源机 DCP → 徕卡 M9 目标机 DCP（二次映射），仅 RAW ----
        if (dng != null && dng.isNotEmpty() && style == Style.L_CLASSIC) {
            val exifFrom = ImageUtils.normalizeExifOrientation(jpeg)
            return processLClassic(app, dng, null, exifFrom, "m9", false, cacheKey)
        }
        if (dng != null && dng.isNotEmpty() && style == Style.GR3) {
            val exifFrom = ImageUtils.normalizeExifOrientation(jpeg)
            return processLClassic(app, dng, null, exifFrom, "gr3", false, cacheKey)
        }
        if (dng != null && dng.isNotEmpty() && style == Style.GRBW) {
            val exifFrom = ImageUtils.normalizeExifOrientation(jpeg)
            return processLClassic(app, dng, null, exifFrom, "gr3", true, cacheKey)
        }
        if (dng != null && dng.isNotEmpty() && style == Style.L_Q3) {
            val exifFrom = ImageUtils.normalizeExifOrientation(jpeg)
            return processLClassic(app, dng, null, exifFrom, "q3", false, cacheKey)
        }
        // ---- RAW 完整 OffLineM9 管线（仅 PERFECT_M9：DCP 桥接 + 按焦距自动选主摄/长焦）----
        if (dng != null && dng.isNotEmpty() && style == Style.PERFECT_M9) {
            val exifFrom = ImageUtils.normalizeExifOrientation(jpeg)
            M9Perfect.runFull(app, dng, exifFrom, onProgress, useDcp = useDcp)?.let { out ->
                return out
            }
            DiagLog.w("Engine", "完美 M9 完整管线不可用，回落后段（JPEG 路径）")
        }
        var work = ImageUtils.normalizeExifOrientation(jpeg)
        if (style == Style.M10R) work = MadridLegendary.process(app, work, "M10R")
        val warmBin = if (style == Style.M10R) "lm_filter_param_m10r_snapshot.bin"
        else "lm_filter_param_m9_snapshot.bin"
        val denoise: Float
        val ev: Float
        val warmth: Float
        if (style == Style.M9P) {
            denoise = LegendaryPostProcessor.M9P_DENOISE
            ev = LegendaryPostProcessor.M9P_EV
            warmth = LegendaryPostProcessor.M9P_WARMTH
        } else {
            denoise = 0.6f
            ev = -0.95f
            warmth = 0.3f
        }
        val out = M9Perfect.run(app, work, denoise, ev, warmth, warmBin, onProgress) ?: return null
        return when (style) {
            Style.M9P -> boostSaturationContrast(out, M9P_BOOST_SATURATION, M9P_BOOST_CONTRAST, M9P_BOOST_WARM)
            Style.M10R -> MadridShader.applyToJpeg(out, 0.3f, 1f, JpegEnc.M9_FAMILY_QUALITY)
            else -> out
        }
    }

    private fun processM9Plus(app: Context, jpeg: ByteArray, onFallback: ((Style) -> Unit)?,
                              allowCpuFallback: Boolean): ByteArray {
        // 完整链：styletrans + 暖调 LUT（参数放大实测无效，保留同 M9）+ Java 侧色彩后推
        LegendaryPostProcessor.processM9Plus(app, jpeg)?.let {
            return boostSaturationContrast(it, M9P_BOOST_SATURATION, M9P_BOOST_CONTRAST, M9P_BOOST_WARM)
        }
        // 降级 1：QNN CPU styletrans + 补暖调 LUT + 同样色彩后推（保持激进语义）
        if (allowCpuFallback) {
            M9CpuFallback.run(app, jpeg)?.let { cpu ->
                DiagLog.w("Engine", "M9P 完整链不可用，CPU 补丁链接管")
                val warmed = LegendaryPostProcessor.applyWarmLut(
                    app, cpu, LegendaryPostProcessor.M9P_DENOISE,
                    LegendaryPostProcessor.M9P_EV, LegendaryPostProcessor.M9P_WARMTH) ?: cpu
                return boostSaturationContrast(warmed, M9P_BOOST_SATURATION, M9P_BOOST_CONTRAST, M9P_BOOST_WARM)
            }
        }
        // 降级 1.25：蒸馏微网 + M9P 暖调参数 + 同款色彩后推（保持激进语义）
        M9Distill.run(app, jpeg, LegendaryPostProcessor.M9P_DENOISE,
            LegendaryPostProcessor.M9P_EV, LegendaryPostProcessor.M9P_WARMTH)?.let {
            DiagLog.w("Engine", "M9P 蒸馏微网链接管")
            return boostSaturationContrast(it, M9P_BOOST_SATURATION, M9P_BOOST_CONTRAST, M9P_BOOST_WARM)
        }
        // 降级 1.5：ORT 神经网络降级链 + M9P 暖调参数 + 同款色彩后推（保持激进语义）
        if (distillSkipHeavy()) {
            DiagLog.w("Engine", "M9P 蒸馏链 ${M9Distill.lastFail}，跳过 ORT 重链")
        } else {
            M9OrtFallback.run(app, jpeg, LegendaryPostProcessor.M9P_DENOISE,
                LegendaryPostProcessor.M9P_EV, LegendaryPostProcessor.M9P_WARMTH)?.let {
                DiagLog.w("Engine", "M9P ORT 降级链接管")
                return boostSaturationContrast(it, M9P_BOOST_SATURATION, M9P_BOOST_CONTRAST, M9P_BOOST_WARM)
            }
        }
        // 降级 2：纯 M9 LUT + 同款色彩后推
        DiagLog.w("Engine", "M9P 降级纯 LUT (allowCpuFallback=$allowCpuFallback)${cpuNote()}")
        onFallback?.invoke(Style.M9P)
        val lut = MadridLegendary.process(app, jpeg, "M9")
        return boostSaturationContrast(lut, M9P_BOOST_SATURATION, M9P_BOOST_CONTRAST, M9P_BOOST_WARM)
    }

    /** ColorMatrix 饱和度+对比度+暖偏后推，解码/编码失败返回原字节。 */
    private fun boostSaturationContrast(jpeg: ByteArray, saturation: Float, contrast: Float,
                                        warmGain: Float = 0f): ByteArray {
        return try {
            val bmp = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
            val cm = android.graphics.ColorMatrix()
            cm.setSaturation(saturation)
            if (warmGain != 0f) {
                val w = android.graphics.ColorMatrix()
                w.setScale(1f + warmGain, 1f, 1f - warmGain, 1f)
                cm.postConcat(w)
            }
            val c = android.graphics.ColorMatrix()
            val s = contrast
            val t = 128f * (1f - s)   // 对比度绕中点 128 旋转的正确偏移，如 s=1.10 → t=-12.8
            c.set(floatArrayOf(
                s, 0f, 0f, 0f, t,
                0f, s, 0f, 0f, t,
                0f, 0f, s, 0f, t,
                0f, 0f, 0f, 1f, 0f))
            cm.postConcat(c)
            val paint = android.graphics.Paint()
            paint.colorFilter = android.graphics.ColorMatrixColorFilter(cm)
            val out = android.graphics.Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
            android.graphics.Canvas(out).drawBitmap(bmp, 0f, 0f, paint)
            bmp.recycle()
            // 后推增益（饱和 1.25 / 对比 1.10）会同步放大 8bit 量化台阶，且本方法自己就是
            // 一次「解码→矩阵→编码」的重量化点：蒸馏链上游的抖色在这里会被抹掉，必须在
            // 编码前补一次（幅度 1.0 LSB，与 M9Distill 出口同口径）。
            Dither.tpdf(out, 1.0f)
            val encoded = JpegEnc.encode(out, JpegEnc.M9_FAMILY_QUALITY)
            out.recycle()
            MadridLegendary.copyExif(jpeg, encoded)
        } catch (t: Throwable) {
            DiagLog.e("Engine", "色彩后推失败，返回原字节", t)
            jpeg
        }
    }

    private fun processM10R(app: Context, jpeg: ByteArray, onFallback: ((Style) -> Unit)?,
                            allowCpuFallback: Boolean): ByteArray {
        // 1. LUT filter（MadridLegendary，legend18 m10r bin）
        val lut = MadridLegendary.process(app, jpeg, "M10R")
        // 2. styletrans + 暖调 LUT（LegendaryPostProcessor，m10r bin）；失败保留 lut 降级
        val ai = LegendaryPostProcessor.processM10R(app, lut)
        if (ai == null) {
            // 降级 1：QNN CPU 后端补丁链
            val cpu = if (allowCpuFallback) M9CpuFallback.run(app, lut) else null
            if (cpu != null) {
                DiagLog.w("Engine", "M10R styletrans 失败，CPU 补丁链接管")
                return MadridShader.applyToJpeg(cpu, 0.3f, 1f, JpegEnc.M9_FAMILY_QUALITY)
            }
            // 降级 1.25：蒸馏微网（m10r 暖调 bin）+ 暗角
            M9Distill.run(app, lut, 0.6f, -0.95f, 0.3f,
                warmBin = "lm_filter_param_m10r_snapshot.bin")?.let {
                DiagLog.w("Engine", "M10R 蒸馏微网链接管")
                return MadridShader.applyToJpeg(it, 0.3f, 1f, JpegEnc.M9_FAMILY_QUALITY)
            }
            // 降级 1.5：ORT 神经网络降级链（m10r 暖调 bin）+ 暗角
            if (distillSkipHeavy()) {
                DiagLog.w("Engine", "M10R 蒸馏链 ${M9Distill.lastFail}，跳过 ORT 重链")
            } else {
                M9OrtFallback.run(app, lut, 0.6f, -0.95f, 0.3f,
                    warmBin = "lm_filter_param_m10r_snapshot.bin")?.let {
                    DiagLog.w("Engine", "M10R ORT 降级链接管")
                    return MadridShader.applyToJpeg(it, 0.3f, 1f, JpegEnc.M9_FAMILY_QUALITY)
                }
            }
            // 降级 2：纯 LUT + 暗角
            DiagLog.w("Engine", "M10R 降级纯 LUT+暗角 (allowCpuFallback=$allowCpuFallback)${cpuNote()}")
            onFallback?.invoke(Style.M10R)
        }
        // 3. 暗角 + 颗粒
        return MadridShader.applyToJpeg(ai ?: lut, 0.3f, 1f, JpegEnc.M9_FAMILY_QUALITY)
    }

    /**
     * 降级附注：CPU 补丁链最近一次的状态首行（exit=… / decode fail / 空）。
     * 原先由 diagNative() 去抓系统 logcat（需 READ_LOGS，分享版不申请该权限），
     * 现改为直接取进程内 M9CpuFallback.lastStatus，信息等价且零权限、零开销。
     */
    private fun cpuNote(): String {
        val st = M9CpuFallback.lastStatus?.lineSequence()?.firstOrNull()?.trim()
        return if (st.isNullOrEmpty()) "" else " cpu=$st"
    }

    private fun processM4(app: Context, jpeg: ByteArray, onFallback: ((Style) -> Unit)?): ByteArray {
        // Alexa/2049 青橙电影：固定 65³ 3D LUT（离线烘焙）
        val out = AlexaLut.process(app, jpeg)
        if (out === jpeg) {
            // LUT 失败：整链降级，回原图
            DiagLog.w("Engine", "M4 LUT 加载失败，输出原图")
            onFallback?.invoke(Style.M4)
            return out
        }
        // 轻暗角 + 颗粒收尾（密度独立于 M10R 0.3 / M13 0.18）
        return MadridShader.applyToJpeg(out, 0.22f)
    }

    /**
     * ARRI 家族统一收尾：assets 3D LUT 查表 → 颗粒 + 暗角。
     *
     * 网格边长由文件长度反推（33³/65³ 混用，见 AlexaLut#decode），配方与校验见
     * 预设参数与离线校验脚本。LUT 失败=输出原图并回调。
     */
    private fun processArriLut(app: Context, jpeg: ByteArray, style: Style, asset: String,
                               grain: Float, vignette: Float,
                               onFallback: ((Style) -> Unit)?): ByteArray {
        val out = AlexaLut.process(app, jpeg, asset)
        if (out === jpeg) {
            // LUT 失败：整链降级，回原图
            DiagLog.w("Engine", "${style.label} LUT 加载失败，输出原图")
            onFallback?.invoke(style)
            return out
        }
        return MadridShader.applyToJpeg(out, grain, vignette)
    }

    /** ARRI 709：Rec.709 观感直出（33³ LUT，中性低反差、轻微膝部压缩） */
    private fun processArri709(app: Context, jpeg: ByteArray, onFallback: ((Style) -> Unit)?): ByteArray =
        processArriLut(app, jpeg, Style.A709, AlexaLut.LUT_ARRI709, 0.14f, 0.70f, onFallback)

    /** Reveal：还原通透、低反差柔和（33³ LUT，灰阶中段近乎中性） */
    private fun processReveal(app: Context, jpeg: ByteArray, onFallback: ((Style) -> Unit)?): ByteArray =
        processArriLut(app, jpeg, Style.REVEAL, AlexaLut.LUT_ARRIREVEAL, 0.10f, 0.50f, onFallback)

    /** Dune：沙漠哑光——低饱和、蓝带压暗、绿植转黄绿（65³ LUT） */
    private fun processDune(app: Context, jpeg: ByteArray, onFallback: ((Style) -> Unit)?): ByteArray =
        processArriLut(app, jpeg, Style.DUNE, AlexaLut.LUT_ARRI_DUNE, 0.26f, 0.85f, onFallback)

    /** LaLaLand：黄昏绚丽——蓝紫霓虹提饱和、暖调高光（65³ LUT） */
    private fun processLaLaLand(app: Context, jpeg: ByteArray, onFallback: ((Style) -> Unit)?): ByteArray =
        processArriLut(app, jpeg, Style.LALALAND, AlexaLut.LUT_ARRI_LALA, 0.12f, 0.80f, onFallback)

    /** Joker：绿调阴郁——低饱和、绿带压向青绿、重颗粒暗角（33³ LUT） */
    private fun processJoker(app: Context, jpeg: ByteArray, onFallback: ((Style) -> Unit)?): ByteArray =
        processArriLut(app, jpeg, Style.JOKER, AlexaLut.LUT_ARRI_JOKER, 0.30f, 1.00f, onFallback)

    /**
     * CCD 家族统一收尾：SepLUT 打底 + 档位色彩层 → 颗粒/暗角（强度随档位，见 [PortraitFilm.Profile]）。
     *
     * 三档共用同一个 ONNX session（权重与档位无关），逐像素参数由 PortraitFilm 按档缓存。
     * SepLUT 不可用时降级 M9 纯 LUT（保持彩色胶片语义），并按实际档位回调。
     */
    private fun processCcd(app: Context, jpeg: ByteArray, profile: PortraitFilm.Profile,
                           onFallback: ((Style) -> Unit)?): ByteArray {
        val style = when (profile) {
            PortraitFilm.Profile.COOL -> Style.M13
            PortraitFilm.Profile.PINK -> Style.CCDP
            PortraitFilm.Profile.WARM -> Style.CCDW
        }
        val out = PortraitFilm.process(app, jpeg, profile)
        if (out != null) return MadridShader.applyToJpeg(out, profile.grain, profile.vignette)
        // 降级：SepLUT 不可用 → M9 纯 LUT 档
        DiagLog.w("Engine", "${style.id} SepLUT 失败(${PortraitFilm.lastError})，降级 M9 LUT")
        onFallback?.invoke(style)
        return MadridLegendary.process(app, jpeg, "M9")
    }

    private fun processLP9(app: Context, jpeg: ByteArray, onFallback: ((Style) -> Unit)?): ByteArray {
        // L-P9「P9 鲜艳」：测量式拟合 65³ 3D LUT（离线烘焙）
        // v2：pre 域色度清理（P9Post）——治"云斑显形"（LUT 饱和增益把云 vs 蓝天色度差放大 ×1.5）
        // 2026-10-28：回退到 v1.4.0 语义（用户验收版本：无门控全域清理 + 双次编码）
        val out = AlexaLut.process(app, jpeg, "lut_p9vibrant.bin", P9Post.get())
        if (out === jpeg) {
            // LUT 失败：整链降级，回原图
            DiagLog.w("Engine", "LP9 LUT 加载失败，输出原图")
            onFallback?.invoke(Style.LP9)
            return out
        }
        // 极轻暗角收尾（无颗粒，P9 直出干净；密度独立于 M4 0.22 / M13 0.18）
        return MadridShader.applyToJpeg(out, 0f, 0.3f)
    }

    /**
     * L-M9「一瞬 M9」：主路径 = Lm9Stats 统计对齐链（三区域软权重 + 三档 1D 曲线，
     * PC 对拍台 lm9v2_work/m2/stats_ref.py）；次路径 = Lm9Net 蒸馏微网（1.12MB int8，
     * 512 分块 + 64px 羽化重叠）；两条都不可用才回落 M9 正常链。
     *
     * 历史：更早的「65³ LUT + Lm9Post 局部算子」链已废弃——LUT 逐像素同映射，
     * 表达不了 M9 的 lux/CCT 条件化与空间自适应，只能靠手搓天空/肤色掩码补丁去凑。
     *
     * v16 起统计链带两层护栏（治灰白薄雾/云的絮状硬边色块）：
     *   1) 中性亮部归天空（NEUTRAL_ENABLED）：低饱和 + 中高亮的雾/云/白墙权重恒 1.0，
     *      不再被 other 档压暗 24~28%，分类方差归零；
     *   2) 权重场空间化（FIELD_ENABLED）：权重在探测图上算后高斯平滑再上采样，
     *      逐像素项只占 25%，消除类内噪声驱动的摆动。
     * 旧 skyDomain 单等效曲线补丁已停用（SKY_DOMAIN_ENABLED=false）。
     *
     * 无暗角无颗粒（M9 直出干净）。失败（OOM/资产缺失/推理异常）→ 回落 M9 正常链并提醒用户。
     */
    private fun processLM9(app: Context, jpeg: ByteArray, onFallback: ((Style) -> Unit)?,
                           allowCpuFallback: Boolean): ByteArray {
        // 主路径 v0：统计同源（非学习）。与目标风格池的统计量对齐；
        // 学习式微网目前仍偏暗（用离线目标训练所致），暂不作主路径，留作次路径与轨道 B 迭代。
        Lm9Stats.run(app, jpeg)?.let { return it }
        Lm9Net.run(app, jpeg)?.let {
            DiagLog.w("Engine", "L-M9 统计链不可用，走学习式微网")
            return it
        }
        DiagLog.w("Engine", "L-M9 两条链均不可用，回落 M9 正常链")
        onFallback?.invoke(Style.LM9)
        return processM9(app, jpeg, onFallback, allowCpuFallback)
    }
}
