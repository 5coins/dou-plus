package com.xposed.douyinhelper.hook

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.xposed.douyinhelper.R
import com.xposed.douyinhelper.util.HookUtils
import com.xposed.douyinhelper.util.MediaCache
import com.xposed.douyinhelper.util.MediaDownloader
import com.xposed.douyinhelper.util.MediaKind
import com.xposed.douyinhelper.util.MediaResolver
import com.xposed.douyinhelper.util.ModuleSettings
import com.xposed.douyinhelper.util.NotificationHelper
import com.xposed.douyinhelper.util.VvicDecoder
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 分享面板 Hook
 *
 * 在抖音分享弹窗中追加一行「保存到相册」：
 * - 视频作品：保存无水印视频（downloadAddr 去 watermark 参数，或 play_addr 兜底）
 * - 图集作品：保存所有图片；实况照片会额外保存视频部分
 *
 * 相比旧版：
 * - 不再给任意「下半屏 + 3 个可点击项」的弹窗误注入（必须出现分享相关文案或 share 类名）
 * - 同一窗口只注入一次
 * - 使用主题文字色，深色模式可见
 */
class SharePanelHook : BaseHook {

    companion object {
        private const val TAG = "SharePanelHook"
        private const val BUTTON_TAG = "dou_plus_save_btn"

        private val SHARE_HINTS = listOf(
            "分享到", "分享至", "发送给", "分享给", "复制链接",
            "保存本地", "保存到相册", "保存视频", "更多分享"
        )

        /** 类简名里出现这些词才认为是分享面板容器（不能拿完整类名判断，packages 里也有 share） */
        private val SHARE_CLASS_MARKERS = listOf(
            "sharepanel", "sharesheet", "shareboard", "sharedialog",
            "sharebottom", "sharepopup", "sharelayout"
        )

        /** 防止连点造成重复下载 */
        private val saving = AtomicBoolean(false)
    }

