package com.lmcamera.app

import android.content.Context
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.File

/**
 * EXIF 抄写：把源容器（HEIF 等）的 EXIF 标签逐条写进重编码后的 JPEG 工作字节。
 *
 * 为什么需要：Bitmap.compress 不写 EXIF，HEIF 导入的工作字节从生成那一刻起就没有
 * 机型/光圈/快门/ISO/日期/GPS；下游所有 copyExif 传递的源都是这串空元数据 → 导出丢拍摄参数。
 * （JPG 导入走原字节直通、天然带 EXIF；RAW 属另一档，本类只服务重编码入径。）
 *
 * 保真度：标准 IFD0 / ExifIFD / GPS IFD 全覆盖；**不含 MakerNote 与未知私有 tag**
 * （androidx ExifInterface 不暴露），IFD1 缩略图被丢弃。读取失败或任何异常一律返回原 JPEG（零副作用）。
 *
 * 实现约束（androidx exifinterface 1.3.7 实测 API）：
 * ① 没有 `getAttributes()`，无法枚举标签，故只能按下面的白名单逐项 `getAttribute`；
 * ② 只有无参 `saveAttributes()`（原地回写，要求实例由"文件路径"构造），没有 OutputStream 版本，
 *    所以先把目标字节落一个临时文件，抄完再读回来。
 */
object ExifTransplant {

    /**
     * 待抄写的 EXIF 标签白名单（仅包含 1.3.7 里真实存在的公开常量）。
     *
     * 刻意不收：Orientation（单独强制写 1）、ImageWidth/Length、PixelXDimension/PixelYDimension
     * （处理/缩放后与实际像素不符，严格查看器会显示旧尺寸）、Thumbnail 与各类 offset（指向文件内部结构）。
     */
    private val TAGS = arrayOf(
        // ---- IFD0：机型与描述 ----
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_ARTIST,
        ExifInterface.TAG_COPYRIGHT,
        ExifInterface.TAG_IMAGE_DESCRIPTION,
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_X_RESOLUTION,
        ExifInterface.TAG_Y_RESOLUTION,
        ExifInterface.TAG_RESOLUTION_UNIT,
        // ---- ExifIFD：时间 ----
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME,
        ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME,
        ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        // ---- ExifIFD：曝光/镜头（"拍摄参数"主体）----
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_EXPOSURE_PROGRAM,
        ExifInterface.TAG_EXPOSURE_MODE,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_SHUTTER_SPEED_VALUE,
        ExifInterface.TAG_APERTURE_VALUE,
        ExifInterface.TAG_MAX_APERTURE_VALUE,
        ExifInterface.TAG_BRIGHTNESS_VALUE,
        ExifInterface.TAG_METERING_MODE,
        ExifInterface.TAG_LIGHT_SOURCE,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_FLASH_ENERGY,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_FOCAL_PLANE_X_RESOLUTION,
        ExifInterface.TAG_FOCAL_PLANE_Y_RESOLUTION,
        ExifInterface.TAG_FOCAL_PLANE_RESOLUTION_UNIT,
        ExifInterface.TAG_SUBJECT_DISTANCE,
        ExifInterface.TAG_SUBJECT_DISTANCE_RANGE,
        ExifInterface.TAG_SUBJECT_AREA,
        ExifInterface.TAG_SUBJECT_LOCATION,
        ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
        ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_SCENE_CAPTURE_TYPE,
        ExifInterface.TAG_GAIN_CONTROL,
        ExifInterface.TAG_CONTRAST,
        ExifInterface.TAG_SATURATION,
        ExifInterface.TAG_SHARPNESS,
        ExifInterface.TAG_CUSTOM_RENDERED,
        ExifInterface.TAG_SENSING_METHOD,
        ExifInterface.TAG_FILE_SOURCE,
        ExifInterface.TAG_SCENE_TYPE,
        ExifInterface.TAG_CFA_PATTERN,
        ExifInterface.TAG_SPECTRAL_SENSITIVITY,
        ExifInterface.TAG_DEVICE_SETTING_DESCRIPTION,
        // ---- ExifIFD：感光度 ----
        ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_SENSITIVITY_TYPE,
        ExifInterface.TAG_STANDARD_OUTPUT_SENSITIVITY,
        ExifInterface.TAG_RECOMMENDED_EXPOSURE_INDEX,
        ExifInterface.TAG_ISO_SPEED,
        ExifInterface.TAG_ISO_SPEED_LATITUDE_YYY,
        ExifInterface.TAG_ISO_SPEED_LATITUDE_ZZZ,
        // ---- ExifIFD：机身/镜头标识 ----
        ExifInterface.TAG_LENS_MAKE,
        ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_LENS_SPECIFICATION,
        ExifInterface.TAG_LENS_SERIAL_NUMBER,
        ExifInterface.TAG_BODY_SERIAL_NUMBER,
        ExifInterface.TAG_CAMERA_OWNER_NAME,
        ExifInterface.TAG_IMAGE_UNIQUE_ID,
        ExifInterface.TAG_USER_COMMENT,
        // ---- ExifIFD：版本/色彩 ----
        ExifInterface.TAG_EXIF_VERSION,
        ExifInterface.TAG_FLASHPIX_VERSION,
        ExifInterface.TAG_COLOR_SPACE,
        ExifInterface.TAG_COMPONENTS_CONFIGURATION,
        ExifInterface.TAG_COMPRESSED_BITS_PER_PIXEL,
        // ---- GPS IFD（整段保留，缩略图内不重挖）----
        ExifInterface.TAG_GPS_VERSION_ID,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_SATELLITES,
        ExifInterface.TAG_GPS_STATUS,
        ExifInterface.TAG_GPS_MEASURE_MODE,
        ExifInterface.TAG_GPS_DOP,
        ExifInterface.TAG_GPS_SPEED_REF,
        ExifInterface.TAG_GPS_SPEED,
        ExifInterface.TAG_GPS_TRACK_REF,
        ExifInterface.TAG_GPS_TRACK,
        ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
        ExifInterface.TAG_GPS_IMG_DIRECTION,
        ExifInterface.TAG_GPS_MAP_DATUM,
        ExifInterface.TAG_GPS_PROCESSING_METHOD,
        ExifInterface.TAG_GPS_AREA_INFORMATION,
        ExifInterface.TAG_GPS_DIFFERENTIAL,
        ExifInterface.TAG_GPS_H_POSITIONING_ERROR,
        ExifInterface.TAG_GPS_DEST_LATITUDE_REF,
        ExifInterface.TAG_GPS_DEST_LATITUDE,
        ExifInterface.TAG_GPS_DEST_LONGITUDE_REF,
        ExifInterface.TAG_GPS_DEST_LONGITUDE,
        ExifInterface.TAG_GPS_DEST_BEARING_REF,
        ExifInterface.TAG_GPS_DEST_BEARING,
        ExifInterface.TAG_GPS_DEST_DISTANCE_REF,
        ExifInterface.TAG_GPS_DEST_DISTANCE,
    )

