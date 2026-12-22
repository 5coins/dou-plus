package com.xposed.douyinhelper

import android.app.Application
import com.google.android.material.color.DynamicColors

class DouPlusApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Android 12+ 使用壁纸取色（Material You）；低版本自动退回 Material 3 基础配色
        DynamicColors.applyToActivitiesIfAvailable(this)
    }
}