    override fun init(classLoader: ClassLoader) {
        HookUtils.safeHook {
            val viewClass = XposedHelpers.findClass("android.view.View", classLoader)
            XposedBridge.hookAllMethods(viewClass, "onAttachedToWindow", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val group = param.thisObject as? ViewGroup ?: return
                        if (group.childCount < 2) return
                        if (!quickCandidate(group)) return
                        group.post { maybeInject(group) }
                    } catch (_: Throwable) {}
                }
            })
            HookUtils.log("$TAG: View 附加 Hook 已安装")
        }

        // 一些版本的分享面板是 Dialog / BottomSheet，补一层检查
        for (className in listOf(
            "android.app.Dialog",
            "com.google.android.material.bottomsheet.BottomSheetDialog"
        )) {
            try {
                val cls = Class.forName(className, false, classLoader)
                XposedBridge.hookAllMethods(cls, "show", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val dialog = param.thisObject
                            val window = HookUtils.callMethod(dialog, "getWindow") ?: return
                            val decor = HookUtils.callMethod(window, "getDecorView") as? ViewGroup ?: return
                            decor.post { maybeInject(decor) }
                        } catch (_: Throwable) {}
                    }
                })
            } catch (_: Throwable) {}
        }
    }

    /** 廉价的预筛选：类名/tag/描述含 share，或直接子 View 出现分享文案 */
    private fun quickCandidate(group: ViewGroup): Boolean {
        val cn = group.javaClass.name.lowercase()
        if (isShareClass(cn)) return true
        val tag = group.tag?.toString()?.lowercase() ?: ""
        if (tag.contains("share") || tag.contains("分享")) return true
        val desc = group.contentDescription?.toString()?.lowercase() ?: ""
        if (desc.contains("share") || desc.contains("分享")) return true

        val count = minOf(group.childCount, 20)
        for (i in 0 until count) {
            val child = group.getChildAt(i)
            if (child is TextView) {
                if (isShareHint(child.text?.toString() ?: "")) return true
            } else if (child is ViewGroup) {
                if (isShareClass(child.javaClass.name.lowercase())) return true
            }
        }
        return false
    }

    private fun isShareClass(fullClassName: String): Boolean {
        val simple = fullClassName.substringAfterLast('.').lowercase()
        if (simple.contains("share") && (simple.contains("panel") || simple.contains("sheet") ||
                simple.contains("board") || simple.contains("dialog") ||
                simple.contains("popup") || simple.contains("layout"))) return true
        return SHARE_CLASS_MARKERS.any { simple.contains(it) }
    }

    private fun maybeInject(container: ViewGroup) {
        try {
            val root = rootOf(container)
            val existing = root.findViewWithTag<View>(BUTTON_TAG)
            if (existing != null) {
                // 同一个面板再次触发时顺手刷新文案（视频/图集可能变了），正在保存则不动
                if (!saving.get()) {
                    val label = labelForCurrentMedia()
                    val holder = existing.getTag(R.id.dou_plus_row_holder) as? SaveRowHolder
                    if (holder != null) {
                        holder.idleTitle = label.title
                        holder.idleSubtitle = label.subtitle
                        setRowIdle(existing)
                    }
                }
                return
            }
            val target = chooseTarget(container)
            if (!isActuallyVisible(target)) {
                HookUtils.log("$TAG: 跳过不可见候选 ${target.javaClass.simpleName}")
                return
            }
            if (!isSharePanel(container)) return

            HookUtils.log("$TAG: 命中: ${describe(container)} -> target=${target.javaClass.simpleName}")
            target.addView(createSaveButtonRow(target.context))
            HookUtils.log("$TAG: 分享面板检测成功，已注入保存按钮 (${target.javaClass.simpleName})")
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 注入按钮失败: ${t.message}")
        }
    }

    /**
     * 命中点往往是面板里的某一行（例如标题行 X.0uB0），
     * 真正的容器是它的父级 LinearLayout；把按钮追加到父级末尾，避免挤压标题栏。
     */
    private fun chooseTarget(container: ViewGroup): ViewGroup {
        val parent = container.parent
        if (parent is LinearLayout && parent.childCount >= 2) {
            return parent
        }
        return container
    }

    private fun isActuallyVisible(view: View): Boolean {
        if (!view.isShown) return false
        if (view.width <= 0 || view.height <= 0) return false
        if (view.alpha < 0.05f) return false
        return true
    }

    private fun describe(container: ViewGroup): String {
        val hints = ArrayList<String>()
        collectHints(container, 0, intArrayOf(0), hints)
        val loc = IntArray(2)
        container.getLocationOnScreen(loc)
        val parents = ArrayList<String>()
        var p: Any? = container.parent
        var guard = 0
        while (p is View && guard < 6) {
            parents.add(p.javaClass.simpleName)
            p = p.parent
            guard++
        }
        return "cls=${container.javaClass.name} hints=$hints ${container.width}x${container.height}@${loc[0]},${loc[1]} parents=$parents tag=${container.tag}"
    }

    private fun rootOf(view: View): View {
        var current: View = view
        var parent = view.parent
        var guard = 0
        while (parent is View && guard < 20) {
            current = parent
            parent = current.parent
            guard++
        }
        return current
    }

    private fun isSharePanel(container: ViewGroup): Boolean {
        if (container.childCount < 2) return false
        val cn = container.javaClass.name.lowercase()
        val tag = container.tag?.toString()?.lowercase() ?: ""
        val desc = container.contentDescription?.toString()?.lowercase() ?: ""
        val hints = ArrayList<String>()
        collectHints(container, 0, intArrayOf(0), hints)
        if (hints.isNotEmpty()) return true
        if (isShareClass(cn) || tag.contains("share") || desc.contains("share")) return true
        return false
    }

    private fun collectHints(view: View, depth: Int, visited: IntArray, out: MutableList<String>) {
        if (depth > 4 || visited[0] > 120 || out.size >= 6) return
        visited[0]++
        if (view is TextView) {
            val text = view.text?.toString() ?: ""
            for (hint in SHARE_HINTS) {
                if (text.contains(hint) && !out.contains(hint)) out.add(hint)
            }
        }
        if (view is ViewGroup) {
            val count = minOf(view.childCount, 40)
            for (i in 0 until count) {
                collectHints(view.getChildAt(i), depth + 1, visited, out)
                if (out.size >= 6) return
            }
        }
    }

    private fun isShareHint(text: String): Boolean {
        if (text.isEmpty()) return false
        return SHARE_HINTS.any { text.contains(it) }
    }

    private fun createSaveButtonRow(context: Context): LinearLayout {
        val density = context.resources.displayMetrics.density
        val textPrimary = themeColor(context, android.R.attr.textColorPrimary, Color.parseColor("#161823"))
        val textSecondary = themeColor(context, android.R.attr.textColorSecondary, textPrimary)
        val label = labelForCurrentMedia()

        val radius = 22f * density
        // 中性色：跟随系统文字主色做淡色容器，不抢抖音分享面板的强调色
        val containerColor = Color.argb(
            24, Color.red(textPrimary), Color.green(textPrimary), Color.blue(textPrimary)
        )
        val rippleColor = Color.argb(
            40, Color.red(textPrimary), Color.green(textPrimary), Color.blue(textPrimary)
        )
        val contentBg = GradientDrawable().apply {
            cornerRadius = radius
            setColor(containerColor)
        }
        val maskBg = GradientDrawable().apply {
            cornerRadius = radius
            setColor(Color.WHITE)
        }

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = BUTTON_TAG
            isClickable = true
            isFocusable = true
            minimumHeight = (56 * density).toInt()
            setPadding(
                (16 * density).toInt(), (12 * density).toInt(),
                (16 * density).toInt(), (12 * density).toInt()
            )
            background = RippleDrawable(ColorStateList.valueOf(rippleColor), contentBg, maskBg)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(
                    (16 * density).toInt(), (10 * density).toInt(),
                    (16 * density).toInt(), (12 * density).toInt()
                )
            }
        }

        val icon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setImageDrawable(DownloadIconDrawable(textPrimary))
            contentDescription = null
        }
        val progress = ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
            indeterminateTintList = ColorStateList.valueOf(textPrimary)
            visibility = View.GONE
            contentDescription = null
        }
        val iconBox = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                (24 * density).toInt(),
                (24 * density).toInt()
            ).apply { marginEnd = (12 * density).toInt() }
            addView(icon, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
            addView(progress, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }

        val title = TextView(context).apply {
            text = label.title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(textPrimary)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            includeFontPadding = false
        }
        val subtitle = TextView(context).apply {
            text = label.subtitle
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(textSecondary)
            maxLines = 1
            includeFontPadding = false
        }
        val textBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(title)
            addView(subtitle, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (2 * density).toInt() })
        }

        row.addView(iconBox)
        row.addView(textBox)
        row.contentDescription = "${label.title}，${label.subtitle}"
        row.setTag(
            R.id.dou_plus_row_holder,
            SaveRowHolder(row, title, subtitle, icon, progress, label.title, label.subtitle)
        )
        row.setOnClickListener { v -> onSaveClicked(v) }
        return row
    }

    private fun themeColor(context: Context, attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        return if (context.theme.resolveAttribute(attr, tv, true)) {
            if (tv.resourceId != 0) ContextCompat.getColor(context, tv.resourceId) else tv.data
        } else {
            fallback
        }
    }

    /** 根据当前作品类型生成按钮文案；作品信息还没缓存时退回通用文案 */
    private fun labelForCurrentMedia(): SaveLabel {
        val aweme = MediaCache.getCurrentAweme() ?: return SaveLabel("保存到相册", "无水印保存")
        return try {
            val images = XposedHelpers.getObjectField(aweme, "images") as? List<*>
            if (!images.isNullOrEmpty()) {
                if (images.size == 1) {
                    val item = images[0]
                    val live = item != null && try {
                        XposedHelpers.getObjectField(item, "video") != null
                    } catch (_: Throwable) {
                        false
                    }
                    if (live) return SaveLabel("保存实况照片", "无水印 · 图片 + 视频")
                    return SaveLabel("保存原图", "无水印 · 原图直出")
                }
                SaveLabel("保存全部 ${images.size} 张原图", "无水印 · 原图直出")
            } else {
                val video = XposedHelpers.getObjectField(aweme, "video")
                if (video != null) SaveLabel("保存无水印视频", "无水印 · 原画质优先")
                else SaveLabel("保存到相册", "无水印保存")
            }
        } catch (_: Throwable) {
            SaveLabel("保存到相册", "无水印保存")
        }
    }

    private fun cancelPendingRevert(row: View, holder: SaveRowHolder) {
        holder.pendingRevert?.let { row.removeCallbacks(it) }
        holder.pendingRevert = null
    }

    private fun setRowIdle(row: View) {
        val holder = row.getTag(R.id.dou_plus_row_holder) as? SaveRowHolder ?: return
        row.post {
            cancelPendingRevert(row, holder)
            holder.title.text = holder.idleTitle
            holder.subtitle.text = holder.idleSubtitle
            row.contentDescription = "${holder.idleTitle}，${holder.idleSubtitle}"
            holder.icon.visibility = View.VISIBLE
            holder.progress.visibility = View.GONE
            row.isEnabled = true
            row.isClickable = true
            row.alpha = 1f
        }
    }

    private fun setRowSaving(row: View) {
        val holder = row.getTag(R.id.dou_plus_row_holder) as? SaveRowHolder ?: return
        row.post {
            cancelPendingRevert(row, holder)
            holder.icon.visibility = View.GONE
            holder.progress.visibility = View.VISIBLE
            holder.title.text = "正在保存…"
            holder.subtitle.text = "请稍候"
            row.contentDescription = "正在保存，请稍候"
            row.isEnabled = false
            row.isClickable = false
            row.alpha = 0.86f
        }
    }

    private fun setRowProgress(row: View, done: Int, total: Int) {
        val holder = row.getTag(R.id.dou_plus_row_holder) as? SaveRowHolder ?: return
        row.post {
            if (!saving.get()) return@post
            holder.title.text = "正在保存 $done/$total…"
            holder.subtitle.text = "请稍候"
            row.contentDescription = "正在保存 $done/$total，请稍候"
        }
    }

    private fun setRowSuccess(row: View) {
        val holder = row.getTag(R.id.dou_plus_row_holder) as? SaveRowHolder ?: return
        row.post {
            cancelPendingRevert(row, holder)
            holder.icon.visibility = View.VISIBLE
            holder.progress.visibility = View.GONE
            holder.title.text = "已保存 ✓"
            holder.subtitle.text = "已保存到相册"
            row.contentDescription = "已保存到相册"
            row.isEnabled = true
            row.isClickable = true
            row.alpha = 1f
            val revert = Runnable { if (!saving.get()) setRowIdle(row) }
            holder.pendingRevert = revert
            row.postDelayed(revert, 1800L)
        }
    }

    private fun setRowError(row: View, message: String = "保存失败，点此重试") {
        val holder = row.getTag(R.id.dou_plus_row_holder) as? SaveRowHolder ?: return
        row.post {
            cancelPendingRevert(row, holder)
            holder.icon.visibility = View.VISIBLE
            holder.progress.visibility = View.GONE
            holder.title.text = message
            holder.subtitle.text = "请重试"
            row.contentDescription = message
            row.isEnabled = true
            row.isClickable = true
            row.alpha = 1f
            val revert = Runnable { if (!saving.get()) setRowIdle(row) }
            holder.pendingRevert = revert
            row.postDelayed(revert, 2200L)
        }
    }

    private data class SaveLabel(val title: String, val subtitle: String)

    private class SaveRowHolder(
        val row: View,
        val title: TextView,
        val subtitle: TextView,
        val icon: ImageView,
        val progress: ProgressBar,
        var idleTitle: String,
        var idleSubtitle: String
    ) {
        var pendingRevert: Runnable? = null
    }

    /** 纯代码绘制的下载箭头图标，不依赖模块资源，注入到抖音进程也安全 */
    private class DownloadIconDrawable(color: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            this.color = color
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f) return
            paint.strokeWidth = w * 0.085f
            val cx = b.left + w * 0.5f
            val top = b.top.toFloat()
            canvas.drawLine(cx, top + h * 0.12f, cx, top + h * 0.64f, paint)
            canvas.drawLine(cx - w * 0.22f, top + h * 0.43f, cx, top + h * 0.66f, paint)
            canvas.drawLine(cx + w * 0.22f, top + h * 0.43f, cx, top + h * 0.66f, paint)
            canvas.drawLine(
                b.left + w * 0.18f, top + h * 0.86f,
                b.left + w * 0.82f, top + h * 0.86f, paint
            )
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun onSaveClicked(view: View) {
        val context = view.context
        if (!saving.compareAndSet(false, true)) {
            toast(context, "正在保存中，请稍候…")
            return
        }
        setRowSaving(view)

        try {
            val aweme = MediaCache.getCurrentAweme()
            if (aweme == null) {
                toast(context, "无法获取当前作品信息，请重试")
                saving.set(false)
                setRowIdle(view)
                return
            }

            val config = ModuleSettings.get(context)
            val saveDir = ModuleSettings.sanitizeDirectory(config.saveDirectory)
            val media = MediaResolver.resolve(aweme, config.maxShortSide)
            if (media == null || media.isEmpty) {
                toast(context, "未找到可保存的媒体")
                saving.set(false)
                setRowIdle(view)
                return
            }

            val appContext = context.applicationContext ?: context
            val base = media.awemeId ?: System.currentTimeMillis().toString()
            HookUtils.log(
                "$TAG: 解析完成 id=$base 视频候选=${media.videoUrls.size} 图集=${media.images.size} " +
                    "vvic=${media.images.count { it.originalVvicUrl != null }} " +
                    "quality=${config.downloadQuality} dir=$saveDir"
            )

            // 图集作品的 Aweme.video 也可能非空（抖音为图文生成的播放对象），
            // 因此只要 images 非空就优先按图集保存。
            if (media.hasVideo && !media.hasImages) {
                toast(context, "正在保存无水印视频…")
                MediaDownloader.downloadFirst(
                    appContext,
                    media.videoUrls,
                    "douplus_${base}.mp4",
                    MediaKind.VIDEO,
                    onComplete = {
                        toast(appContext, "视频已保存到相册 ✓")
                        notifyComplete(appContext, "douplus_${base}.mp4")
                        saving.set(false)
                        setRowSuccess(view)
                    },
                    onError = { e ->
                        HookUtils.log("$TAG: 视频保存失败: ${e.message}")
                        toast(appContext, "视频保存失败")
                        notifyError(appContext, "douplus_${base}.mp4", e.message ?: "保存失败")
                        saving.set(false)
                        setRowError(view, "保存失败，点此重试")
                    },
                    saveDir = saveDir
                )
                return
            }

            // 图集 / 实况
            val items = media.images
            val imageJobs = items.withIndex().filter {
                it.value.imageUrl != null || it.value.originalVvicUrl != null
            }
            val liveVideos = items.withIndex().filter {
                config.saveLivePhotoVideo && it.value.liveVideoUrl != null
            }
            val total = imageJobs.size + liveVideos.size
            if (total == 0) {
                toast(context, "未找到可保存的媒体")
                saving.set(false)
                setRowIdle(view)
                return
            }

            toast(context, "正在保存 ${items.size} 张图片…")
            val finished = AtomicInteger(0)
            val failed = AtomicInteger(0)
            val settle: (Boolean) -> Unit = { ok ->
                if (!ok) failed.incrementAndGet()
                val done = finished.incrementAndGet()
                if (done < total) {
                    setRowProgress(view, done, total)
                } else {
                    saving.set(false)
                    if (failed.get() == 0) {
                        toast(appContext, "已保存全部媒体 ✓")
                        notifyComplete(appContext, "已保存全部媒体")
                        setRowSuccess(view)
                    } else {
                        val msg = "部分保存失败（${failed.get()}/$total）"
                        toast(appContext, msg)
                        notifyError(appContext, "保存图片", msg)
                        setRowError(view, "部分保存失败，点此重试")
                    }
                }
            }

            // 图片顺序处理：解码 1920×2592 Bitmap 较占内存，避免多张并发 OOM
            if (imageJobs.isNotEmpty()) {
                Thread {
                    for ((index, item) in imageJobs) {
                        val ok = saveImageSync(appContext, item, base, index, saveDir)
                        settle(ok)
                    }
                }.start()
            }

            // 实况视频单独下载
            for ((index, item) in liveVideos) {
                val url = item.liveVideoUrl ?: continue
                MediaDownloader.downloadFirst(
                    appContext,
                    listOf(url),
                    "douplus_${base}_${index}_live.mp4",
                    MediaKind.VIDEO,
                    onComplete = { settle(true) },
                    onError = { e ->
                        HookUtils.log("$TAG: 实况视频[$index] 保存失败: ${e.message}")
                        settle(false)
                    },
                    saveDir = saveDir
                )
            }
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 保存流程异常: ${t.message}")
            toast(context, "保存失败")
            notifyError(context, "保存", t.message ?: "保存失败")
            saving.set(false)
            setRowError(view, "保存失败，点此重试")
        }
    }

    private fun toast(context: Context, message: String) {
        if (ModuleSettings.get(context).showToast) {
            HookUtils.showToast(context, message)
        }
    }

    private fun notifyComplete(context: Context, name: String) {
        try {
            if (ModuleSettings.get(context).showNotification) {
                NotificationHelper.showComplete(context, name)
            }
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 完成通知失败: ${t.message}")
        }
    }

    private fun notifyError(context: Context, name: String, error: String) {
        try {
            if (ModuleSettings.get(context).showNotification) {
                NotificationHelper.showError(context, name, error)
            }
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 失败通知失败: ${t.message}")
        }
    }

    /**
     * 单张图片保存：优先 vvic 原图（抖音自带 Heif 解码 → 无损 WebP/PNG），失败回退标准图。
     * 在后台线程调用。
     */
    private fun saveImageSync(
        context: android.content.Context,
        item: MediaResolver.ImageItem,
        base: String,
        index: Int,
        saveDir: String
    ): Boolean {
        val vvic = item.originalVvicUrl
        if (vvic != null && VvicDecoder.isAvailable()) {
            val downloaded = MediaDownloader.downloadBytesSync(vvic)
            if (downloaded != null) {
                val bitmap = VvicDecoder.decode(downloaded.bytes)
                if (bitmap != null) {
                    val width = bitmap.width
                    val height = bitmap.height
                    val uri = MediaDownloader.saveBitmapLossless(
                        context, bitmap, "douplus_${base}_$index", saveDir
                    )
                    bitmap.recycle()
                    if (uri != null) {
                        HookUtils.log("$TAG: 图片[$index] vvic 原图已保存 ${width}x${height}")
                        return true
                    }
                }
            }
            HookUtils.log("$TAG: 图片[$index] vvic 解码失败，回退标准图")
        }

        val fallback = item.imageUrl ?: return false
        val downloaded = MediaDownloader.downloadBytesSync(fallback) ?: return false
        val uri = MediaDownloader.saveImageBytes(
            context, downloaded.bytes, "douplus_${base}_$index", downloaded.contentType, saveDir
        )
        if (uri != null) {
            HookUtils.log("$TAG: 图片[$index] 已保存标准图 (${downloaded.bytes.size}B, ${downloaded.contentType})")
        }
        return uri != null
    }
}
