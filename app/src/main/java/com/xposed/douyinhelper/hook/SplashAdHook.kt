package com.xposed.douyinhelper.hook

import android.app.Activity
import android.os.Bundle
import com.xposed.douyinhelper.util.HookUtils
import com.xposed.douyinhelper.util.ModuleSettings
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * 开屏广告清除。
 *
 * 41.7.0 的展示链路：
 * SplashAdEntryServiceImpl -> SplashService.LJIILLIIL -> SplashAdActivity
 * 优先在进入展示前拦截，SplashAdActivity.onCreate 作为兜底。
 */
class SplashAdHook : BaseHook {
    companion object {
        private const val TAG = "SplashAdHook"
        private const val SPLASH_SERVICE =
            "com.bytedance.ies.ugc.aweme.commercialize.splash.core.SplashService"
        private const val SPLASH_ACTIVITY =
            "com.bytedance.ies.ugc.aweme.commercialize.splash.show.SplashAdActivity"
    }

    override fun init(classLoader: ClassLoader) {
        HookUtils.safeHook {
            try {
                val service = XposedHelpers.findClass(SPLASH_SERVICE, classLoader)
                val method = service.getDeclaredMethod(
                    "LJIILLIIL",
                    Activity::class.java,
                    Boolean::class.javaPrimitiveType!!,
                    Boolean::class.javaPrimitiveType!!
                )
                XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            val activity = param.args.getOrNull(0) as? Activity ?: return
                            if (ModuleSettings.get(activity.applicationContext).removeSplashAd) {
                                HookUtils.log("$TAG: 跳过开屏广告展示")
                                param.result = null
                            }
                        } catch (t: Throwable) {
                            HookUtils.log("$TAG: LJIILLIIL 拦截异常: ${t.message}")
                        }
                    }
                })
                HookUtils.log("$TAG: SplashService hook 已安装")
            } catch (t: Throwable) {
                HookUtils.log("$TAG: SplashService hook 失败: ${t.javaClass.simpleName}: ${t.message}")
            }

            try {
                val activityClass = XposedHelpers.findClass(SPLASH_ACTIVITY, classLoader)
                val onCreate = activityClass.getDeclaredMethod("onCreate", Bundle::class.java)
                XposedBridge.hookMethod(onCreate, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            val activity = param.thisObject as? Activity ?: return
                            if (ModuleSettings.get(activity.applicationContext).removeSplashAd) {
                                HookUtils.log("$TAG: 拦截 SplashAdActivity")
                                activity.finish()
                                param.result = null
                            }
                        } catch (t: Throwable) {
                            HookUtils.log("$TAG: onCreate 拦截异常: ${t.message}")
                        }
                    }
                })
                HookUtils.log("$TAG: SplashAdActivity hook 已安装")
            } catch (t: Throwable) {
                HookUtils.log("$TAG: SplashAdActivity hook 失败: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }
}
