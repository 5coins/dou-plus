package com.xposed.douyinhelper.util

/**
 * 从抖音 Aweme 对象中解析可保存的媒体（视频 / 图集 / 实况）。
 *
 * 适配说明（抖音 38.7.0 实测）：
 * - Video.downloadAddr 的 urlList 带 `watermark=1` 参数，去掉 watermark 参数后仍可下载（206）
 * - Video._h264PlayAddr / _playAddr / _playAddrH265 以及 dash 流地址本身不带水印
 * - Aweme.images 是 List<com.ss.ugc.aweme.ImageUrlStruct>：
 *   watermarkFreeDownloadUrlList（无水印图）、video（实况视频，类型同样是 Video）
 *
 * 这里全部走反射，不直接依赖抖音类，类名/字段变化时只需要改常量。
 */
object MediaResolver {

    data class ImageItem(
        val imageUrl: String?,
        /** vvic 原图（HEIF+VVC），由抖音自带 Heif 解码器转成 Bitmap，画质最高 */
        val originalVvicUrl: String?,
        val liveVideoUrl: String?
    )

    data class ResolvedMedia(
        val awemeId: String?,
        val desc: String?,
        val videoUrls: List<String>,
        val images: List<ImageItem>
    ) {
        val hasVideo: Boolean get() = videoUrls.isNotEmpty()
        val hasImages: Boolean get() = images.isNotEmpty()
        val isEmpty: Boolean get() = !hasVideo && !hasImages
    }

    /**
     * 播放流字段（带字段名/编码优先级）。
     * 优先级只在分辨率相同时作为 tie-break：0=H.264，1=默认(通常 H.264)，2=H.265。
     */
    private val PLAY_STREAM_FIELDS = listOf(
        "_h264PlayAddr" to 0,
        "playAddrH264" to 0,
        "playAddrH264Lowbr" to 0,
        "_playAddr" to 1,
        "playAddr" to 1,
        "playAddrLowbr" to 1,
        "_playAddrH265" to 2,
        "playAddrH265" to 2,
        "playAddrH265Lowbr" to 2
    )

    /**
     * 41.7.0 的 Video 字段被混淆成 a/b/d/O 等短名，但 Gson 的 @SerializedName
     * 仍然保留原始 JSON 名。按序列化名查找，避免依赖混淆后的 Java 字段名。
     */
    private val SERIALIZED_PLAY_STREAM_FIELDS = listOf(
        "play_addr_h264" to 0,
        "play_addr" to 1,
        "play_addr_265" to 2,
        "play_addr_lowbr" to 1
    )

    /**
     * 解析一个 Aweme 对象。
     * @return 解析结果；没有任何可保存媒体时返回 null
     */
    fun resolve(aweme: Any, maxShortSide: Int = Int.MAX_VALUE): ResolvedMedia? {
        return try {
            val awemeId = (str(aweme, "aid") ?: str(aweme, "awemeId"))?.safeId()
            val desc = str(aweme, "desc")

            val videoObj = field(aweme, "video")
            val videoUrls = if (videoObj != null) videoCandidates(videoObj, maxShortSide) else emptyList()

            val images = ArrayList<ImageItem>()
            val imagesField = field(aweme, "images")
            if (imagesField is List<*>) {
                for ((idx, item) in imagesField.withIndex()) {
                    if (item == null) continue
                    val wmFreeList = field(item, "watermarkFreeDownloadUrlList") as? List<*>
                    val dlList = field(item, "downloadUrlList") as? List<*>
                    val urlList = field(item, "urlList") as? List<*>
                    val wmPick = pickImageUrl(wmFreeList)
                    val urlPick = pickImageUrl(urlList)
                    val dlPick = pickImageUrl(dlList)
                    // 图片优先级：watermarkFreeDownloadUrlList（如存在）→ urlList（展示图）
                    // → downloadUrlList（模板常带 -water，带水印，放最后兜底）
                    val imageUrl = wmPick ?: urlPick ?: dlPick
                    val vvicUrl = pickVvicUrl(urlList)
                        ?: pickVvicUrl(wmFreeList)
                        ?: pickVvicUrl(dlList)
                    val chosenSource = when {
                        imageUrl == null -> "none"
                        imageUrl == wmPick -> "wmFree"
                        imageUrl == urlPick -> "urlList"
                        imageUrl == dlPick -> "downloadUrlList"
                        else -> "unknown"
                    }
                    HookUtils.log(
                        "MediaResolver: image[$idx] wmFree=${wmFreeList?.size ?: 0} " +
                            "dl=${dlList?.size ?: 0} url=${urlList?.size ?: 0} chosen=$chosenSource " +
                            "| wmFreePath=${pathOf(wmPick)} | urlPick=${pathOf(urlPick)} | dlPick=${pathOf(dlPick)}"
                    )

                    val liveVideoObj = field(item, "video")
                    val liveVideoUrl = if (liveVideoObj != null) {
                        videoCandidates(liveVideoObj, maxShortSide).firstOrNull()
                    } else null

                    if (imageUrl != null || vvicUrl != null || liveVideoUrl != null) {
                        images.add(ImageItem(imageUrl, vvicUrl, liveVideoUrl))
                    }
                }
            }

            if (videoUrls.isEmpty() && images.isEmpty()) null
            else ResolvedMedia(awemeId, desc, videoUrls, images)
        } catch (t: Throwable) {
            HookUtils.log("MediaResolver: 解析失败: ${t.message}")
            null
        }
    }

