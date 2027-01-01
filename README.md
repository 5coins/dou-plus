# Dou+ — 抖音增强工具

基于 LSPosed/Xposed 的抖音增强模块，提供无水印保存、动态表情保存、信息流广告过滤和开屏广告清除。

> 基于 [ldykxmm/dou-plus](https://github.com/ldykxmm/dou-plus) 修改，新增广告过滤与开屏广告清除功能。

## 当前版本

- **v1.6.7**
- 适配抖音 **41.7.0**（versionCode 410701）
- 环境：Android 9.0+ / LSPosed（已在 2.2.3 验证）

## 主要功能

- 分享面板一键保存无水印视频、图集和实况照片
- 评论区图片、实况和表情保存
- 动态表情自动转 GIF；可开启「保留源文件格式」保存 WebP/HEIF/HEIC
- 保存进度：按钮内百分比/张数进度条，并同步通知栏
- 信息流广告过滤与开屏广告清除，可在设置中开关

## 安装

1. 从 [Releases](https://github.com/5coins/dou-plus/releases/latest) 下载最新 APK
2. 安装后，在 LSPosed 管理器中启用 **Dou+** 并勾选 **抖音**
3. 强制停止抖音后重新打开

保存位置：视频 `Movies/<设置目录>`，图片 `Pictures/<设置目录>`。

## 文档

- [详细功能与实现](DETAILS.md)
- [抖音兼容性笔记](COMPATIBILITY.md)
- [GitHub Releases](https://github.com/5coins/dou-plus/releases)

## 免责声明

本模块仅供学习交流使用。请尊重创作者版权，勿将保存内容用于商业用途或未经授权的传播。

## License

[![License: MITNC-1.1](https://img.shields.io/badge/License-MITNC--1.1-red.svg)](https://github.com/the-shop/mitnc/blob/v1.1/LICENSE)

本项目代码采用 [MITNC-1.1](LICENSE)（MIT + No Capture License，源可用许可；NC 指 No Capture，不是 NonCommercial）。

上游 [ldykxmm/dou-plus](https://github.com/ldykxmm/dou-plus) 的原始代码按其 MIT License 声明保留原许可。
