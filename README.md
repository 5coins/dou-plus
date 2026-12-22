# Dou+ — 抖音增强工具

基于 LSPosed/Xposed 框架的 Android 模块，为抖音提供无水印保存和增强功能。

## 当前状态（v1.6.0）

适配抖音 **38.7.0**（Android 14 / LSPosed 2.2.3 实测）。

v1.4.0 延续“删繁就简”的重构：删除了依赖 `/playwm/` 的旧 URL 策略、Aweme 全 getter Hook、
自动批量下载类 Hook，只保留可靠链路。

### 已实现

- **api-play ratio 升级（v1.4.1）**：当画质档位分辨率高于播放流（如只有 576p 播放流、720p 仅在 bvc2 档位）时，
  对去 watermark 的 api-play 地址把 `ratio` 改为 `720p`，服务端会返回 **720×1280 H.264 无水印**流
  （实测签名不校验 ratio；1080p 请求会被回退到 540p，所以只升 720p）
- **分享面板保存按钮（v1.6.0）**：在抖音分享弹窗注入保存按钮，自绘矢量下载图标 + 双行文案；
  视频显示「保存无水印视频」、单图「保存原图」、多图「保存全部 N 张原图」、实况「保存实况照片」；
  中性色圆角容器（取主题文字色低透明度，不抢抖音强调色），保存中显示进度、完成后「已保存 ✓」、失败可重试
- **无水印视频**：
  - 画质优先：读取 `_playAddr` / `_playAddrH265` / `_h264PlayAddr` 等播放流的 `width`/`height`，
    按分辨率从高到低选（同分辨率按 URL 的 `br` 码率降序，再按编码优先级）
  - 38.7.0 实测：`_playAddr` 可达 **1080×1920 HEVC(hvc1) + AAC 音轨**，无水印；`_h264PlayAddr` 只有 576×1024
  - 兜底：`downloadAddr` 去 `watermark` 参数（实测 540p 无水印）、`bitRate` 档位（720p bvc2，普通播放器可能不支持）只在前面都失败时使用
- **图集**：
  - **vvic 原图（画质与客户端一致）**：`urlList` 里的 `~tplv-...-origin.image`
    （HEIF + VVC）用抖音自带的 `com.bytedance.fresco.nativeheif.Heif.toRgba` 解码，
    得到原始分辨率 Bitmap 后以无损 WebP（API 30+）/PNG 保存
    - 38.7.0 实测：1920×2592 原图 → 无损 WebP 3.2MB，无水印（q80 JPEG 只有 1692×2284）
    - 该入口来自抖音自己的 `libttheif_dec.so`，模块不额外打包 VVC 解码器；类不存在时自动回退
  - **标准图回退**：`watermarkFreeDownloadUrlList` → `urlList` 中非 `-water` 的标准图片
    （jpeg/jpg/webp/png，跳过 `.image` vvic）→ `downloadUrlList`（模板带 `-water`，最后兜底）
  - 扩展名按 HTTP `Content-Type` 修正（vvic/WebP/JPEG 都能正确落盘）
- **实况照片**：`ImageUrlStruct.video` 非空时，额外保存 `.mp4`
- **设置（v1.4.0 起已接入）**：
  - 保存目录（单层目录名，非法字符自动替换；默认 `Dou+`）
  - 下载质量：最高 / 中等(≤720p) / 省流量(≤540p)，按视频短边限制
  - 实况照片同时保存视频开关
  - 保存提示 Toast / 保存完成（或失败）通知
  - 跨进程读取：抖音进程通过**显式有序广播**同步读取模块设置
    （Android 11+ 的包可见性会拦截 ContentProvider，`forceQueryable` 实测也无效）
  - **设置页 Material 3（v1.5.0）**：Material 3 DayNight + Android 12+ 动态取色（Material You），
    卡片分组、MaterialSwitch、Material 输入框/单选对话框；旧 PreferenceFragment 已移除
- 保存位置：`Movies/<设置目录>`、`Pictures/<设置目录>`（Android 10+ 走 MediaStore）

### 兼容性要点（抖音 38.7.0 实测）

- 播放地址已不含 `/playwm/`；`downloadAddr` 的无 watermark 参数 CDN 地址仍是带水印版本，
  必须用“api-play 去 watermark 参数”的地址或播放流，详见 [COMPATIBILITY.md](COMPATIBILITY.md)
- `Aweme`：`getAid()` / `getVideo()` / `getAwemeType()` 可用；`images` 是 public 字段（旧版 `getImages()` 已没有）
- 实况/图片模型 `ImageModel` 已删除，当前是 `com.ss.ugc.aweme.ImageUrlStruct`
  （含 `watermarkFreeDownloadUrlList`、`video`、`livePhotoType`）
- `Video` 字段：`_playAddr`、`_h264PlayAddr`、`_playAddrH265`、`downloadAddr`、`_dashVideoInfo`、`bitRate`

### 暂未实现 / 待重做

- 评论区媒体保存、下载弹窗 Hook、分享 Intent 拦截、自动保存（旧实现已移除，待按新模型重写）
- 通知目前只在保存完成/失败时发，没有进度通知
- 实况照片（`ImageUrlStruct.video`）尚未在真实实况作品上回归
- 1080p bvc2 档位且播放流只有 720p 时暂未升级（ratio=1080p 回退风险）

## 系统要求

- Android 9.0+（API 28）
- LSPosed（推荐 1.8+；本项目在 2.2.3 验证）
- 抖音正式版（`com.ss.android.ugc.aweme`），已验证 38.7.0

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

MIT License