    /**
     * 返回视频的无水印候选地址（按推荐顺序，已去重）。
     */
    fun videoCandidates(video: Any, maxShortSide: Int = Int.MAX_VALUE): List<String> {
        val out = LinkedHashSet<String>()

        // 画质档位信息（bitRate 列表 / dashVideoInfo.videoBitrates）
        val qualities = qualityEntries(video)
        val tierMaxShort = qualities.mapNotNull {
            if (it.width > 0 && it.height > 0) minOf(it.width, it.height) else null
        }.maxOrNull() ?: 0
        if (qualities.isNotEmpty()) {
            HookUtils.log(
                "MediaResolver: 画质档位=${qualities.size} " +
                    qualities.take(10).joinToString(" | ") {
                        "${it.gear}/${it.bitRate}bps/q${it.qualityType}/${it.codec}/${it.width}x${it.height}"
                    }
            )
        }

        // 0. 画质档位里有更高的分辨率（如 720p bvc2），但普通播放流只有 576p。
        //    实测发现 api-play 地址的 ratio 参数签名不校验：去掉 watermark 后把
        //    ratio=540p 改成 ratio=720p，会返回 720x1280 H.264 无水印流。
        //    因此当档位分辨率 > 播放流时，优先生成 ratio 升级候选。
        val fullStreams = playStreams(video)
        val streams = selectStreams(fullStreams, maxShortSide)
        val bestPlayShort = fullStreams.maxOfOrNull { it.shortSide } ?: 0
        val selectedPlayShort = streams.maxOfOrNull { it.shortSide } ?: 0
        val targetRatio = when {
            maxShortSide >= Int.MAX_VALUE ->
                // 只升级到实测稳定的 720p；1080p 档位请求可能被服务端回退到 540p，暂不冒险
                if (tierMaxShort >= 720 && bestPlayShort < 720) 720 else 0
            else -> {
                val t = minOf(tierMaxShort, maxShortSide, 720)
                if (t >= 540 && (t > selectedPlayShort || selectedPlayShort > maxShortSide)) t else 0
            }
        }

        // downloadAddr 去 watermark 后的地址（api-play；保留到下一步生成 ratio 变体）
        val dlClean = LinkedHashSet<String>()
        if (maxShortSide >= 540) {
            val downloadModel = field(video, "downloadAddr")
                ?: serializedNameField(video, "download_addr")
                ?: serializedNameField(video, "new_download_addr")
            downloadModel?.let {
                addUrlList(dlClean, it, transform = true, requireStrippedWatermark = true)
            }
        }
        var ratioCount = 0
        if (targetRatio > 0) {
            for (u in dlClean) {
                if (!u.contains("/aweme/v1/play")) continue
                val upgraded = withRatio(u, targetRatio)
                if (upgraded != u && out.add(upgraded)) ratioCount++
            }
            if (ratioCount > 0) {
                HookUtils.log("MediaResolver: 无 watermark 接口 ratio=${targetRatio}p 候选=$ratioCount")
            }
        }

        // 1. 播放流：按分辨率从高到低；同分辨率优先 H.264/默认，再 H.265。
        //    实测（38.7.0）：_playAddr / _playAddrH265 可到 1080x1920，_h264PlayAddr 只有 576x1024，
        //    而 downloadAddr 去 watermark 只有 540p，bitRate 档位里的 720p 是 bvc2。
        if (streams.isNotEmpty()) {
            HookUtils.log(
                "MediaResolver: 播放流 " +
                    streams.joinToString(" | ") { "${it.name}=${it.width}x${it.height}" }
            )
        }
        var playCount = 0
        for (stream in streams) {
            for (u in stream.urls) if (out.add(u)) playCount++
        }
        streams.firstOrNull()?.let {
            HookUtils.log("MediaResolver: 播放流首选 ${it.name} (${it.width}x${it.height}, codecRank=${it.codecRank})")
        }

        // 2. downloadAddr：只保留“带 watermark 参数、去掉参数后可用”的地址。
        //    实测：downloadAddr 里不带 watermark 参数的 CDN 地址是带水印变体（帧里能看到抖音号），
        //    不能直接保存；api-play 带 watermark=1 的地址去掉参数后才是无水印版本。
        var dlCount = 0
        for (u in dlClean) {
            if (out.add(u)) dlCount++
        }

        // 3. 画质档位（bvc2/H.265 等）只作最后兜底；普通播放器可能解不了 bvc2。
        var qCount = 0
        val tierList = if (maxShortSide >= Int.MAX_VALUE) qualities else qualities.filter {
            it.width > 0 && it.height > 0 && minOf(it.width, it.height) <= maxShortSide
        }
        for (q in tierList) {
            for (u in q.urls) if (out.add(u)) {
                qCount++
            }
        }

        HookUtils.log(
            "MediaResolver: 视频候选=${out.size} " +
                "(画质上限=${if (maxShortSide >= Int.MAX_VALUE) "最高" else "${maxShortSide}p"}, " +
                "ratio=${targetRatio}p×$ratioCount, 播放流=$playCount, " +
                "download去水印=$dlCount, 画质档=$qCount)"
        )
        return out.toList()
    }

