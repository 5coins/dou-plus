package com.xposed.douyinhelper.ui

import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.xposed.douyinhelper.R
import com.xposed.douyinhelper.util.ModuleSettings

/**
 * Dou+ 设置页面（Material 3）
 *
 * 所有设置仍通过 DouSettings 读写，抖音进程通过 SettingsReceiver 广播读取。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var tvSaveDirectoryValue: TextView
    private lateinit var tvQualityValue: TextView

    private val qualityValues: Array<String> by lazy {
        resources.getStringArray(R.array.download_quality_values)
    }
    private val qualityEntries: Array<String> by lazy {
        resources.getStringArray(R.array.download_quality_entries)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DouSettings.init(applicationContext)
        setContentView(R.layout.activity_settings)

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        tvSaveDirectoryValue = findViewById(R.id.tv_save_directory_value)
        tvQualityValue = findViewById(R.id.tv_quality_value)

        bindSwitch(
            R.id.row_live_video,
            R.id.sw_live_video,
            { DouSettings.isAutoSaveLivePhoto() },
            { DouSettings.setAutoSaveLivePhoto(it) }
        )
        bindSwitch(
            R.id.row_show_toast,
            R.id.sw_show_toast,
            { DouSettings.isShowToast() },
            { DouSettings.setShowToast(it) }
        )
        bindSwitch(
            R.id.row_show_notification,
            R.id.sw_show_notification,
            { DouSettings.isShowNotification() },
            { DouSettings.setShowNotification(it) }
        )
        bindSwitch(
            R.id.row_filter_ads,
            R.id.sw_filter_ads,
            { DouSettings.isFilterAds() },
            { DouSettings.setFilterAds(it) }
        )
        bindSwitch(
            R.id.row_remove_splash_ad,
            R.id.sw_remove_splash_ad,
            { DouSettings.isRemoveSplashAd() },
            { DouSettings.setRemoveSplashAd(it) }
        )

        findViewById<View>(R.id.row_save_directory).setOnClickListener { showDirectoryDialog() }
        findViewById<View>(R.id.row_quality).setOnClickListener { showQualityDialog() }

        updateDirectoryValue()
        updateQualityValue()

        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        } catch (_: Throwable) {
            ""
        }
        findViewById<TextView>(R.id.tv_version).text =
            getString(R.string.settings_version_format, version)
    }

    private fun bindSwitch(
        rowId: Int,
        switchId: Int,
        getter: () -> Boolean,
        setter: (Boolean) -> Unit
    ) {
        val row = findViewById<View>(rowId)
        val switch = findViewById<MaterialSwitch>(switchId)
        switch.isChecked = getter()
        row.setOnClickListener {
            val next = !switch.isChecked
            switch.isChecked = next
            setter(next)
        }
    }

    private fun updateDirectoryValue() {
        tvSaveDirectoryValue.text =
            getString(R.string.settings_current_format, DouSettings.getSaveDirectory())
    }

    private fun updateQualityValue() {
        val idx = qualityValues.indexOf(DouSettings.getDownloadQuality()).coerceAtLeast(0)
        val label = qualityEntries.getOrElse(idx) { qualityEntries.firstOrNull().orEmpty() }
        tvQualityValue.text = getString(R.string.settings_current_format, label)
    }

    private fun showDirectoryDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_save_directory, null)
        val til = view.findViewById<TextInputLayout>(R.id.til_dir)
        val edit = view.findViewById<TextInputEditText>(R.id.et_dir)
        edit.setText(DouSettings.getSaveDirectory())
        edit.setSelection(edit.text?.length ?: 0)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.pref_save_directory_title)
            .setView(view)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val raw = edit.text?.toString()?.trim().orEmpty()
                if (raw.isEmpty()) {
                    til.error = getString(R.string.settings_dir_empty_error)
                    return@setOnClickListener
                }
                til.error = null
                DouSettings.setSaveDirectory(ModuleSettings.sanitizeDirectory(raw))
                updateDirectoryValue()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun showQualityDialog() {
        val current = qualityValues.indexOf(DouSettings.getDownloadQuality()).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.pref_download_quality_title)
            .setSingleChoiceItems(R.array.download_quality_entries, current) { dialog, which ->
                if (which in qualityValues.indices) {
                    DouSettings.setDownloadQuality(qualityValues[which])
                    updateQualityValue()
                }
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