    /** 读取源容器的可抄 EXIF 字段；读不到返回 null（区别于「读到了但没有字段」的空表）。 */
    private fun pick(srcBytes: ByteArray): Map<String, String>? {
        return try {
            val src = ExifInterface(ByteArrayInputStream(srcBytes))
            val m = LinkedHashMap<String, String>()
            for (tag in TAGS) {
                val v = try {
                    src.getAttribute(tag)
                } catch (t: Throwable) {
                    null
                }
                if (!v.isNullOrEmpty()) m[tag] = v
            }
            m
        } catch (t: Throwable) {
            DiagLog.i("Exif", "源 EXIF 不可读（${t.javaClass.simpleName}）")
            null
        }
    }

    /**
     * 原地回填：把 [srcHeader]（源容器头部字节，仅需含 APP1）的 EXIF 写进 [jpegFile]。
     *
     * 用于 200MP 全像素直通导出——此时主图 60MB 级字节已在磁盘上，
     * 走 [copy] 的「读进内存 + 写临时文件 + 读回」会多付两次整幅拷贝。
     *
     * @return 是否完成回填（失败时文件保持原样）。
     */
    fun copyInPlace(
        context: Context,
        srcHeader: ByteArray,
        jpegFile: File,
        orientation: String = "1"
    ): Boolean {
        val picked = pick(srcHeader) ?: return false
        if (picked.isEmpty()) {
            DiagLog.i("Exif", "源容器无可抄 EXIF 字段（原地），跳过抄写")
            return false
        }
        return try {
            val dst = ExifInterface(jpegFile.absolutePath)
            for ((tag, value) in picked) dst.setAttribute(tag, value)
            dst.setAttribute(ExifInterface.TAG_ORIENTATION, orientation)
            dst.saveAttributes()
            DiagLog.i("Exif", "原地抄写 ${picked.size} 项 ori=$orientation " +
                "model=${picked[ExifInterface.TAG_MODEL] ?: "-"}")
            true
        } catch (t: Throwable) {
            DiagLog.w("Exif", "EXIF 原地抄写失败，保留原文件：${t.message}")
            false
        }
    }

