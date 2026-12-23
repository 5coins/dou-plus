package com.xposed.douyinhelper.hook

import android.os.SystemClock
import com.xposed.douyinhelper.util.ClassFinder
import com.xposed.douyinhelper.util.ContextHelper
import com.xposed.douyinhelper.util.HookUtils
import com.xposed.douyinhelper.util.ModuleSettings
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 信息流广告过滤。
 *
 * 41.7.0 实测广告特点：
 * - Aweme.isAd (@SerializedName("is_ads")) == true
 * - awemeRawAd (@SerializedName("raw_ad_data")) 可以是 null
 * - 因此不能用 Aweme.getAd()（它要求 isAd && awemeRawAd != null）
 *
 * 过滤点放在 FeedItemList 的列表入口，直接修改底层 List；
 * 这样后续就算有代码直接读 FeedItemList.items 字段，看到的也是过滤后的数据。
 */
class AdFilterHook : BaseHook {
    companion object {
        private const val TAG = "AdFilter"
        private val FEED_LIST_CLASSES = listOf(
            "com.ss.android.ugc.aweme.feed.model.FeedItemList"
        )
        private val LIST_METHODS = listOf("getItems", "getItemsP", "getItemsNotNull")
        private val watcherStarted = AtomicBoolean(false)
    }

    private var rawAdGetter: Method? = null
    @Volatile
    private var filterAdsEnabled = true

    override fun init(classLoader: ClassLoader) {
        HookUtils.safeHook {
            val feedListClass = ClassFinder.findClass(classLoader, FEED_LIST_CLASSES)
            if (feedListClass == null) {
                HookUtils.log("$TAG: 未找到 FeedItemList")
                return@safeHook
            }
            try {
                val awemeClass = XposedHelpers.findClass(
                    "com.ss.android.ugc.aweme.feed.model.Aweme", classLoader
                )
                val extClass = XposedHelpers.findClass(
                    "com.ss.android.ugc.aweme.feed.model.AwemeRawAdExtensions", classLoader
                )
                rawAdGetter = extClass.getDeclaredMethod("getAwemeRawAd", awemeClass).apply {
                    isAccessible = true
                }
            } catch (t: Throwable) {
                HookUtils.log("$TAG: 取 rawAd 扩展失败: ${t.message}")
            }
            var hooked = 0
            for (methodName in LIST_METHODS) {
                try {
                    val method = feedListClass.getDeclaredMethod(methodName)
                    XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            try {
                                @Suppress("UNCHECKED_CAST")
                                val list = param.result as? MutableList<Any?> ?: return
                                filterList(list, methodName)
                            } catch (t: Throwable) {
                                HookUtils.log("$TAG: 过滤失败 ${t.javaClass.simpleName}: ${t.message}")
                            }
                        }
                    })
                    hooked++
                } catch (_: Throwable) {}
            }
            startSettingsWatcher()
            HookUtils.log("$TAG: 广告过滤已安装 hooks=$hooked")
        }
    }

    private fun startSettingsWatcher() {
        if (!watcherStarted.compareAndSet(false, true)) return
        Thread({
            var last: Boolean? = null
            while (true) {
                try {
                    val context = ContextHelper.getContext()
                    if (context != null) {
                        val enabled = ModuleSettings.get(context).filterAds
                        filterAdsEnabled = enabled
                        if (last != enabled) {
                            HookUtils.log("$TAG: 广告过滤开关=${if (enabled) "开" else "关"}")
                            last = enabled
                        }
                    }
                } catch (_: Throwable) {}
                SystemClock.sleep(2000)
            }
        }, "DouPlus-AdFilterSettings").apply {
            isDaemon = true
            start()
        }
    }

    private fun filterList(list: MutableList<Any?>, source: String) {
        if (!filterAdsEnabled) return
        val removedIds = ArrayList<String>()
        val iterator = list.iterator()
        while (iterator.hasNext()) {
            val aweme = iterator.next() ?: continue
            if (!isAdAweme(aweme)) continue
            val id = (field(aweme, "aid") as? String) ?: "unknown"
            try {
                iterator.remove()
                removedIds.add(id)
            } catch (_: UnsupportedOperationException) {
                HookUtils.log("$TAG: 列表不可修改 source=$source")
                return
            }
        }
        if (removedIds.isNotEmpty()) {
            HookUtils.log(
                "$TAG: 移除广告 source=$source count=${removedIds.size} " +
                    "ids=${removedIds.joinToString(",")}"
            )
        }
    }

    private fun isAdAweme(aweme: Any): Boolean {
        if (field(aweme, "isAd") == true) return true
        if (field(aweme, "awemeRawAd") != null) return true
        if ((field(aweme, "awemeType") as? Number)?.toInt() == 145) return true
        return try {
            rawAdGetter?.invoke(null, aweme) != null
        } catch (_: Throwable) {
            false
        }
    }

    private fun field(obj: Any, name: String): Any? {
        var cls: Class<*>? = obj.javaClass
        while (cls != null && cls != Any::class.java) {
            try {
                val f = cls.getDeclaredField(name)
                f.isAccessible = true
                return f.get(obj)
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }
}
