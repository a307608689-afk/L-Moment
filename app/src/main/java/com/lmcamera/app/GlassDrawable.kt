package com.lmcamera.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import java.lang.ref.WeakReference

/**
 * 液态玻璃材质 Drawable 工厂（UI 翻新 B0 底座，Full 档配方于后续批对齐 Inkvol GlassSurface）。
 *
 * 两条实现路线：
 * - [glass]/[panel]/[glassSelected]：Inkvol GlassTier.None 降级路径（无 backdrop 时自动回退到它），
 *   观感 = 半透明渐变实底 + 1dp 描边 + 顶部内高光；
 * - [glassBlurred]：真透底玻璃（BlurBackdrop 小图采样 + vibrancy + **平面 tint 55/52** +
 *   **亮缘白 rim** + 内高光 + 上缘聚光），用于悬浮在预览画面之上的 chrome/面板/侧栏。
 *
 * 全部胶囊/圆角矩形统一从本工厂取背景；配合 GlassPressFeedback（无 ripple 按压缩放）
 * 即满足设计规范 §1「点击反馈几何一致性」。
 */
object GlassDrawable {

    /** 玻璃胶囊/圆角矩形（普通件，降级档）：radiusDp 为圆角半径（胶囊 = 半高） */
    fun glass(c: Context, radiusDp: Float): LayerDrawable = layer(
        c,
        LmTheme.glassTintTop(c),
        LmTheme.glassTintBottom(c),
        LmTheme.glassOutline(c),
        radiusDp,
    )

    /** 玻璃面板（面板件，降级档：adjPanel/弹窗卡，垫层与描边均实一档） */
    fun panel(c: Context, radiusDp: Float): LayerDrawable = layer(
        c,
        LmTheme.panelTint(c),
        LmTheme.panelTint(c),
        LmTheme.panelOutline(c),
        radiusDp,
    )

    /**
     * 真透底玻璃（Full 档，**严格照抄 GlassSurface 绘制序列**）：
     * vibrancy → blur([blurRadiusDp]：底栏 12 / 小件 8，对齐 Inkvol 调用点档位)
     * → lens(14dp/10dp，无色散) → highlight(宽 0.9dp、柔化 1.4dp、alpha 0.9 边缘柔光，
     * **无硬描边**)；surfaceTint 平面（白 52%/黑 55%）；内高光 0→0.85h 淡出；
     * **无投影**（源码 shadow = { null }）。
     * @param fallbackSolid 无底图回退：true = 预览区同底色实底（侧栏大面板）；false = 降级玻璃渐变
     */
    fun glassBlurred(
        c: Context,
        backdrop: BlurBackdrop,
        host: View,
        owner: View,
        radiusDp: Float,
        fallbackSolid: Boolean = false,
        blurRadiusDp: Float = 12f,
    ): Drawable = BlurredGlassDrawable(
        c, backdrop, host, owner,
        LmTheme.dp(c, radiusDp).toFloat(),
        fallbackSolid = fallbackSolid,
        blurRadiusPx = LmTheme.dp(c, blurRadiusDp).toFloat(),
    )

    /** 实底件（主按钮/选中 chip 底等）：纯色 + 可选描边 */
    fun solid(c: Context, color: Int, radiusDp: Float, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = LmTheme.dp(c, radiusDp).toFloat()
            setColor(color)
            strokeColor?.let { setStroke(LmTheme.dp(c, 1f), it) }
        }

    /** 玻璃选中态（降级档）：玻璃垫层与选中浸染色相混合（对齐 Inkvol selectedTint 语义） */
    fun glassSelected(c: Context, radiusDp: Float): LayerDrawable {
        val sel = LmTheme.selectedTint(c)
        return layer(
            c,
            mix(LmTheme.glassTintTop(c), sel, 0.65f),
            mix(LmTheme.glassTintBottom(c), sel, 0.65f),
            mix(LmTheme.glassOutline(c), sel, 0.5f),
            radiusDp,
        )
    }

    // ---------------- 内部 ----------------

