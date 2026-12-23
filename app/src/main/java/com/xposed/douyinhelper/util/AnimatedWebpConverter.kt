package com.xposed.douyinhelper.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.squareup.gifencoder.GifEncoder
import com.squareup.gifencoder.ImageOptions
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * 动态 WebP 转 GIF。
 *
 * 抖音 41.7.0 的动态表情、`Emoji.animateUrl` 可能直接返回动态 WebP。
 * Android 没有公开的逐帧动画 WebP 解码 API，这里解析 RIFF/VP8X/ANIM/ANMF，
 * 把每个 ANMF 里的 ALPH+VP8（或 VP8L）重新封成独立静态 WebP，交给
 * BitmapFactory 解码，再按 ANMF 的偏移/混合/销毁标志合成，用 Square
 * gifencoder 编码为 GIF。GIF 不支持透明通道，画布铺白色（与 HEIF 转 GIF 一致）。
 */
object AnimatedWebpConverter {
    private const val TAG = "AnimatedWebpConverter"

    data class Conversion(val frameCount: Int, val gifBytes: ByteArray?)

    private data class Chunk(val id: String, val data: ByteArray)

    private data class Frame(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val durationMs: Int,
        val flags: Int,
        val chunks: List<Chunk>
    )

    private data class Animation(
        val width: Int,
        val height: Int,
        val loopCount: Int,
        val frames: List<Frame>
    )

    fun convert(bytes: ByteArray): Conversion? {
        return try {
            val animation = parse(bytes) ?: return null
            if (animation.frames.isEmpty()) return null
            if (animation.frames.size == 1) return Conversion(1, null)
            val gif = encode(animation)
            Conversion(animation.frames.size, gif)
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 解析动画 WebP 失败: ${t.message}")
            null
        }
    }

    private fun parse(bytes: ByteArray): Animation? {
        if (bytes.size < 12) return null
        if (String(bytes, 0, 4, Charsets.ISO_8859_1) != "RIFF" ||
            String(bytes, 8, 4, Charsets.ISO_8859_1) != "WEBP"
        ) return null
        val riffSize = readU32(bytes, 4)
        val limit = minOf(bytes.size, 8 + riffSize)
        if (limit < 12) return null

        var width = 0
        var height = 0
        var loopCount = 0
        var hasAnimation = false
        val frames = ArrayList<Frame>()
        var offset = 12
        while (offset + 8 <= limit) {
            val id = String(bytes, offset, 4, Charsets.ISO_8859_1)
            val size = readU32(bytes, offset + 4)
            val dataStart = offset + 8
            val dataEnd = dataStart + size
            if (size < 0 || dataEnd > limit) break
            when (id) {
                "VP8X" -> {
                    if (size >= 10) {
                        width = 1 + readU24(bytes, dataStart + 4)
                        height = 1 + readU24(bytes, dataStart + 7)
                    }
                }
                "ANIM" -> {
                    hasAnimation = true
                    if (size >= 6) loopCount = readU16(bytes, dataStart + 4)
                }
                "ANMF" -> {
                    val frame = parseFrame(bytes, dataStart, dataEnd)
                    if (frame != null) frames.add(frame)
                }
            }
            offset = dataEnd + (size and 1)
        }
        if (width <= 0 || height <= 0) return null
        if (frames.isEmpty()) return null
        if (frames.size == 1 && !hasAnimation) return null
        return Animation(width, height, loopCount, frames)
    }

    private fun parseFrame(bytes: ByteArray, start: Int, end: Int): Frame? {
        if (end - start < 16) return null
        val x = 2 * readU24(bytes, start)
        val y = 2 * readU24(bytes, start + 3)
        val width = 1 + readU24(bytes, start + 6)
        val height = 1 + readU24(bytes, start + 9)
        val duration = readU24(bytes, start + 12)
        val flags = bytes[start + 15].toInt() and 0xFF
        if (width <= 0 || height <= 0) return null

        val chunks = ArrayList<Chunk>()
        var offset = start + 16
        while (offset + 8 <= end) {
            val id = String(bytes, offset, 4, Charsets.ISO_8859_1)
            val size = readU32(bytes, offset + 4)
            val dataStart = offset + 8
            val dataEnd = dataStart + size
            if (size < 0 || dataEnd > end) break
            if (id == "ALPH" || id == "VP8 " || id == "VP8L") {
                chunks.add(Chunk(id, bytes.copyOfRange(dataStart, dataEnd)))
            }
            offset = dataEnd + (size and 1)
        }
        if (chunks.none { it.id == "VP8 " || it.id == "VP8L" }) return null
        return Frame(x, y, width, height, duration, flags, chunks)
    }