    /** 替换 URL 查询串里的 ratio 参数（没有就追加） */
    private fun withRatio(url: String, ratio: Int): String {
        val marker = "ratio="
        val idx = url.indexOf(marker)
        if (idx < 0) {
            val sep = if (url.contains('?')) "&" else "?"
            return "$url${sep}ratio=${ratio}p"
        }
        val end = url.indexOf('&', idx).let { if (it < 0) url.length else it }
        return url.substring(0, idx) + "ratio=${ratio}p" + url.substring(end)
    }

    /** 按设置里的画质上限筛选播放流；没有符合的就退到最小可用流，保证还能保存 */
    private fun selectStreams(streams: List<PlayStream>, maxShortSide: Int): List<PlayStream> {
        if (maxShortSide >= Int.MAX_VALUE) return streams
        val known = streams.filter { it.shortSide > 0 }
        val within = known.filter { it.shortSide <= maxShortSide }
        if (within.isNotEmpty()) return within
        val min = known.minByOrNull { it.shortSide } ?: streams.firstOrNull()
        if (min != null) {
            HookUtils.log(
                "MediaResolver: 没有 ≤${maxShortSide}p 的流，改用最小可用 ${min.name} (${min.shortSide}p)"
            )
            return listOf(min)
        }
        return emptyList()
    }

    private data class PlayStream(
        val name: String,
        val width: Int,
        val height: Int,
        val codecRank: Int,
        val urls: List<String>,
        val brHint: Int
    ) {
        val shortSide: Int
            get() = when {
                width > 0 && height > 0 -> minOf(width, height)
                width > 0 -> width
                height > 0 -> height
                else -> 0
            }
    }