    /**
     * lens 折射 AGSL —— **原样取自 io.github.kyant0:backdrop 2.0.1**
     * （com.kyant.backdrop.internal.ShadersKt 常量反汇编还原，非自写近似）：
     * 圆角矩形 SDF + 边缘折射位移 circleMap + 7 通道色散采样。
     * 走 Paint.setRuntimeShaderEffect(shader, "content")，content = 位图采样结果。
     */
    private const val LENS_AGSL = """
uniform shader content;

uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;
uniform float chromaticAberration;


float radiusAt(float2 coord, float4 radii) {
    if (coord.x >= 0.0) {
        if (coord.y <= 0.0) return radii.y;
        else return radii.z;
    } else {
        if (coord.y <= 0.0) return radii.x;
        else return radii.w;
    }
}

float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float outside = length(max(cornerCoord, 0.0)) - radius;
    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
    return outside + inside;
}

float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        return sign(coord) * normalize(max(cornerCoord, 0.0));
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}

float circleMap(float x) {
    return 1.0 - sqrt(1.0 - x * x);
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(coord, cornerRadii);

    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) {
        return content.eval(coord);
    }
    sd = min(sd, 0.0);

    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius) + depthEffect * normalize(centeredCoord));

    float2 refractedCoord = coord + d * grad;
    float dispersionIntensity = chromaticAberration * ((centeredCoord.x * centeredCoord.y) / (halfSize.x * halfSize.y));
    float2 dispersedCoord = d * grad * dispersionIntensity;

    half4 color = half4(0.0);

    half4 red = content.eval(refractedCoord + dispersedCoord);
    color.r += red.r / 3.5;
    color.a += red.a / 7.0;

    half4 orange = content.eval(refractedCoord + dispersedCoord * (2.0 / 3.0));
    color.r += orange.r / 3.5;
    color.g += orange.g / 7.0;
    color.a += orange.a / 7.0;

    half4 yellow = content.eval(refractedCoord + dispersedCoord * (1.0 / 3.0));
    color.r += yellow.r / 3.5;
    color.g += yellow.g / 3.5;
    color.a += yellow.a / 7.0;

    half4 green = content.eval(refractedCoord);
    color.g += green.g / 3.5;
    color.a += green.a / 7.0;

    half4 cyan = content.eval(refractedCoord - dispersedCoord * (1.0 / 3.0));
    color.g += cyan.g / 3.5;
    color.b += cyan.b / 3.0;
    color.a += cyan.a / 7.0;

    half4 blue = content.eval(refractedCoord - dispersedCoord * (2.0 / 3.0));
    color.b += blue.b / 3.0;
    color.a += blue.a / 7.0;

    half4 purple = content.eval(refractedCoord - dispersedCoord);
    color.r += purple.r / 7.0;
    color.b += purple.b / 3.0;
    color.a += purple.a / 7.0;

    return color;
}
"""

    /**
     * highlight 柔光 AGSL：照抄 Highlight 语义（SDF 与 lens 同源）——
     * 沿形状边界的高斯白光：`exp(-(sd/blur)²)`，边界处最亮（alpha 0.9），向内外 1.4dp 柔化。
     */
    private const val HIGHLIGHT_AGSL = """
uniform shader content;

uniform float2 size;
uniform float4 cornerRadii;
uniform float widthPx;
uniform float blurPx;
uniform float alpha;


float radiusAt(float2 coord, float4 radii) {
    if (coord.x >= 0.0) {
        if (coord.y <= 0.0) return radii.y;
        else return radii.z;
    } else {
        if (coord.y <= 0.0) return radii.x;
        else return radii.w;
    }
}

float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float outside = length(max(cornerCoord, 0.0)) - radius;
    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
    return outside + inside;
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = coord - halfSize;
    float radius = radiusAt(coord, cornerRadii);
    float sd = sdRoundedRect(centeredCoord, halfSize, radius);

    float w = exp(-(sd * sd) / (blurPx * blurPx));
    float glow = alpha * w;

    half4 c = content.eval(coord);
    c.rgb = mix(c.rgb, half3(1.0), glow);
    return c;
}
"""

