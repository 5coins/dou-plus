package com.xposed.douyinhelper

import android.app.Application
import android.content.Context
import com.xposed.douyinhelper.hook.AdFilterHook
import com.xposed.douyinhelper.hook.BaseHook
import com.xposed.douyinhelper.hook.FeedHook
import com.xposed.douyinhelper.hook.SharePanelHook
import com.xposed.douyinhelper.hook.SplashAdHook
import com.xposed.douyinhelper.util.ContextHelper
import com.xposed.douyinhelper.util.DexCompatLocator
import com.xposed.douyinhelper.util.HookUtils
import com.xposed.douyinhelper.util.VvicDecoder
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dou+ - Xposed 模块入口
 *
 * 作用域: com.ss.android.ugc.aweme (抖音)
 * 功能: 无水印保存视频、图集、实况照片、评论区媒体，分享面板一键保存
 *
 * 兼容: LSPosed 2.0.x (API 101) / LSPosed 1.x (API 93+)
 */
class MainHook : IXposedHookLoadPackage {

    companion object {
        const val LOG_TAG = "Dou+"
        const val TARGET_PACKAGE = "com.ss.android.ugc.aweme"
        const val MODULE_VERSION = "1.6.7"
    }

    private val injectionToastShown = AtomicBoolean(false)

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != TARGET_PACKAGE) return

        HookUtils.log("========== Dou+ v$MODULE_VERSION ==========")
        HookUtils.log("模块加载中... 包名: ${lpparam.packageName}")
        HookUtils.log("进程名: ${lpparam.processName}")
        HookUtils.log("类加载器: ${lpparam.classLoader::class.java.name}")

        logLSPosedVersion()

        try {
            ContextHelper.init(lpparam)
            VvicDecoder.init(lpparam.classLoader)

            val hooks = mutableListOf<BaseHook>(
                // 只保留必要的 Hook：
                // - FeedHook：记录当前 Aweme（仅 getAid/getVideo/getAwemeType 入口）
                // - AdFilterHook：仅主进程，按设置过滤信息流广告
                // - SharePanelHook：分享面板「保存到相册」按钮
                //
                // v1.3.0 已移除 CommentHook / LivePhotoHook / DownloadHook /
                // DownloadDialogHook / ShareHook：
                // 它们依赖的 ImageModel/DownloadManager 类已消失，且包含全局点击 Hook、
                // 自动批量下载等高风险行为，待按新模型重写后再考虑恢复。
                FeedHook()
            )
            if (lpparam.processName == TARGET_PACKAGE) {
                hooks.add(AdFilterHook())
                hooks.add(SplashAdHook())
            }
            hooks.add(SharePanelHook())

            var successCount = 0
            var failCount = 0
            for (hook in hooks) {
                try {
                    hook.init(lpparam.classLoader)
                    successCount++
                    HookUtils.log("${hook::class.simpleName} 初始化成功")
                } catch (t: Throwable) {
                    failCount++
                    HookUtils.log("${hook::class.simpleName} 初始化失败: ${t.message}")
                }
            }

            HookUtils.log("Hook 模块加载完成: 成功=$successCount, 失败=$failCount")
            HookUtils.log("==============================================")
            if (failCount == 0 && lpparam.processName == TARGET_PACKAGE) {
                showInjectionToastWhenReady(
                    lpparam.classLoader,
                    "Dou+ v$MODULE_VERSION 已注入成功"
                )
            }
            if (lpparam.processName == TARGET_PACKAGE) {
                DexCompatLocator.startAsync(lpparam.classLoader)
            }
        } catch (t: Throwable) {
            HookUtils.log("模块加载失败: ${t.message}")
            HookUtils.log("堆栈: ${t.stackTraceToString().take(300)}")
        }
    }

    /**
     * 主进程模块加载成功后提示一次。模块加载时 Application 可能还没创建，
     * 这时挂到 Application.onCreate 上再显示。
     */
    private fun showInjectionToastWhenReady(classLoader: ClassLoader, message: String) {
        try {
            val ready = ContextHelper.getContext()
            if (ready != null) {
                showInjectionToastOnce(ready, message)
                return
            }
            val appClass = XposedHelpers.findClass("android.app.Application", classLoader)
            XposedBridge.hookAllMethods(appClass, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val app = param.thisObject as? Application ?: return
                        showInjectionToastOnce(app.applicationContext, message)
                    } catch (_: Throwable) {}
                }
            })
        } catch (t: Throwable) {
            HookUtils.log("注入成功提示安排失败: ${t.message}")
        }
    }

    private fun showInjectionToastOnce(context: Context, message: String) {
        if (!injectionToastShown.compareAndSet(false, true)) return
        HookUtils.log("注入成功提示: $message")
        HookUtils.showToast(context, message)
    }

    private fun logLSPosedVersion() {
        try {
            val spClass = Class.forName("android.os.SystemProperties")
            val getMethod = spClass.getMethod("get", String::class.java, String::class.java)
            val lsposedVersion = getMethod.invoke(null, "persist.lsposed.version", "unknown") as String
            val apiVersion = getMethod.invoke(null, "persist.lsposed.api", "unknown") as String
            if (lsposedVersion != "unknown") {
                HookUtils.log("LSPosed 版本: $lsposedVersion, API: $apiVersion")
            } else {
                HookUtils.log("LSPosed 版本: 未能检测 (可能是 LSPosed 2.0.x)")
            }
        } catch (_: Throwable) {
            HookUtils.log("LSPosed 版本检测跳过")
        }
    }
}