    private fun playStreams(video: Any): List<PlayStream> {
        val streams = ArrayList<PlayStream>()
        val seenModels = java.util.IdentityHashMap<Any, Boolean>()

        fun addModel(label: String, codecRank: Int, model: Any?) {
            if (model == null) return
            if (seenModels.put(model, true) != null) return
            val urls = LinkedHashSet<String>()
            addUrlList(urls, model, transform = true)
            if (urls.isEmpty()) return
            streams.add(
                PlayStream(
                    label,
                    intField(model, "width"),
                    intField(model, "height"),
                    codecRank,
                    urls.toList(),
                    parseBrHint(urls.firstOrNull())
                )
            )
        }

        for ((name, codecRank) in PLAY_STREAM_FIELDS) {
            addModel(name, codecRank, field(video, name))
        }
        for ((serializedName, codecRank) in SERIALIZED_PLAY_STREAM_FIELDS) {
            addModel(serializedName, codecRank, serializedNameField(video, serializedName))
        }
        return streams.sortedWith(
            compareByDescending<PlayStream> { it.shortSide }
                .thenByDescending { it.brHint }
                .thenBy { it.codecRank }
        )
    }

    private fun parseBrHint(url: String?): Int {
        if (url == null) return 0
        val m = Regex("[?&]br=(\\d+)").find(url) ?: return 0
        return m.groupValues[1].toIntOrNull() ?: 0
    }

    private data class QualityEntry(
        val gear: String,
        val bitRate: Int,
        val qualityType: Int,
        val urls: List<String>,
        val width: Int,
        val height: Int,
        val codec: String
    )

    /**
     * 收集 `video.bitRate` 与 `_dashVideoInfo.videoBitrates` 中的画质档位，
     * 按 bitRate 降序返回（已去重）。
     */
    private fun qualityEntries(video: Any): List<QualityEntry> {
        val found = LinkedHashMap<String, QualityEntry>()

        fun addFrom(listObj: Any?) {
            val list = listObj as? List<*> ?: return
            for (item in list) {
                if (item == null) continue
                val bitRate = intField(item, "bitRate")
                val gear = str(item, "gearName") ?: ""
                val qualityType = intField(item, "qualityType")
                val rawH265 = intField(item, "isH265")
                val rawBytevc1 = intField(item, "isBytevc1")
                val codec = when {
                    rawBytevc1 == 1 || rawH265 == 1 -> "h265"
                    rawBytevc1 >= 2 || rawH265 >= 2 -> "bvc2"
                    else -> "h264"
                }
                val urls = LinkedHashSet<String>()
                for (fieldName in listOf("playAddr", "playAddr265", "playAddrBytevc1")) {
                    val model = field(item, fieldName)
                    if (model != null) addUrlList(urls, model, transform = true)
                }
                if (urls.isEmpty()) continue
                val key = "$gear|$bitRate|$qualityType"
                if (!found.containsKey(key)) {
                    found[key] = QualityEntry(
                        gear, bitRate, qualityType, urls.toList(),
                        callInt(item, "getVideoWidth"), callInt(item, "getVideoHeight"),
                        codec
                    )
                }
            }
        }

        addFrom(field(video, "bitRate") ?: serializedNameField(video, "bit_rate"))
        val dash = field(video, "_dashVideoInfo")
        if (dash != null) addFrom(field(dash, "videoBitrates"))

        return found.values.sortedByDescending { it.bitRate }
    }

    private fun addUrlList(
        out: MutableSet<String>,
        urlModel: Any,
        transform: Boolean,
        requireStrippedWatermark: Boolean = false
    ): Int {
        val list = (field(urlModel, "urlList") ?: field(urlModel, "url_list")) as? List<*> ?: return 0
        var added = 0
        for (v in list) {
            if (v !is String || !v.startsWith("http")) continue
            val hadWatermark = v.contains("watermark=", ignoreCase = true)
            if (requireStrippedWatermark && !hadWatermark) continue
            val url = if (transform) UrlParser.getNoWatermarkUrl(v) else v
            // 仍然带 watermark 参数的地址直接丢弃，避免保存带水印版本
            if (url.contains("watermark=", ignoreCase = true)) continue
            if (url.isNotEmpty() && out.add(url)) added++
        }
        return added
    }

