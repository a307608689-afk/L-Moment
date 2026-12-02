package com.lmcamera.app.dcp

import android.content.Context
import org.json.JSONObject

/**
 * DCP 配置库：从 assets/dcp 读取索引，按「机型 + 等效焦距」匹配源机配置，
 * 按镜头档返回 17U 目标机配置。
 *
 * 索引 `dcp/dcp_index.json`：
 * ```
 * { "targets": { "17U_WIDE": {"file": "xiaomi17u_wide.bin"}, ... },
 *   "sources": [ {"file": "src_xxx.bin", "model": "Xiaomi 15 Ultra Rear Wide Camera"}, ... ] }
 * ```
 *
 * 找不到源机配置（vivo / 子品牌 / 超广）时返回 null，由调用方退 DNG 内嵌 ColorMatrix。
 */
object DcpLibrary {

    class Entry(val file: String, val model: String)

    @Volatile private var loaded = false
    private var targets: Map<String, String> = emptyMap()
    private var sources: List<Entry> = emptyList()

    private fun ensure(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            try {
                val text = context.assets.open("dcp/dcp_index.json")
                    .use { String(it.readBytes(), Charsets.UTF_8) }
                val root = JSONObject(text)
                val tm = HashMap<String, String>()
                root.optJSONObject("targets")?.let { t ->
                    val keys = t.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        tm[k] = t.getJSONObject(k).getString("file")
                    }
                }
                val list = ArrayList<Entry>()
                root.optJSONArray("sources")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        list.add(Entry(o.getString("file"), o.getString("model")))
                    }
                }
                targets = tm
                sources = list
            } catch (t: Throwable) {
                // 索引缺失时保持空库，调用方自动退化
            }
            loaded = true
        }
    }

    /** 目标机配置：camera = main/tele。 */
    fun target(context: Context, camera: String): DcpProfile? {
        ensure(context)
        val key = if (camera == "tele") "17U_TELE" else "17U_WIDE"
        val file = targets[key] ?: return null
        return DcpProfile.load(context, "dcp/$file")
    }

    /**
     * 目标机：徕卡 M9（L-经典）。
     *
     * 与 17U 目标机的根本区别：M9 的 DCP 就是最终色彩，
     * 不能再叠 17U 的 cc15/tdl/gamma152/cv122（那是 17U 传感器空间的调校表）。
     */
    fun targetM9(context: Context): DcpProfile? {
        ensure(context)
        val file = targets["M9"] ?: return null
        return DcpProfile.load(context, "dcp/$file")
    }

    /** 目标机：理光 GR III（L-经典 通用框架，青绿街拍）。 */
    fun targetGr3(context: Context): DcpProfile? {
        ensure(context)
        val file = targets["GR3"] ?: return null
        return DcpProfile.load(context, "dcp/$file")
    }

    /** 目标机：徕卡 Q3（L-Q3，鲜亮浓郁的相机色彩）。 */
    fun targetQ3(context: Context): DcpProfile? {
        ensure(context)
        val file = targets["Q3"] ?: return null
        return DcpProfile.load(context, "dcp/$file")
    }

    /**
     * 源机配置：按 DNG Model 与等效焦距匹配。
     * 焦距 → 镜头关键词：<20 Ultrawide、20–60 Wide、>=60 Telephoto。
     */
    fun source(context: Context, model: String, focal35: Double): DcpProfile? {
        ensure(context)
        if (model.isBlank() || sources.isEmpty()) return null
        // DNG 的 Model 可能带内部型号后缀（如 "Xiaomi 15 Ultra/25019PNF3C"），先去掉再匹配
        val base = model.substringBefore("/").trim()
        val lens = when {
            focal35 <= 0.0 -> "Wide"
            focal35 < 20.0 -> "Ultrawide"
            focal35 < 60.0 -> "Wide"
            else -> "Telephoto"
        }
        fun matches(e: Entry): Boolean =
            e.model.contains(model, true) ||
                    (base.isNotEmpty() && e.model.contains(base, true))
        val strict = sources.firstOrNull { e ->
            matches(e) && e.model.contains(lens, true) &&
                    !(lens == "Wide" && e.model.contains("Ultrawide", true)) &&
                    !(lens == "Telephoto" && e.model.contains("Super Telephoto", true))
        }
        val loose = strict ?: sources.firstOrNull { e -> matches(e) }
        return loose?.let { DcpProfile.load(context, "dcp/${it.file}") }
    }

    /** 库是否可用（用于 UI 提示与开关默认值）。 */
    fun available(context: Context): Boolean {
        ensure(context)
        return targets.isNotEmpty() && sources.isNotEmpty()
    }
}