    private fun layer(
        c: Context,
        top: Int,
        bottom: Int,
        outline: Int,
        radiusDp: Float,
    ): LayerDrawable {
        val r = LmTheme.dp(c, radiusDp).toFloat()

        val base = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = r
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            colors = intArrayOf(top, bottom)
            setStroke(LmTheme.dp(c, 1f), outline)
        }

        val glow = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = r
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            colors = intArrayOf(
                LmTheme.setColorAlpha(Color.WHITE, LmTheme.innerGlowAlpha),
                Color.TRANSPARENT,
            )
        }

        return LayerDrawable(arrayOf(base, glow))
    }

    /**
     * 真透底玻璃 Drawable（**严格照抄 GlassSurface 绘制序列**）：
     * - GPU 管线（API 31+）：RenderNode 位图偏移采样 → RenderEffect 链
     *   highlight ∘ lens ∘ blur ∘ vibrancy（与 drawBackdrop effects 顺序一致）；
     * - highlight：边缘柔光（宽 0.9dp / 柔化 1.4dp / alpha 0.9），**无硬描边**；
     * - tint：单色平面（深 Black55% / 浅 surface52%）；
     * - 内高光：白 8% 顶部洗光；**无投影**（源码 shadow = { null }）；
     * - API < 31：软件预糊回退（降级渐变）。
     */
    private class BlurredGlassDrawable(
        private val c: Context,
        backdrop: BlurBackdrop,
        host: View,
        owner: View,
        private val r: Float,
        private val fallbackSolid: Boolean = false,
        private val blurRadiusPx: Float,
    ) : Drawable() {

        private val backdropRef = WeakReference(backdrop)
        private val hostRef = WeakReference(host)
        private val ownerRef = WeakReference(owner)

        private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        private val matrix = android.graphics.Matrix()
        private var shader: BitmapShader? = null
        private var shaderSrc: Bitmap? = null

        /**
         * vibrancy：**严格照抄 backdrop 库 VibrantColorFilter 真值**
         * （ColorFilterKt 静态块：colorControlsColorFilter(brightness=0, contrast=1, saturation=1.5)）
         */
        private val vibrancy = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1.5f) })

        /** Full 档平面 tint：单色，无渐变（Inkvol drawRect(surfaceTint) 口径） */
        private val flatTint = LmTheme.glassTintFlat(c)

        /** 内高光：白 8% 顶部洗光（GlassSurface drawInnerGlow 口径） */
        private val glow = GradientDrawable().apply {
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            colors = intArrayOf(
                LmTheme.setColorAlpha(Color.WHITE, LmTheme.innerGlowAlpha),
                Color.TRANSPARENT,
            )
            cornerRadius = r
        }

        private val rr = FloatArray(8) { r }
        private val rectF = RectF()
        private val clip = Path()

        /** GPU 管线载体（路线 1）：RenderNode 录制位图采样 + RenderEffect 链合成 */
        private var renderNode: android.graphics.RenderNode? = null
        private var gpuKey = 0L
        private var gpuShaderSrc: Bitmap? = null
        private val gpuPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            rectF.set(b)
            clip.reset()
            clip.addRoundRect(rectF, rr, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clip)

            val bd = backdropRef.get()
            val hv = hostRef.get()
            val ow = ownerRef.get()
            val bm = bd?.bitmap
            // 路线 1（GPU 管线，API 31+）：RenderNode 录制位图采样 → RenderEffect 链
            // vibrancy(饱和1.5) → blur(12dp 真高斯) → lens(库里现成 AGSL)。
            // 与 backdrop 库 drawBackdrop 的机制逐项一致；低版本回退软件预糊路径。
            if (android.os.Build.VERSION.SDK_INT >= 31 &&
                bm != null && !bm.isRecycled && hv != null && ow != null && hv.width > 0
            ) {
                var ax = 0
                var ay = 0
                var cur: View? = ow
                while (cur != null && cur !== hv) {
                    ax += cur.left
                    ay += cur.top
                    cur = cur.parent as? View
                }
                drawGpuPipeline(canvas, b, bm, ax, ay)
            } else if (bm != null && !bm.isRecycled && hv != null && ow != null && hv.width > 0) {
                if (shaderSrc !== bm) {
                    shader = BitmapShader(bm, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                    shaderSrc = bm
                }
                var ax = 0
                var ay = 0
                var cur: View? = ow
                while (cur != null && cur !== hv) {
                    ax += cur.left
                    ay += cur.top
                    cur = cur.parent as? View
                }
                matrix.reset()
                val s = hv.width.toFloat() / bm.width
                matrix.setScale(s, s)
                matrix.postTranslate(-(b.left + ax).toFloat(), -(b.top + ay).toFloat())
                shader?.setLocalMatrix(matrix)
                paint.shader = shader
                paint.colorFilter = vibrancy
                canvas.drawRect(rectF, paint)
                paint.shader = null
                paint.colorFilter = null
            } else {
                // 无底图（空态/未快照）回退：
                // - fallbackSolid（侧栏大面板）= 预览区同底色实底（用户「同色一体」定稿）；
                // - 普通小件（按钮/chips）= 降级档玻璃渐变，保留玻璃层次（用户「改色改回去」）
                paint.colorFilter = null
                if (fallbackSolid) {
                    paint.shader = null
                    paint.setColor(LmTheme.previewBg(c))
                } else {
                    paint.shader = LinearGradient(
                        0f, b.top.toFloat(), 0f, b.bottom.toFloat(),
                        LmTheme.glassTintTop(c), LmTheme.glassTintBottom(c),
                        Shader.TileMode.CLAMP
                    )
                }
                canvas.drawRect(rectF, paint)
                paint.shader = null
            }
            // 平面 tint
            paint.colorFilter = null
            paint.shader = null
            paint.setColor(flatTint)
            canvas.drawRect(rectF, paint)
            // 内高光（上缘白洗光；GlassSurface drawInnerGlow 口径，无投影无暗影无硬描边）
            glow.setBounds(b)
            glow.draw(canvas)
            canvas.restore()
        }

        /**
         * GPU 管线绘制（API 31+，与 backdrop 库 drawBackdrop 同机制）：
         * RenderNode 录制「位图偏移采样」→ 挂 RenderEffect 链
         * lens(AGSL 原文) ∘ blur(12dp 真高斯) ∘ vibrancy(饱和 1.5)，一次 GPU 合成后画进画布。
         * node 坐标 = 本 view 局部坐标；采样矩阵把 node 坐标映射回 host 全屏快照。
         */
        @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.S)
        private fun drawGpuPipeline(canvas: Canvas, b: android.graphics.Rect, bm: Bitmap, ax: Int, ay: Int) {
            val w = b.width()
            val h = b.height()
            if (w <= 0 || h <= 0) return
            val hv = hostRef.get() ?: return
            val key = (w.toLong() shl 32) or h.toLong()

            val node = renderNode ?: android.graphics.RenderNode("lm-glass").also { renderNode = it }
            node.setPosition(0, 0, w, h)

            if (gpuShaderSrc !== bm) {
                shader = BitmapShader(bm, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                shaderSrc = bm
                gpuShaderSrc = bm
                gpuKey = 0L   // 底图换：矩阵需重设
            }
            // node 内坐标 (x,y) 对应 host 坐标 (x+b.left+ax, y+b.top+ay)
            val s = hv.width.toFloat() / bm.width
            matrix.reset()
            matrix.setScale(s, s)
            matrix.postTranslate((b.left + ax).toFloat(), (b.top + ay).toFloat())
            shader?.setLocalMatrix(matrix)

            val rec = node.beginRecording()
            rec.drawRect(0f, 0f, w.toFloat(), h.toFloat(), gpuPaint.apply { shader = this@BlurredGlassDrawable.shader })
            node.endRecording()

            if (gpuKey != key) {
                val blur = android.graphics.RenderEffect.createBlurEffect(
                    blurRadiusPx, blurRadiusPx, Shader.TileMode.CLAMP
                )
                val vib = android.graphics.RenderEffect.createColorFilterEffect(vibrancy)
                val lens = android.graphics.RenderEffect.createRuntimeShaderEffect(
                    lensShaderFor(w, h), "content"
                )
                val highlight = android.graphics.RenderEffect.createRuntimeShaderEffect(
                    highlightShaderFor(w, h), "content"
                )
                // 链序严格对齐 GlassSurface.drawBackdrop：vibrancy → blur → lens → highlight
                node.setRenderEffect(
                    android.graphics.RenderEffect.createChainEffect(
                        highlight,
                        android.graphics.RenderEffect.createChainEffect(
                            lens,
                            android.graphics.RenderEffect.createChainEffect(blur, vib)
                        )
                    )
                )
                gpuKey = key
            }
            canvas.drawRenderNode(node)
        }

        /**
         * highlight 柔光 shader：**照抄 Highlight 语义**（宽 0.9dp、柔化 1.4dp、alpha 0.9）——
         * 沿形状边缘的高斯白光，替代我自制的硬描边。SDF 与 lens 同源。
         */
        @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.S)
        private fun highlightShaderFor(w: Int, h: Int): android.graphics.RuntimeShader {
            val key = (w.toLong() shl 32) or h.toLong() or 0x400000000L
            if (hlShader == null || hlKey != key) {
                val rs = android.graphics.RuntimeShader(HIGHLIGHT_AGSL)
                rs.setFloatUniform("size", w.toFloat(), h.toFloat())
                rs.setFloatUniform("cornerRadii", r, r, r, r)
                rs.setFloatUniform("widthPx", LmTheme.dp(c, 1f).toFloat() * 0.9f)
                rs.setFloatUniform("blurPx", LmTheme.dp(c, 1f).toFloat() * 1.4f)
                rs.setFloatUniform("alpha", 0.9f)
                hlShader = rs
                hlKey = key
            }
            return hlShader!!
        }

        /** highlight 着色器缓存 */
        private var hlShader: android.graphics.RuntimeShader? = null
        private var hlKey = 0L

        /** lens 着色器缓存（按绘制尺寸重建，uniforms 与 GlassSurface 默认参数一致） */
        private var lensShader: android.graphics.RuntimeShader? = null
        private var lensKey = 0L
        private val density = c.resources.displayMetrics.density

        @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.S)
        private fun lensShaderFor(w: Int, h: Int): android.graphics.RuntimeShader {
            val key = (w.toLong() shl 32) or h.toLong()
            if (lensShader == null || lensKey != key) {
                val rs = android.graphics.RuntimeShader(LENS_AGSL)
                rs.setFloatUniform("size", w.toFloat(), h.toFloat())
                rs.setFloatUniform("offset", 0f, 0f)
                rs.setFloatUniform("cornerRadii", r, r, r, r)
                // GlassSurface 默认：refractionHeight 14dp / refractionAmount 10dp / 无色散
                rs.setFloatUniform("refractionHeight", 14f * density)
                rs.setFloatUniform("refractionAmount", 10f * density)
                rs.setFloatUniform("depthEffect", 0f)
                rs.setFloatUniform("chromaticAberration", 0f)
                lensShader = rs
                lensKey = key
            }
            return lensShader!!
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** alpha 感知的颜色混合：RGB 按 weight 混合，alpha 取两色较强者 */
    private fun mix(base: Int, over: Int, weight: Float): Int {
        val w = weight.coerceIn(0f, 1f)
        val r = (Color.red(base) * (1 - w) + Color.red(over) * w).toInt()
        val g = (Color.green(base) * (1 - w) + Color.green(over) * w).toInt()
        val b = (Color.blue(base) * (1 - w) + Color.blue(over) * w).toInt()
        val a = maxOf(Color.alpha(base), Color.alpha(over))
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }
}
