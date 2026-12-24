package com.xposed.douyinhelper.util

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 模块设置（跨进程读取）
 *
 * 模块设置保存在模块 App（com.xposed.douyinhelper）的 SharedPreferences 中。
 * 抖音进程采用“显式有序广播 + resultReceiver”同步读取：
 * - ContentProvider 方案会被 Android 11+ 包可见性拦下来（forceQueryable 也无效）
 * - 显式广播到具体组件不受包可见性限制
 * 带 1.5s 缓存，避免每次点击都跨进程。
 */
data class ModuleConfig(
    val saveDirectory: String = "Dou+",
    val downloadQuality: String = "high",   // high / medium / low
    val showToast: Boolean = true,
    val showNotification: Boolean = true,
    val saveLivePhotoVideo: Boolean = true,
    val filterAds: Boolean = true,
    val removeSplashAd: Boolean = true
) {
    /** 画质档位对应的短边上限（长边视频按短边判断 540/720/1080） */
    val maxShortSide: Int
        get() = when (downloadQuality) {
            "medium" -> 720
            "low" -> 540
            else -> Int.MAX_VALUE
        }
}

object ModuleSettings {

    private const val TAG = "ModuleSettings"
    private const val ACTION_GET_SETTINGS = "com.xposed.douyinhelper.GET_SETTINGS"
    private const val MODULE_PACKAGE = "com.xposed.douyinhelper"
    private const val RECEIVER_CLASS = "com.xposed.douyinhelper.provider.SettingsReceiver"
    private const val TTL_MS = 1500L

    private val handlerThread by lazy {
        HandlerThread("DouPlus-Settings").apply { start() }
    }
    private val resultHandler by lazy { Handler(handlerThread.looper) }

    @Volatile
    private var cached: ModuleConfig? = null

    @Volatile
    private var cachedAt = 0L

    @Volatile
    private var failureLogged = false

    fun get(context: Context): ModuleConfig {
        val now = System.currentTimeMillis()
        val current = cached
        if (current != null && now - cachedAt < TTL_MS) return current

        val cfg = requestViaBroadcast(context.applicationContext) ?: ModuleConfig()
        cached = cfg
        cachedAt = now
        return cfg
    }

    private fun requestViaBroadcast(context: Context): ModuleConfig? {
        return try {
            val latch = CountDownLatch(1)
            var received: Bundle? = null
            val resultReceiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    received = try { getResultExtras(true) } catch (_: Throwable) { null }
                    latch.countDown()
                }
            }
            val intent = Intent(ACTION_GET_SETTINGS).apply {
                component = ComponentName(MODULE_PACKAGE, RECEIVER_CLASS)
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            }
            context.sendOrderedBroadcast(intent, null, resultReceiver, resultHandler, 0, null, null)

            if (!latch.await(500, TimeUnit.MILLISECONDS)) {
                if (!failureLogged) {
                    failureLogged = true
                    HookUtils.log("$TAG: 读取设置超时（使用默认值）")
                }
                return null
            }
            val extras = received ?: return null
            resultHandler.post { } // 保持 handler 存活
            ModuleConfig(
                saveDirectory = extras.getString("save_directory") ?: "Dou+",
                downloadQuality = extras.getString("download_quality") ?: "high",
                showToast = extras.getBoolean("show_toast", true),
                showNotification = extras.getBoolean("show_notification", true),
                saveLivePhotoVideo = extras.getBoolean("save_live_photo_video", true),
                filterAds = extras.getBoolean("filter_ads", true),
                removeSplashAd = extras.getBoolean("remove_splash_ad", true)
            )
        } catch (t: Throwable) {
            if (!failureLogged) {
                failureLogged = true
                HookUtils.log("$TAG: 读取设置失败（使用默认值）: ${t.javaClass.simpleName}: ${t.message}")
            }
            null
        }
    }

    /** 保存目录只允许单层目录名，去掉斜杠/.. 等，防止穿越到别的目录 */
    fun sanitizeDirectory(dir: String?): String {
        val cleaned = (dir ?: "").trim()
            .replace('/', '_')
            .replace('\\', '_')
            .filter { !it.isISOControl() }
            .take(32)
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return "Dou+"
        return cleaned
    }

    /** 设置改动后（测试/调试）让缓存立即失效 */
    fun invalidateCache() {
        cached = null
        cachedAt = 0L
    }
}
