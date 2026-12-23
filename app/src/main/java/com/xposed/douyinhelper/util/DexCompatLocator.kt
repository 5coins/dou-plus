package com.xposed.douyinhelper.util

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 抖音版本适配定位器。
 *
 * 混淆后的方法名会随版本变化，首次启动时用 DexKit 按结构特征扫描：
 * - SharePanelDialog 中返回 SharePackage 的无参方法（38.7: getSharePackage，41.7: LJLZ）
 * - ShareUtilImpl 中返回 IShareUtilService 的 static 无参入口（38.7: LJJJJZI，41.7: LJLIIL）
 *
 * 结果按目标 App 的 versionCode 缓存在目标进程的 SharedPreferences。
 * 扫描和缓存都在后台，失败时调用方仍可使用硬编码候选。
 */
object DexCompatLocator {

    private const val TAG = "DexCompatLocator"
    private const val PREFS_NAME = "dou_plus_dex_locator"
    private const val KEY_SCHEMA = "schema"
    private const val SCHEMA = 1
    private const val KEY_TARGET_VERSION = "target_version"
    private const val KEY_SHARE_PACKAGE_METHOD = "share_package_method"
    private const val KEY_SHARE_UTIL_ACCESSOR = "share_util_accessor"

    private const val SHARE_PANEL_CLASS =
        "com.ss.android.ugc.aweme.im.share.aweme.only.sharepanel.ui.SharePanelDialog"
    private const val SHARE_PACKAGE_CLASS =
        "com.ss.android.ugc.aweme.sharer.ui.SharePackage"
    private const val SHARE_UTIL_CLASS =
        "com.ss.android.ugc.aweme.refactor.douyin.share.impl.ShareUtilImpl"
    private const val SHARE_UTIL_SERVICE_CLASS =
        "com.ss.android.ugc.aweme.share.service.IShareUtilService"

    private val started = AtomicBoolean(false)

    @Volatile
    private var loaded = false

    @Volatile
    private var sharePackageMethod: String? = null

    @Volatile
    private var shareUtilAccessor: String? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var progressDialog: Dialog? = null
    private var progressActivity: Activity? = null

    @Volatile
    private var progressNeeded = false

    fun sharePackageMethod(): String? = if (loaded) sharePackageMethod else null

    fun shareUtilAccessor(): String? = if (loaded) shareUtilAccessor else null

