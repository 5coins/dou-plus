# Dou+ 详细功能与实现

本文件保留完整的功能、实现、构建和兼容性细节；项目概览请看 [README.md](README.md)。

> 基于 [ldykxmm/dou-plus](https://github.com/ldykxmm/dou-plus) 修改，新增信息流广告过滤功能。

## 当前状态（v1.6.7）

适配抖音（Douyin）**41.7.0**（versionCode 410701，Android 14 / LSPosed 2.2.3 实测）。

v1.4.0 延续“删繁就简”的重构：删除了依赖 `/playwm/` 的旧 URL 策略、Aweme 全 getter Hook、
自动批量下载类 Hook，只保留可靠链路。

### 已实现

- **开屏广告清除（v1.6.7）**：设置页「广告 → 清除开屏广告」开关，默认开启。Hook
  `SplashService.LJIILLIIL(Activity, boolean, boolean)` 在展示入口跳过，并以
  `SplashAdActivity.onCreate` 兜底；只跳过展示，不主动请求广告
- **保存进度（v1.6.6）**：分享面板保存按钮内显示进度——视频按下载字节显示百分比和细进度条，
  图集/实况按已完成张数，表情显示「正在下载表情…」/「正在转换 GIF…」；系统通知栏同步显示
  进度通知，完成后自动撤掉并发送完成/失败通知。`MediaDownloader` 增加字节进度回调，
  `SharePanelHook.SaveProgress` 聚合单文件/多文件进度，按钮进度和通知互不依赖
- **信息流广告过滤（v1.6.5）**：Hook `FeedItemList` 的 `getItems` / `getItemsP` /
  `getItemsNotNull`，移除 `Aweme.isAd=true`、带 `awemeRawAd`（含
  `AwemeRawAdExtensions`）以及 `awemeType=145` 的直播电商卡片；设置页提供
  「广告 → 过滤信息流广告」开关，默认开启。广告仍由服务端下发，过滤只影响客户端展示
- **抖音 41.7.0 适配（v1.6.4）**：
  - `SharePanelDialog` 的 `getSharePackage()` 改为 `LJLZ()`，配置字段由
    `sharePanelConfig` 改为 `b`（`b.LIZIZ`）；`ShareUtilImpl` 静态入口由 `LJJJJZI()`
    改为 `LJLIIL()`
  - 评论参数类 `CommentActionParams` 已不存在，改为 `X.0cXh`（字段 `LJIIIIZZ` 为 `Comment`）；
    保留旧类兼容，并从 `SaveImageActionItem` 构造参数动态推导评论参数类
  - 视频播放流改用 `@SerializedName` 读取 41.7.0 的 `play_addr_h264` / `play_addr_265` /
    `play_addr` / `play_addr_lowbr`，优先标准 H.264/H.265，避免退回普通播放器解不了的 bvc2 档
  - 首次启动用 DexKit 按目标 versionCode 自定位分享方法并缓存到
    `dou_plus_dex_locator`；扫描时显示「Dou+ 首次适配」进度弹窗，完成后自动关闭
- **作品对象捕获（v1.6.3）**：分享面板保存改为优先从当前打开的 `SharePanelDialog`
  的 `SharePackage` 取作品，修复视频/图集/实况保存串到预加载作品的问题；评论仍走
  `CommentActionParams`
- **启动注入提示（v1.6.2 起）**：抖音主进程的 Hook 全部加载成功后显示一次 Toast，
  内容为模块当前版本（当前「Dou+ v1.6.7 已注入成功」）；只在主进程、加载无失败时显示
- **api-play ratio 升级（v1.4.1）**：当画质档位分辨率高于播放流（如只有 576p 播放流、720p 仅在 bvc2 档位）时，
  对去 watermark 的 api-play 地址把 `ratio` 改为 `720p`，服务端会返回 **720×1280 H.264 无水印**流
  （实测签名不校验 ratio；1080p 请求会被回退到 540p，所以只升 720p）
- **分享面板保存按钮（v1.6.0）**：在抖音分享弹窗注入保存按钮，自绘矢量下载图标 + 双行文案；
  视频显示「保存无水印视频」、单图「保存原图」、多图「保存全部 N 张原图」、实况「保存实况照片」；
  中性色圆角容器，保存中显示进度、完成后保持绿色「已保存 ✓」、失败可重试
  - v1.6.1：按钮文字色改为从分享面板自身的原生 TextView 取样，修复「分享给」等弹窗
    Context 主题反色导致的白字白底；首次点击解析不到刚打开的作品媒体时自动重试
- **评论区媒体保存（v1.6.1）**：
  - 评论图片/实况：有原生保存行时替换为「保存评论图片/保存评论实况」；没有原生保存行的长按菜单
    （如「分享评论给」）则在菜单动作行里插入自己的按钮；下载查看器原图后**默认转 JPG（q95，
    分辨率不变）**、无水印；保存过程中按钮和通知栏显示进度；成功不额外弹 Toast/通知，只把按钮变绿
  - 评论实况图：Hook 评论长按保存菜单，捕获当前 `CommentActionParams.Comment`，按图片资源 ID
    匹配 `CommentImageStruct.liveVideo.url_list`，同时保存当前评论的 JPG 和 `_live.mp4`
  - 评论表情：表情预览页注入「保存表情」；从 `EmojiDetailDialogNew` 的 `e.LIZ.animateUrl`
    取源（失败再回退旧 Fresco URL）；GIF 源保存 `.gif`，动态 HEIF 用
    `HeifImage/HeifFrame` 转 GIF，动态 WebP 解析 ANMF 逐帧转 GIF；静态表情（HEIC/WebP 等）
    转 JPG q95；原图或转换失败才回退当前帧 JPG
  - 表情预览的「保存表情」下方有「保留源文件格式」开关：默认关闭（动态转 GIF、静态转 JPG），
    开启后按源格式保存 WebP/HEIF/HEIC；开关状态在抖音进程内持久化
- **无水印视频**：
  - 画质优先：读取播放流（38.7.0 的 `_playAddr` / `_h264PlayAddr` / `_playAddrH265`，
    41.7.0 的 `@SerializedName("play_addr")` / `play_addr_h264` / `play_addr_265`），
    按分辨率从高到低选（同分辨率按 URL 的 `br` 码率降序，再按编码优先级）；bvc2 档只作最后兜底
  - 38.7.0 实测：`_playAddr` 可达 **1080×1920 HEVC(hvc1) + AAC 音轨**，无水印；`_h264PlayAddr` 只有 576×1024
  - 兜底：`downloadAddr` 去 `watermark` 参数（实测 540p 无水印）、`bitRate` 档位（720p bvc2，普通播放器可能不支持）只在前面都失败时使用
- **图集**：
  - **vvic 原图（画质与客户端一致）**：`urlList` 里的 `~tplv-...-origin.image`
    （HEIF + VVC）用抖音自带的 `com.bytedance.fresco.nativeheif.Heif.toRgba` 解码，
    得到原始分辨率 Bitmap 后**统一保存为 JPG（q95）**
    - 38.7.0 实测：1920×2592 原图保持该分辨率，无水印（q80 JPEG 只有 1692×2284）
    - 该入口来自抖音自己的 `libttheif_dec.so`，模块不额外打包 VVC 解码器；类不存在时自动回退
  - **标准图回退**：`watermarkFreeDownloadUrlList` → `urlList` 中非 `-water` 的标准图片
    （jpeg/jpg/webp/png，跳过 `.image` vvic）→ `downloadUrlList`（模板带 `-water`，最后兜底）
  - 标准图若不是 JPEG（HEIC/WebP/PNG 等），解码后转成 **JPG（q95，分辨率不变）** 再落盘；
    所有静态图片（含评论区图片）默认都是 `.jpg`
- **实况照片**：`ImageUrlStruct.video` 非空时，额外保存 `.mp4`；已在真实实况作品上回归
- **设置（v1.4.0 起已接入）**：
  - 保存目录（单层目录名，非法字符自动替换；默认 `Dou+`）
  - 下载质量：最高 / 中等(≤720p) / 省流量(≤540p)，按视频短边限制
  - 实况照片同时保存视频开关
  - **过滤信息流广告（v1.6.5）**：设置页「广告」分组提供开关，默认开启；关闭后恢复原始信息流
  - 保存提示 Toast / 保存完成（或失败）通知
  - 跨进程读取：抖音进程通过**显式有序广播**同步读取模块设置
    （Android 11+ 的包可见性会拦截 ContentProvider，`forceQueryable` 实测也无效）
  - **设置页 Material 3（v1.5.0）**：Material 3 DayNight + Android 12+ 动态取色（Material You），
    卡片分组、MaterialSwitch、Material 输入框/单选对话框；旧 PreferenceFragment 已移除
- 保存位置：`Movies/<设置目录>`、`Pictures/<设置目录>`（Android 10+ 走 MediaStore）

### 兼容性要点（抖音 41.7.0 实测，38.7.0 保留兼容）

- 41.7.0 的 `Video` 字段被混淆为 `a`/`b`/`d`/`O` 等；按 38.7.0 的字段名读取会得到
  `播放流=0` 并退回 bvc2 档，必须按 `@SerializedName("play_addr_h264")` 等注解定位
- 播放地址已不含 `/playwm/`；`downloadAddr` 的无 watermark 参数 CDN 地址仍是带水印版本，
  必须用“api-play 去 watermark 参数”的地址或播放流，详见 [COMPATIBILITY.md](COMPATIBILITY.md)
- `Aweme`：`getAid()` / `getVideo()` / `getAwemeType()` 可用；`images` 是 public 字段（旧版 `getImages()` 已没有）
- 实况/图片模型 `ImageModel` 已删除，当前是 `com.ss.ugc.aweme.ImageUrlStruct`
  （含 `watermarkFreeDownloadUrlList`、`video`、`livePhotoType`）
- 38.7.0 的 `Video` 字段：`_playAddr`、`_h264PlayAddr`、`_playAddrH265`、`downloadAddr`、`_dashVideoInfo`、`bitRate`

### 暂未实现 / 待重做

- 下载弹窗 Hook、分享 Intent 拦截、自动保存（旧实现已移除，待按新模型重写）
- 1080p bvc2 档位且播放流只有 720p 时暂未升级（ratio=1080p 回退风险）

## 系统要求

- Android 9.0+（API 28）
- LSPosed（推荐 1.8+；本项目在 2.2.3 验证）
- 抖音正式版（`com.ss.android.ugc.aweme`），已验证 41.7.0（versionCode 410701）

## 安装

1. 从 Releases 或自行构建获取 APK
2. 安装 APK（允许未知来源）
3. LSPosed 管理器 → 模块 → 启用 **Dou+** → 作用域勾选 **抖音**
4. 强制停止抖音后打开（**不要**把抖音加入 Magisk denylist，否则 Zygisk 不会注入 LSPosed）

## 构建

需要 JDK 17、Android SDK 34：

```bash
./gradlew assembleDebug
```

Release（当前用 debug 签名，便于直接安装；正式分发请替换 keystore）：

```bash
./gradlew assembleRelease
```

ARM64 主机（如手机上的 proot Ubuntu）若 SDK 自带 aapt2 为 x86_64，可覆盖为本机 aapt2：

```bash
./gradlew assembleDebug -Pandroid.aapt2FromMavenOverride=/usr/bin/aapt2
```

## 项目结构

```
app/src/main/java/com/xposed/douyinhelper/
├── MainHook.kt                  # 模块入口（只挂 FeedHook / SharePanelHook）
├── DouPlusApp.kt                # Application（Android 12+ 动态取色）
├── hook/
│   ├── BaseHook.kt              # Hook 基础接口
│   ├── FeedHook.kt              # 记录当前 Aweme（getAid/getVideo/getAwemeType）
│   └── SharePanelHook.kt        # 分享面板注入「保存到相册」
├── ui/
│   ├── SettingsActivity.kt      # Material 3 设置页面
│   └── DouSettings.kt           # 设置管理
├── provider/
│   └── SettingsReceiver.kt      # 给抖音进程回传设置（显式有序广播）
└── util/
    ├── MediaResolver.kt         # 从 Aweme 解析无水印视频/图集/实况 URL
    ├── MediaDownloader.kt       # 多候选回退下载 + MediaStore 保存
    ├── VvicDecoder.kt           # 反射调用抖音 Heif 解码器解 vvic 原图
    ├── MediaCache.kt            # 当前 Aweme 缓存
    ├── ModuleSettings.kt        # 跨进程读取模块设置（带 1.5s 缓存）
    ├── UrlParser.kt             # URL 处理
    ├── ClassFinder.kt           # 类查找工具
    ├── HookUtils.kt             # Hook 工具
    ├── ContextHelper.kt         # Context 获取
    └── NotificationHelper.kt    # 保存完成/失败通知
```

## 免责声明

本模块仅供学习交流使用。请尊重创作者版权，勿将保存内容用于商业用途或未经授权的传播。

## License

[MITNC-1.0](LICENSE)；上游 [ldykxmm/dou-plus](https://github.com/ldykxmm/dou-plus) 的原始代码保留其 MIT License。
