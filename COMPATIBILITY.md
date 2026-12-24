# 抖音兼容性笔记

> 最近验证：2026-12-23，抖音 **41.7.0**（versionCode 410701，targetSdk 34）
> 环境：OnePlus Ace 3V / Android 14 / LSPosed 2.2.3 (7982) / Magisk 31.1
> 第 1–13 节为 38.7.0 历史笔记；41.7.0 适配见第 14 节。

本文记录 38.7.0 的关键结构，便于后续版本适配。改动前先跑一遍下面的“验证清单”。

## 1. 类与字段

| 用途 | 38.7.0 实际 | 备注 |
|---|---|---|
| 作品模型 | `com.ss.android.ugc.aweme.feed.model.Aweme` | 可用方法：`getAid()`、`getVideo()`、`getAwemeType()`；`video`、`images`、`aid`、`desc` 是 public 字段；**没有 `getImages()`** |
| 视频模型 | `com.ss.android.ugc.aweme.feed.model.Video` | 字段：`_playAddr`、`_h264PlayAddr`、`_playAddrH265`、`downloadAddr`、`_dashVideoInfo`、`bitRate`、`hasWaterMark` |
| 播放地址模型 | `com.ss.android.ugc.aweme.feed.model.VideoUrlModel`（继承 `UrlModel`） | `urlList` 在父类 `com.ss.android.ugc.aweme.base.model.UrlModel` |
| 图片/实况模型 | `com.ss.ugc.aweme.ImageUrlStruct`（`Aweme.images` 的实际元素类型） | 字段：`watermarkFreeDownloadUrlList`、`downloadUrlList`、`urlList`、`video`（类型是 `feed.model.Video`）、`livePhotoType`、`uri` |
| 旧的 `ImageModel` | ❌ 已删除 | `com.ss.android.ugc.aweme.feed.model.ImageModel`、`com.ss.ugc.aweme.ImageModel` 均不存在 |
| 旧下载管理类 | ❌ 3 个候选均不存在 | `...download.api.DownloadManager` 等 |
| 评论模型 | `com.ss.android.ugc.aweme.comment.model.Comment` | 仍存在 |

Hook 数量建议：只挂需要的入口。38.7.0 上 `Aweme` 有 1134 个 declaredMethods，旧实现会挂 119 个；
`Comment` 有 137 个，旧实现会挂 59 个。现在 `FeedHook` 只挂 3 个入口。

## 2. URL 与水印（关键）

`Aweme.getVideo()` 返回的 `Video` 里：

- `_playAddr` / `_h264PlayAddr` / `_playAddrH265` 的 `urlList`：
  - 形如 `https://v5-colda.douyinvod.com/.../video/tos/cn/...?...`，**没有 `/playwm/`**
  - 兜底 `https://api-play.amemv.com/aweme/v1/play/?video_id=...&sign=...`，也没有水印参数
- `downloadAddr.urlList`：
  - 前两条是 CDN 地址（**无 watermark 参数，但实测带水印**，帧里能看到「抖音 / 抖音号」）
  - 最后一条是 `https://api-play.amemv.com/aweme/v1/play/?video_id=...&watermark=1&...&biz_sign=...`
  - **去掉 `watermark` 参数后仍可下载（HTTP 206），且实测帧内无水印**（签名没有因此失效；后续版本需留意）
- `Video.hasWaterMark = true`、`hasSuffixWaterMark = true`（38.7.0 的字段值，可作参考，但不要依赖它判断 URL）
- `downloadAddr` 去掉 watermark 后样本：原 10,510,761 字节 → 7,414,113 字节；播放流样本约 3.1 MB

### 画质档位（同一条视频 38.7.0 实测）

