package com.xposed.douyinhelper.hook

import com.xposed.douyinhelper.util.ClassFinder
import com.xposed.douyinhelper.util.HookUtils
import com.xposed.douyinhelper.util.MediaCache
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge

/**
 * Feed 流 Hook — 只做“记录当前 Aweme”
 *
 * 旧实现会 Hook Aweme 上 119 个 getter 并在每次回调里递归反射扫描字段，
 * 在抖音 38.7.0 上既卡又无法命中新的 URL 形式，已废弃。
 *
 * 现在只挂少量高频入口（getAid / getVideo / getAwemeType 等），
 * 真正解析 URL 放到用户点保存时由 MediaResolver 完成。
 */
class FeedHook : BaseHook {

    companion object {
        private const val TAG = "FeedHook"
        private val AWEME_CLASS_CANDIDATES = listOf(
            "com.ss.android.ugc.aweme.feed.model.Aweme",
            "com.ss.ugc.aweme.Aweme"
        )
        /** 38.7.0 只确认 getAid / getVideo / getAwemeType，其余为兼容旧版本 */
        private val ENTRY_METHODS = listOf("getAid", "getVideo", "getAwemeType")
        private val LIST_METHODS = listOf("getImages", "getImageInfos", "getImageList")
    }

    override fun init(classLoader: ClassLoader) {
        HookUtils.safeHook {
            val awemeClass = ClassFinder.findClass(classLoader, AWEME_CLASS_CANDIDATES)
            if (awemeClass == null) {
                HookUtils.log("$TAG: 未找到 Aweme 类")
                return@safeHook
            }

            var hooked = 0
            val callback = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        MediaCache.setCurrentAweme(param.thisObject)
                    } catch (_: Throwable) {}
                }
            }

            for (name in ENTRY_METHODS) {
                try {
                    val method = awemeClass.getDeclaredMethod(name)
                    XposedBridge.hookMethod(method, callback)
                    hooked++
                    HookUtils.log("$TAG: hooked ${awemeClass.simpleName}.$name()")
                } catch (_: Throwable) {
                    HookUtils.log("$TAG: 跳过不存在的方法 $name()")
                }
            }

            // 旧版本有 getImages()；38.7.0 的 Aweme.images 是 public 字段，只挂到不存在的名字也无害
            for (name in LIST_METHODS) {
                if (awemeClass.declaredMethods.any { it.name == name && it.parameterTypes.isEmpty() }) {
                    XposedBridge.hookAllMethods(awemeClass, name, callback)
                    hooked++
                    HookUtils.log("$TAG: hooked ${awemeClass.simpleName}.$name()")
                }
            }

            HookUtils.log("$TAG: 共挂载 $hooked 个入口（旧版为 119 个 getter）")
        }
    }
}
