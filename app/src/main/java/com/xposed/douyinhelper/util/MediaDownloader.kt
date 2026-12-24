package com.xposed.douyinhelper.util

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

enum class MediaKind { VIDEO, IMAGE, OTHER }

data class Downloaded(val bytes: ByteArray, val contentType: String)

/**
 * 媒体下载器
 *
 * - 支持多个候选 URL 依次回退（签名过期/403/内容不对时换下一个）
 * - 校验 Content-Type，避免把 HTML 错误页当视频存进相册
 * - Android 10+ 使用 MediaStore（Scoped Storage）
 */
object MediaDownloader {

    private const val TAG = "MediaDownloader"
    private const val BUFFER_SIZE = 8192
    private const val SAVE_DIR_NAME = "Dou+"

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/126.0.0.0 Mobile Safari/537.36"

    /**
     * 依次尝试 urls，成功一个即结束。
     */
    fun downloadFirst(
        context: Context,
        urls: List<String>,
        fileName: String,
        kind: MediaKind,
        onComplete: ((Uri?) -> Unit)? = null,
        onError: ((Throwable) -> Unit)? = null,
        saveDir: String = SAVE_DIR_NAME,
        onProgress: ((Long, Long) -> Unit)? = null
    ) {
        if (urls.isEmpty()) {
            onError?.invoke(IOException("没有可用的下载地址"))
            return
        }
        Thread {
            var lastError: Throwable? = null
            for ((index, url) in urls.withIndex()) {
                val host = try { Uri.parse(url).host } catch (_: Throwable) { null }
                try {
                    HookUtils.log("$TAG: [$kind] 尝试候选 ${index + 1}/${urls.size} host=$host")
                    val connection = createConnection(url)
                    if (connection == null) {
                        lastError = IOException("连接失败/状态码异常")
                        continue
                    }
                    val contentType = connection.contentType ?: ""
                    val totalSize = connection.contentLength

                    if (!acceptableContentType(kind, contentType)) {
                        HookUtils.log("$TAG: 内容类型不符($contentType)，换下一个候选")
                        connection.disconnect()
                        lastError = IOException("内容类型不符: $contentType")
                        continue
                    }

                    val finalName = normalizeFileName(fileName, contentType, kind)
                    val uri = saveToMediaStore(
                        context,
                        connection.inputStream,
                        finalName,
                        contentType,
                        kind,
                        saveDir,
                        totalSize.toLong(),
                        onProgress
                    )
                    connection.disconnect()

                    if (uri != null) {
                        HookUtils.log("$TAG: 下载完成 $finalName (${totalSize} bytes)")
                        onComplete?.invoke(uri)
                        return@Thread
                    }
                    lastError = IOException("写入相册失败")
                } catch (t: Throwable) {
                    HookUtils.log("$TAG: 候选失败: ${t.javaClass.simpleName}: ${t.message}")
                    lastError = t
                }
            }
            HookUtils.log("$TAG: 所有候选均失败: ${lastError?.message}")
            onError?.invoke(lastError ?: IOException("下载失败"))
        }.start()
    }

    /**
     * 兼容旧接口：单个 URL 下载。
     */
    fun download(
        context: Context,
        url: String,
        fileName: String,
        onComplete: ((Uri?) -> Unit)? = null,
        onError: ((Throwable) -> Unit)? = null
    ) {
        downloadFirst(context, listOf(url), fileName, inferKind(fileName), onComplete, onError)
    }

    /**
     * 同步下载整个文件到内存（用于 vvic 原图，一般几百 KB～几 MB）。
     * 调用方应工作在线程里。
     */
    fun downloadBytesSync(
        url: String,
        onProgress: ((Long, Long) -> Unit)? = null
    ): Downloaded? {
        return try {
            val connection = createConnection(url) ?: return null
            try {
                val contentType = (connection.contentType ?: "").lowercase()
                if (contentType.contains("text/html") || contentType.contains("application/json")) {
                    HookUtils.log("$TAG: 拒绝非媒体内容: $contentType")
                    return null
                }
                val length = connection.contentLength
                if (length > 40 * 1024 * 1024) {
                    HookUtils.log("$TAG: 文件过大: $length")
                    return null
                }
                Downloaded(
                    readBytesWithProgress(connection.inputStream, length.toLong(), onProgress),
                    contentType
                )
            } finally {
                try { connection.disconnect() } catch (_: Throwable) {}
            }
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 下载到内存失败: ${t.message}")
            null
        }
    }