| 来源 | 字段 | 分辨率 | 编码 | 音轨 | 备注 |
|---|---|---|---|---|---|
| 播放流（首选） | `_playAddr` | 1080×1920 | hevc (hvc1) | AAC | 无水印，与客户端播放质量一致 |
| 播放流 | `_playAddrH265` | 1080×1920 | 通常 hvc1 | AAC | 与 `_playAddr` 同分辨率时的备选 |
| 播放流 | `_h264PlayAddr` | 576×1024 | H.264 | AAC | H.264 兜底，分辨率低 |
| 下载（兜底） | `downloadAddr` 去 watermark | 约 540p | H.264 | AAC | 无水印，实测 576×768/576×1022 |
| 画质档位（兜底） | `bitRate` / dash `videoBitrates` | 720×1280 | **bvc2** | AAC | `isH265=2`（字节自研），普通播放器/相册可能解不了 |
| 带水印变体 | `downloadAddr` 的 CDN 地址 | 720×1278 | H.264 | AAC | 帧里能看到「抖音/抖音号」，**不要直接保存** |

结论：
1. `playwm → play` 策略在 38.7.0 完全无效（24 个唯一 URL 命中 0 个）；
2. 直接保存 `downloadAddr` 的 CDN 地址会得到带水印视频；
3. 追求画质应**按播放流分辨率排序**：`_playAddr` / `_playAddrH265`（1080p）优先，
   同分辨率优先 H.264/默认，`_h264PlayAddr`（576p）其次；
4. `downloadAddr` 去掉 `watermark=` 参数得到的 api-play 是无水印 540p 兜底；
5. `bitRate` 档位里的 720p 可能是 `bvc2`（`isH265=2`），兼容性差，放最后；
6. 下载前可用 `VideoUrlModel.width/height` 字段判断分辨率，不要只看 `br=` 参数。

## 3. 图集与实况

- `Aweme.images` 是 public 字段（`List<ImageUrlStruct>`），**没有 getter**；需要直接读字段。
- 图集作品 `Aweme.video` 也可能非空（抖音为图文生成的播放对象，可能是音乐/幻灯片地址），
  因此**只要 `images` 非空就按图集保存**，不要优先走 video。
- 图片 URL 有三组：`watermarkFreeDownloadUrlList`（本样本为空）、`urlList`（展示图）、
  `downloadUrlList`（带水印下载图，模板 `~tplv-dy-kuchen-v1-water:...`）。
  - `urlList` 里通常同时有：
    - `~tplv-wftb4kr1i9-origin.image` → `ftypvvic` 私有格式，普通相册/编辑器打不开（不要优先）
    - `~tplv-dy-aweme-images-ds-rs-v1:<w>:<h>:q80.jpeg` → **标准 JPEG、无水印**（应优先）
  - `downloadUrlList` 全部带 `-water` 模板（webp/jpeg），**保存会有「抖音号」水印**，只能最后兜底
  - 推荐顺序：`watermarkFreeDownloadUrlList` → 从 `urlList` 选“非 -water + 标准扩展名” → `downloadUrlList`
  - 下载器应按 HTTP `Content-Type` 修正扩展名（展示图可能是 `image/vvic`）
- 实测图集保存文件：`douplus_<awemeId>_<index>.jpg`（JPEG 1692×2284，无水印），文件头 `ff d8 ff e0 ... JFIF`。
- **vvic 原图（画质最高）**：`urlList` 里 `~tplv-...-origin.image` 是 `ftypvvic`（mif1 容器 + `vvc1`/H.266）
  - 文件实测：`ispe` 1920×2592，181,398 字节；CDN q80 JPEG 只有 1692×2284
  - Android `ImageDecoder`/`BitmapFactory`、系统 MediaCodec（VVC=0）都解不了 vvic
  - 抖音自带 `libttheif_dec.so` + Java 类 `com.bytedance.fresco.nativeheif.Heif`
    （38.7.0 位于 classes40.dex，未见混淆），可直接反射调用：
    ```
    Heif.toRgba(byte[] data, boolean ttHeifDecOpt, int len,
                boolean vvicDecOpt, int vvicOptMode,
                boolean heicWpp, int heicThreads,
                boolean vvicWpp, int vvicThreads,
                int sampleSize, int rectLeft, int rectTop, int rectHeight, int rectWidth,
                boolean fixVvicDecode) : HeifData
    ```
    抖音自己的调用在 `com.bytedance.fresco.heif.HeifBitmapFactoryImpl`，选项来自 `X.C15431Cat`
    （默认：opt=false、mode=0、threads=1、wpp=false、fix=false）。
    模块实测可用：`(data, false, len, false, 0, false, 1, false, 1, 1, -1,-1,-1,-1, false)`
    得到 `HeifData{error=0,width=1920,height=2592,data=19,906,560 bytes}`
  - 取 Bitmap 不调用 `HeifData.newBitmap()`（依赖 `X.0bOs`），而是复刻同样逻辑：
    `Bitmap.createBitmap(width, height, ARGB_8888)` + `copyPixelsFromBuffer(ByteBuffer.wrap(data))`
  - 落盘：v1.6.1 起统一转为 JPEG q95（分辨率保持 1920×2592），不再保存无损 WebP/PNG
  - 若该类不存在或解码失败，回退到 `urlList` 的 q80 JPEG（1692×2284）
  - 注意：此链路依赖抖音内部类/库（当前版本稳定保留），升级后需回归；HDR gain map 未处理（8bit RGBA）