    /**
     * 从 urlList 里挑图片地址：
     * - 优先非 water 模板（-water / watermark 是带水印变体）
     * - 优先标准扩展名（jpeg/jpg/webp/png/gif），避免 `.image`（抖音私有 vvic，普通相册打不开）
     */
    private fun pickImageUrl(list: List<*>?): String? {
        val urls = list?.filterIsInstance<String>()?.filter { it.startsWith("http") } ?: return null
        if (urls.isEmpty()) return null

        fun path(u: String): String = u.substringAfter("://").substringBefore("?").lowercase()
        fun isWatermarked(u: String): Boolean {
            val p = path(u)
            return p.contains("-water") || p.contains("watermark") || p.contains("_water")
        }
        fun extRank(u: String): Int {
            val p = path(u)
            return when {
                p.endsWith(".jpeg") || p.endsWith(".jpg") || p.endsWith(".webp") ||
                    p.endsWith(".png") || p.endsWith(".gif") -> 0
                p.endsWith(".heic") || p.endsWith(".heif") || p.endsWith(".avif") -> 1
                else -> 2
            }
        }

        val clean = urls.filterNot { isWatermarked(it) }
        val candidates = if (clean.isNotEmpty()) clean else urls
        return candidates.sortedWith(compareBy { extRank(it) }).firstOrNull()
    }

    /**
     * 从列表里挑 vvic 原图：`~tplv-...-origin.image`（HEIF + VVC，抖音客户端直接解码这种）。
     * 典型 urlList 结构：[vvic origin, vvic mirror, jpeg q80]。
     */
    private fun pickVvicUrl(list: List<*>?): String? {
        val urls = list?.filterIsInstance<String>()?.filter { it.startsWith("http") } ?: return null
        val candidates = urls.filter { u ->
            val p = u.substringAfter("://").substringBefore("?").lowercase()
            (p.endsWith(".image") || p.contains("vvic")) &&
                !p.contains("-water") && !p.contains("watermark") && !p.contains("_water")
        }
        return candidates.firstOrNull { it.contains("origin") } ?: candidates.firstOrNull()
    }

    private fun pathOf(url: String?): String {
        if (url == null) return "-"
        return url.substringAfter("://").substringBefore("?").take(400)
    }

    private fun str(obj: Any, name: String): String? = field(obj, name) as? String

    private fun intField(obj: Any, name: String): Int =
        (field(obj, name) as? Number)?.toInt() ?: 0

    private fun callInt(obj: Any, methodName: String): Int {
        return try {
            val m = obj.javaClass.getMethod(methodName)
            (m.invoke(obj) as? Number)?.toInt() ?: 0
        } catch (_: Throwable) {
            0
        }
    }

    /**
     * 沿继承链反射读取字段（public 字段与父类字段都可以读到）。
     */
    private fun field(obj: Any, name: String): Any? {
        var c: Class<*>? = obj.javaClass
        while (c != null && c != Any::class.java) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                return f.get(obj)
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    /**
     * 按 Gson @SerializedName 的原始 JSON 名读取字段，兼容 R8 混淆后的字段名。
     */
    private fun serializedNameField(obj: Any, serializedName: String): Any? {
        var c: Class<*>? = obj.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                try {
                    val annotation = f.annotations.firstOrNull { ann ->
                        (ann as? java.lang.annotation.Annotation)
                            ?.annotationType()
                            ?.name
                            ?.endsWith("SerializedName") == true
                    } ?: continue
                    val value = annotation.javaClass
                        .getMethod("value")
                        .invoke(annotation) as? String
                    if (value == serializedName) {
                        f.isAccessible = true
                        return f.get(obj)
                    }
                } catch (_: Throwable) {}
            }
            c = c.superclass
        }
        return null
    }

    private fun String.safeId(): String? {
        val s = filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(24)
        return s.ifEmpty { null }
    }
}
