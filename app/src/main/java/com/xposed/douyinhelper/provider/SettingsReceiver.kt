package com.xposed.douyinhelper.provider

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.xposed.douyinhelper.ui.DouSettings

/**
 * 给抖音进程（Xposed 模块）同步回传模块设置的显式广播接收器。
 *
 * 之所以不用 ContentProvider：Android 11+ 的包可见性会让抖音进程找不到模块的 provider
 * （forceQueryable 也没生效）；显式广播不受包可见性限制。
 *
 * 模块侧用 sendOrderedBroadcast 指定 resultReceiver，拿到 setResultExtras 的内容。
 */
class SettingsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_GET_SETTINGS) return
        val ctx = context.applicationContext
        DouSettings.init(ctx)
        val extras = Bundle().apply {
            putString("save_directory", DouSettings.getSaveDirectory())
            putString("download_quality", DouSettings.getDownloadQuality())
            putBoolean("show_toast", DouSettings.isShowToast())
            putBoolean("show_notification", DouSettings.isShowNotification())
            putBoolean("save_live_photo_video", DouSettings.isAutoSaveLivePhoto())
            putBoolean("filter_ads", DouSettings.isFilterAds())
            putBoolean("remove_splash_ad", DouSettings.isRemoveSplashAd())
        }
        setResultCode(Activity.RESULT_OK)
        setResultExtras(extras)
    }

    companion object {
        const val ACTION_GET_SETTINGS = "com.xposed.douyinhelper.GET_SETTINGS"
        const val PACKAGE_NAME = "com.xposed.douyinhelper"
        const val RECEIVER_CLASS = "com.xposed.douyinhelper.provider.SettingsReceiver"
    }
}