    /**
     * 把 [srcBytes]（HEIF/JPEG 等 ExifInterface 可解析的容器）的 EXIF 写进 [dstJpeg]。
     *
     * @param orientation 写入的 Orientation 值。调用方经 [ImageUtils.resolveWorkOrientation]
     *   判定：像素已被摆正时写 "1"（否则查看器二次旋转），方向未被应用时沿用源值。
     * @return 带 EXIF 的新 JPEG 字节；源无 EXIF 或任何失败时返回 [dstJpeg] 原样。
     */
    fun copy(context: Context, srcBytes: ByteArray, dstJpeg: ByteArray, orientation: String = "1"): ByteArray {
        val picked = pick(srcBytes) ?: run {
            DiagLog.i("Exif", "源 EXIF 不可读，跳过抄写")
            return dstJpeg
        }
        if (picked.isEmpty()) {
            DiagLog.i("Exif", "源容器无可抄 EXIF 字段，跳过抄写")
            return dstJpeg
        }
        return write(context, picked, dstJpeg, orientation, "抄写")
    }

    /**
     * 伴生 JPG 合并抄写（小米专业模式 RAW 的补救入口）：
     * 主源（DNG）优先，伴生 JPG 只补主源没有的字段（GPS / 镜头 / 焦距）。
     *
     * 背景：小米 13/14/15 专业模式出的 DNG 不写 GPS、镜头、焦距（机型/曝光/时间齐全），
     * 同目录伴生 JPG 却带完整 EXIF；官方确认该缺陷不修。
     *
     * 主源已带 GPS 时**不调用** [companionProvider]，保证自带 GPS 的 RAW 零额外查询、零行为变化。
     *
     * @param companionProvider 惰性取伴生容器字节（调用方通常只读 EXIF 头部）；返回 null = 查不到。
     */
    fun copyWithCompanion(
        context: Context,
        primary: ByteArray,
        dstJpeg: ByteArray,
        orientation: String = "1",
        companionProvider: (() -> ByteArray?)? = null
    ): ByteArray {
        val primaryPicked = pick(primary)
        val provider = companionProvider
        val hasIso = hasUsable(primaryPicked, ExifInterface.TAG_ISO_SPEED_RATINGS) ||
            hasUsable(primaryPicked, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY) ||
            hasUsable(primaryPicked, ExifInterface.TAG_ISO_SPEED)
        val needCompanion = provider != null && (
            !hasUsable(primaryPicked, ExifInterface.TAG_GPS_LATITUDE) ||
                !hasUsable(primaryPicked, ExifInterface.TAG_GPS_LONGITUDE) ||
                !hasIso ||
                CORE_SHOT_TAGS.any { !hasUsable(primaryPicked, it) }
            )
        var companionPicked: Map<String, String>? = null
        if (needCompanion && provider != null) {
            companionPicked = try {
                provider()?.let { pick(it) }
            } catch (t: Throwable) {
                DiagLog.w("Exif", "伴生 EXIF 读取失败：${t.message}")
                null
            }
        }
        val merged = LinkedHashMap<String, String>()
        primaryPicked?.let { merged.putAll(it) }
        val added = ArrayList<String>(0)
        val replaced = ArrayList<String>(0)
        companionPicked?.let { m ->
            for ((tag, value) in m) {
                val old = merged[tag]
                if (old == null) {
                    merged[tag] = value
                    added += tag
                } else if (isPlaceholderValue(tag, old)) {
                    // 「有 tag 但值是 0/1 占位」（UltraRAW 常见）也算缺，允许伴生覆盖
                    merged[tag] = value
                    replaced += tag
                }
            }
        }
        if (merged.isEmpty()) {
            DiagLog.i("Exif", "主源/伴生均无可抄 EXIF 字段，跳过抄写")
            return dstJpeg
        }
        val gps = merged.keys.count { it.startsWith("GPS") }
        DiagLog.i(
            "Exif",
            "合并：主 ${primaryPicked?.size ?: 0} 项 + 伴生补 ${added.size} 项" +
                (if (replaced.isNotEmpty()) " / 覆盖占位 ${replaced.size} 项" else "") +
                "，GPS $gps 项" + (if (companionPicked == null) "（未查伴生）" else "")
        )
        if (added.isNotEmpty()) DiagLog.i("Exif", "伴生补入：${describeTags(added)}")
        if (replaced.isNotEmpty()) DiagLog.i("Exif", "占位覆盖：${describeTags(replaced)}")
        return write(context, merged, dstJpeg, orientation, "合并抄写")
    }

