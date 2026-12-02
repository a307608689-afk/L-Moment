#include <jni.h>
#include <android/log.h>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <sched.h>
#include "libraw/libraw.h"

#define LOG_TAG "RawDecoder"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

extern "C" {

/**
 * 提取 RAW 内嵌的厂商预览图（JPEG 字节）。
 * 厂商 ISP 渲染，色彩最准确；失败或无预览返回 null。
 */
JNIEXPORT jbyteArray JNICALL
Java_com_lmcamera_app_RawDecoder_nativeExtractPreview(JNIEnv *env, jclass, jbyteArray data) {
    if (data == nullptr) return nullptr;
    jsize len = env->GetArrayLength(data);
    if (len <= 0) return nullptr;
    jbyte *buf = env->GetByteArrayElements(data, nullptr);
    if (buf == nullptr) return nullptr;

    jbyteArray result = nullptr;
    libraw_data_t *raw = libraw_init(0);
    if (raw != nullptr) {
        if (libraw_open_buffer(raw, buf, len) == LIBRAW_SUCCESS) {
            if (libraw_unpack_thumb(raw) == LIBRAW_SUCCESS &&
                raw->thumbnail.tformat == LIBRAW_THUMBNAIL_JPEG &&
                raw->thumbnail.tlength > 0 && raw->thumbnail.thumb != nullptr) {
                result = env->NewByteArray(raw->thumbnail.tlength);
                if (result != nullptr) {
                    env->SetByteArrayRegion(result, 0, raw->thumbnail.tlength,
                                            (jbyte *) raw->thumbnail.thumb);
                }
            }
        }
        libraw_close(raw);
    }
    env->ReleaseByteArrayElements(data, buf, JNI_ABORT);
    return result;
}


/**
 * 解码实现。autoBrightThr 透传给 LibRaw：取直方图最亮该比例的分位点作为白点，
 * 0.01 为 LibRaw 默认（与旧版本行为完全一致）。
 */
static jintArray decodeInternal(JNIEnv *env, jbyteArray data, jfloat autoBrightThr) {
    if (data == nullptr) return nullptr;
    jsize len = env->GetArrayLength(data);
    if (len <= 0) return nullptr;

    jbyte *buf = env->GetByteArrayElements(data, nullptr);
    if (buf == nullptr) return nullptr;

    jintArray result = nullptr;
    libraw_data_t *raw = libraw_init(0);
    if (raw == nullptr) {
        env->ReleaseByteArrayElements(data, buf, JNI_ABORT);
        return nullptr;
    }

    do {
        if (libraw_open_buffer(raw, buf, len) != LIBRAW_SUCCESS) {
            LOGE("open_buffer failed");
            break;
        }
        // 显影参数：必须用相机白平衡（默认日光 WB 会导致严重色偏），sRGB 8bit 输出
        raw->params.use_camera_wb = 1;
        raw->params.use_auto_wb = 0;
        raw->params.output_color = 1;   // sRGB
        raw->params.output_bps = 8;
        raw->params.no_auto_bright = 0; // LibRaw 标准自动亮度
        raw->params.auto_bright_thr = autoBrightThr;
        if (libraw_unpack(raw) != LIBRAW_SUCCESS) {
            LOGE("unpack failed");
            break;
        }
        if (libraw_dcraw_process(raw) != LIBRAW_SUCCESS) {
            LOGE("dcraw_process failed");
            break;
        }
        libraw_processed_image_t *img = libraw_dcraw_make_mem_image(raw, nullptr);
        if (img == nullptr) {
            LOGE("make_mem_image failed");
            break;
        }

        int w = img->width;
        int h = img->height;
        int colors = img->colors; // 期望 3 (RGB)
        int bps = img->bits;      // 期望 8
        if (w <= 0 || h <= 0) {
            libraw_dcraw_clear_mem(img);
            break;
        }

        long total = (long) w * h;
        result = env->NewIntArray(2 + total);
        if (result == nullptr) {
            libraw_dcraw_clear_mem(img);
            break;
        }

        jint *out = env->GetIntArrayElements(result, nullptr);
        if (out == nullptr) {
            env->DeleteLocalRef(result);
            result = nullptr;
            libraw_dcraw_clear_mem(img);
            break;
        }

        out[0] = w;
        out[1] = h;
        unsigned char *p = img->data;
        if (colors == 3 && bps == 8) {
            for (long i = 0; i < total; i++) {
                int r = p[i * 3 + 0];
                int g = p[i * 3 + 1];
                int b = p[i * 3 + 2];
                out[2 + i] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        } else if (colors == 1 && bps == 8) {
            for (long i = 0; i < total; i++) {
                int g = p[i];
                out[2 + i] = 0xFF000000 | (g << 16) | (g << 8) | g;
            }
        } else {
            LOGI("unexpected colors=%d bps=%d, fallback to black", colors, bps);
            for (long i = 0; i < total; i++) out[2 + i] = 0xFF000000;
        }
        env->ReleaseIntArrayElements(result, out, 0);

        libraw_dcraw_clear_mem(img);
        LOGI("decoded %dx%d (colors=%d bps=%d)", w, h, colors, bps);
    } while (false);

    libraw_close(raw);
    env->ReleaseByteArrayElements(data, buf, JNI_ABORT);
    return result;
}

/** 解码 RAW 字节（LibRaw 默认 auto_bright_thr = 0.01）。失败返回 null。 */
JNIEXPORT jintArray JNICALL
Java_com_lmcamera_app_RawDecoder_nativeDecode(JNIEnv *env, jclass, jbyteArray data) {
    return decodeInternal(env, data, 0.01f);
}

/** 带 auto_bright_thr 的解码（RAW 解码亮度档位）。非法阈值回落到默认值。 */
JNIEXPORT jintArray JNICALL
Java_com_lmcamera_app_RawDecoder_nativeDecodeWithThr(JNIEnv *env, jclass, jbyteArray data,
                                                         jfloat autoBrightThr) {
    if (!(autoBrightThr > 0.0f) || autoBrightThr >= 0.5f) autoBrightThr = 0.01f;
    return decodeInternal(env, data, autoBrightThr);
}

/**
 * 线性解码（OffLineM9 前段输入）：LibRaw 16bit linear RAW，相机色彩空间。
 * 等价 rawpy.postprocess(gamma=(1,1), output_bps=16, output_color=raw, demosaic=AHD,
 * user_wb=mul, highlight=Clip, no_auto_bright=True)。
 *
 * 返回 direct ByteBuffer：前 8 字节 int w、int h，随后 w*h*3 个 u16（RGB 交错，本机字节序）。
 * 内存由 malloc 分配（堆外，不受 Java 堆限制），必须由 nativeFreeLinear 释放。
 */
JNIEXPORT jobject JNICALL
Java_com_lmcamera_app_RawDecoder_nativeDecodeLinear(JNIEnv *env, jclass, jbyteArray data,
                                                        jdoubleArray wbMul, jboolean half,
                                                        jboolean fastPreview) {
    if (data == nullptr) return nullptr;
    jsize len = env->GetArrayLength(data);
    if (len <= 0) return nullptr;
    jbyte *buf = env->GetByteArrayElements(data, nullptr);
    if (buf == nullptr) return nullptr;

    jobject direct = nullptr;
    libraw_data_t *raw = libraw_init(0);
    do {
        if (raw == nullptr) {
            LOGE("libraw_init failed (linear)");
            break;
        }
        if (libraw_open_buffer(raw, buf, len) != LIBRAW_SUCCESS) {
            LOGE("open_buffer failed (linear)");
            break;
        }

        float mul[4] = {1.0f, 1.0f, 1.0f, 1.0f};
        if (wbMul != nullptr && env->GetArrayLength(wbMul) >= 3) {
            jdouble *m = env->GetDoubleArrayElements(wbMul, nullptr);
            if (m != nullptr) {
                mul[0] = (float) m[0];
                mul[1] = (float) m[1];
                mul[2] = (float) m[2];
                mul[3] = (float) m[1];   // G2
                env->ReleaseDoubleArrayElements(wbMul, m, JNI_ABORT);
            }
        }

        // 与 OffLineM9 的 rawpy 调用逐项对齐（rawpy 的 user_wb 即 LibRaw 的 user_mul）
        for (int i = 0; i < 4; i++) raw->params.user_mul[i] = mul[i];
        LOGI("linear wbMul=[%.4f,%.4f,%.4f,%.4f]", mul[0], mul[1], mul[2], mul[3]);
        raw->params.use_camera_wb = 0;
        raw->params.use_auto_wb = 0;
        raw->params.output_color = 0;        // raw：保持相机色彩空间
        raw->params.output_bps = 16;
        raw->params.gamm[0] = 1.0f;          // gamma=(1,1) → 线性
        raw->params.gamm[1] = 1.0f;
        raw->params.no_auto_bright = 1;
        raw->params.bright = 1.0f;
        raw->params.highlight = 0;           // clip
        // 预览专用快速 demosaic（bilinear）：预览 1600px 下画质差异不可见，解码提速 ~3 倍；
        // 成片（fastPreview=false）保持 AHD，结果逐字节不变
        raw->params.user_qual = fastPreview ? 0 : 3;
        raw->params.half_size = half ? 1 : 0;

        if (libraw_unpack(raw) != LIBRAW_SUCCESS) {
            LOGE("unpack failed (linear)");
            break;
        }
        if (libraw_dcraw_process(raw) != LIBRAW_SUCCESS) {
            LOGE("dcraw_process failed (linear)");
            break;
        }
        libraw_processed_image_t *img = libraw_dcraw_make_mem_image(raw, nullptr);
        if (img == nullptr) {
            LOGE("make_mem_image failed (linear)");
            break;
        }
        LOGI("linear pre_mul=[%.4f,%.4f,%.4f,%.4f] maximum=%u",
             raw->color.pre_mul[0], raw->color.pre_mul[1],
             raw->color.pre_mul[2], raw->color.pre_mul[3], raw->color.maximum);
        {
            const unsigned short *dbg = (const unsigned short *) img->data;
            LOGI("linear px0=[%u,%u,%u]", dbg[0], dbg[1], dbg[2]);
        }

        int w = img->width;
        int h = img->height;
        int colors = img->colors;
        int bps = img->bits;
        if (w <= 0 || h <= 0 || colors != 3 || bps != 16) {
            LOGE("unexpected linear output %dx%d colors=%d bps=%d", w, h, colors, bps);
            libraw_dcraw_clear_mem(img);
            break;
        }

        size_t nbytes = (size_t) w * (size_t) h * 3u * 2u;
        unsigned char *mem = (unsigned char *) malloc(8 + nbytes);
        if (mem == nullptr) {
            LOGE("malloc %zu failed", nbytes);
            libraw_dcraw_clear_mem(img);
            break;
        }
        int *head = (int *) mem;
        head[0] = w;
        head[1] = h;
        // img->data 已是 LibRaw scale_colors 后的 16bit 线性数据（与 rawpy postprocess 一致），
        // 直接复制即可；不要再按白点二次缩放（会把整体亮度放大数倍、压扁分布，导致 AE 全错）。
        memcpy(mem + 8, img->data, nbytes);
        libraw_dcraw_clear_mem(img);

        direct = env->NewDirectByteBuffer(mem, (jlong) (8 + nbytes));
        if (direct == nullptr) {
            free(mem);
            LOGE("NewDirectByteBuffer failed");
            break;
        }
        LOGI("linear decoded %dx%d (%.1f MB)", w, h, nbytes / 1048576.0);
    } while (false);

    if (raw != nullptr) libraw_close(raw);
    env->ReleaseByteArrayElements(data, buf, JNI_ABORT);
    return direct;
}


/**
 * 线性 sRGB 解码（RAW 自适应曲线前段）：16bit 线性输出、sRGB 色彩空间、相机白平衡，
 * 关闭 LibRaw 自动亮度（白点与提亮完全交给上层曲线，避免二次缩放）。
 *
 * 等价 rawpy.postprocess(use_camera_wb=True, output_color=sRGB, output_bps=16,
 * gamma=(1,1), no_auto_bright=True, highlight=Clip, demosaic=AHD)。
 *
 * 返回 direct ByteBuffer：前 8 字节 int w、int h，随后 w*h*3 个 u16（RGB 交错，本机字节序）。
 * 内存由 malloc 分配，必须由 nativeFreeLinear 释放。
 */
JNIEXPORT jobject JNICALL
Java_com_lmcamera_app_RawDecoder_nativeDecodeLinearSrgb(JNIEnv *env, jclass, jbyteArray data) {
    if (data == nullptr) return nullptr;
    jsize len = env->GetArrayLength(data);
    if (len <= 0) return nullptr;
    jbyte *buf = env->GetByteArrayElements(data, nullptr);
    if (buf == nullptr) return nullptr;

    jobject direct = nullptr;
    libraw_data_t *raw = libraw_init(0);
    do {
        if (raw == nullptr) {
            LOGE("libraw_init failed (linear srgb)");
            break;
        }
        if (libraw_open_buffer(raw, buf, len) != LIBRAW_SUCCESS) {
            LOGE("open_buffer failed (linear srgb)");
            break;
        }

        raw->params.use_camera_wb = 1;
        raw->params.use_auto_wb = 0;
        raw->params.output_color = 1;        // sRGB
        raw->params.output_bps = 16;
        raw->params.gamm[0] = 1.0f;          // gamma=(1,1) → 线性
        raw->params.gamm[1] = 1.0f;
        raw->params.no_auto_bright = 1;
        raw->params.bright = 1.0f;
        raw->params.highlight = 0;           // clip
        raw->params.user_qual = 3;           // AHD
        raw->params.half_size = 0;

        if (libraw_unpack(raw) != LIBRAW_SUCCESS) {
            LOGE("unpack failed (linear srgb)");
            break;
        }
        if (libraw_dcraw_process(raw) != LIBRAW_SUCCESS) {
            LOGE("dcraw_process failed (linear srgb)");
            break;
        }
        libraw_processed_image_t *img = libraw_dcraw_make_mem_image(raw, nullptr);
        if (img == nullptr) {
            LOGE("make_mem_image failed (linear srgb)");
            break;
        }

        int w = img->width;
        int h = img->height;
        int colors = img->colors;
        int bps = img->bits;
        if (w <= 0 || h <= 0 || colors != 3 || bps != 16) {
            LOGE("unexpected linear srgb output %dx%d colors=%d bps=%d", w, h, colors, bps);
            libraw_dcraw_clear_mem(img);
            break;
        }

        size_t nbytes = (size_t) w * (size_t) h * 3u * 2u;
        unsigned char *mem = (unsigned char *) malloc(8 + nbytes);
        if (mem == nullptr) {
            LOGE("malloc %zu failed (linear srgb)", nbytes);
            libraw_dcraw_clear_mem(img);
            break;
        }
        int *head = (int *) mem;
        head[0] = w;
        head[1] = h;
        memcpy(mem + 8, img->data, nbytes);
        libraw_dcraw_clear_mem(img);

        direct = env->NewDirectByteBuffer(mem, (jlong) (8 + nbytes));
        if (direct == nullptr) {
            free(mem);
            LOGE("NewDirectByteBuffer failed (linear srgb)");
            break;
        }
        LOGI("linear sRGB decoded %dx%d (%.1f MB)", w, h, nbytes / 1048576.0);
    } while (false);

    if (raw != nullptr) libraw_close(raw);
    env->ReleaseByteArrayElements(data, buf, JNI_ABORT);
    return direct;
}


/**
 * 线性 sRGB 解码（探针版）：与 nativeDecodeLinearSrgb 参数完全一致，仅把
 * highlight 与 adjust_maximum_thr 暴露给调用方，用于验证「超白点是否被 clip」。
 *
 * 仅供 debug 诊断入口（BatchTestActivity mode=linprobe）使用；产品链固定调用
 * nativeDecodeLinearSrgb（两参数写死），本方法不参与任何出图路径。
 *
 * @param highlight LibRaw dcraw 高光模式：0=clip（现状）、2=Blend、5/6=Recon 类
 * @param amt       LibRaw adjust_maximum_thr：0.75 为默认（按直方图自动拉白点），
 *                  1.0 = 关闭自动调整（用相机白点，超白点才可能保留）
 */
JNIEXPORT jobject JNICALL
Java_com_lmcamera_app_RawDecoder_nativeDecodeLinearSrgbEx(
        JNIEnv *env, jclass, jbyteArray data, jint highlight, jfloat amt) {
    if (data == nullptr) return nullptr;
    jsize len = env->GetArrayLength(data);
    if (len <= 0) return nullptr;
    jbyte *buf = env->GetByteArrayElements(data, nullptr);
    if (buf == nullptr) return nullptr;

    jobject direct = nullptr;
    libraw_data_t *raw = libraw_init(0);
    do {
        if (raw == nullptr) {
            LOGE("libraw_init failed (linear srgb ex)");
            break;
        }
        if (libraw_open_buffer(raw, buf, len) != LIBRAW_SUCCESS) {
            LOGE("open_buffer failed (linear srgb ex)");
            break;
        }

        raw->params.use_camera_wb = 1;
        raw->params.use_auto_wb = 0;
        raw->params.output_color = 1;        // sRGB
        raw->params.output_bps = 16;
        raw->params.gamm[0] = 1.0f;          // gamma=(1,1) → 线性
        raw->params.gamm[1] = 1.0f;
        raw->params.no_auto_bright = 1;
        raw->params.bright = 1.0f;
        raw->params.user_qual = 3;           // AHD
        raw->params.half_size = 0;
        // 仅这两项与产品链不同（探针的自变量）
        raw->params.highlight = highlight;
        raw->params.adjust_maximum_thr = amt;

        if (libraw_unpack(raw) != LIBRAW_SUCCESS) {
            LOGE("unpack failed (linear srgb ex)");
            break;
        }
        if (libraw_dcraw_process(raw) != LIBRAW_SUCCESS) {
            LOGE("dcraw_process failed (linear srgb ex)");
            break;
        }
        libraw_processed_image_t *img = libraw_dcraw_make_mem_image(raw, nullptr);
        if (img == nullptr) {
            LOGE("make_mem_image failed (linear srgb ex)");
            break;
        }

        int w = img->width;
        int h = img->height;
        int colors = img->colors;
        int bps = img->bits;
        if (w <= 0 || h <= 0 || colors != 3 || bps != 16) {
            LOGE("unexpected linear srgb ex output %dx%d colors=%d bps=%d", w, h, colors, bps);
            libraw_dcraw_clear_mem(img);
            break;
        }

        size_t nbytes = (size_t) w * (size_t) h * 3u * 2u;
        unsigned char *mem = (unsigned char *) malloc(8 + nbytes);
        if (mem == nullptr) {
            LOGE("malloc %zu failed (linear srgb ex)", nbytes);
            libraw_dcraw_clear_mem(img);
            break;
        }
        int *head = (int *) mem;
        head[0] = w;
        head[1] = h;
        memcpy(mem + 8, img->data, nbytes);
        libraw_dcraw_clear_mem(img);

        direct = env->NewDirectByteBuffer(mem, (jlong) (8 + nbytes));
        if (direct == nullptr) {
            free(mem);
            LOGE("NewDirectByteBuffer failed (linear srgb ex)");
            break;
        }
        LOGI("linear-ex decoded hl=%d amt=%.2f %dx%d (%.1f MB)",
             highlight, (double) amt, w, h, nbytes / 1048576.0);
    } while (false);

    if (raw != nullptr) libraw_close(raw);
    env->ReleaseByteArrayElements(data, buf, JNI_ABORT);
    return direct;
}


/** 释放 nativeDecodeLinear 的堆外缓冲。 */
JNIEXPORT void JNICALL
Java_com_lmcamera_app_RawDecoder_nativeFreeLinear(JNIEnv *env, jclass, jobject buffer) {
    if (buffer == nullptr) return;
    void *addr = env->GetDirectBufferAddress(buffer);
    if (addr != nullptr) free(addr);
}

/**
 * 分配一块 malloc 堆外缓冲并包装成 direct ByteBuffer（仅字节容量，无格式约定）。
 * 与 nativeDecodeLinear 同一所有权体系：返回值必须且只能由 nativeFreeLinear 释放。
 *
 * 2026-12-01 新增：half 兜底降采样（downsampleLinear2x）此前用
 * ByteBuffer.allocateDirect 分配，其内存归 Java GC（Cleaner）管，
 * 进 PreviewLinearCache 后被 LRU 逐出时 nativeFreeLinear 对它执行 free() =
 * 非法释放（双重所有权）→ SIGABRT「Pointer tag ... truncated」。
 * 降采样缓冲改走本方法分配后，缓存内所有缓冲统一为 native 所有权，逐出释放合法。
 */
JNIEXPORT jobject JNICALL
Java_com_lmcamera_app_RawDecoder_nativeAllocLinear(JNIEnv *env, jclass, jint bytes) {
    if (bytes <= 0) return nullptr;
    void *buf = malloc((size_t) bytes);
    if (buf == nullptr) return nullptr;
    return env->NewDirectByteBuffer(buf, (jlong) bytes);
}

// ---- 厂商引擎桥（包名去 leica 的兼容层）----
//
// 两个预编译厂商库（无源码）内部按旧包名静态注册 JNI 符号：
//   liblmembed.so     → Java_com_codex_leicaapp_LegendaryPostProcessor_*
//   libmadridlegend.so → Java_com_codex_leicaapp_MadridLegendary_*
// Java 侧包名已改为 com.codex.lmapp，JVM 按新名找符号必然失败；
// 这里在自研 librawdecoder.so 里实现新名符号，dlopen 厂商库后 dlsym 旧名转发。
// 函数签名必须与 Java 声明逐一严格一致（无重载 → 无签名修饰）。

static void *lmEngineLib(const char *name) {
    static void *warm = nullptr;
    static void *madrid = nullptr;
    if (strcmp(name, "liblmembed.so") == 0) {
        if (!warm) warm = dlopen(name, RTLD_NOW | RTLD_LOCAL);
        return warm;
    }
    if (strcmp(name, "libmadridlegend.so") == 0) {
        if (!madrid) madrid = dlopen(name, RTLD_NOW | RTLD_LOCAL);
        return madrid;
    }
    return nullptr;
}

static void *lmEngineSym(const char *lib, const char *sym) {
    void *h = lmEngineLib(lib);
    return h ? dlsym(h, sym) : nullptr;
}

JNIEXPORT jboolean JNICALL
Java_com_codex_lmapp_LegendaryPostProcessor_lmWarmEnsure(JNIEnv *, jclass) {
    return lmEngineLib("liblmembed.so") != nullptr ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_codex_lmapp_LegendaryPostProcessor_applyOriginalFilter(
        JNIEnv *env, jclass c, jobject b, jstring bin,
        jfloat lux, jfloat cct, jfloat zoom, jfloat time) {
    using Fn = jboolean (*)(JNIEnv *, jclass, jobject, jstring, jfloat, jfloat, jfloat, jfloat);
    static Fn fn = reinterpret_cast<Fn>(lmEngineSym(
            "liblmembed.so", "Java_com_codex_leicaapp_LegendaryPostProcessor_applyOriginalFilter"));
    if (!fn) return JNI_FALSE;
    return fn(env, c, b, bin, lux, cct, zoom, time);
}

JNIEXPORT jboolean JNICALL
Java_com_codex_lmapp_LegendaryPostProcessor_applyMonochrome(
        JNIEnv *env, jclass c, jobject b, jstring runner, jstring cache) {
    using Fn = jboolean (*)(JNIEnv *, jclass, jobject, jstring, jstring);
    static Fn fn = reinterpret_cast<Fn>(lmEngineSym(
            "liblmembed.so", "Java_com_codex_leicaapp_LegendaryPostProcessor_applyMonochrome"));
    if (!fn) return JNI_FALSE;
    return fn(env, c, b, runner, cache);
}

JNIEXPORT jboolean JNICALL
Java_com_codex_lmapp_LegendaryPostProcessor_applyStyle(
        JNIEnv *env, jclass c, jobject b, jstring runner, jstring cache,
        jstring models, jint rotation, jint lux, jint cct) {
    using Fn = jboolean (*)(JNIEnv *, jclass, jobject, jstring, jstring, jstring, jint, jint, jint);
    static Fn fn = reinterpret_cast<Fn>(lmEngineSym(
            "liblmembed.so", "Java_com_codex_leicaapp_LegendaryPostProcessor_applyStyle"));
    if (!fn) return JNI_FALSE;
    return fn(env, c, b, runner, cache, models, rotation, lux, cct);
}

JNIEXPORT jboolean JNICALL
Java_com_codex_lmapp_LegendaryPostProcessor_applyWarmOriginalFilter(
        JNIEnv *env, jclass c, jobject b, jstring bin,
        jfloat lux, jfloat cct, jfloat zoom, jfloat time,
        jfloat denoise, jfloat ev, jfloat warmth) {
    using Fn = jboolean (*)(JNIEnv *, jclass, jobject, jstring,
                            jfloat, jfloat, jfloat, jfloat, jfloat, jfloat, jfloat);
    static Fn fn = reinterpret_cast<Fn>(lmEngineSym(
            "liblmembed.so", "Java_com_codex_leicaapp_LegendaryPostProcessor_applyWarmOriginalFilter"));
    if (!fn) return JNI_FALSE;
    return fn(env, c, b, bin, lux, cct, zoom, time, denoise, ev, warmth);
}

JNIEXPORT jboolean JNICALL
Java_com_codex_lmapp_MadridLegendary_filter(
        JNIEnv *env, jclass c, jobject bitmap, jstring binPath,
        jfloat lux, jfloat cct, jfloat zoom, jfloat extra) {
    using Fn = jboolean (*)(JNIEnv *, jclass, jobject, jstring, jfloat, jfloat, jfloat, jfloat);
    static Fn fn = reinterpret_cast<Fn>(lmEngineSym(
            "libmadridlegend.so", "Java_com_codex_leicaapp_MadridLegendary_filter"));
    if (!fn) return JNI_FALSE;
    return fn(env, c, bitmap, binPath, lux, cct, zoom, extra);
}

JNIEXPORT jboolean JNICALL
Java_com_codex_lmapp_MadridLegendary_grain(
        JNIEnv *env, jclass c, jobject bitmap, jstring monopanRunnerPath, jstring cachePath) {
    using Fn = jboolean (*)(JNIEnv *, jclass, jobject, jstring, jstring);
    static Fn fn = reinterpret_cast<Fn>(lmEngineSym(
            "libmadridlegend.so", "Java_com_codex_leicaapp_MadridLegendary_grain"));
    if (!fn) return JNI_FALSE;
    return fn(env, c, bitmap, monopanRunnerPath, cachePath);
}

/**
 * 绑定当前线程到 mask 指定的 CPU 集合（bit i = cpu i），返回旧掩码；失败返回 -1。
 * 线程亲和性批（CpuAffinity）：在 ORT createSession 前绑定调用线程，
 * ORT IntraOp 线程池子线程继承掩码，推理全程落在大核上。
 */
JNIEXPORT jlong JNICALL
Java_com_lmcamera_app_RawDecoder_cpuAffinityBind(JNIEnv *, jclass, jlong mask) {
    cpu_set_t old;
    CPU_ZERO(&old);
    if (sched_getaffinity(0, sizeof(old), &old) != 0) return -1;
    cpu_set_t next;
    CPU_ZERO(&next);
    for (int i = 0; i < CPU_SETSIZE && i < 64; ++i) {
        if (mask & (1LL << i)) CPU_SET(i, &next);
    }
    if (CPU_COUNT(&next) == 0) return -1;
    if (sched_setaffinity(0, sizeof(next), &next) != 0) return -1;
    jlong om = 0;
    for (int i = 0; i < CPU_SETSIZE && i < 64; ++i) {
        if (CPU_ISSET(i, &old)) om |= (1LL << i);
    }
    return om;
}

} // extern "C"