- 实况：`ImageUrlStruct.video` 非空时额外用视频候选逻辑下载 `.mp4`。

## 4. 分享面板

38.7.0 实测的分享面板结构（供以后重写识别逻辑）：

- 匹配到的标题行：混淆类 `X.0uB0`，hint 文本 `分享给`，尺寸 1240×166，y 约 2119（不同页面高度可能变）
- 其父链：`LinearLayout → FrameLayout → ConstraintLayout → ConstraintLayout → FrameLayout → CoordinatorLayout`
  - `X.0uB0` 的父级 `LinearLayout` 是面板内容容器，按钮应追加到这里（追加到 `X.0uB0` 会挤压标题）
- **不要用完整类名 `contains("share")` 判断**：`com.ss.android.ugc.aweme.feed.share.long_click.*`
  是右侧分享按钮，包里也含 `share`（曾因此误注入到分享按钮，拦截点击）；要用类简名或文本 hint
- 只靠文案判定时要求真正出现分享类词（`分享到/分享给/复制链接/保存本地/保存到相册...`），并检查 `isShown` + 尺寸 > 0

## 5. 验证清单（升级抖音后跑一遍）

1. 构建安装，启用模块 + 作用域抖音，**确认抖音不在 Magisk denylist**
2. `logcat -b all | grep -a "Dou+"` 应出现 `Dou+ v1.6.0`、`FeedHook: hooked Aweme.getAid()/getVideo()/getAwemeType()`、
   `SharePanelHook 初始化成功`
3. 视频：打开分享面板 → 出现「保存到相册」→ 点击 → `Movies/Dou+` 生成 `douplus_<aid>.mp4`：
   - 文件头 `ftyp`、能被播放器/OpenCV 打开
   - 抽中间帧确认 **无「抖音 / 抖音号」水印**
   - 日志 `MediaResolver: 播放流 ...` 与 `首选播放流 ...`，候选 1 应是分辨率最高的播放流
   - 用 `ffmpeg -i`/`ffprobe` 确认分辨率、编码与音轨（本次：1080×1920 hevc + AAC）
4. 图集：在「图文」作品分享面板保存 → `Pictures/Dou+` 生成多张图；
   可用深链打开已知图文：`am start -a android.intent.action.VIEW -d "snssdk1128://aweme/detail/<awemeId>"`
5. 滑 feed 若干条，`logcat -b crash` 应无新崩溃；模块日志不应在启动/滑动时出现「分享面板检测成功」
6. 恢复：测试后把抖音加回 Magisk denylist（如需要隐藏 root），并停掉临时 frida-server

## 6. 已知未验证/待办

- 不同视频/不同会话的档位可能不同（同一作品见过 576p 播放流 + 720p bvc2，也见过 720p H.265 播放流）；
  已实测 1080p `_playAddr`、576p 播放流 + ratio 升级到 720p H.264、720p H.265 播放流、
  540p downloadAddr 几条路径
- 评论区长按菜单的实况视频链路已在 v1.6.1 重写；下载弹窗、分享 Intent 等旧 Hook 仍未恢复

## 7. 设置跨进程（v1.4.0 实测）

