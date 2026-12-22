package com.xposed.douyinhelper.util

import android.graphics.Bitmap
import java.lang.reflect.Method
import java.nio.ByteBuffer

/**
 * 用抖音自带的 libttheif_dec（com.bytedance.fresco.nativeheif.Heif）解码 vvic（HEIF + VVC）原图。
 *
 * 这条链路能让图片保存达到客户端显示质量：vvic 原图通常比 CDN 的 q80 JPEG 大一圈
 * （实测某图 vvic 1920×2592 / JPEG 1692×2284）。
 *
 * 仅使用反射 + 抖音进程内的类/库，不需要额外打包 VVC 解码器。
 * 失败时返回 null，调用方回退到标准 JPEG。
 */
object VvicDecoder {

    private const val TAG = "VvicDecoder"

    @Volatile
    private var available = false

    @Volatile
    private var initialized = false

    private var toRgba: Method? = null

    @Synchronized
    fun init(classLoader: ClassLoader) {
        if (initialized) return
        initialized = true
        try {
            val heifClass = Class.forName(
                "com.bytedance.fresco.nativeheif.Heif", false, classLoader
            )
            // 与 HeifBitmapFactoryImpl 中调用完全一致：
            // toRgba(byte[], ttHeifDecOpt, len, vvicDecOpt, vvicOptMode,
            //        heicWpp, heicThreads, vvicWpp, vvicThreads,
            //        sampleSize, rectLeft, rectTop, rectHeight, rectWidth, fixVvicDecode)
            toRgba = heifClass.getDeclaredMethod(
                "toRgba",
                ByteArray::class.java,
                Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType
            )
            available = true
            HookUtils.log("$TAG: bridge ready (com.bytedance.fresco.nativeheif.Heif)")
        } catch (t: Throwable) {
            available = false
            HookUtils.log("$TAG: 不可用: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    fun isAvailable(): Boolean = available && toRgba != null

    /**
     * 解码 vvic 字节；成功返回 ARGB_8888 Bitmap，失败 null。
     */
    fun decode(bytes: ByteArray): Bitmap? {
        if (!isAvailable()) return null
        return try {
            // 默认参数与抖音配置类 C15431Cat 的默认值一致（opt=false, threads=1, rect=-1 表示整图）
            val data = toRgba?.invoke(
                null,
                bytes,
                false, bytes.size,
                false, 0,
                false, 1,
                false, 1,
                1,
                -1, -1, -1, -1,
                false
            ) ?: return null

            val error = (HookUtils.getField(data, "error") as? Int) ?: -1
            val width = (HookUtils.getField(data, "width") as? Int) ?: 0
            val height = (HookUtils.getField(data, "height") as? Int) ?: 0
            val pixels = HookUtils.getField(data, "data") as? ByteArray

            HookUtils.log("$TAG: toRgba error=$error size=${width}x$height bytes=${pixels?.size ?: 0}")
            if (error != 0 || width <= 0 || height <= 0 || pixels == null) return null

            // 与 HeifData.newBitmap() 内部一致的构造方式，但不依赖其 X.0bOs 工具类
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
            bitmap
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 解码异常: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }
}
