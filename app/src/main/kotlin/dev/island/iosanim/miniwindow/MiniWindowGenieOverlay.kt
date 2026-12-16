package dev.island.iosanim.miniwindow

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.SurfaceControl
import android.view.View
import android.view.WindowManager
import dev.island.iosanim.hooks.SystemUiIslandRuntime
import java.lang.reflect.Method

/**
 * Full-screen AGSL RuntimeShader overlay in SystemUI that renders the curved macOS-Genie
 * S-curve suction funnel for returning mini-windows below `DynamicIslandWindow`.
 */
internal class MiniWindowGenieOverlay(private val host: SystemUiIslandRuntime.Host) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var view: GenieCanvasView? = null
    private var wm: WindowManager? = null
    private var attached = false
    private var captureUnavailable = false
    private var shaderUnavailable = false

    private var captureLayersMethod: Method? = null
    private var builderCtor: java.lang.reflect.Constructor<*>? = null
    private var setFrameScaleMethod: Method? = null
    private var setSecureMethod: Method? = null
    private var buildArgsMethod: Method? = null
    private var asBitmapMethod: Method? = null

    fun captureLeash(leash: SurfaceControl): Bitmap? {
        if (captureUnavailable || Build.VERSION.SDK_INT < 34 || !leash.isValid) return null
        return runCatching {
            ensureCaptureApi()
            val builder = builderCtor!!.newInstance(leash)
            setFrameScaleMethod?.invoke(builder, 0.75f)
            setSecureMethod?.invoke(builder, true)
            val args = buildArgsMethod!!.invoke(builder)
            val hardwareBuffer = captureLayersMethod!!.invoke(null, args) ?: return null
            asBitmapMethod!!.invoke(hardwareBuffer) as? Bitmap
        }.onFailure {
            captureUnavailable = true
            host.log(Log.WARN, "Mini-window ScreenCapture unavailable, falling back to flat suction", it)
        }.getOrNull()
    }

    fun showFrame(context: Context, bitmap: Bitmap, warp: MiniWindowEntryMotion.GenieWarp, blurPx: Float) {
        if (shaderUnavailable || Build.VERSION.SDK_INT < 33) return
        val appContext = context.applicationContext ?: context
        if (Looper.getMainLooper().isCurrentThread) {
            renderOnMain(appContext, bitmap, warp, blurPx)
        } else {
            mainHandler.post { renderOnMain(appContext, bitmap, warp, blurPx) }
        }
    }

    fun hide() {
        if (Looper.getMainLooper().isCurrentThread) {
            hideOnMain()
        } else {
            mainHandler.post { hideOnMain() }
        }
    }

    private fun ensureCaptureApi() {
        if (captureLayersMethod != null) return
        val scClass = Class.forName("android.window.ScreenCapture")
        val argsClass = Class.forName("android.window.ScreenCapture\$LayerCaptureArgs")
        val builderClass = Class.forName("android.window.ScreenCapture\$LayerCaptureArgs\$Builder")
        val shbClass = Class.forName("android.window.ScreenCapture\$ScreenshotHardwareBuffer")
        builderCtor = builderClass.getConstructor(SurfaceControl::class.java)
        setFrameScaleMethod = runCatching {
            builderClass.getMethod("setFrameScale", Float::class.javaPrimitiveType)
        }.getOrNull()
        setSecureMethod = runCatching {
            builderClass.getMethod("setCaptureSecureLayers", Boolean::class.javaPrimitiveType)
        }.getOrNull()
        buildArgsMethod = builderClass.getMethod("build")
        captureLayersMethod = scClass.getMethod("captureLayers", argsClass)
        asBitmapMethod = shbClass.getMethod("asBitmap")
    }

    private fun renderOnMain(context: Context, bitmap: Bitmap, warp: MiniWindowEntryMotion.GenieWarp, blurPx: Float) {
        if (!ensureOverlayView(context)) return
        val v = view ?: return
        v.update(bitmap, warp, blurPx)
        if (v.visibility != View.VISIBLE) {
            v.visibility = View.VISIBLE
        }
    }

    private fun hideOnMain() {
        val v = view ?: return
        v.clear()
        if (v.visibility != View.GONE) {
            v.visibility = View.GONE
        }
    }

    private fun ensureOverlayView(context: Context): Boolean {
        if (attached && view != null) return true
        val windowManager = wm ?: (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.also { wm = it }
            ?: return false
        return runCatching {
            val v = view ?: GenieCanvasView(context).also { view = it }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                title = "MiniWindowGenieOverlay"
            }
            v.visibility = View.GONE
            windowManager.addView(v, lp)
            attached = true
            true
        }.onFailure {
            shaderUnavailable = true
            host.log(Log.WARN, "Mini-window Genie overlay window unavailable", it)
        }.getOrDefault(false)
    }

    private inner class GenieCanvasView(context: Context) : View(context) {
        private val shader = RuntimeShader(GENIE_AGSL)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var currentBitmap: Bitmap? = null
        private var bitmapShader: BitmapShader? = null
        private var warp: MiniWindowEntryMotion.GenieWarp? = null
        private var appliedBlur = 0f

        init {
            setLayerType(LAYER_TYPE_HARDWARE, null)
        }

        fun update(bitmap: Bitmap, nextWarp: MiniWindowEntryMotion.GenieWarp, blurPx: Float) {
            if (currentBitmap !== bitmap) {
                currentBitmap = bitmap
                val bs = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                bitmapShader = bs
                shader.setInputShader("uTex", bs)
            }
            warp = nextWarp
            val clampedBlur = blurPx.coerceIn(0f, 36f)
            if (kotlin.math.abs(clampedBlur - appliedBlur) >= 1f) {
                appliedBlur = clampedBlur
                setRenderEffect(
                    if (clampedBlur >= 1f) RenderEffect.createBlurEffect(clampedBlur, clampedBlur, Shader.TileMode.CLAMP)
                    else null,
                )
            }
            invalidate()
        }

        fun clear() {
            warp = null
            currentBitmap = null
            bitmapShader = null
            if (appliedBlur != 0f) {
                appliedBlur = 0f
                setRenderEffect(null)
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = warp ?: return
            val bmp = currentBitmap ?: return
            if (!w.active || w.alpha <= 0f || bitmapShader == null) return
            shader.setFloatUniform("uTexSize", bmp.width.toFloat(), bmp.height.toFloat())
            shader.setFloatUniform("uTopY", w.topY)
            shader.setFloatUniform("uBotY", w.botY)
            shader.setFloatUniform("uTopCX", w.topCenterX)
            shader.setFloatUniform("uTopW", w.topWidth)
            shader.setFloatUniform("uBotCX", w.botCenterX)
            shader.setFloatUniform("uBotW", w.botWidth)
            shader.setFloatUniform("uRadius", w.radius)
            shader.setFloatUniform("uAlpha", w.alpha)
            shader.setFloatUniform("uCropTop", w.cropTop)
            shader.setFloatUniform("uCropH", w.cropH)
            paint.shader = shader
            val left = (minOf(w.topCenterX - w.topWidth * .5f, w.botCenterX - w.botWidth * .5f) - 4f).coerceAtLeast(0f)
            val right = (maxOf(w.topCenterX + w.topWidth * .5f, w.botCenterX + w.botWidth * .5f) + 4f).coerceAtMost(width.toFloat())
            val top = (w.topY - 4f).coerceAtLeast(0f)
            val bottom = (w.botY + 4f).coerceAtMost(height.toFloat())
            if (right > left && bottom > top) {
                canvas.drawRect(left, top, right, bottom, paint)
            }
        }
    }

    private companion object {
        const val GENIE_AGSL = """
            uniform shader uTex;
            uniform float2 uTexSize;
            uniform float uTopY;
            uniform float uBotY;
            uniform float uTopCX;
            uniform float uTopW;
            uniform float uBotCX;
            uniform float uBotW;
            uniform float uRadius;
            uniform float uAlpha;
            uniform float uCropTop;
            uniform float uCropH;

            half4 main(float2 fragCoord) {
                if (fragCoord.y < uTopY || fragCoord.y > uBotY || uAlpha <= 0.0) {
                    return half4(0.0);
                }
                float spanY = max(uBotY - uTopY, 1.0);
                float v = clamp((fragCoord.y - uTopY) / spanY, 0.0, 1.0);
                float sv = v * v * (3.0 - 2.0 * v);
                float cx = mix(uTopCX, uBotCX, sv);
                float hw = 0.5 * mix(uTopW, uBotW, sv);
                if (hw < 0.5) return half4(0.0);
                float dx = fragCoord.x - cx;
                if (abs(dx) > hw + 1.5) return half4(0.0);
                float r = min(uRadius, min(hw, 0.5 * spanY));
                float2 q = float2(abs(dx) - (hw - r), abs(fragCoord.y - 0.5 * (uTopY + uBotY)) - (0.5 * spanY - r));
                float dist = min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
                float edgeAlpha = clamp(0.5 - dist, 0.0, 1.0);
                if (edgeAlpha <= 0.0) return half4(0.0);
                float u = (dx / (2.0 * hw)) + 0.5;
                float texV = uCropTop + v * uCropH;
                half4 col = uTex.eval(float2(clamp(u, 0.0, 1.0) * uTexSize.x, clamp(texV, 0.0, 1.0) * uTexSize.y));
                float a = edgeAlpha * uAlpha;
                return half4(col.rgb * a, col.a * a);
            }
        """
    }
}