- **ContentProvider 不可用**：抖音进程调用时系统报
  `IllegalArgumentException: Unknown authority com.xposed.douyinhelper.settings`
  （Android 11+ 包可见性）；provider 加 `android:forceQueryable="true"` 后仍然失败。
- **可用方案：显式有序广播 + resultReceiver**
  - 模块 App 注册 `SettingsReceiver`（action `com.xposed.douyinhelper.GET_SETTINGS`，exported）
  - 抖音进程：
    ```
    sendOrderedBroadcast(Intent(action).setComponent(ComponentName(modulePkg, receiverCls))
        .addFlags(FLAG_INCLUDE_STOPPED_PACKAGES), null,
        resultReceiver, backgroundHandler, 0, null, null)
    ```
    resultReceiver 必须用**后台 HandlerThread** 的 Handler，否则主线程 `CountDownLatch.await()` 会死锁
  - 超时 500ms，结果缓存 1.5s；超时回退默认值
- 设置项：`save_directory`、`download_quality`(high/medium/low)、`show_toast`、
  `show_notification`、`save_live_photo_video`（复用 `auto_save_live_photo` 键）
- 画质：
  - `medium` → 上限 720（短边），`low` → 上限 540；播放流按 `min(width,height)` 过滤；
    同分辨率用 URL `br=` 降序，再按 codecRank
  - 没有符合上限的流时退到最小可用流（保证能保存）
  - 实测：设置为 `medium` 后日志 `画质上限=720p, quality=medium`，下载成功
- 持久化：设置在模块 App 的 `DouSettings`（`douyin_helper_settings`）里；
  实测跨进程重启仍保留。**不要用 root 直接改模块 App 的 `shared_prefs` 文件**（路径/标签可能不对，会被覆盖），
  请走设置页或 `DouSettings` API。

## 8. 视频画质档位与 api-play ratio 升级（v1.4.1）

案例视频：`https://v.douyin.com/LUBCfsrkBH0` → aweme `7720933481774120889`（17.09s）。

- **同一作品两次解析得到不同质量集合**（服务端/AB 会变）：
  - 20:49 会话：播放流 `_h264PlayAddr/_playAddr/playAddrLowbr = 576×1024`（H.264）、
    `_playAddrH265 = 540×960`；画质档位有 `720×1280 bvc2`（606 kbps）等。
    客户端用 bvc2 放 720p；模块当时按“播放流优先”保存 576×1024 H.264（1445 kb/s）。
  - 20:56 会话：播放流变成 `_playAddrH265 = 720×1280`，画质档位为 H.265 720/540；
    模块保存 720×1280 HEVC（949 kb/s）。
- **api-play 地址的 ratio 参数不参与签名校验**：
  - 原 URL：`api-play.amemv.com/aweme/v1/play/?video_id=...&ratio=540p&watermark=1&...&biz_sign=...`
  - 去 `watermark` 后：`ratio=540p` → 576×1024 H.264；
    `ratio=720p` → **720×1280 H.264 (High)、1407 kb/s、17.09s、无 watermark**；
    `ratio=1080p` → 回退 576×1024。
  - 保留 `watermark=1` 的原 URL 是 720×1280、20.11s、带水印（末尾有额外内容），不用于保存。
  - 改 `improve_bitrate=0/1` 结果不变。
- **v1.4.1 逻辑**：
  - 从 `downloadAddr` 的 api-play 去 watermark 地址生成 ratio 变体；
  - 仅当画质档位最高短边 ≥720 且播放流最高 <720 时请求 720p（高画质），
    中/低画质则按上限取 540/720；
  - 候选顺序：ratio 升级 → 播放流 → download 去水印 → 画质档（bvc2 等最后）；
  - 不请求 1080p（避免回退 540p 反而变差）；请求失败会继续尝试后续候选。
  - 系统 MediaCodec 无 bvc2 解码器（VVC/bvc/bytevc 查询均为 0），所以不能直接保存 bvc2 档位。


## 9. 设置页 Material 3（v1.5.0 实测）

- 主题 `Theme.DouPlus` 继承 `Theme.Material3.DayNight.NoActionBar`；
  `DouPlusApp` 在 `onCreate` 调用 `DynamicColors.applyToActivitiesIfAvailable`，
  Android 12+ 自动取壁纸色（本机 Android 14 实测取到棕色调），低版本回退 M3 基础配色