    /** 保存下载好的图片字节，扩展名按 Content-Type 决定。 */
    fun saveImageBytes(
        context: Context,
        bytes: ByteArray,
        baseName: String,
        contentType: String,
        saveDir: String = SAVE_DIR_NAME
    ): Uri? {
        val ext = extFromContentType(contentType) ?: "jpg"
        return saveToMediaStore(
            context, ByteArrayInputStream(bytes), "$baseName.$ext", contentType, MediaKind.IMAGE, saveDir
        )
    }

    /**
     * 保存 Bitmap：API 30+ 用无损 WebP（体积比 PNG 小），低版本用 PNG。
     * 用于 vvic 原图解码后的无损落盘。
     */
    fun saveBitmapLossless(
        context: Context,
        bitmap: Bitmap,
        baseName: String,
        saveDir: String = SAVE_DIR_NAME
    ): Uri? {
        val useWebp = Build.VERSION.SDK_INT >= 30
        val format = if (useWebp) Bitmap.CompressFormat.WEBP_LOSSLESS else Bitmap.CompressFormat.PNG
        val ext = if (useWebp) "webp" else "png"
        val out = ByteArrayOutputStream()
        if (!bitmap.compress(format, 100, out)) return null
        val bytes = out.toByteArray()
        HookUtils.log("$TAG: Bitmap 压缩为 $ext: ${bytes.size} bytes (${bitmap.width}x${bitmap.height})")
        return saveToMediaStore(
            context, ByteArrayInputStream(bytes), "$baseName.$ext",
            if (useWebp) "image/webp" else "image/png", MediaKind.IMAGE, saveDir
        )
    }