    /**
     * 落盘模板：1.3.7 只有原地 saveAttributes()，必须落临时文件；
     * JPEG 主图像数据是逐字节搬运，不重编码。
     */
    private fun write(
        context: Context,
        picked: Map<String, String>,
        dstJpeg: ByteArray,
        orientation: String,
        label: String
    ): ByteArray {
        val tmp = File(context.cacheDir, "exif_work_${System.nanoTime()}.jpg")
        return try {
            tmp.writeBytes(dstJpeg)
            val dst = ExifInterface(tmp.absolutePath)
            val failed = ArrayList<String>(0)
            for ((tag, value) in picked) {
                try {
                    dst.setAttribute(tag, value)
                } catch (t: Throwable) {
                    // 单个 tag 写入失败只跳过：伴生 JPG 会带进数组/UNDEFINED 类型 tag，
                    // 不能让一项不支持把整次抄写作废（否则连原有的机型/参数都没了）
                    failed += tag
                }
            }
            dst.setAttribute(ExifInterface.TAG_ORIENTATION, orientation)
            dst.saveAttributes()
            val out = tmp.readBytes()
            DiagLog.i("Exif", "$label ${picked.size} 项 ${dstJpeg.size}B→${out.size}B " +
                "ori=$orientation model=${picked[ExifInterface.TAG_MODEL] ?: "-"}")
            if (failed.isNotEmpty()) {
                DiagLog.w("Exif", "$label 跳过 ${failed.size} 项：${failed.joinToString(",")}")
            }
            out
        } catch (t: Throwable) {
            DiagLog.w("Exif", "EXIF $label 失败，保留原字节：${t.message}")
            dstJpeg
        } finally {
            tmp.delete()
        }
    }

    /**
     * 「有 tag 但值是占位」判定：只对物理上必须 > 0 的参数生效
     * （FNumber / ExposureTime / ISO / 焦距 / 焦平面分辨率；UltraRAW 常见 0/1 占位）。
     * APEX 类（ApertureValue / ShutterSpeedValue / BrightnessValue）的 0 是合法值，不在此列。
     */
    private fun isPlaceholderValue(tag: String, value: String?): Boolean {
        if (value.isNullOrBlank()) return true
        if (tag !in ZERO_INVALID_TAGS) return false
        val n = rationalToDouble(value) ?: return false
        return n <= 0.0
    }

    private fun hasUsable(picked: Map<String, String>?, tag: String): Boolean {
        val v = picked?.get(tag) ?: return false
        return !isPlaceholderValue(tag, v)
    }

    /** ExifInterface 的 RATIONAL 可能返回 "1.63" 或 "163/100"，两种都认。 */
    private fun rationalToDouble(v: String): Double? {
        val s = v.trim()
        val slash = s.indexOf('/')
        return try {
            if (slash > 0) {
                val a = s.substring(0, slash).trim().toDoubleOrNull() ?: return null
                val b = s.substring(slash + 1).trim().toDoubleOrNull() ?: return null
                if (b == 0.0) null else a / b
            } else {
                s.toDoubleOrNull()
            }
        } catch (t: Throwable) {
            null
        }
    }

    /** 日志用：折叠成「关键项点名 + GPS×n + Lens×n + 其它×n」，避免一次刷几十行。 */
    private fun describeTags(tags: List<String>): String {
        val gps = tags.count { it.startsWith("GPS") }
        val lens = tags.count { it.startsWith("Lens") }
        val shot = tags.filter { it in SHOT_TAG_SET }
        val other = tags.size - gps - lens - shot.size
        val sb = StringBuilder()
        if (shot.isNotEmpty()) sb.append(shot.joinToString(","))
        if (gps > 0) {
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append("GPS×").append(gps)
        }
        if (lens > 0) {
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append("Lens×").append(lens)
        }
        if (other > 0) {
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append("其它×").append(other)
        }
        return sb.toString()
    }

    /** 物理上必须 > 0 的拍摄参数：<= 0 视为占位（会被伴生覆盖）。 */
    private val ZERO_INVALID_TAGS = setOf(
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_FOCAL_PLANE_X_RESOLUTION,
        ExifInterface.TAG_FOCAL_PLANE_Y_RESOLUTION,
        ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_ISO_SPEED
    )

    /** 决定「要不要去查伴生」的核心参数（任一缺失/占位即查；ISO 在调用处按三选一判定）。 */
    private val CORE_SHOT_TAGS = arrayOf(
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_FOCAL_LENGTH
    )

    /** 日志里的「关键项点名」集合。 */
    private val SHOT_TAG_SET = setOf(
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_EXPOSURE_PROGRAM,
        ExifInterface.TAG_EXPOSURE_MODE,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_SHUTTER_SPEED_VALUE,
        ExifInterface.TAG_APERTURE_VALUE,
        ExifInterface.TAG_MAX_APERTURE_VALUE,
        ExifInterface.TAG_METERING_MODE,
        ExifInterface.TAG_LIGHT_SOURCE,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_SCENE_CAPTURE_TYPE,
        ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_ISO_SPEED,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL
    )
}