- 页面结构：`MaterialToolbar` + `NestedScrollView` + `MaterialCardView`（Filled/Outlined 分组）+
  `MaterialSwitch` + `MaterialAlertDialogBuilder` + `TextInputLayout`（OutlinedBox）
- 旧 `PreferenceFragment` 与 `res/xml/prefs.xml` 已删除；设置读写仍走 `DouSettings`，
  抖音进程读取仍走 `SettingsReceiver` 显式广播，链路未变
- 真机验证：
  - 开关切换后杀进程重开仍保留（显示通知开关）
  - 下载质量对话框可选中等画质，页面“当前”摘要同步更新
  - 保存目录对话框输入 `DouPlusM3` 后确认，页面摘要更新
  - 抖音内保存日志出现 `quality=medium dir=DouPlusM3`，文件落到 `Movies/DouPlusM3`


## 10. 分享面板保存按钮（v1.6.0）

- 位置：`SharePanelHook.createSaveButtonRow`；纯原生 View + 自绘 `DownloadIconDrawable`，
  不依赖模块的 Material 类/资源（按钮运行在抖音进程）
- 文案根据当前作品动态生成：
  - 视频 → `保存无水印视频` / `无水印 · 原画质优先`
  - 1 张图 → `保存原图` / `无水印 · 原图直出`
  - 多张图 → `保存全部 N 张原图` / `无水印 · 原图直出`
  - 1 张图且带 `video` 字段 → `保存实况照片` / `无水印 · 图片 + 视频`
- 样式：中性色圆角容器 + `RippleDrawable` 波纹。v1.6.1 起文字主色优先从分享面板自身
  可见的原生 TextView 采样（再回退到 Context 主题色），避免「分享给」弹窗的 Context
  主题反色导致白字白底；**不取 colorAccent**
- 状态：
  - 点击后禁用点击，显示 `ProgressBar` + `正在保存…` / `请稍候`
  - 图集每完成一张更新 `正在保存 i/N…`
  - 全部完成 → 绿色 `已保存 ✓` / `已保存到相册`，保持到面板重新创建
  - 失败 → `保存失败，点此重试` / `部分保存失败，点此重试`，2.2s 后恢复
- 去重：`BUTTON_TAG`；已有按钮再次命中分享面板时刷新动态文案（`SaveRowHolder` 存在
  `R.id.dou_plus_row_holder` keyed tag 中）
- v1.6.1 首次点击若作品媒体尚未填充好，会自动每 300ms 重试解析，最多 20 次，
  不再要求用户点第二次
- 验证：视频/图集分享面板截图正常；`正在保存…` 与 `已保存 ✓` 状态正常；保存流程与日志无回归


## 11. 评论区图片/实况/表情（v1.6.1）

### 评论图片

- 长按评论图片的「分享评论给」面板：原生「保存到相册」行标题被找到后替换为
  「保存评论图片」行，原行隐藏；评论按钮使用独立 tag `dou_plus_comment_btn`
- 部分评论实况图的长按菜单没有原生「保存到相册」行（只有「转发评论到日常」「复制该评论」
  「举报」「识别图片」「搜索」）。v1.6.1 会在「转发评论到日常」等锚点所在的 `LinearLayout`
  （资源 id `5xk`）中插入自己的保存按钮；此时不隐藏任何原生行
- 为覆盖这类菜单，除 `SaveImageActionItem` 外还 Hook `CommentActionParams` 构造函数，
  缓存最新的当前评论参数（`LJIIIIZZ` 是 `Comment`）
- 原图 URL 来自当前查看器 `ImageView.getController().getImageRequest().getSourceUri()`
  （`RemoteImageView` / `AssembleScaleView` + Fresco），默认下载原图并转为 JPEG q95
- 实测同一评论图片在 `image_config` 缓存中有两档：
  - 缩略图：`medium-heic:494:369`，494×369，`sc=thumb`
  - 查看器大图：`kuchen-heic:q86`，1454×1108，`sc=image`