    /**
     * 在模块加载后调用。等待 Application Context 就绪后，在后台完成一次扫描。
     * 不能阻塞目标 App 启动。
     */
    fun startAsync(classLoader: ClassLoader) {
        if (!started.compareAndSet(false, true)) return
        Thread({
            try {
                val context = waitForContext(30_000L)
                if (context == null) {
                    HookUtils.log("$TAG: 等待 Context 超时，跳过本次自定位")
                    started.set(false)
                    return@Thread
                }
                loadOrScan(context, classLoader)
            } catch (t: Throwable) {
                HookUtils.log("$TAG: 自定位异常: ${t.message}")
                started.set(false)
            }
        }, "DouPlus-DexLocator").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    private fun waitForContext(timeoutMs: Long): Context? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            ContextHelper.getContext()?.let { return it }
            try {
                Thread.sleep(200L)
            } catch (_: InterruptedException) {
                return null
            }
        }
        return ContextHelper.getContext()
    }

    private fun loadOrScan(context: Context, classLoader: ClassLoader) {
        val targetVersion = try {
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 读取目标版本失败: ${t.message}")
            return
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cachedVersion = prefs.getLong(KEY_TARGET_VERSION, -1L)
        val cachedSchema = prefs.getInt(KEY_SCHEMA, -1)
        if (cachedSchema == SCHEMA && cachedVersion == targetVersion) {
            sharePackageMethod = prefs.getString(KEY_SHARE_PACKAGE_METHOD, "")
                ?.takeIf { it.isNotBlank() }
            shareUtilAccessor = prefs.getString(KEY_SHARE_UTIL_ACCESSOR, "")
                ?.takeIf { it.isNotBlank() }
            loaded = true
            HookUtils.log(
                "$TAG: 命中缓存 target=${targetVersion} " +
                    "sharePackage=${sharePackageMethod ?: "-"} " +
                    "shareUtil=${shareUtilAccessor ?: "-"}"
            )
            return
        }

        startProgress()
        val start = SystemClock.elapsedRealtime()
        try {
            System.loadLibrary("dexkit")
            HookUtils.log("$TAG: libdexkit.so 已通过 System.loadLibrary 加载")
        } catch (t: Throwable) {
            HookUtils.log(
                "$TAG: System.loadLibrary(dexkit) 失败: " +
                    "${t.javaClass.simpleName}: ${t.message}"
            )
        }
        var bridge: DexKitBridge? = null
        try {
            bridge = try {
                DexKitBridge.create(classLoader, false)
            } catch (t: Throwable) {
                HookUtils.log("$TAG: DexKit ClassLoader 初始化失败，改试 APK 路径: ${t.message}")
                DexKitBridge.create(context.applicationInfo.sourceDir)
            }
            val kit = bridge ?: return

            val shareMethods = kit.findMethod {
                matcher {
                    declaredClass(SHARE_PANEL_CLASS)
                    returnType = SHARE_PACKAGE_CLASS
                    paramCount = 0
                }
            }
            val accessors = kit.findMethod {
                matcher {
                    declaredClass(SHARE_UTIL_CLASS)
                    returnType = SHARE_UTIL_SERVICE_CLASS
                    paramCount = 0
                    modifiers = Modifier.PUBLIC or Modifier.STATIC
                }
            }

            sharePackageMethod = shareMethods.firstOrNull()?.name
            shareUtilAccessor = accessors.firstOrNull()?.name
            loaded = true

            prefs.edit()
                .putInt(KEY_SCHEMA, SCHEMA)
                .putLong(KEY_TARGET_VERSION, targetVersion)
                .putString(KEY_SHARE_PACKAGE_METHOD, sharePackageMethod ?: "")
                .putString(KEY_SHARE_UTIL_ACCESSOR, shareUtilAccessor ?: "")
                .apply()

            HookUtils.log(
                "$TAG: 自定位完成 target=${targetVersion} " +
                    "sharePackage=${sharePackageMethod ?: "-"}(${shareMethods.size}) " +
                    "shareUtil=${shareUtilAccessor ?: "-"}(${accessors.size}) " +
                    "耗时=${SystemClock.elapsedRealtime() - start}ms"
            )
        } catch (t: Throwable) {
            HookUtils.log(
                "$TAG: DexKit 扫描失败: ${t.javaClass.simpleName}: ${t.message} " +
                    "(耗时=${SystemClock.elapsedRealtime() - start}ms)"
            )
        } finally {
            stopProgress()
            try {
                bridge?.close()
            } catch (_: Throwable) {}
        }
    }

    private val progressLoop = object : Runnable {
        override fun run() {
            if (!progressNeeded) return
            syncProgressDialog()
            mainHandler.postDelayed(this, 500L)
        }
    }

    private fun startProgress() {
        if (progressNeeded) return
        progressNeeded = true
        mainHandler.post(progressLoop)
    }

    private fun stopProgress() {
        progressNeeded = false
        mainHandler.removeCallbacks(progressLoop)
        mainHandler.post { dismissProgress() }
    }

    private fun syncProgressDialog() {
        if (!progressNeeded) return
        val activity = ContextHelper.getCurrentActivity()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            dismissProgress()
            return
        }
        if (progressDialog?.isShowing == true && progressActivity === activity) return
        if (activity.window?.decorView?.windowToken == null) return

        dismissProgress()
        try {
            val night = (activity.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            val surface = if (night) 0xFF2A2A2D.toInt() else Color.WHITE
            val titleColor = if (night) 0xFFF5F5F7.toInt() else 0xFF1C1C1E.toInt()
            val bodyColor = if (night) 0xFFB8B8C0.toInt() else 0xFF616168.toInt()
            val accent = if (night) 0xFF8AB4FF.toInt() else 0xFF4F7DE0.toInt()

            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(24).toFloat()
                    setColor(surface)
                    setStroke(dp(1), if (night) 0x33FFFFFF else 0x14000000)
                }
                elevation = dp(8).toFloat()
                setPadding(dp(24), dp(22), dp(24), dp(20))
            }
            val title = TextView(activity).apply {
                text = "Dou+ 首次适配"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(titleColor)
            }
            card.addView(title)
            val body = TextView(activity).apply {
                text = "正在识别分享面板与媒体入口"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(bodyColor)
            }
            card.addView(
                body,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(10)
                }
            )
            val progress = ProgressBar(
                activity,
                null,
                android.R.attr.progressBarStyleHorizontal
            ).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(accent)
                minimumHeight = dp(4)
            }
            card.addView(
                progress,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(4)
                ).apply {
                    topMargin = dp(20)
                }
            )
            val caption = TextView(activity).apply {
                text = "完成后自动关闭"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(bodyColor)
            }
            card.addView(
                caption,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(10)
                }
            )

            val root = FrameLayout(activity).apply {
                setPadding(dp(12), dp(6), dp(12), dp(6))
            }
            root.addView(
                card,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            val dialog = Dialog(activity)
            dialog.setContentView(root)
            dialog.setCancelable(false)
            dialog.setCanceledOnTouchOutside(false)
            dialog.window?.let { window ->
                window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                val attrs = window.attributes
                attrs.dimAmount = 0.35f
                window.attributes = attrs
            }
            dialog.show()
            dialog.window?.setLayout(
                (activity.resources.displayMetrics.widthPixels * 0.86f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            progressDialog = dialog
            progressActivity = activity
            HookUtils.log("$TAG: 已显示首次适配进度弹窗")
        } catch (t: Throwable) {
            HookUtils.log(
                "$TAG: 显示进度弹窗失败: ${t.javaClass.simpleName}: ${t.message}"
            )
            dismissProgress()
        }
    }

    private fun dp(value: Int): Int {
        val activity = ContextHelper.getCurrentActivity() ?: return value
        return (value * activity.resources.displayMetrics.density).toInt()
    }

    private fun dismissProgress() {
        if (progressDialog != null) {
            HookUtils.log("$TAG: 已关闭首次适配进度弹窗")
        }
        try {
            progressDialog?.dismiss()
        } catch (_: Throwable) {}
        progressDialog = null
        progressActivity = null
    }
}