    private fun extFromContentType(contentType: String): String? {
        val ct = contentType.substringBefore(';').trim().lowercase()
        val known = when (ct) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/heic" -> "heic"
            "image/heif" -> "heif"
            "image/gif" -> "gif"
            "image/avif" -> "avif"
            else -> null
        }
        if (known != null) return known
        if (ct.startsWith("image/")) {
            val sub = ct.substringAfter('/').replace(Regex("[^a-z0-9]"), "")
            if (sub.isNotEmpty()) return sub
        }
        return null
    }

    private fun inferKind(fileName: String): MediaKind {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".m3u8") ||
                lower.endsWith(".webm") -> MediaKind.VIDEO
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
                lower.endsWith(".webp") || lower.endsWith(".heic") || lower.endsWith(".heif") ||
                lower.endsWith(".gif") -> MediaKind.IMAGE
            else -> MediaKind.OTHER
        }
    }

    private fun acceptableContentType(kind: MediaKind, contentType: String): Boolean {
        if (contentType.isEmpty()) return true
        val ct = contentType.lowercase()
        if (ct.contains("text/html") || ct.contains("application/json") || ct.startsWith("text/")) {
            return false
        }
        return when (kind) {
            MediaKind.VIDEO -> ct.contains("video") || ct.contains("octet-stream")
            MediaKind.IMAGE -> ct.contains("image") || ct.contains("octet-stream")
            MediaKind.OTHER -> true
        }
    }

    /**
     * 用 HTTP Content-Type 修正文件扩展名（例如展示图 URL 可能是 vvic，不能按 .jpg 存）。
     */
    private fun normalizeFileName(fileName: String, contentType: String, kind: MediaKind): String {
        if (kind == MediaKind.OTHER) return fileName
        val ct = contentType.substringBefore(';').trim().lowercase()
        val known = when (ct) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/heic" -> "heic"
            "image/heif" -> "heif"
            "image/gif" -> "gif"
            "image/avif" -> "avif"
            "video/mp4" -> "mp4"
            "video/quicktime" -> "mov"
            else -> {
                if (ct.startsWith("image/") || ct.startsWith("video/")) {
                    ct.substringAfter('/').replace(Regex("[^a-z0-9]"), "")
                } else null
            }
        }
        if (known.isNullOrEmpty()) return fileName
        val base = fileName.substringBeforeLast('.', fileName)
        return "$base.$known"
    }

    private fun createConnection(urlStr: String): HttpURLConnection? {
        var current = urlStr
        var redirects = 0
        while (redirects <= 5) {
            val connection = try {
                URL(current).openConnection() as HttpURLConnection
            } catch (t: Throwable) {
                HookUtils.log("$TAG: 创建连接失败: ${t.message}")
                return null
            }
            connection.apply {
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Referer", "https://www.douyin.com/")
                setRequestProperty("Accept", "*/*")
            }

            val code = try {
                connection.connect()
                connection.responseCode
            } catch (t: Throwable) {
                HookUtils.log("$TAG: 请求失败: ${t.message}")
                connection.disconnect()
                return null
            }

            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrEmpty()) return null
                current = try {
                    if (location.startsWith("http")) location else URL(URL(current), location).toString()
                } catch (_: Throwable) {
                    return null
                }
                redirects++
                continue
            }

            if (code == 200 || code == 206) return connection
            HookUtils.log("$TAG: HTTP $code")
            connection.disconnect()
            return null
        }
        return null
    }

    private fun saveToMediaStore(
        context: Context,
        inputStream: InputStream,
        fileName: String,
        contentType: String,
        kind: MediaKind,
        saveDir: String,
        totalSize: Long = -1L,
        onProgress: ((Long, Long) -> Unit)? = null
    ): Uri? {
        val isVideo = kind == MediaKind.VIDEO
        val isImage = kind == MediaKind.IMAGE

        val mimeType = when {
            fileName.endsWith(".mp4", true) -> "video/mp4"
            fileName.endsWith(".mov", true) -> "video/quicktime"
            fileName.endsWith(".heic", true) -> "image/heic"
            fileName.endsWith(".heif", true) -> "image/heif"
            fileName.endsWith(".jpg", true) || fileName.endsWith(".jpeg", true) -> "image/jpeg"
            fileName.endsWith(".png", true) -> "image/png"
            fileName.endsWith(".webp", true) -> "image/webp"
            fileName.endsWith(".gif", true) -> "image/gif"
            else -> if (contentType.isNotEmpty()) contentType else "application/octet-stream"
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return saveLegacy(
                context, inputStream, fileName, mimeType, isVideo, isImage, saveDir,
                totalSize, onProgress
            )
        }

        val collection = when {
            isVideo -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            isImage -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val relativePath = when {
            isVideo -> Environment.DIRECTORY_MOVIES + "/" + saveDir
            isImage -> Environment.DIRECTORY_PICTURES + "/" + saveDir
            else -> Environment.DIRECTORY_DOWNLOADS + "/" + saveDir
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values) ?: return null

        return try {
            resolver.openOutputStream(uri)?.use { outputStream ->
                copyWithProgress(inputStream, outputStream, totalSize, onProgress)
            } ?: throw IOException("openOutputStream returned null")

            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 写入文件失败: ${t.message}")
            try { resolver.delete(uri, null, null) } catch (_: Throwable) {}
            null
        }
    }

    private fun saveLegacy(
        context: Context,
        inputStream: InputStream,
        fileName: String,
        mimeType: String,
        isVideo: Boolean,
        isImage: Boolean,
        saveDir: String,
        totalSize: Long,
        onProgress: ((Long, Long) -> Unit)?
    ): Uri? {
        val dir = when {
            isVideo -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
            isImage -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            else -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        }
        val targetDir = File(dir, saveDir)
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            HookUtils.log("$TAG: 创建目录失败: ${targetDir.absolutePath}")
            return null
        }
        val file = File(targetDir, fileName)
        return try {
            FileOutputStream(file).use {
                copyWithProgress(inputStream, it, totalSize, onProgress)
            }
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(mimeType), null)
            Uri.fromFile(file)
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 写入文件失败: ${t.message}")
            null
        }
    }

    private fun copyWithProgress(
        input: InputStream,
        output: OutputStream,
        totalSize: Long,
        onProgress: ((Long, Long) -> Unit)?
    ) {
        val buffer = ByteArray(BUFFER_SIZE)
        var copied = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            copied += read
            try {
                onProgress?.invoke(copied, totalSize)
            } catch (_: Throwable) {}
        }
    }

    private fun readBytesWithProgress(
        input: InputStream,
        totalSize: Long,
        onProgress: ((Long, Long) -> Unit)?
    ): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE)
        var copied = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            copied += read
            try {
                onProgress?.invoke(copied, totalSize)
            } catch (_: Throwable) {}
        }
        return output.toByteArray()
    }
}