- 修改 URL 的 `q`、模板或去掉模板会被签名校验拒绝（403），当前 1454×1108 即接口可得的最高档；
  评论区图片没有视频式多档清晰度菜单
- 评论图片默认保存为 `.jpg`，保存成功不弹 Toast/通知，仅保持绿色按钮

### 评论实况图

- 相关类：
  - 旧/Gson 模型：`com.ss.android.ugc.aweme.comment.model.CommentImageStruct`
    （`originUrl` / `cropUrl` / `mediumUrl` / `thumbUrl` / `downloadUrl` + `liveVideo`）
  - 实况视频：`com.ss.android.ugc.aweme.comment.model.CommentImageLiveVideoStruct`
    （`vid`、`url_list`、`duration`、`size`）
  - KMP 模型：`com.bytedance.kmp.aweme.CommentImageStruct`（5 个 UrlModel + `LJFF`）
    与 `com.bytedance.kmp.aweme.CommentLivePhotoStruct`（`vid`、`content`、`url_list`、
    `duration`、`definition`、`size`）
- 长按菜单的保存项是
  `com.ss.android.ugc.aweme.comment.manager.longclickaction.actions.SaveImageActionItem`，
  构造参数 `CommentActionParams` 的 `LJIIIIZZ` 是当前评论对象；Hook 构造函数缓存最新参数
- 无原生保存行的菜单通过上文的 `CommentActionParams` 构造 Hook 取得当前评论；注入按钮的
  文案会根据评论是否带实况视频显示「保存评论实况」或「保存评论图片」
- 保存时按当前图片资源 ID 匹配评论图片结构，图片取 `originUrl`（优先），视频取 `liveVideo.urlList`，
  命名为 `douplus_comment_<时间戳>.jpg` + `douplus_comment_<时间戳>_live.mp4`
- 选图时按屏幕内可见面积计算，避免选中 ViewPager 预加载的下一张评论图

### 评论表情

- 表情预览页按 `分享表情` / `添加表情` / `相似表情` 定位；注入「保存表情」按钮
- 从 `RemoteImageView` 的 Fresco `ImageRequest` 取源地址。实测源 URL 为 `.heif` 且带
  `sc=sticker_heif`，直接下载返回 GIF89a（约 814 KB）；去掉 `sc` 会返回 HEIF（不动的静图）
- 因此表情保存前强制补/改 `sc=sticker_heif`：返回 GIF 时直接保存 `.gif`；
  实测静态表情在同参数下返回 `image/heic`（几 KB），v1.6.1 转 JPG q95 保存
- 动态表情的源不一定是 GIF：实测部分 URL 在 `sc=sticker_heif` 下仍返回
  `ftyp msf1` 的 HEIF 动画序列（约 27 KB～1.4 MB，改 sc/format 参数均无效）。
  v1.6.1 用抖音自带：
  - `com.bytedance.fresco.animatedheif.HeifImage`：`create(byte[])`、`getFrameCount()`、
    `getFrameDurations()`、`getFrame(i)`、`getWidth()/getHeight()`、`dispose()`
  - `com.bytedance.fresco.animatedheif.HeifFrame`：`renderFrame(w,h,bitmap)`、
    `getXOffset/getYOffset`、`isBlendWithPreviousFrame()`、`shouldDisposeToBackgroundColor()`
  逐帧合成后用 `com.squareup:gifencoder:0.10.1` 编为 GIF（白色背景；库不支持透明）。
  单帧 HEIF 仍转 JPG；GIF 编码失败/原图下载失败才回退当前帧 JPG


## 12. 启动注入提示（v1.6.2 起）

- `MainHook.handleLoadPackage` 在 `FeedHook`、`SharePanelHook` 全部 `init` 成功、
  `failCount == 0` 且 `lpparam.processName == com.ss.android.ugc.aweme` 时安排一次
  Toast「Dou+ v<模块版本> 已注入成功」（当前 v1.6.7）
- 模块加载时 `Application` 可能尚未创建：若 `ContextHelper.getContext()` 为空，
  额外 Hook `android.app.Application.onCreate`，在回调里用 `applicationContext` 显示
