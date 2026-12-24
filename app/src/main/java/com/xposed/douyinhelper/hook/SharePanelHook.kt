package com.xposed.douyinhelper.hook

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.xposed.douyinhelper.R
import com.xposed.douyinhelper.util.AnimatedHeifConverter
import com.xposed.douyinhelper.util.AnimatedWebpConverter
import com.xposed.douyinhelper.util.DexCompatLocator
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
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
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
        private const val MAX_MEDIA_RESOLVE_RETRIES = 20
        private const val BUTTON_TAG = "dou_plus_save_btn"
        private const val COMMENT_BUTTON_TAG = "dou_plus_comment_btn"
        private const val STICKER_BUTTON_TAG = "dou_plus_sticker_btn"
        private const val STICKER_SOURCE_SWITCH_TAG = "dou_plus_sticker_source_switch"
        private const val STICKER_UI_PREFS = "dou_plus_sticker_ui"
        private const val STICKER_KEEP_SOURCE = "keep_source_format"

        private val SHARE_HINTS = listOf(
            "分享到", "分享至", "发送给", "分享给", "复制链接",
            "保存本地", "保存视频", "更多分享"
        )

        /** 评论区/评论图片的分享面板（“分享评论给”“转发评论到日常”），不是作品分享面板，不能注入 */
        private val COMMENT_SHARE_MARKERS = listOf(
            "分享评论", "转发评论", "评论给"
        )

        /** 评论面板里原生保存行出现的文案，用来让 quickCandidate 能命中评论面板 */
        private val COMMENT_TRIGGER_HINTS = listOf(
            "保存到相册", "保存本地"
        )

        /** 表情包预览页（分享表情 / 添加表情 / 相似表情）的关键字 */
        private val STICKER_PREVIEW_MARKERS = listOf(
            "分享表情", "添加表情", "相似表情"
        )

        /** 类简名里出现这些词才认为是分享面板容器（不能拿完整类名判断，packages 里也有 share） */
        private val SHARE_CLASS_MARKERS = listOf(
            "sharepanel", "sharesheet", "shareboard", "sharedialog",
            "sharebottom", "sharepopup", "sharelayout"
        )

        /** 防止连点造成重复下载 */
        private val saving = AtomicBoolean(false)

        @Volatile
        private var lastCommentSaveParams: Any? = null

        @Volatile
        private var lastCommentSaveAt: Long = 0L
    }

    @Volatile
    private var awemeClassLoader: ClassLoader? = null
    @Volatile
    private var sharePanelDialogRef: WeakReference<Any>? = null
    @Volatile
    private var sharePanelAweme: Any? = null
    @Volatile
    private var stickerDialogRef: WeakReference<Any>? = null

    private data class CommentImageMedia(
        val imageUrls: List<String>,
        val videoUrls: List<String>,
        val bestImageUrl: String? = null
    )

    override fun init(classLoader: ClassLoader) {
        AnimatedHeifConverter.init(classLoader)
        HookUtils.safeHook {
            val viewClass = XposedHelpers.findClass("android.view.View", classLoader)
            XposedBridge.hookAllMethods(viewClass, "onAttachedToWindow", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val obj = param.thisObject as? View ?: return
                        if (obj is TextView) {
                            val text = obj.text?.toString() ?: ""
                            val isCommentPanelText =
                                COMMENT_SHARE_MARKERS.any { text.contains(it) } ||
                                    COMMENT_TRIGGER_HINTS.any { text.contains(it) }
                            if (isCommentPanelText) {
                                obj.post { maybeInjectFromTextView(obj) }
                                // 面板先出现、原生保存行后挂上的情况，延迟再试一次
                                obj.postDelayed({ maybeInjectFromTextView(obj) }, 350L)
                            }
                            if (STICKER_PREVIEW_MARKERS.any { text.contains(it) }) {
                                obj.post { maybeInjectStickerPreview(obj) }
                                obj.postDelayed({ maybeInjectStickerPreview(obj) }, 400L)
                            }
                            return
                        }
                        val group = obj as? ViewGroup ?: return
                        if (group.childCount < 2) return
                        if (!quickCandidate(group)) return
                        group.post { maybeInject(group) }
                    } catch (_: Throwable) {}
                }
            })
            HookUtils.log("$TAG: View 附加 Hook 已安装")
        }

        // 评论面板/表情预览的视图常是预加载的：attach 时文案还没设置，需要再钩 setText
        HookUtils.safeHook {
            val tvClass = XposedHelpers.findClass("android.widget.TextView", classLoader)
            val setTextHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val tv = param.thisObject as? TextView ?: return
                        val text = tv.text?.toString() ?: return
                        if (COMMENT_SHARE_MARKERS.any { text.contains(it) } ||
                            COMMENT_TRIGGER_HINTS.any { text.contains(it) }) {
                            tv.post { maybeInjectFromTextView(tv) }
                            tv.postDelayed({ maybeInjectFromTextView(tv) }, 350L)
                        }
                        if (STICKER_PREVIEW_MARKERS.any { text.contains(it) }) {
                            tv.post { maybeInjectStickerPreview(tv) }
                            tv.postDelayed({ maybeInjectStickerPreview(tv) }, 400L)
                        }
                    } catch (_: Throwable) {}
                }
            }
            XposedHelpers.findAndHookMethod(
                tvClass, "setText", CharSequence::class.java, TextView.BufferType::class.java, setTextHook
            )
            XposedHelpers.findAndHookMethod(
                tvClass, "setText", CharSequence::class.java, setTextHook
            )
            HookUtils.log("$TAG: TextView.setText Hook 已安装")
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

        hookCommentSaveAction(classLoader)
        awemeClassLoader = classLoader
        hookSharePanelAweme(classLoader)
        hookStickerDialog(classLoader)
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
                val text = child.text?.toString() ?: ""
                if (isShareHint(text) || COMMENT_TRIGGER_HINTS.any { text.contains(it) }) return true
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
            if (containsMarkerText(root, STICKER_PREVIEW_MARKERS)) {
                maybeInjectStickerPreview(container)
                return
            }
            if (containsMarkerText(root, COMMENT_SHARE_MARKERS)) {
                injectCommentImageButton(root)
                return
            }
            val existing = root.findViewWithTag<View>(BUTTON_TAG)
            if (existing != null) {
                // 同一个面板再次触发时顺手刷新文案（视频/图集可能变了），正在保存则不动
                if (!saving.get()) {
                    val label = labelForCurrentMedia()
                    val holder = existing.getTag(R.id.dou_plus_row_holder) as? SaveRowHolder
                    if (holder != null && !holder.success) {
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
            target.addView(createSaveButtonRow(target.context, referenceView = target))
            HookUtils.log("$TAG: 分享面板检测成功，已注入保存按钮 (${target.javaClass.simpleName})")
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 注入按钮失败: ${t.message}")
        }
    }

    private fun maybeInjectFromTextView(view: View) {
        try {
            val root = rootOf(view)
            if (containsMarkerText(root, COMMENT_SHARE_MARKERS)) {
                injectCommentImageButton(root)
            }
        } catch (_: Throwable) {}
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
        return view.rootView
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

    /** 在 View 树里找指定文案（用于识别评论分享面板等非作品面板） */
    private fun containsMarkerText(
        view: View,
        markers: List<String>,
        depth: Int = 0,
        counter: IntArray = intArrayOf(0)
    ): Boolean {
        if (depth > 40 || counter[0] > 2000) return false
        counter[0]++
        if (view is TextView) {
            val text = view.text?.toString() ?: ""
            if (markers.any { text.contains(it) }) return true
        }
        val desc = view.contentDescription?.toString() ?: ""
        if (markers.any { desc.contains(it) }) return true
        if (view is ViewGroup) {
            val count = minOf(view.childCount, 40)
            for (i in 0 until count) {
                if (containsMarkerText(view.getChildAt(i), markers, depth + 1, counter)) return true
            }
        }
        return false
    }

    private fun isShareHint(text: String): Boolean {
        if (text.isEmpty()) return false
        return SHARE_HINTS.any { text.contains(it) }
    }

    /** 表情包预览页：用关键字定位按钮和主图，插入「保存表情」 */
    private fun maybeInjectStickerPreview(anchor: View, retries: Int = 2) {
        try {
            val root = rootOf(anchor)
            if (root.findViewWithTag<View>(STICKER_BUTTON_TAG) != null) return
            val shareText = findTextViewWithText(root, listOf("分享表情"))
            val addText = findTextViewWithText(root, listOf("添加表情"))
            if (shareText == null || addText == null) {
                if (retries > 0) {
                    anchor.postDelayed({ maybeInjectStickerPreview(anchor, retries - 1) }, 400L)
                }
                return
            }
            val buttonRow = lowestCommonAncestor(shareText, addText, root)
            if (buttonRow == null) {
                if (retries > 0) {
                    anchor.postDelayed({ maybeInjectStickerPreview(anchor, retries - 1) }, 400L)
                }
                return
            }
            var container: View? = buttonRow
            var found: ImageView? = null
            var guard = 0
            while (container != null && guard++ < 8) {
                val candidate = findLargestImageView(container)
                if (candidate != null && candidate.width >= 150 && candidate.height >= 150) {
                    found = candidate
                    break
                }
                if (container === root) break
                container = container.parent as? View
            }
            if (found == null) {
                HookUtils.log("$TAG: 表情预览未找到主图")
                if (retries > 0) {
                    anchor.postDelayed({ maybeInjectStickerPreview(anchor, retries - 1) }, 400L)
                }
                return
            }
            val sticker = found
            val row = createSaveButtonRow(
                root.context,
                label = SaveLabel("保存表情", "保存到相册"),
                withMargins = true,
                onClick = { v -> onStickerSaveClicked(v, sticker) },
                referenceView = root
            )
            row.tag = STICKER_BUTTON_TAG
            (row.layoutParams as? LinearLayout.LayoutParams)?.let {
                it.bottomMargin = (4 * root.resources.displayMetrics.density).toInt()
                row.layoutParams = it
            }
            val panel = LinearLayout(root.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            panel.addView(row)
            panel.addView(createStickerSourceToggle(root.context, root))

            var inserted = false
            val parent = buttonRow.parent as? LinearLayout
            if (parent != null && parent.orientation == LinearLayout.VERTICAL) {
                parent.addView(panel, parent.indexOfChild(buttonRow))
                inserted = true
            } else if (parent != null) {
                val grand = parent.parent as? LinearLayout
                if (grand != null && grand.orientation == LinearLayout.VERTICAL) {
                    grand.addView(panel, grand.indexOfChild(parent))
                    inserted = true
                }
            }
            if (!inserted) {
                val frame = findFrameLayoutAncestor(buttonRow, root) ?: (root as? FrameLayout)
                if (frame != null) {
                    val density = root.resources.displayMetrics.density
                    val lp = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP
                    )
                    lp.topMargin = (72 * density).toInt()
                    frame.addView(panel, lp)
                    inserted = true
                }
            }
            if (inserted) {
                HookUtils.log("$TAG: 表情保存按钮已注入")
            } else {
                HookUtils.log("$TAG: 表情预览找不到插入容器")
            }
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 注入表情保存按钮失败: ${t.message}")
        }
    }

    private fun tryInvokeNoArg(obj: Any?, methodName: String): Any? {
        if (obj == null) return null
        var cls: Class<*>? = obj.javaClass
        while (cls != null) {
            try {
                val method = cls.getDeclaredMethod(methodName)
                method.isAccessible = true
                return method.invoke(obj)
            } catch (_: Throwable) {}
            cls = cls.superclass
        }
        return null
    }

    private fun lowestCommonAncestor(a: View, b: View, root: View): View? {
        val ancestors = HashSet<View>()
        var cur: View? = a
        while (cur != null) {
            ancestors.add(cur)
            if (cur === root) break
            cur = cur.parent as? View
        }
        cur = b
        while (cur != null) {
            if (ancestors.contains(cur)) return cur
            if (cur === root) break
            cur = cur.parent as? View
        }
        return null
    }

    private fun findLargestImageView(view: View, counter: IntArray = intArrayOf(0)): ImageView? {
        if (counter[0] > 2000) return null
        counter[0]++
        var best: ImageView? = null
        var bestArea = 0
        if (view is ImageView) {
            val area = view.width * view.height
            if (area > bestArea) {
                best = view
                bestArea = area
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until minOf(view.childCount, 40)) {
                val child = view.getChildAt(i)
                val candidate = findLargestImageView(child, counter)
                if (candidate != null) {
                    val area = candidate.width * candidate.height
                    if (area > bestArea) {
                        best = candidate
                        bestArea = area
                    }
                }
            }
        }
        return best
    }

    private fun findFrameLayoutAncestor(view: View, root: View): FrameLayout? {
        var cur: View? = view
        var guard = 0
        while (cur != null && guard++ < 60) {
            if (cur is FrameLayout) return cur
            if (cur === root) break
            cur = cur.parent as? View
        }
        return root as? FrameLayout
    }

    private fun captureStickerBitmap(view: ImageView): Bitmap? {
        try {
            val drawable = view.drawable
            if (drawable is BitmapDrawable) {
                val bmp = drawable.bitmap
                if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                    val copy = bmp.copy(Bitmap.Config.ARGB_8888, false)
                    if (copy != null) return copy
                }
            }
            val w = view.width
            val h = view.height
            if (w <= 0 || h <= 0) return null
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            view.draw(canvas)
            return bitmap
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 截取表情失败: ${t.message}")
            return null
        }
    }

    private fun onStickerSaveClicked(row: View, sticker: ImageView) {
        val context = row.context
        if (!saving.compareAndSet(false, true)) {
            toast(context, "正在保存中，请稍候…")
            return
        }
        setRowSaving(row)
        val appContext = context.applicationContext ?: context
        val keepSource = isStickerKeepSource(appContext)
        HookUtils.log("$TAG: 表情保留源格式=$keepSource")
        val modelSource = stickerEmojiUrlFromDialog()
        val viewSource = extractFrescoSourceUrl(sticker)
        val sourceUrl = modelSource ?: viewSource
        HookUtils.log(
            "$TAG: 表情源 model=${modelSource?.take(180) ?: "-"} " +
                "view=${viewSource?.take(180) ?: "-"}"
        )
        if (sourceUrl == null) {
            saveStickerFrame(row, sticker, appContext)
            return
        }
        val progress = SaveProgress(
            appContext, "正在保存表情", 1,
            ModuleSettings.get(appContext).showNotification
        )
        progress.start("正在下载表情…")
        setRowIndeterminate(row, "正在下载表情…")
        val gifUrl = forceStickerGifUrl(sourceUrl)
        Thread {
            try {
                val downloaded = MediaDownloader.downloadBytesSync(
                    gifUrl,
                    { downloadedBytes, totalBytes ->
                        progress.updateBytes(downloadedBytes, totalBytes)
                    }
                )
                if (downloaded != null) {
                    val bytes = downloaded.bytes
                    val contentType = downloaded.contentType.ifEmpty { "application/octet-stream" }
                    val isGif = contentType.contains("gif") ||
                        (bytes.size >= 6 &&
                            String(bytes, 0, 6, Charsets.ISO_8859_1).startsWith("GIF"))
                        val animatedWebp = isAnimatedWebp(bytes)
                    var outBytes: ByteArray? = null
                    var outType = "image/jpeg"
                    var label = "JPG"
                    if (keepSource) {
                        val sourceType = normalizeImageType(contentType, bytes)
                        outBytes = bytes
                        outType = sourceType
                        label = imageTypeLabel(sourceType)
                        HookUtils.log("$TAG: 表情保留源格式 type=$sourceType")
                    } else if (isGif) {
                        outBytes = bytes
                        outType = "image/gif"
                        label = "GIF"
                    } else if (animatedWebp) {
                        progress.setIndeterminate("正在转换 GIF…")
                        setRowIndeterminate(row, "正在转换 GIF…")
                        val conversion = AnimatedWebpConverter.convert(bytes)
                        val gifBytes = conversion?.gifBytes
                        if (conversion != null && conversion.frameCount > 1 &&
                            gifBytes != null
                        ) {
                            outBytes = gifBytes
                            outType = "image/gif"
                            label = "GIF"
                            HookUtils.log(
                                "$TAG: 动态表情 WebP 已转 GIF " +
                                    "frames=${conversion.frameCount}"
                            )
                        } else {
                            outBytes = bytes
                            outType = "image/webp"
                            label = "WebP"
                            HookUtils.log(
                                "$TAG: 动态表情 WebP 转 GIF 失败，保留 WebP " +
                                    "frames=${conversion?.frameCount ?: 0}"
                            )
                        }
                    } else {
                        val isHeif = contentType.contains("heif") ||
                            contentType.contains("heic") ||
                            (bytes.size >= 12 &&
                                String(bytes, 4, 4, Charsets.ISO_8859_1) == "ftyp")
                        val msf1 = bytes.size >= 12 &&
                            String(bytes, 4, 4, Charsets.ISO_8859_1) == "ftyp" &&
                            String(bytes, 8, 4, Charsets.ISO_8859_1) == "msf1"
                        if (isHeif) {
                            progress.setIndeterminate("正在转换 GIF…")
                            setRowIndeterminate(row, "正在转换 GIF…")
                            val conversion = AnimatedHeifConverter.convert(bytes)
                            if (conversion != null && conversion.frameCount > 1) {
                                val gifBytes = conversion.gifBytes
                                if (gifBytes != null) {
                                    outBytes = gifBytes
                                    outType = "image/gif"
                                    label = "GIF"
                                    HookUtils.log(
                                        "$TAG: 动态表情 HEIF 已转 GIF " +
                                            "frames=${conversion.frameCount}"
                                    )
                                } else {
                                    HookUtils.log(
                                        "$TAG: 动态表情 HEIF 转 GIF 失败 " +
                                            "frames=${conversion.frameCount}"
                                    )
                                }
                            } else if (msf1) {
                                HookUtils.log("$TAG: 动态表情 HEIF(msf1) 解码失败")
                                progress.finish()
                                saving.set(false)
                                setRowError(row, "动态表情转 GIF 失败")
                                return@Thread
                            }
                        }
                        if (outBytes == null) {
                            val isJpeg = contentType.contains("jpeg") ||
                                contentType.contains("jpg") || looksLikeJpeg(bytes)
                            val jpegBytes = if (isJpeg) bytes else convertImageToJpeg(bytes)
                            if (jpegBytes != null) {
                                outBytes = jpegBytes
                                label = "JPG"
                            } else {
                                HookUtils.log("$TAG: 静态表情转 JPG 失败 sourceType=$contentType")
                            }
                        }
                    }
                    val data = outBytes
                    if (data != null) {
                        val config = ModuleSettings.get(appContext)
                        val saveDir = ModuleSettings.sanitizeDirectory(config.saveDirectory)
                        val name = "douplus_sticker_${System.currentTimeMillis()}"
                        val uri = MediaDownloader.saveImageBytes(
                            appContext, data, name, outType, saveDir
                        )
                        if (uri != null) {
                            HookUtils.log(
                                "$TAG: 表情已保存为 $label size=${data.size} " +
                                    "sourceType=$contentType"
                            )
                            toast(appContext, "表情已保存为 $label ✓")
                            progress.finish()
                            notifyComplete(appContext, "表情已保存")
                            saving.set(false)
                            setRowSuccess(row)
                            return@Thread
                        }
                    }
                }
                HookUtils.log("$TAG: 表情原图下载/保存失败，回退截帧")
                progress.finish()
            } catch (t: Throwable) {
                HookUtils.log("$TAG: 保存表情原图异常: ${t.message}")
                progress.finish()
            }
            Handler(Looper.getMainLooper()).post {
                saveStickerFrame(row, sticker, appContext)
            }
        }.start()
    }

    private fun extractFrescoSourceUrl(view: ImageView): String? {
        return try {
            val controller = tryInvokeNoArg(view, "getController") ?: return null
            val request = tryInvokeNoArg(controller, "getImageRequest") ?: return null
            val uri = tryInvokeNoArg(request, "getSourceUri") ?: return null
            val url = uri.toString()
            if (url.startsWith("http")) url else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun hookStickerDialog(classLoader: ClassLoader) {
        try {
            val clazz = XposedHelpers.findClass(
                "com.ss.android.ugc.aweme.emoji.similaremoji.EmojiDetailDialogNew",
                classLoader
            )
            XposedBridge.hookAllConstructors(clazz, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val dialog = param.thisObject ?: return
                        stickerDialogRef = WeakReference(dialog)
                    } catch (_: Throwable) {}
                }
            })
            HookUtils.log("$TAG: 表情详情窗口 Hook 已安装")
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 表情详情窗口 Hook 跳过: ${t.message}")
        }
    }

    private fun stickerEmojiUrlFromDialog(): String? {
        val dialog = stickerDialogRef?.get() ?: return null
        val showing = try {
            XposedHelpers.callMethod(dialog, "isShowing") as? Boolean
        } catch (_: Throwable) {
            null
        }
        if (showing == false) return null

        val emoji = findEmojiInStickerDialog(dialog) ?: return null
        val animate = fieldValue(emoji, "animateUrl")
            ?: serializedNameField(emoji, "animate_url")
        val static = fieldValue(emoji, "staticUrl")
            ?: serializedNameField(emoji, "static_url")
        return urlFromUrlModel(animate) ?: urlFromUrlModel(static)
    }

    private fun findEmojiInStickerDialog(dialog: Any): Any? {
        val params = fieldValue(dialog, "e")
        val direct = fieldValue(params, "LIZ")
        if (direct != null && direct.javaClass.name.endsWith(".Emoji")) return direct

        for (root in listOf(dialog, params)) {
            if (root == null) continue
            var cls: Class<*>? = root.javaClass
            var guard = 0
            while (cls != null && cls != Any::class.java && guard++ < 6) {
                for (field in cls.declaredFields) {
                    try {
                        if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                        field.isAccessible = true
                        val value = field.get(root) ?: continue
                        if (value.javaClass.name.endsWith(".Emoji")) return value
                    } catch (_: Throwable) {}
                }
                cls = cls.superclass
            }
        }
        return null
    }

    private fun urlFromUrlModel(model: Any?): String? {
        val list = fieldValue(model, "urlList") as? List<*>
            ?: fieldValue(model, "url_list") as? List<*>
            ?: return null
        return list.filterIsInstance<String>().firstOrNull { it.startsWith("http") }
    }

    private fun serializedNameField(obj: Any, name: String): Any? {
        var cls: Class<*>? = obj.javaClass
        while (cls != null && cls != Any::class.java) {
            for (field in cls.declaredFields) {
                try {
                    val annotation = field.annotations.firstOrNull { ann ->
                        (ann as? java.lang.annotation.Annotation)
                            ?.annotationType()
                            ?.name
                            ?.endsWith("SerializedName") == true
                    } ?: continue
                    val value = annotation.javaClass
                        .getMethod("value")
                        .invoke(annotation) as? String
                    if (value == name) {
                        field.isAccessible = true
                        return field.get(obj)
                    }
                } catch (_: Throwable) {}
            }
            cls = cls.superclass
        }
        return null
    }

    private fun isAnimatedWebp(bytes: ByteArray): Boolean {
        if (bytes.size < 16) return false
        if (String(bytes, 0, 4, Charsets.ISO_8859_1) != "RIFF" ||
            String(bytes, 8, 4, Charsets.ISO_8859_1) != "WEBP"
        ) return false
        return containsAscii(bytes, "ANIM") || containsAscii(bytes, "ANMF")
    }

    private fun containsAscii(bytes: ByteArray, needle: String): Boolean {
        if (needle.isEmpty()) return true
        val pattern = needle.toByteArray(Charsets.ISO_8859_1)
        outer@ for (i in 0..bytes.size - pattern.size) {
            for (j in pattern.indices) {
                if (bytes[i + j] != pattern[j]) continue@outer
            }
            return true
        }
        return false
    }

    private fun createStickerSourceToggle(context: Context, referenceView: View): LinearLayout {
        val density = context.resources.displayMetrics.density
        val fallbackPrimary = themeColor(
            context, android.R.attr.textColorPrimary, Color.parseColor("#161823")
        )
        val sampled = findPanelTextColor(referenceView)
        val textPrimary = sampled ?: fallbackPrimary
        val textSecondary = sampled?.let {
            Color.argb(0xB3, Color.red(it), Color.green(it), Color.blue(it))
        } ?: themeColor(context, android.R.attr.textColorSecondary, textPrimary)
        val luminance = Color.red(textPrimary) * 0.299f +
            Color.green(textPrimary) * 0.587f + Color.blue(textPrimary) * 0.114f
        val accent = if (luminance > 150f) Color.parseColor("#8AB4FF")
        else Color.parseColor("#4F7DE0")

        val block = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (20 * density).toInt(), 0,
                (20 * density).toInt(), (6 * density).toInt()
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val line = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = "保留源文件格式"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(textPrimary)
        }
        line.addView(
            title,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        val switch = Switch(context).apply {
            tag = STICKER_SOURCE_SWITCH_TAG
            contentDescription = "保留源文件格式"
            isChecked = isStickerKeepSource(context)
            trackTintList = ColorStateList(
                arrayOf(
                    intArrayOf(android.R.attr.state_checked),
                    intArrayOf()
                ),
                intArrayOf(
                    Color.argb(110, Color.red(accent), Color.green(accent), Color.blue(accent)),
                    Color.argb(55, Color.red(textPrimary), Color.green(textPrimary), Color.blue(textPrimary))
                )
            )
            thumbTintList = ColorStateList(
                arrayOf(
                    intArrayOf(android.R.attr.state_checked),
                    intArrayOf()
                ),
                intArrayOf(accent, textSecondary)
            )
            setOnCheckedChangeListener { _, checked ->
                setStickerKeepSource(context, checked)
                HookUtils.log("$TAG: 表情保留源格式=${if (checked) "开" else "关"}")
            }
        }
        line.addView(switch)
        block.addView(line)
        val hint = TextView(context).apply {
            text = "关闭：动态转 GIF，静态转 JPG"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(textSecondary)
        }
        block.addView(
            hint,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (2 * density).toInt()
            }
        )
        return block
    }

    private fun isStickerKeepSource(context: Context): Boolean {
        return (context.applicationContext ?: context)
            .getSharedPreferences(STICKER_UI_PREFS, Context.MODE_PRIVATE)
            .getBoolean(STICKER_KEEP_SOURCE, false)
    }

    private fun setStickerKeepSource(context: Context, keep: Boolean) {
        (context.applicationContext ?: context)
            .getSharedPreferences(STICKER_UI_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(STICKER_KEEP_SOURCE, keep)
            .apply()
    }

    private fun normalizeImageType(contentType: String, bytes: ByteArray): String {
        val ct = contentType.substringBefore(';').trim().lowercase()
        if (ct.startsWith("image/") && ct != "image/octet-stream") {
            return when {
                ct == "image/jpg" -> "image/jpeg"
                ct == "image/x-png" -> "image/png"
                ct.contains("heic") || ct.contains("heix") -> "image/heic"
                ct.contains("heif") || ct.contains("mif1") || ct.contains("msf1") -> "image/heif"
                else -> ct
            }
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
        ) return "image/jpeg"
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) return "image/png"
        if (bytes.size >= 6 &&
            String(bytes, 0, 6, Charsets.ISO_8859_1).startsWith("GIF8")
        ) return "image/gif"
        if (bytes.size >= 12 &&
            String(bytes, 0, 4, Charsets.ISO_8859_1) == "RIFF" &&
            String(bytes, 8, 4, Charsets.ISO_8859_1) == "WEBP"
        ) return "image/webp"
        if (bytes.size >= 12 &&
            String(bytes, 4, 4, Charsets.ISO_8859_1) == "ftyp"
        ) {
            val brand = String(bytes, 8, 4, Charsets.ISO_8859_1)
            return if (brand == "heic" || brand == "heix" ||
                brand == "hevc" || brand == "hevx"
            ) "image/heic" else "image/heif"
        }
        return if (ct.startsWith("image/")) ct else "image/jpeg"
    }

    private fun imageTypeLabel(type: String): String {
        return when {
            type.contains("gif") -> "GIF"
            type.contains("webp") -> "WebP"
            type.contains("heif") -> "HEIF"
            type.contains("heic") -> "HEIC"
            type.contains("png") -> "PNG"
            type.contains("avif") -> "AVIF"
            type.contains("jpeg") || type.contains("jpg") -> "JPG"
            else -> type.substringAfter('/').uppercase().ifEmpty { "图片" }
        }
    }

    /** 评论表情的签名 URL 里，sc=sticker_heif 会让服务端返回 GIF；缺这个参数时补上 */
    private fun forceStickerGifUrl(url: String): String {
        val host = try {
            java.net.URI(url).host ?: ""
        } catch (_: Throwable) {
            ""
        }
        if (!host.contains("douyinpic.com") && !host.contains("byteimg.com")) return url
        val scPattern = Regex("([?&])sc=[^&]*")
        var out = scPattern.replace(url) { match -> "${match.groupValues[1]}sc=sticker_heif" }
        if (!Regex("([?&])sc=").containsMatchIn(out)) {
            val hashIndex = out.indexOf('#')
            val base = if (hashIndex >= 0) out.substring(0, hashIndex) else out
            val fragment = if (hashIndex >= 0) out.substring(hashIndex) else ""
            out = base + (if (base.contains('?')) "&" else "?") + "sc=sticker_heif" + fragment
        }
        return out
    }

    private fun saveStickerFrame(row: View, sticker: ImageView, appContext: Context) {
        val bitmap = captureStickerBitmap(sticker)
        if (bitmap == null) {
            HookUtils.log("$TAG: 表情截取失败，无法保存")
            saving.set(false)
            setRowError(row, "保存表情失败")
            return
        }
        Thread {
            try {
                val config = ModuleSettings.get(appContext)
                val saveDir = ModuleSettings.sanitizeDirectory(config.saveDirectory)
                val name = "douplus_sticker_${System.currentTimeMillis()}"
                val uri = saveBitmapAsJpeg(appContext, bitmap, name, saveDir)
                bitmap.recycle()
                if (uri != null) {
                    toast(appContext, "表情已保存（当前帧）✓")
                    notifyComplete(appContext, "表情已保存")
                    saving.set(false)
                    setRowSuccess(row)
                } else {
                    toast(appContext, "保存表情失败")
                    saving.set(false)
                    setRowError(row, "保存表情失败")
                }
            } catch (t: Throwable) {
                HookUtils.log("$TAG: 保存表情异常: ${t.message}")
                try { bitmap.recycle() } catch (_: Throwable) {}
                saving.set(false)
                setRowError(row, "保存表情失败")
            }
        }.start()
    }

    /** 评论区长按图片的分享面板：用我们自己的按钮替换原生保存行，点击后调用原生保存 */
    private fun injectCommentImageButton(root: View) {
        if (root.findViewWithTag<View>(COMMENT_BUTTON_TAG) != null) {
            return
        }
        val title = findTextViewWithText(root, listOf("保存到相册", "保存本地"))
        if (title == null) {
            if (!injectCommentButtonWithoutNativeRow(root)) {
                HookUtils.log("$TAG: 评论分享面板未找到原生保存行")
            }
            return
        }

        var clickable: View? = null
        var cur: View? = title
        var guard = 0
        while (cur != null && cur !== root && guard++ < 8) {
            if (cur !== title && cur.isClickable) {
                clickable = cur
                break
            }
            cur = cur.parent as? View
        }
        if (clickable == null) {
            HookUtils.log("$TAG: 评论保存行不可点击")
            return
        }

        var list: LinearLayout? = null
        var wrapper: View? = clickable
        var candidate: View? = clickable.parent as? View
        guard = 0
        while (candidate != null && candidate !== root && guard++ < 6) {
            if (candidate is LinearLayout && candidate.childCount >= 2) {
                list = candidate
                break
            }
            wrapper = candidate
            candidate = candidate.parent as? View
        }
        if (list == null || wrapper == null) {
            HookUtils.log("$TAG: 未找到评论菜单行容器")
            return
        }

        val nativeRow = clickable
        val row = createSaveButtonRow(
            list.context,
            label = commentButtonLabel(),
            withMargins = false,
            onClick = { v -> onCommentImageSaveClicked(v, nativeRow) },
            referenceView = list
        )
        row.tag = COMMENT_BUTTON_TAG
        val index = list.indexOfChild(wrapper).coerceAtLeast(0)
        list.addView(row, index)
        wrapper.visibility = View.GONE
        HookUtils.log("$TAG: 评论图片保存按钮已注入（替换原生保存行）")
    }

    private fun commentButtonLabel(): SaveLabel {
        val live = commentImageMediaFromLastMenu().any { it.videoUrls.isNotEmpty() }
        return if (live) {
            SaveLabel("保存评论实况", "无水印 · 图片 + 视频")
        } else {
            SaveLabel("保存评论图片", "保存到相册")
        }
    }

    private fun injectCommentButtonWithoutNativeRow(root: View): Boolean {
        var anchor: TextView? = null
        for (needle in listOf("转发评论到日常", "复制该评论", "识别图片", "搜索")) {
            anchor = findTextViewWithText(root, listOf(needle))
            if (anchor != null) break
        }
        if (anchor == null) return false

        var clickable: View? = null
        var cur: View? = anchor
        var guard = 0
        while (cur != null && cur !== root && guard++ < 8) {
            if (cur !== anchor && cur.isClickable) {
                clickable = cur
                break
            }
            cur = cur.parent as? View
        }
        if (clickable == null) return false

        var list: LinearLayout? = null
        var wrapper: View? = clickable
        var candidate: View? = clickable.parent as? View
        guard = 0
        while (candidate != null && candidate !== root && guard++ < 12) {
            if (candidate is LinearLayout && candidate.childCount >= 2) {
                list = candidate
                break
            }
            wrapper = candidate
            candidate = candidate.parent as? View
        }
        if (list == null || wrapper == null) return false

        val row = createSaveButtonRow(
            list.context,
            label = commentButtonLabel(),
            withMargins = false,
            onClick = { v -> onCommentImageSaveClicked(v, null) },
            referenceView = root
        )
        row.tag = COMMENT_BUTTON_TAG
        list.addView(row, list.indexOfChild(wrapper).coerceAtLeast(0))
        HookUtils.log("$TAG: 评论菜单无原生保存行，已插入保存按钮")
        return true
    }

    private fun findTextViewWithText(
        view: View,
        needles: List<String>,
        depth: Int = 0,
        counter: IntArray = intArrayOf(0)
    ): TextView? {
        if (depth > 40 || counter[0] > 2000) return null
        counter[0]++
        if (view is TextView) {
            val text = (view.text?.toString() ?: "").trim()
            if (needles.any { text.contains(it) }) return view
        }
        if (view is ViewGroup) {
            val count = minOf(view.childCount, 40)
            for (i in 0 until count) {
                findTextViewWithText(view.getChildAt(i), needles, depth + 1, counter)
                    ?.let { return it }
            }
        }
        return null
    }

    private fun hookSharePanelAweme(classLoader: ClassLoader) {
        try {
            val clazz = XposedHelpers.findClass(
                "com.ss.android.ugc.aweme.im.share.aweme.only.sharepanel.ui.SharePanelDialog",
                classLoader
            )
            XposedBridge.hookAllConstructors(clazz, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val dialog = param.thisObject ?: return
                        sharePanelDialogRef = WeakReference<Any>(dialog)
                        val aweme = extractAwemeFromSharePanelDialog(dialog)
                        if (aweme != null) {
                            sharePanelAweme = aweme
                            val id = try {
                                XposedHelpers.callMethod(aweme, "getAid")?.toString()
                            } catch (_: Throwable) {
                                null
                            }
                            HookUtils.log("$TAG: 分享面板绑定作品 id=${id ?: "?"}")
                        } else {
                            HookUtils.log("$TAG: 分享面板已创建，暂未取到作品")
                        }
                    } catch (t: Throwable) {
                        HookUtils.log("$TAG: 分享面板作品捕获失败: ${t.message}")
                    }
                }
            })
            HookUtils.log("$TAG: 分享面板作品 Hook 已安装")
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 分享面板作品 Hook 安装失败: ${t.message}")
        }
    }

    private fun currentSaveAweme(): Any? {
        val dialog = sharePanelDialogRef?.get()
        if (dialog != null) {
            val showing = try {
                XposedHelpers.callMethod(dialog, "isShowing") as? Boolean
            } catch (_: Throwable) {
                null
            }
            if (showing == true) {
                val fromDialog = extractAwemeFromSharePanelDialog(dialog)
                if (fromDialog != null) {
                    sharePanelAweme = fromDialog
                    return fromDialog
                }
                if (sharePanelAweme != null) return sharePanelAweme
            }
        }
        return MediaCache.getCurrentAweme()
    }

    private fun extractAwemeFromSharePanelDialog(dialog: Any): Any? {
        val sharePackage = sharePackageFromDialog(dialog) ?: return null
        return extractAwemeFromSharePackage(sharePackage)
    }

    private fun sharePackageFromDialog(dialog: Any): Any? {
        val cl = awemeClassLoader ?: dialog.javaClass.classLoader
        val pkgType = try {
            XposedHelpers.findClass("com.ss.android.ugc.aweme.sharer.ui.SharePackage", cl)
        } catch (_: Throwable) {
            null
        }
        fun isSharePackage(value: Any?): Boolean {
            if (value == null) return false
            return pkgType?.isInstance(value) == true || value.javaClass.name.endsWith("SharePackage")
        }

        // 优先使用 DexKit 按版本定位到的方法，再回退已知候选
        val methodNames = LinkedHashSet<String>()
        DexCompatLocator.sharePackageMethod()?.let { methodNames.add(it) }
        methodNames.add("getSharePackage")
        methodNames.add("LJLZ")
        for (name in methodNames) {
            val value = try {
                XposedHelpers.callMethod(dialog, name)
            } catch (_: Throwable) {
                null
            }
            if (isSharePackage(value)) return value
        }

        // 38.7: sharePanelConfig.LIZIZ；41.7: b.LIZIZ
        for (configName in listOf("sharePanelConfig", "b")) {
            val config = fieldValue(dialog, configName) ?: continue
            var cls: Class<*>? = config.javaClass
            while (cls != null && cls != Any::class.java) {
                for (field in cls.declaredFields) {
                    try {
                        if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                        field.isAccessible = true
                        val value = field.get(config)
                        if (isSharePackage(value)) return value
                    } catch (_: Throwable) {}
                }
                cls = cls.superclass
            }
        }

        // 最后直接扫描面板对象的字段，防止字段/方法名再次变化
        var cls: Class<*>? = dialog.javaClass
        while (cls != null && cls != Any::class.java) {
            for (field in cls.declaredFields) {
                try {
                    if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                    field.isAccessible = true
                    val value = field.get(dialog)
                    if (isSharePackage(value)) return value
                } catch (_: Throwable) {}
            }
            cls = cls.superclass
        }
        return null
    }

    private fun extractAwemeFromSharePackage(sharePackage: Any): Any? {
        val cl = awemeClassLoader ?: sharePackage.javaClass.classLoader
        try {
            val utilClass = XposedHelpers.findClass(
                "com.ss.android.ugc.aweme.refactor.douyin.share.impl.ShareUtilImpl",
                cl
            )
            // 优先使用 DexKit 按版本定位到的入口，再回退已知候选
            val accessors = LinkedHashSet<String>()
            DexCompatLocator.shareUtilAccessor()?.let { accessors.add(it) }
            accessors.add("LJLIIL")
            accessors.add("LJJJJZI")
            for (accessor in accessors) {
                val service = try {
                    XposedHelpers.callStaticMethod(utilClass, accessor)
                } catch (_: Throwable) {
                    null
                } ?: continue
                val aweme = try {
                    XposedHelpers.callMethod(service, "extractAwemeFromSharePackage", sharePackage)
                } catch (_: Throwable) {
                    null
                }
                if (aweme != null) return aweme
            }
        } catch (_: Throwable) {}
        try {
            val pkgClass = XposedHelpers.findClass(
                "com.ss.android.ugc.aweme.share.improve.pkg.AwemeSharePackage",
                cl
            )
            if (pkgClass.isInstance(sharePackage)) {
                val field = pkgClass.getDeclaredField("q")
                field.isAccessible = true
                val aweme = field.get(sharePackage)
                if (aweme != null) return aweme
            }
        } catch (_: Throwable) {}
        try {
            val awemeClass = XposedHelpers.findClass(
                "com.ss.android.ugc.aweme.feed.model.Aweme",
                cl
            )
            var cls: Class<*>? = sharePackage.javaClass
            while (cls != null && cls != Any::class.java) {
                for (field in cls.declaredFields) {
                    if (field.type == awemeClass) {
                        field.isAccessible = true
                        val aweme = field.get(sharePackage)
                        if (aweme != null) return aweme
                    }
                }
                cls = cls.superclass
            }
        } catch (_: Throwable) {}
        return null
    }

    private fun hookCommentSaveAction(classLoader: ClassLoader) {
        var saveActionClass: Class<*>? = null
        try {
            val clazz = XposedHelpers.findClass(
                "com.ss.android.ugc.aweme.comment.manager.longclickaction.actions.SaveImageActionItem",
                classLoader
            )
            saveActionClass = clazz
            XposedBridge.hookAllConstructors(clazz, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val params = param.args.firstOrNull {
                            it != null && it.javaClass.name.contains("CommentActionParams")
                        } ?: param.args.firstOrNull {
                            it != null && extractCommentFromParams(it) != null
                        } ?: param.args.firstOrNull() ?: return
                        lastCommentSaveParams = params
                        lastCommentSaveAt = System.currentTimeMillis()
                    } catch (_: Throwable) {}
                }
            })
            HookUtils.log("$TAG: 评论保存菜单 Hook 已安装")
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 评论保存菜单 Hook 安装失败: ${t.message}")
        }
        // 从保存 Action 的构造参数动态推导当前版本的评论参数类；
        // 38.7 是 CommentActionParams，41.7 是 X.0cXh，均持有 LJIIIIZZ: Comment。
        val paramClassNames = LinkedHashSet<String>()
        paramClassNames.add("X.0cXh")
        paramClassNames.add("com.ss.android.ugc.aweme.comment.CommentActionParams")
        saveActionClass?.let { clazz ->
            for (ctor in clazz.declaredConstructors) {
                for (pt in ctor.parameterTypes) {
                    try {
                        if (pt.declaredFields.any {
                                it.type.name == "com.ss.android.ugc.aweme.comment.model.Comment"
                            }) {
                            paramClassNames.add(pt.name)
                        }
                    } catch (_: Throwable) {}
                }
            }
        }
        var paramsHooked = 0
        for (className in paramClassNames) {
            try {
                val paramsCls = XposedHelpers.findClass(className, classLoader)
                XposedBridge.hookAllConstructors(paramsCls, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val params = param.thisObject ?: return
                            lastCommentSaveParams = params
                            lastCommentSaveAt = System.currentTimeMillis()
                        } catch (_: Throwable) {}
                    }
                })
                paramsHooked++
            } catch (_: Throwable) {}
        }
        if (paramsHooked > 0) {
            HookUtils.log("$TAG: 评论操作参数 Hook 已安装 (count=$paramsHooked)")
        } else {
            HookUtils.log("$TAG: 评论操作参数 Hook 未找到可用类")
        }
    }

    private fun commentImageMediaFromLastMenu(): List<CommentImageMedia> {
        if (System.currentTimeMillis() - lastCommentSaveAt > 10 * 60 * 1000L) return emptyList()
        val params = lastCommentSaveParams ?: return emptyList()
        val comment = extractCommentFromParams(params) ?: return emptyList()
        return extractCommentImageMedia(comment)
    }

    private fun extractCommentFromParams(params: Any): Any? {
        fieldValue(params, "LJIIIIZZ")?.let { return it }
        var cls: Class<*>? = params.javaClass
        var guard = 0
        while (cls != null && cls != Any::class.java && guard++ < 6) {
            for (field in cls.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                try {
                    field.isAccessible = true
                    val value = field.get(params) ?: continue
                    if (value.javaClass.name.endsWith(".Comment")) return value
                } catch (_: Throwable) {}
            }
            cls = cls.superclass
        }
        return null
    }

    private fun extractCommentImageMedia(comment: Any): List<CommentImageMedia> {
        val lists = ArrayList<List<*>>()
        for (name in listOf("imageList", "image_list", "images", "picList", "pic_list")) {
            (fieldValue(comment, name) as? List<*>)?.let { lists.add(it) }
        }
        if (lists.isEmpty()) {
            var cls: Class<*>? = comment.javaClass
            var guard = 0
            while (cls != null && cls != Any::class.java && guard++ < 5 && lists.isEmpty()) {
                for (field in cls.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                    try {
                        field.isAccessible = true
                        val value = field.get(comment)
                        if (value is List<*> && value.any {
                                it != null && looksLikeCommentImage(it)
                            }) {
                            lists.add(value)
                            break
                        }
                    } catch (_: Throwable) {}
                }
                cls = cls.superclass
            }
        }
        val result = ArrayList<CommentImageMedia>()
        val seen = HashSet<Int>()
        for (list in lists) {
            for (item in list) {
                if (item == null || !looksLikeCommentImage(item)) continue
                if (!seen.add(System.identityHashCode(item))) continue
                extractCommentImageMediaItem(item)?.let { result.add(it) }
            }
        }
        return result
    }

    private fun looksLikeCommentImage(item: Any): Boolean {
        var cls: Class<*>? = item.javaClass
        var guard = 0
        while (cls != null && cls != Any::class.java && guard++ < 8) {
            for (field in cls.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                if (field.name.lowercase().contains("live")) return true
                if (field.type.name.contains("UrlModel")) return true
                try {
                    field.isAccessible = true
                    val value = field.get(item) ?: continue
                    val cn = value.javaClass.name
                    if (cn.contains("UrlModel") || cn.contains("LivePhoto") ||
                        cn.contains("LiveVideo")) return true
                } catch (_: Throwable) {}
            }
            cls = cls.superclass
        }
        return false
    }

    private fun extractCommentImageMediaItem(item: Any): CommentImageMedia? {
        val imageUrls = LinkedHashSet<String>()
        val videoUrls = LinkedHashSet<String>()
        var bestPriority = Int.MAX_VALUE
        var bestImageUrl: String? = null
        var cls: Class<*>? = item.javaClass
        var guard = 0
        while (cls != null && cls != Any::class.java && guard++ < 8) {
            for (field in cls.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                try {
                    field.isAccessible = true
                    val value = field.get(item) ?: continue
                    val fieldName = field.name.lowercase()
                    val className = value.javaClass.name
                    val video = fieldName.contains("live") ||
                        className.contains("LivePhoto") || className.contains("LiveVideo")
                    val fieldUrls = LinkedHashSet<String>()
                    collectHttpStrings(value, 0, fieldUrls, HashSet(), 4)
                    if (video) {
                        videoUrls.addAll(fieldUrls)
                    } else {
                        imageUrls.addAll(fieldUrls)
                        val priority = imageFieldPriority(field.name)
                        if (fieldUrls.isNotEmpty() && priority < bestPriority) {
                            bestPriority = priority
                            bestImageUrl = fieldUrls.first()
                        }
                    }
                } catch (_: Throwable) {}
            }
            cls = cls.superclass
        }
        if (imageUrls.isEmpty() && videoUrls.isEmpty()) return null
        if (bestImageUrl == null) bestImageUrl = imageUrls.firstOrNull()
        return CommentImageMedia(imageUrls.toList(), videoUrls.toList(), bestImageUrl)
    }

    private fun imageFieldPriority(fieldName: String): Int {
        return when {
            fieldName.equals("originUrl", true) || fieldName == "LIZ" -> 0
            fieldName.equals("downloadUrl", true) || fieldName == "LJ" -> 1
            fieldName.equals("mediumUrl", true) || fieldName == "LIZLLL" -> 2
            fieldName.equals("cropUrl", true) || fieldName == "LIZIZ" -> 3
            fieldName.equals("thumbUrl", true) || fieldName == "LIZJ" -> 4
            else -> 5
        }
    }

    private fun collectHttpStrings(
        obj: Any?,
        depth: Int,
        out: MutableSet<String>,
        visited: MutableSet<Int>,
        maxDepth: Int
    ) {
        if (obj == null || depth > maxDepth || out.size >= 20) return
        when (obj) {
            is String -> {
                if (obj.startsWith("http")) out.add(obj.take(1000))
                return
            }
            is Collection<*> -> {
                var n = 0
                for (item in obj) {
                    if (n++ > 50) break
                    collectHttpStrings(item, depth + 1, out, visited, maxDepth)
                }
                return
            }
            is Array<*> -> {
                for (item in obj.take(50)) {
                    collectHttpStrings(item, depth + 1, out, visited, maxDepth)
                }
                return
            }
            is Map<*, *> -> {
                var n = 0
                for ((_, value) in obj) {
                    if (n++ > 50) break
                    collectHttpStrings(value, depth + 1, out, visited, maxDepth)
                }
                return
            }
            is Number, is Boolean, is Char -> return
        }
        val name = obj.javaClass.name
        if (name.startsWith("java.") || name.startsWith("javax.") ||
            name.startsWith("kotlin.") || name.startsWith("dalvik.") ||
            name.startsWith("android.")) {
            return
        }
        if (!visited.add(System.identityHashCode(obj))) return
        var cls: Class<*>? = obj.javaClass
        var fields = 0
        while (cls != null && cls != Any::class.java && fields < 80) {
            for (field in cls.declaredFields) {
                if (fields++ > 80) break
                if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                try {
                    field.isAccessible = true
                    collectHttpStrings(field.get(obj), depth + 1, out, visited, maxDepth)
                } catch (_: Throwable) {}
            }
            cls = cls.superclass
        }
    }

    private fun pickCommentImageMedia(
        entries: List<CommentImageMedia>,
        sourceUrl: String?
    ): CommentImageMedia? {
        if (entries.isEmpty()) return null
        val key = sourceUrl?.let { assetKey(it) }
        if (key != null) {
            entries.firstOrNull { entry ->
                entry.imageUrls.any { assetKey(it) == key }
            }?.let { return it }
        }
        entries.singleOrNull()?.let { return it }
        return entries.filter { it.videoUrls.isNotEmpty() }.singleOrNull()
    }

    private fun assetKey(url: String): String? {
        return try {
            val path = Uri.parse(url).path ?: return null
            val base = path.substringBefore('~').trimEnd('/')
            val segment = base.substringAfterLast('/').substringBefore('.')
            segment.lowercase().takeIf { it.length >= 8 }
        } catch (_: Throwable) {
            null
        }
    }

    private fun fieldValue(obj: Any?, name: String): Any? {
        if (obj == null) return null
        return try {
            XposedHelpers.getObjectField(obj, name)
        } catch (_: Throwable) {
            null
        }
    }

    private fun onCommentImageSaveClicked(view: View, nativeRow: View?) {
        val context = view.context
        if (!saving.compareAndSet(false, true)) {
            toast(context, "正在保存中，请稍候…")
            return
        }
        setRowSaving(view)
        val appContext = context.applicationContext ?: context
        val commentEntries = commentImageMediaFromLastMenu()
        val scannedUrl = if (commentEntries.size == 1) {
            null
        } else {
            findLargestCommentImageView()?.let { extractFrescoSourceUrl(it) }
        }
        val currentEntry = pickCommentImageMedia(commentEntries, scannedUrl)
        val imageUrl = currentEntry?.bestImageUrl
            ?: currentEntry?.imageUrls?.firstOrNull()
            ?: scannedUrl
        if (imageUrl == null) {
            HookUtils.log("$TAG: 未找到评论原图 URL，回退原生保存")
            fallbackNativeCommentSave(view, nativeRow)
            return
        }
        val videoUrls = currentEntry?.videoUrls.orEmpty()
        val stamp = System.currentTimeMillis()
        val config = ModuleSettings.get(appContext)
        val saveDir = ModuleSettings.sanitizeDirectory(config.saveDirectory)
        val totalUnits = if (videoUrls.isNotEmpty()) 2 else 1
        val progress = SaveProgress(
            appContext,
            if (videoUrls.isEmpty()) "正在保存评论图片" else "正在保存评论实况",
            totalUnits,
            config.showNotification
        )
        progress.start("正在下载评论图片…")
        setRowIndeterminate(view, "正在下载评论图片…")
        val lastUiPercent = AtomicInteger(-1)
        val updateRowProgress = { base: Int, downloadedBytes: Long, totalBytes: Long, text: String ->
            if (totalBytes > 0) {
                val percent = (
                    (base + (downloadedBytes.toDouble() / totalBytes).coerceIn(0.0, 1.0)) /
                        totalUnits.coerceAtLeast(1) * 100.0
                    ).toInt().coerceIn(0, 100)
                if (lastUiPercent.getAndSet(percent) != percent) {
                    setRowPercent(view, percent, text)
                }
            } else if (lastUiPercent.getAndSet(-2) != -2) {
                setRowIndeterminate(view, text)
            }
        }
        Thread {
            try {
                val downloaded = MediaDownloader.downloadBytesSync(
                    imageUrl,
                    { downloadedBytes, totalBytes ->
                        progress.updateBytes(downloadedBytes, totalBytes)
                        updateRowProgress(0, downloadedBytes, totalBytes, "正在下载评论图片…")
                    }
                )
                if (downloaded != null) {
                    val bytes = downloaded.bytes
                    val contentType = downloaded.contentType.ifEmpty { "image/jpeg" }
                    val isJpeg = contentType.contains("jpeg") || contentType.contains("jpg") ||
                        looksLikeJpeg(bytes)
                    val jpegBytes = if (isJpeg) bytes else convertImageToJpeg(bytes)
                    if (jpegBytes == null) {
                        HookUtils.log("$TAG: 评论图片转 JPG 失败 sourceType=$contentType")
                        progress.finish()
                        saving.set(false)
                        setRowError(view, "转 JPG 失败")
                        return@Thread
                    }
                    val name = "douplus_comment_$stamp"
                    val uri = MediaDownloader.saveImageBytes(
                        appContext, jpegBytes, name, "image/jpeg", saveDir
                    )
                    if (uri != null) {
                        HookUtils.log(
                            "$TAG: 评论图片已保存为 JPG size=${jpegBytes.size} " +
                                "sourceType=$contentType converted=${!isJpeg}"
                        )
                        if (videoUrls.isNotEmpty()) {
                            HookUtils.log("$TAG: 评论实况视频开始下载 candidates=${videoUrls.size}")
                            progress.updateCompleted(1, "1/$totalUnits")
                            setRowIndeterminate(view, "正在下载评论实况…")
                            MediaDownloader.downloadFirst(
                                appContext,
                                videoUrls,
                                "douplus_comment_${stamp}_live.mp4",
                                MediaKind.VIDEO,
                                onComplete = {
                                    HookUtils.log("$TAG: 评论实况视频已保存")
                                    progress.finish()
                                    saving.set(false)
                                    setRowSuccess(view)
                                },
                                onError = { e ->
                                    HookUtils.log("$TAG: 评论实况视频保存失败: ${e.message}")
                                    progress.finish()
                                    saving.set(false)
                                    setRowError(view, "视频保存失败")
                                },
                                saveDir = saveDir,
                                onProgress = { downloadedBytes, totalBytes ->
                                    progress.updateBytes(downloadedBytes, totalBytes)
                                    updateRowProgress(
                                        1, downloadedBytes, totalBytes, "正在下载评论实况…"
                                    )
                                }
                            )
                        } else {
                            progress.finish()
                            saving.set(false)
                            setRowSuccess(view)
                        }
                        return@Thread
                    }
                }
                HookUtils.log("$TAG: 评论原图下载/保存失败，回退原生保存")
                progress.finish()
            } catch (t: Throwable) {
                HookUtils.log("$TAG: 保存评论原图异常: ${t.message}")
                progress.finish()
            }
            Handler(Looper.getMainLooper()).post {
                fallbackNativeCommentSave(view, nativeRow)
            }
        }.start()
    }

    /** 评论图片默认 JPG：非 JPEG 源图在本地解码后压缩成 JPEG，分辨率不变 */
    private fun convertImageToJpeg(bytes: ByteArray): ByteArray? {
        var bitmap: Bitmap? = null
        try {
            bitmap = if (Build.VERSION.SDK_INT >= 28) {
                val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
                ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            } else {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 评论图片解码失败: ${t.message}")
            try {
                bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } catch (_: Throwable) {}
        }
        if (bitmap == null && VvicDecoder.isAvailable()) {
            bitmap = VvicDecoder.decode(bytes)
        }
        if (bitmap == null) return null
        return try {
            val out = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) out.toByteArray() else null
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 评论图片 JPEG 压缩失败: ${t.message}")
            null
        } finally {
            try { bitmap.recycle() } catch (_: Throwable) {}
        }
    }

    private fun looksLikeJpeg(bytes: ByteArray): Boolean {
        return bytes.size >= 3 && bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
    }

    private fun saveBitmapAsJpeg(
        context: Context,
        bitmap: Bitmap,
        baseName: String,
        saveDir: String
    ): Uri? {
        return try {
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) return null
            MediaDownloader.saveImageBytes(
                context, out.toByteArray(), baseName, "image/jpeg", saveDir
            )
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 保存 JPG 失败: ${t.message}")
            null
        }
    }

    private fun fallbackNativeCommentSave(row: View, nativeRow: View?) {
        try {
            val handled = nativeRow != null && nativeRow.performClick()
            if (!handled) {
                HookUtils.log("$TAG: 评论图片原生保存入口触发失败")
                saving.set(false)
                setRowError(row, "保存入口不可用")
                return
            }
            // 原生保存是异步的，给个短延迟后显示绿色成功状态
            row.postDelayed({
                saving.set(false)
                setRowSuccess(row)
            }, 700L)
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 触发评论图片保存失败: ${t.message}")
            saving.set(false)
            setRowError(row, "保存失败，点此重试")
        }
    }

    private fun collectWindowRoots(): List<View> {
        return try {
            val wmgClass = Class.forName("android.view.WindowManagerGlobal")
            val instance = wmgClass.getDeclaredMethod("getInstance").invoke(null)
            val field = wmgClass.getDeclaredField("mViews")
            field.isAccessible = true
            val views = field.get(instance) as? List<*>
            views?.filterIsInstance<View>() ?: emptyList()
        } catch (t: Throwable) {
            HookUtils.log("$TAG: 读取窗口列表失败: ${t.message}")
            emptyList()
        }
    }

    private fun findLargestCommentImageView(): ImageView? {
        var best: ImageView? = null
        var bestArea = 0
        val roots = collectWindowRoots()
        for (root in roots) {
            val candidate = findLargestFrescoImageView(root) ?: continue
            val area = visibleArea(candidate)
            if (area > bestArea) {
                best = candidate
                bestArea = area
            }
        }
        return best
    }

    private fun findLargestFrescoImageView(root: View): ImageView? {
        var best: ImageView? = null
        var bestArea = 0
        val counter = intArrayOf(0)
        fun walk(view: View, depth: Int) {
            if (depth > 50 || counter[0] > 3000) return
            counter[0]++
            if (view is ImageView) {
                val area = visibleArea(view)
                if (area >= 200 * 200 && view.isShown && view.alpha > 0.1f &&
                    area > bestArea && extractFrescoSourceUrl(view) != null) {
                    best = view
                    bestArea = area
                }
            }
            if (view is ViewGroup) {
                val count = minOf(view.childCount, 60)
                for (i in 0 until count) {
                    walk(view.getChildAt(i), depth + 1)
                }
            }
        }
        walk(root, 0)
        return best
    }

    private fun visibleArea(view: View): Int {
        return try {
            val rect = Rect()
            if (!view.getGlobalVisibleRect(rect)) return 0
            val metrics = view.resources.displayMetrics
            val left = maxOf(rect.left, 0)
            val top = maxOf(rect.top, 0)
            val right = minOf(rect.right, metrics.widthPixels)
            val bottom = minOf(rect.bottom, metrics.heightPixels)
            if (right <= left || bottom <= top) 0 else (right - left) * (bottom - top)
        } catch (_: Throwable) {
            0
        }
    }

    private fun createSaveButtonRow(
        context: Context,
        label: SaveLabel = labelForCurrentMedia(),
        withMargins: Boolean = true,
        onClick: ((View) -> Unit)? = null,
        referenceView: View? = null
    ): LinearLayout {
        val density = context.resources.displayMetrics.density
        val fallbackPrimary = themeColor(
            context, android.R.attr.textColorPrimary, Color.parseColor("#161823")
        )
        val sampled = referenceView?.let { findPanelTextColor(it) }
        val textPrimary = sampled ?: fallbackPrimary
        val textSecondary = sampled?.let {
            Color.argb(0xB3, Color.red(it), Color.green(it), Color.blue(it))
        } ?: themeColor(context, android.R.attr.textColorSecondary, textPrimary)

        val radius = 22f * density
        // 中性色：跟随系统文字主色做淡色容器，不抢抖音分享面板的强调色
        val containerColor = Color.argb(
            24, Color.red(textPrimary), Color.green(textPrimary), Color.blue(textPrimary)
        )
        val rippleColor = Color.argb(
            40, Color.red(textPrimary), Color.green(textPrimary), Color.blue(textPrimary)
        )
        val luminance = Color.red(textPrimary) * 0.299f +
            Color.green(textPrimary) * 0.587f + Color.blue(textPrimary) * 0.114f
        val isDarkTheme = luminance > 150f
        val successColor = if (isDarkTheme) Color.parseColor("#5CD67A") else Color.parseColor("#1B8E45")
        val successSubtitleColor = Color.argb(
            200, Color.red(successColor), Color.green(successColor), Color.blue(successColor)
        )
        val successContainerColor = Color.argb(
            28, Color.red(successColor), Color.green(successColor), Color.blue(successColor)
        )
        val successRippleColor = Color.argb(
            46, Color.red(successColor), Color.green(successColor), Color.blue(successColor)
        )
        val contentBg = GradientDrawable().apply {
            cornerRadius = radius
            setColor(containerColor)
        }
        val maskBg = GradientDrawable().apply {
            cornerRadius = radius
            setColor(Color.WHITE)
        }
        val ripple = RippleDrawable(ColorStateList.valueOf(rippleColor), contentBg, maskBg)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = BUTTON_TAG
            isClickable = true
            isFocusable = true
            minimumHeight = ((if (withMargins) 56 else 48) * density).toInt()
            setPadding(
                (16 * density).toInt(), (12 * density).toInt(),
                (16 * density).toInt(), (12 * density).toInt()
            )
            background = ripple
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (withMargins) {
                    setMargins(
                        (16 * density).toInt(), (10 * density).toInt(),
                        (16 * density).toInt(), (12 * density).toInt()
                    )
                }
            }
        }

        val iconDrawable = DownloadIconDrawable(textPrimary)
        val icon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setImageDrawable(iconDrawable)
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
        val progressBar = ProgressBar(
            context, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            isIndeterminate = false
            max = 100
            progressTintList = ColorStateList.valueOf(textPrimary)
            progressBackgroundTintList = ColorStateList.valueOf(
                Color.argb(
                    38,
                    Color.red(textPrimary),
                    Color.green(textPrimary),
                    Color.blue(textPrimary)
                )
            )
            visibility = View.GONE
            contentDescription = null
        }
        val textBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(title)
            addView(subtitle, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (2 * density).toInt() })
            addView(progressBar, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (3 * density).toInt()
            ).apply {
                topMargin = (4 * density).toInt()
                bottomMargin = (2 * density).toInt()
            })
        }

        row.addView(iconBox)
        row.addView(textBox)
        row.contentDescription = "${label.title}，${label.subtitle}"
        row.setTag(
            R.id.dou_plus_row_holder,
            SaveRowHolder(
                row, title, subtitle, icon, progress, progressBar,
                iconDrawable, contentBg, ripple,
                textPrimary, textSecondary, containerColor, rippleColor,
                successColor, successSubtitleColor, successContainerColor, successRippleColor,
                label.title, label.subtitle
            )
        )
        row.setOnClickListener(onClick ?: { v -> onSaveClicked(v) })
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

    /** 从分享面板自身的原生 TextView 取文字主色，避免某些弹窗 Context 主题反色导致白字白底 */
    private fun findPanelTextColor(reference: View): Int? {
        val counts = LinkedHashMap<Int, Int>()
        val seen = HashSet<View>()
        val counter = intArrayOf(0)
        var node: View? = reference
        var level = 0
        while (node != null && level < 4) {
            collectPanelTextColors(node, counts, seen, counter, 0)
            if (counts.values.sum() >= 3) break
            node = node.parent as? View
            level++
        }
        return counts.entries
            .filter { Color.alpha(it.key) >= 160 }
            .maxByOrNull { it.value }
            ?.key
    }

    private fun collectPanelTextColors(
        view: View,
        counts: LinkedHashMap<Int, Int>,
        seen: MutableSet<View>,
        counter: IntArray,
        depth: Int
    ) {
        if (depth > 30 || counter[0] > 1200) return
        if (!seen.add(view)) return
        counter[0]++
        if (view is TextView) {
            val text = view.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty() && view.isShown && view.alpha > 0.5f && !isOwnRow(view)) {
                val color = view.currentTextColor
                if (Color.alpha(color) >= 160) {
                    counts[color] = (counts[color] ?: 0) + 1
                }
            }
        }
        if (view is ViewGroup) {
            val childCount = minOf(view.childCount, 40)
            for (i in 0 until childCount) {
                val child = view.getChildAt(i)
                if (child.visibility == View.VISIBLE) {
                    collectPanelTextColors(child, counts, seen, counter, depth + 1)
                }
            }
        }
    }

    private fun isOwnRow(view: View): Boolean {
        var cur: View? = view
        var guard = 0
        while (cur != null && guard++ < 20) {
            val tag = cur.tag
            if (tag == BUTTON_TAG || tag == COMMENT_BUTTON_TAG || tag == STICKER_BUTTON_TAG) return true
            cur = cur.parent as? View
        }
        return false
    }

    /** 根据当前作品类型生成按钮文案；作品信息还没缓存时退回通用文案 */
    private fun labelForCurrentMedia(): SaveLabel {
        val aweme = currentSaveAweme() ?: return SaveLabel("保存到相册", "无水印保存")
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

    private fun applyNeutralColors(holder: SaveRowHolder) {
        holder.contentBg.setColor(holder.containerColor)
        holder.ripple.setColor(ColorStateList.valueOf(holder.rippleColor))
        holder.iconDrawable.setIconColor(holder.titleColor)
        holder.title.setTextColor(holder.titleColor)
        holder.subtitle.setTextColor(holder.subtitleColor)
    }

    private fun applySuccessColors(holder: SaveRowHolder) {
        holder.contentBg.setColor(holder.successContainerColor)
        holder.ripple.setColor(ColorStateList.valueOf(holder.successRippleColor))
        holder.iconDrawable.setIconColor(holder.successColor)
        holder.title.setTextColor(holder.successColor)
        holder.subtitle.setTextColor(holder.successSubtitleColor)
    }

    private fun setRowIdle(row: View) {
        val holder = row.getTag(R.id.dou_plus_row_holder) as? SaveRowHolder ?: return
        row.post {
            cancelPendingRevert(row, holder)
            holder.success = false
            applyNeutralColors(holder)
            holder.title.text = holder.idleTitle
            holder.subtitle.text = holder.idleSubtitle
            row.contentDescription = "${holder.idleTitle}，${holder.idleSubtitle}"
            holder.icon.visibility = View.VISIBLE
            holder.progress.visibility = View.GONE
            holder.progressBar.visibility = View.GONE
            row.isEnabled = true
            row.isClickable = true
            row.alpha = 1f
        }
    }

    private fun setRowSaving(row: View) {
        val holder = row.getTag(R.id.dou_plus_row_holder) as? SaveRowHolder ?: return
        row.post {
            cancelPendingRevert(row, holder)
            holder.success = false
            applyNeutralColors(holder)
            holder.icon.visibility = View.GONE
            holder.progress.visibility = View.VISIBLE
            holder.progressBar.visibility = View.GONE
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
            holder.progress.visibility = View.GONE
            holder.progressBar.visibility = View.VISIBLE
            holder.progressBar.progress = if (total > 0) {
                (done * 100 / total).coerceIn(0, 100)
            } else {
                0
            }
            row.contentDescription = "正在保存 $done/$total，请稍候"
        }
    }

    private fun setRowPercent(row: View, percent: Int, subtitle: String = "请稍候") {
        val holder = row.getTag(R.id.dou_plus_row_holder) as? SaveRowHolder ?: return
        row.post {
            if (!saving.get()) return@post
            val p = percent.coerceIn(0, 100)
            holder.title.text = "正在保存 $p%…"
            holder.subtitle.text = subtitle
            holder.progress.visibility = View.GONE
            holder.progressBar.visibility = View.VISIBLE
            holder.progressBar.progress = p
            row.contentDescription = "正在保存 $p%，$subtitle"
        }
    }

    private fun setRowIndeterminate(row: View, subtitle: String = "请稍候") {
        val holder = row.getTag(R.id.dou_plus_row_holder) as? SaveRowHolder ?: return
        row.post {
            if (!saving.get()) return@post
            holder.title.text = "正在保存…"
            holder.subtitle.text = subtitle
            holder.progress.visibility = View.VISIBLE
            holder.progressBar.visibility = View.GONE
            row.contentDescription = "正在保存，$subtitle"
        }
    }

    private fun setRowSuccess(row: View) {
        val holder = row.getTag(R.id.dou_plus_row_holder) as? SaveRowHolder ?: return
        row.post {
            cancelPendingRevert(row, holder)
            holder.success = true
            applySuccessColors(holder)
            holder.icon.visibility = View.VISIBLE
            holder.progress.visibility = View.GONE
            holder.progressBar.visibility = View.GONE
            holder.title.text = "已保存 ✓"
            holder.subtitle.text = "已保存到相册"
            row.contentDescription = "已保存到相册"
            row.isEnabled = true
            row.isClickable = false
            row.alpha = 1f
        }
    }

    private fun setRowError(row: View, message: String = "保存失败，点此重试") {
        val holder = row.getTag(R.id.dou_plus_row_holder) as? SaveRowHolder ?: return
        row.post {
            cancelPendingRevert(row, holder)
            holder.success = false
            applyNeutralColors(holder)
            holder.icon.visibility = View.VISIBLE
            holder.progress.visibility = View.GONE
            holder.progressBar.visibility = View.GONE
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
        val progressBar: ProgressBar,
        val iconDrawable: DownloadIconDrawable,
        val contentBg: GradientDrawable,
        val ripple: RippleDrawable,
        val titleColor: Int,
        val subtitleColor: Int,
        val containerColor: Int,
        val rippleColor: Int,
        val successColor: Int,
        val successSubtitleColor: Int,
        val successContainerColor: Int,
        val successRippleColor: Int,
        var idleTitle: String,
        var idleSubtitle: String,
        val createdAt: Long = SystemClock.elapsedRealtime()
    ) {
        var pendingRevert: Runnable? = null
        var success: Boolean = false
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

        fun setIconColor(color: Int) {
            paint.color = color
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun onSaveClicked(view: View) {
        onSaveClicked(view, 0)
    }

    private fun onSaveClicked(view: View, attempt: Int) {
        val context = view.context
        if (attempt == 0) {
            if (!saving.compareAndSet(false, true)) {
                toast(context, "正在保存中，请稍候…")
                return
            }
            setRowSaving(view)
            val holder = view.getTag(R.id.dou_plus_row_holder) as? SaveRowHolder
            if (holder != null) {
                val wait = 1200L - (SystemClock.elapsedRealtime() - holder.createdAt)
                if (wait > 0) {
                    view.postDelayed({ onSaveClicked(view, 1) }, wait)
                    return
                }
            }
        }

        try {
            val aweme = currentSaveAweme()
            if (aweme == null) {
                if (attempt < MAX_MEDIA_RESOLVE_RETRIES) {
                    HookUtils.log(
                        "$TAG: 当前作品信息未就绪，自动重试 " +
                            "${attempt + 1}/$MAX_MEDIA_RESOLVE_RETRIES"
                    )
                    view.postDelayed({ onSaveClicked(view, attempt + 1) }, 300L)
                    return
                }
                toast(context, "无法获取当前作品信息，请重试")
                saving.set(false)
                setRowIdle(view)
                return
            }

            val config = ModuleSettings.get(context)
            val saveDir = ModuleSettings.sanitizeDirectory(config.saveDirectory)
            val media = MediaResolver.resolve(aweme, config.maxShortSide)
            val awemeImages = fieldValue(aweme, "images") as? List<*>
            val holder = view.getTag(R.id.dou_plus_row_holder) as? SaveRowHolder
            val idleTitle = holder?.idleTitle ?: ""
            val labelExpectsImages = idleTitle.contains("实况") || idleTitle.contains("原图")
            val labelExpectsLive = idleTitle.contains("实况")
            val hasImageStructure = !awemeImages.isNullOrEmpty() || labelExpectsImages
            val hasLiveStructure = awemeImages?.any {
                it != null && fieldValue(it, "video") != null
            } == true || labelExpectsLive
            val hasImageJob = media?.images?.any {
                it.imageUrl != null || it.originalVvicUrl != null
            } == true
            val hasLiveJob = media?.images?.any { it.liveVideoUrl != null } == true
            val missingImages = hasImageStructure && !hasImageJob
            val missingLive = hasLiveStructure && config.saveLivePhotoVideo && !hasLiveJob
            if (media == null || media.isEmpty || missingImages || missingLive) {
                if (attempt < MAX_MEDIA_RESOLVE_RETRIES) {
                    val reason = when {
                        missingImages -> "图片原图未就绪"
                        missingLive -> "实况视频未就绪"
                        else -> "作品媒体尚未就绪"
                    }
                    HookUtils.log(
                        "$TAG: $reason，自动重试 " +
                            "${attempt + 1}/$MAX_MEDIA_RESOLVE_RETRIES"
                    )
                    view.postDelayed({ onSaveClicked(view, attempt + 1) }, 300L)
                    return
                }
                val message = when {
                    missingImages -> "图片原图未就绪，请稍后重试"
                    missingLive -> "实况视频未就绪，请稍后重试"
                    else -> "未找到可保存的媒体"
                }
                toast(context, message)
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
                val fileName = "douplus_${base}.mp4"
                var lastUiPercent = -1
                val progress = SaveProgress(
                    appContext, "正在保存视频", 1, config.showNotification
                )
                progress.start(fileName)
                toast(context, "正在保存无水印视频…")
                MediaDownloader.downloadFirst(
                    appContext,
                    media.videoUrls,
                    fileName,
                    MediaKind.VIDEO,
                    onComplete = {
                        progress.finish()
                        toast(appContext, "视频已保存到相册 ✓")
                        notifyComplete(appContext, fileName)
                        saving.set(false)
                        setRowSuccess(view)
                    },
                    onError = { e ->
                        progress.finish()
                        HookUtils.log("$TAG: 视频保存失败: ${e.message}")
                        toast(appContext, "视频保存失败")
                        notifyError(appContext, fileName, e.message ?: "保存失败")
                        saving.set(false)
                        setRowError(view, "保存失败，点此重试")
                    },
                    saveDir = saveDir,
                    onProgress = { downloaded, total ->
                        progress.updateBytes(downloaded, total)
                        if (total > 0) {
                            val pct = ((downloaded.toDouble() / total) * 100.0)
                                .toInt()
                                .coerceIn(0, 100)
                            if (pct != lastUiPercent) {
                                lastUiPercent = pct
                                setRowPercent(view, pct)
                            }
                        } else if (lastUiPercent != -2) {
                            lastUiPercent = -2
                            setRowIndeterminate(view, "正在下载…")
                        }
                    }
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
            val progress = SaveProgress(
                appContext,
                if (liveVideos.isEmpty()) "正在保存图集" else "正在保存实况",
                total,
                config.showNotification
            )
            progress.start("0/$total")
            val finished = AtomicInteger(0)
            val failed = AtomicInteger(0)
            val settle: (Boolean) -> Unit = { ok ->
                if (!ok) failed.incrementAndGet()
                val done = finished.incrementAndGet()
                if (done < total) {
                    setRowProgress(view, done, total)
                    progress.updateCompleted(done, "$done/$total")
                } else {
                    progress.updateCompleted(done, "$done/$total")
                    progress.finish()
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

    /**
     * 保存进度通知封装。只负责一条进度通知的生命周期：
     * 视频按字节更新；图集/实况按完成项数更新。
     */
    private class SaveProgress(
        private val context: Context,
        private val title: String,
        private val totalUnits: Int,
        private val enabled: Boolean
    ) {
        private var notificationId: Int? = null
        private var lastUpdateAt = 0L
        private var lastPercent = -1
        private var completed = 0
        private var currentText = ""

        @Synchronized
        fun start(text: String, indeterminate: Boolean = false) {
            if (!enabled) return
            currentText = text
            notificationId = NotificationHelper.showProgress(
                context, title, text, 0, 0, indeterminate
            )
            lastUpdateAt = SystemClock.elapsedRealtime()
            lastPercent = 0
        }

        @Synchronized
        fun updateBytes(downloaded: Long, total: Long) {
            if (!enabled) return
            val id = notificationId ?: return
            val now = SystemClock.elapsedRealtime()
            if (now - lastUpdateAt < 250L) return

            val indeterminate = total <= 0
            val fraction = if (total > 0) {
                (downloaded.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            val percent = ((completed + fraction) / totalUnits.coerceAtLeast(1) * 100.0)
                .toInt()
                .coerceIn(0, 100)
            if (!indeterminate && percent == lastPercent) return

            lastPercent = percent
            lastUpdateAt = now
            NotificationHelper.updateProgress(
                context,
                id,
                title,
                currentText,
                if (indeterminate) 0 else percent,
                total,
                indeterminate
            )
        }

        @Synchronized
        fun updateCompleted(done: Int, text: String? = null) {
            completed = done
            if (text != null) currentText = text
            if (!enabled) return
            val id = notificationId ?: return
            val total = totalUnits.coerceAtLeast(1)
            val percent = (done.toDouble() / total * 100.0).toInt().coerceIn(0, 100)
            if (done >= total) {
                NotificationHelper.cancel(context, id)
                notificationId = null
            } else {
                NotificationHelper.updateProgress(
                    context, id, title, currentText, percent, 0, false
                )
            }
            lastUpdateAt = SystemClock.elapsedRealtime()
            lastPercent = percent
        }

        @Synchronized
        fun setIndeterminate(text: String) {
            if (!enabled) return
            val id = notificationId ?: return
            currentText = text
            NotificationHelper.updateProgress(
                context, id, title, text, 0, 0, true
            )
            lastUpdateAt = SystemClock.elapsedRealtime()
        }

        @Synchronized
        fun finish() {
            notificationId?.let { NotificationHelper.cancel(context, it) }
            notificationId = null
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
                    val uri = saveBitmapAsJpeg(
                        context, bitmap, "douplus_${base}_$index", saveDir
                    )
                    bitmap.recycle()
                    if (uri != null) {
                        HookUtils.log("$TAG: 图片[$index] vvic 原图已保存为 JPG ${width}x${height}")
                        return true
                    }
                }
            }
            HookUtils.log("$TAG: 图片[$index] vvic 解码失败，回退标准图")
        }

        val fallback = item.imageUrl ?: return false
        val downloaded = MediaDownloader.downloadBytesSync(fallback) ?: return false
        val sourceType = downloaded.contentType.ifEmpty { "image/jpeg" }
        val sourceBytes = downloaded.bytes
        val jpegBytes = if (
            sourceType.contains("jpeg") || sourceType.contains("jpg") ||
            looksLikeJpeg(sourceBytes)
        ) {
            sourceBytes
        } else {
            convertImageToJpeg(sourceBytes)
        }
        if (jpegBytes == null) {
            HookUtils.log("$TAG: 图片[$index] 转 JPG 失败 sourceType=$sourceType")
            return false
        }
        val uri = MediaDownloader.saveImageBytes(
            context, jpegBytes, "douplus_${base}_$index", "image/jpeg", saveDir
        )
        if (uri != null) {
            HookUtils.log(
                "$TAG: 图片[$index] 已保存标准图为 JPG (${jpegBytes.size}B, source=$sourceType)"
            )
        }
        return uri != null
    }
}