    private fun encode(animation: Animation): ByteArray? {
        val width = animation.width
        val height = animation.height
        if (width <= 0 || height <= 0) return null

        val out = ByteArrayOutputStream()
        val encoder = GifEncoder(out, width, height, 0)
        val full = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(full)
        val background = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        full.eraseColor(Color.WHITE)
        val pixels = IntArray(width * height)
        var processed = 0
        try {
            for (frame in animation.frames) {
                val frameBytes = buildFrameWebp(frame) ?: return null
                val decoded = BitmapFactory.decodeByteArray(
                    frameBytes, 0, frameBytes.size,
                    BitmapFactory.Options().apply {
                        inScaled = false
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                ) ?: return null
                try {
                    val left = frame.x.coerceAtLeast(0)
                    val top = frame.y.coerceAtLeast(0)
                    val right = minOf(width, frame.x + frame.width)
                    val bottom = minOf(height, frame.y + frame.height)
                    val blendWithPrevious = (frame.flags and 1) == 0

                    if (!blendWithPrevious) {
                        canvas.drawRect(
                            left.toFloat(), top.toFloat(),
                            right.toFloat(), bottom.toFloat(), background
                        )
                    }
                    canvas.drawBitmap(decoded, frame.x.toFloat(), frame.y.toFloat(), null)
                    full.getPixels(pixels, 0, width, 0, 0, width, height)
                    val delay = (if (frame.durationMs > 0) frame.durationMs else 100)
                        .coerceAtLeast(20)
                    val options = ImageOptions().setDelay(delay.toLong(), TimeUnit.MILLISECONDS)
                    encoder.addImage(pixels, width, options)
                    processed++

                    val dispose = (frame.flags and 2) != 0
                    if (dispose) {
                        canvas.drawRect(
                            left.toFloat(), top.toFloat(),
                            right.toFloat(), bottom.toFloat(), background
                        )
                    }
                } finally {
                    decoded.recycle()
                }
            }
            encoder.finishEncoding()
            val gif = out.toByteArray()
            HookUtils.log(
                "$TAG: 动画 WebP 转 GIF 完成 frames=$processed " +
                    "size=${gif.size} loop=${animation.loopCount}"
            )
            return gif
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 动画 WebP 转 GIF 失败: ${t.message}")
            return null
        } finally {
            try { full.recycle() } catch (_: Throwable) {}
        }
    }

    private fun buildFrameWebp(frame: Frame): ByteArray? {
        if (frame.width <= 0 || frame.height <= 0) return null
        val alpha = frame.chunks.any { it.id == "ALPH" || it.id == "VP8L" }
        val body = ByteArrayOutputStream()
        body.write("WEBP".toByteArray(Charsets.ISO_8859_1))

        val vp8x = ByteArray(10)
        vp8x[0] = (if (alpha) 0x10 else 0).toByte()
        writeU24(vp8x, 4, frame.width - 1)
        writeU24(vp8x, 7, frame.height - 1)
        writeChunk(body, "VP8X", vp8x)
        for (chunk in frame.chunks) {
            writeChunk(body, chunk.id, chunk.data)
        }

        val bodyBytes = body.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.ISO_8859_1))
        writeU32(out, bodyBytes.size)
        out.write(bodyBytes)
        return out.toByteArray()
    }

    private fun writeChunk(out: ByteArrayOutputStream, id: String, data: ByteArray) {
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        writeU32(out, data.size)
        out.write(data)
        if ((data.size and 1) == 1) out.write(0)
    }

    private fun readU16(b: ByteArray, off: Int): Int {
        return (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8)
    }

    private fun readU24(b: ByteArray, off: Int): Int {
        return (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16)
    }

    private fun readU32(b: ByteArray, off: Int): Int {
        return readU16(b, off) or (readU16(b, off + 2) shl 16)
    }

    private fun writeU24(b: ByteArray, off: Int, value: Int) {
        b[off] = (value and 0xFF).toByte()
        b[off + 1] = ((value shr 8) and 0xFF).toByte()
        b[off + 2] = ((value shr 16) and 0xFF).toByte()
    }

    private fun writeU32(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
        out.write((value shr 16) and 0xFF)
        out.write((value shr 24) and 0xFF)
    }
}