- `AtomicBoolean` 保证主进程只显示一次；`HookUtils.showToast` 负责切回主线程


## 13. 作品分享面板作品对象捕获（v1.6.3）

- 问题：`FeedHook` 通过 `Aweme.getAid()/getVideo()/getAwemeType()` 更新
  `MediaCache.currentAweme`，抖音预加载/推荐流会频繁调用这些 getter，导致保存按钮
  拿到的是别的作品（例如保存视频时落到预加载作品）
- 修复：`SharePanelHook` Hook
  `com.ss.android.ugc.aweme.im.share.aweme.only.sharepanel.ui.SharePanelDialog`
  构造函数，保存创建的面板（`WeakReference`）并取 `getSharePackage()`（兜底
  `sharePanelConfig.LIZIZ`）
- 从 `SharePackage` 取 `Aweme`：优先调用
  `ShareUtilImpl.LJJJJZI().extractAwemeFromSharePackage(sharePackage)`，失败时回退
  `AwemeSharePackage.q` 或扫描 `Aweme` 类型字段
- `currentSaveAweme()` 优先使用当前显示面板的 `Aweme`；取不到才回退
  `MediaCache.getCurrentAweme()`。按钮文案 `labelForCurrentMedia()` 和保存入口
  `onSaveClicked()` 都改为使用它
- 已实测：视频 `7705751318681466600`、单图 `7667380377044839153`、5 张图集
  `7720515497347274233`（其中 3 张实况）、实况作品 `7656069328463403953`，日志均出现
  `分享面板绑定作品 id=<对应作品>`，保存结果与该作品一致
- 评论图片/实况仍用 `CommentActionParams.Comment` 和 `CommentImageStruct`（评论面板
  不经过 `SharePanelDialog`）；评论表情仍走预览页源 URL

## 14. 抖音 41.7.0 适配（v1.6.4）

- `SharePanelDialog`：`getSharePackage()` 改为 `LJLZ()`；配置字段 `sharePanelConfig`
  改为 `b`，`SharePackage` 位于 `b.LIZIZ`。保留旧方法与字段回退。
- `ShareUtilImpl` 静态入口：`LJJJJZI()` 改为 `LJLIIL()`。
- 评论参数：`CommentActionParams` 不存在，改为 `X.0cXh`，字段 `LJIIIIZZ` 类型为
  `Comment`；保留旧类兼容，并从 `SaveImageActionItem` 构造参数动态推导评论参数类。
- `Video` 字段被混淆：`play_addr` → `a`、`play_addr_265` → `b`、`play_addr_h264` → `d`、
  `play_addr_lowbr` → `O`、`download_addr` → `v`。改为按 Gson `@SerializedName`
  注解定位字段，优先标准 H.264/H.265 播放流，bvc2 只作最后兜底。
  - 修复前 41.7.0 日志：`播放流=0`，保存文件内部 codec 为 `bvc2`，普通播放器不可读。
  - 修复后实测：`7719862679746410746` 输出 `hvc1`，`7721361724745739257` 输出 `avc1`。
- DexKit 2.3.1 自定位：首次启动扫描 `SharePanelDialog` 中返回 `SharePackage` 的无参方法和
  `ShareUtilImpl` 中返回 `IShareUtilService` 的静态入口；结果按目标 versionCode 缓存在目标
  进程 SharedPreferences `dou_plus_dex_locator`。扫描期间显示「Dou+ 首次适配」进度弹窗，
  完成/失败自动关闭；失败回退硬编码候选。LSPosed 下需显式
  `System.loadLibrary("dexkit")`。
- 动态表情：`EmojiDetailDialogNew` 的 `e.LIZ` 是 `Emoji`，动态源为
  `animateUrl`（`@SerializedName("animate_url")`）；旧 Fresco 源无法获取时改从该模型取源。
  动态 HEIF 用 `HeifImage/HeifFrame` 转 GIF；动态 WebP 解析 RIFF/VP8X/ANIM/ANMF，
  逐帧重建静态 WebP 后用 `BitmapFactory` 解码并编码 GIF。
  表情预览的「保存表情」按钮下方新增「保留源文件格式」开关：默认关闭（动图转 GIF、
  静图转 JPG），开启后按源格式保存 WebP/HEIF/HEIC；状态保存在目标进程
  `dou_plus_sticker_ui` SharedPreferences。
