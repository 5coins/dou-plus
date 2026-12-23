package com.xposed.douyinhelper.util

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.squareup.gifencoder.GifEncoder
import com.squareup.gifencoder.ImageOptions
import java.io.ByteArrayOutputStream
import java.lang.reflect.Method
import java.util.concurrent.TimeUnit

/**
 * 评论表情里的动态 HEIF（ftyp msf1）转 GIF。
 *
 * 使用抖音自带的动画解码器：
 * - com.bytedance.fresco.animatedheif.HeifImage
 * - com.bytedance.fresco.animatedheif.HeifFrame
 *
 * 解码器只能按帧渲染（renderFrame(width, height, bitmap)），GIF 编码用
 * Square 的纯 Java 库 com.squareup:gifencoder（不依赖 AWT）。
 * 该库不支持透明通道，这里把合成画布铺成白色。
 */
object AnimatedHeifConverter {
    private const val TAG = "AnimatedHeifConverter"

    data class Conversion(val frameCount: Int, val gifBytes: ByteArray?)

    private var initialized = false
    private var available = false

    private var createImage: Method? = null
    private var getFrameCount: Method? = null
    private var getWidth: Method? = null
    private var getHeight: Method? = null
    private var getFrameDurations: Method? = null
    private var getFrame: Method? = null
    private var disposeImage: Method? = null

    private var renderFrame: Method? = null
    private var getFrameWidth: Method? = null
    private var getFrameHeight: Method? = null
    private var getXOffset: Method? = null
    private var getYOffset: Method? = null
    private var getDurationMs: Method? = null
    private var isBlendWithPrevious: Method? = null
    private var shouldDispose: Method? = null
    private var disposeFrame: Method? = null

    fun init(classLoader: ClassLoader) {
        if (initialized) return
        initialized = true
        try {
            val imageCls = Class.forName(
                "com.bytedance.fresco.animatedheif.HeifImage", false, classLoader
            )
            val frameCls = Class.forName(
                "com.bytedance.fresco.animatedheif.HeifFrame", false, classLoader
            )
            createImage = imageCls.getMethod("create", ByteArray::class.java)
            getFrameCount = imageCls.getMethod("getFrameCount")
            getWidth = imageCls.getMethod("getWidth")
            getHeight = imageCls.getMethod("getHeight")
            getFrameDurations = imageCls.getMethod("getFrameDurations")
            getFrame = imageCls.getMethod("getFrame", Int::class.javaPrimitiveType)
            disposeImage = imageCls.getMethod("dispose")

            renderFrame = frameCls.getMethod(
                "renderFrame",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Bitmap::class.java
            )
            getFrameWidth = frameCls.getMethod("getWidth")
            getFrameHeight = frameCls.getMethod("getHeight")
            getXOffset = frameCls.getMethod("getXOffset")
            getYOffset = frameCls.getMethod("getYOffset")
            getDurationMs = frameCls.getMethod("getDurationMs")
            isBlendWithPrevious = frameCls.getMethod("isBlendWithPreviousFrame")
            shouldDispose = frameCls.getMethod("shouldDisposeToBackgroundColor")
            disposeFrame = frameCls.getMethod("dispose")

            available = true
            HookUtils.log("$TAG: 动画 HEIF 解码器已就绪")
        } catch (t: Throwable) {
            available = false
            HookUtils.log("$TAG: 不可用: ${t.message}")
        }
    }

    fun isAvailable(): Boolean = available

    /**
     * 解析 HEIF。返回 null 表示不是 HEIF 或解码器失败/不可用；
     * frameCount == 1 表示静态 HEIF；frameCount > 1 时 gifBytes 为转换结果（失败为 null）。
     */
    fun convert(bytes: ByteArray): Conversion? {
        if (!available) return null
        var image: Any? = null
        try {
            image = createImage?.invoke(null, bytes) ?: return null
            val frameCount = intOf(getFrameCount, image) ?: return null
            if (frameCount <= 0) return null
            if (frameCount == 1) return Conversion(1, null)
            val gifBytes = encodeGif(image, frameCount)
            return Conversion(frameCount, gifBytes)
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 解析动画 HEIF 失败: ${t.message}")
            return null
        } finally {
            try { disposeImage?.invoke(image) } catch (_: Throwable) {}
        }
    }

    private fun encodeGif(image: Any, frameCount: Int): ByteArray? {
        val width = intOf(getWidth, image) ?: return null
        val height = intOf(getHeight, image) ?: return null
        if (width <= 0 || height <= 0) return null
        val durations = try {
            getFrameDurations?.invoke(image) as? IntArray
        } catch (_: Throwable) {
            null
        }

        val out = ByteArrayOutputStream()
        val encoder = GifEncoder(out, width, height, 0)
        val full = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        full.eraseColor(Color.WHITE)
        val canvas = Canvas(full)
        val background = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val pixels = IntArray(width * height)
        var processed = 0
        try {
            for (i in 0 until frameCount) {
                val frame = getFrame?.invoke(image, i) ?: return null
                try {
                    val fw = intOf(getFrameWidth, frame) ?: return null
                    val fh = intOf(getFrameHeight, frame) ?: return null
                    if (fw <= 0 || fh <= 0) return null
                    val x = intOf(getXOffset, frame) ?: 0
                    val y = intOf(getYOffset, frame) ?: 0
                    val blend = boolOf(isBlendWithPrevious, frame) ?: false
                    val left = x.coerceAtLeast(0)
                    val top = y.coerceAtLeast(0)
                    val right = minOf(width, x + fw)
                    val bottom = minOf(height, y + fh)

                    if (!blend) {
                        canvas.drawRect(
                            left.toFloat(), top.toFloat(),
                            right.toFloat(), bottom.toFloat(), background
                        )
                    }
                    val frameBitmap = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
                    try {
                        renderFrame?.invoke(frame, fw, fh, frameBitmap)
                        canvas.drawBitmap(frameBitmap, x.toFloat(), y.toFloat(), null)
                    } finally {
                        frameBitmap.recycle()
                    }

                    full.getPixels(pixels, 0, width, 0, 0, width, height)
                    val delayMs = (durations?.getOrNull(i)
                        ?: intOf(getDurationMs, frame) ?: 100).coerceAtLeast(20)
                    val options = ImageOptions().setDelay(delayMs.toLong(), TimeUnit.MILLISECONDS)
                    encoder.addImage(pixels, width, options)
                    processed++

                    if (boolOf(shouldDispose, frame) == true) {
                        canvas.drawRect(
                            left.toFloat(), top.toFloat(),
                            right.toFloat(), bottom.toFloat(), background
                        )
                    }
                } finally {
                    try { disposeFrame?.invoke(frame) } catch (_: Throwable) {}
                }
            }
            encoder.finishEncoding()
            val bytes = out.toByteArray()
            HookUtils.log("$TAG: 动画 HEIF 转 GIF 完成 frames=$processed size=${bytes.size}")
            return bytes
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 动画 HEIF 转 GIF 失败: ${t.message}")
            return null
        } finally {
            try { full.recycle() } catch (_: Throwable) {}
        }
    }

    private fun intOf(method: Method?, target: Any): Int? {
        return try {
            (method?.invoke(target) as? Number)?.toInt()
        } catch (_: Throwable) {
            null
        }
    }

    private fun boolOf(method: Method?, target: Any): Boolean? {
        return try {
            method?.invoke(target) as? Boolean
        } catch (_: Throwable) {
            null
        }
    }
}