- 已实测：41.7.0 视频保存（含 H.264/H.265 播放流修复）、实况保存、动态表情源、
  GIF/WebP 保存及源格式开关；评论图片/实况面板的 41.7 参数类已接入，尚未逐项点验。

## 15. 信息流广告过滤（v1.6.5）

41.7.0 实测有两类信息流广告：

- **视频广告**：`Aweme.isAd == true`（`@SerializedName("is_ads")`），`awemeRawAd`
  字段可能为 `null`；实测 5 条广告均为 `awemeType=0` 或 `68`，`isAd=true`，`rawAd=null`。
- **直播/电商卡片广告**：`awemeType == 145`，`isAd=false`，作者和描述为空，
  `AwemeRawAdExtensions.getAwemeRawAd(aweme)` 用于读取广告模型；例如
  `id=1042191005846223139` 的分享面板只有 `audio/mp4` 流（`play_addr=0x0`），
  没有视频流，因此对它点「保存视频」会失败。

过滤实现（`AdFilterHook`）：

- Hook `FeedItemList` 的 `getItems` / `getItemsP` / `getItemsNotNull`，在列表返回前直接
  从底层 `List` 移除广告条目，这样后续直接访问 `FeedItemList.items` 字段的代码也看不到广告。
- 判定条件：`isAd == true`，或 `awemeRawAd` 字段非空，或
  `AwemeRawAdExtensions.getAwemeRawAd(aweme)` 非空，或 `awemeType == 145`。
- 设置项「过滤信息流广告」：设置页「广告」分组，默认开启；通过
  `DouSettings` → `SettingsReceiver` 广播 → `ModuleConfig.filterAds` 传入抖音进程，
  由 `AdFilterHook` 读取。关闭后恢复原始信息流。
- 仅做客户端展示过滤，广告请求仍由服务端下发；不修改服务端计数。
- `awemeType=145` 目前按广告卡片类型整体过滤，若误伤正常卡片可在设置里关闭开关。

## 16. 保存进度（v1.6.6）

- `MediaDownloader.downloadFirst` / `downloadBytesSync` 增加字节进度回调；
  `Content-Length` 未知时显示不定进度，写入 MediaStore 时按读取字节回调。
- `NotificationHelper` 的进度通知使用同一个通知 ID 更新，完成后先取消进度通知，
  再发送原来的完成/失败通知。
- `SharePanelHook.SaveProgress` 管理一次保存的进度通知：视频按字节，图集/实况按完成
  任务数聚合，表情显示下载/转 GIF 阶段。
- 分享面板保存按钮新增水平进度条：视频显示百分比，图集/实况显示已保存张数，
  表情显示当前阶段；不依赖系统通知权限。
- 评论图片/实况也接入按钮和通知进度，但成功后仍不额外发送完成通知。

## 17. 开屏广告清除（v1.6.7）

41.7.0 开屏广告流程：`SplashAdEntryServiceImpl` 负责入口判断，`SplashService` 负责状态机，
`SplashAdActivity` 负责展示；当前广告对象缓存在 `X.1NKs`（`SplashAd` + 10 秒时间窗），
`SplashService.LJJI()` 返回 `X.1NMh` 管理器的非空实例。

- 设置项「清除开屏广告」：设置页「广告」分组，默认开启；通过 `DouSettings` →
  `SettingsReceiver` → `ModuleConfig.removeSplashAd` 传入抖音进程。
- `SplashAdHook` Hook `SplashService.LJIILLIIL(Activity, boolean, boolean)`，开关开启时
  在展示入口跳过；同时 Hook `SplashAdActivity.onCreate` 作为兜底，直接 `finish()`。
- 只跳过客户端展示，不主动取消/伪造广告请求；关闭开关后恢复原有开屏流程。
- 直接启动 `SplashAdActivity` 且没有广告数据时，会因 `splashAdManager == null` 自行结束；
  该 hook 的直接拦截路径已用该场景验证，真实广告下发场景尚未遇到。
