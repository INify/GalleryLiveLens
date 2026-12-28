# Gallery Live Lens（相册实况识图）

[English](README.md) | **简体中文**

> 为小米 HyperOS 相册（`com.miui.gallery`）带来本地离线的 iOS 风格 **实况文本（Live Text）** 与 **二维码长按预览（QR Peek & Pop）** — 打包为 **KernelSU / Magisk / APatch 一体化模块**，无需 Xposed / LSPosed。

> [!NOTE]
> **AI 生成代码说明 & 欢迎社区审查**
> 本项目的全部代码均由大语言模型在人工引导、产品设计与真机实测下生成。由于本模块以 **Root 权限**运行并会读取本地相册信息，**强烈建议你在刷入或使用前独立审查源代码**。非常欢迎任何开发者进行人工审查、安全审计、提交 Issue 或 Pull Request 来一起改进！

## 效果演示

| 无感浮标触发 | 聚光灯高亮 & QR 聚焦 | Wi-Fi 二维码毛玻璃菜单 |
| :---: | :---: | :---: |
| <img src="docs/screenshots/01_live_button.png" width="240" alt="实况文本浮标"/> | <img src="docs/screenshots/02_spotlight_wifi.png" width="240" alt="聚光灯高亮与 QR 四角聚焦"/> | <img src="docs/screenshots/03_qr_peek_wifi.png" width="240" alt="Wi-Fi 二维码 Peek & Pop 菜单"/> |

| 拖拽选字 & 智能动作栏 | 倾斜文字识别 | HyperOS 风格设置页 |
| :---: | :---: | :---: |
| <img src="docs/screenshots/04_text_selection.png" width="240" alt="直接选字与动作栏"/> | <img src="docs/screenshots/05_tilted_ocr.png" width="240" alt="倾斜文字识别"/> | <img src="docs/screenshots/06_settings.png" width="240" alt="HyperOS 风格设置界面"/> |

## 核心特性

- **一体化 Root 模块**：在 **KernelSU / KernelSU Next / Magisk / APatch** 中刷入单个 `.zip` 并重启即可。自动安装应用并配置悬浮窗/存储等常规权限，仅在打开小米相册看图时自动唤醒，退出即休眠（**近乎零空闲耗电**，无需 Xposed，无需无障碍服务）。
- **100% 本地离线识别**：内置 **PP-OCRv6 Small**（支持 50 种语言）文字识别与 **ML Kit** 二维码/条码识别，全程纯本地运行，应用本身**未声明任何联网权限**。
- **直接扫描原图**：直接读取当前浏览的原图，避免误扫相册工具栏或系统状态栏；遇到双指放大或暂停视频时自动无缝适配，并在分享界面与照片/视频编辑界面自动保持不启动。
- **iOS 风格交互与动效**：
  - **实况文本**：点击右下角按钮高亮全图文字与二维码，或在照片上直接长按任意词语拖拽蓝点选字、复制、打开链接、拨号或分享；单点、滑动切图与双指缩放完全保留相册原生手感。
  - **支持倾斜排版**：书页、快递单、手账等倾斜角度的文字也能贴合高亮与选中。
  - **二维码 Peek & Pop**：长按照片中的二维码弹出毛玻璃快捷菜单（支持直连 Wi-Fi、复制密码、打开链接、分享等），支持丝滑侧滑退出。
- **HyperOS 风格设置页**：自适应深浅色界面、内置 Root 授权状态检测，支持 `跟随系统` / `English` / `中文` 实时切换，也可在 KernelSU 管理器中点击 **Action（操作）** 直接打开。

## 工作原理

- **内核事件按需唤醒**：开机后 `service.sh` 通过轻量级内核 `inotifyd` 监听小米相册的 `debug_log` 目录（平时在内核态阻塞休眠，无轮询空转）。仅当小米相册位于前台时才拉起悬浮识图服务，退出相册后自动销毁。
- **为什么应用需要 Root 权限**：模块刷入脚本会自动授予悬浮窗、存储、通知与省电白名单等常规权限，而 **Root（`su`）权限需由你在管理器中手动批准**。应用仅在**小米相册处于前台期间**以只读方式调用 `su`，用于读取当前相册窗口/原图路径、截取放大视图或暂停视频时的兜底画面，以及通过 `getevent` 被动监听触摸屏长按手势（在不劫持相册原生滑动/缩放的前提下触发选字与二维码预览；离开相册立即停止）。
- **隐私边界**：`AndroidManifest.xml` 中**无 `INTERNET` 权限**，无遥测、不上传图片，也不会修改你的任何相册文件。
- **官方发布签名指纹（SHA-256）**：`f2f609b540891128724f2fa174299819672481d4b60f00a0be5e0e8b5feb6aa3`（`CN=INify, O=GalleryLiveLens`）

## 运行要求与实测环境

- 已 Root 的小米 / POCO / Redmi 设备（`arm64-v8a`）
- **实测系统**：**HyperOS 4.0 / Android 17** + 小米相册（`com.miui.gallery`）
- **APK 最低版本（`minSdk`）**：Android 12（API 31）— **HyperOS 1–3 暂未实测**
- **Root 方案**：**KernelSU / KernelSU Next**、**Magisk** 或 **APatch**

| 组件 | 实测版本 |
| :--- | :--- |
| **机型** | POCO F8 Ultra（`myron`，欧版 EEA） |
| **系统** | Xiaomi HyperOS `OS4.0.1.0.XPMEUXM` |
| **Android** | Android 17（API 37） |
| **小米相册** | `com.miui.gallery` `5.4.3.14-1211-global`（`versionCode: 5040314`） |
| **Root 方案** | KernelSU Next（`ksud 3.0.0`，uapi 6） |

## 安装方法

### 方式一：刷入一体化模块（推荐）

1. 前往 [Releases](https://github.com/INify/GalleryLiveLens/releases) 下载 `GalleryLiveLens-vX.Y.Z-ksu.zip`。
2. 在 **KernelSU 管理器**（或 Magisk / APatch）中刷入该模块包。
3. 重启手机。
4. 打开 **KernelSU / Magisk / APatch 管理器** → **超级用户（Superuser）**，为 **相册实况识图（`io.github.inify.gallerylivelens`）** 开启 Root 授权。
5. 打开小米相册任意包含文字或二维码的照片，即可自动使用实况文本与二维码识图。

### 方式二：从源码编译

需要 **JDK 17** 与 Android SDK（API 35）：

```bash
./gradlew assembleRelease
chmod +x scripts/build_ksu_module.sh
./scripts/build_ksu_module.sh v1.0.0
```

打包产物位于 `dist/GalleryLiveLens-v1.0.0-ksu.zip`。

## 卸载说明

在 **KernelSU / Magisk / APatch 管理器** 中卸载 **Gallery Live Lens** 并重启即可 — 模块卸载脚本会自动停止后台 `inotifyd` 监听进程、清理临时状态文件，并一并卸载配套应用（`io.github.inify.gallerylivelens`）。

## 故障排查

- **打开相册照片没有任何反应**：打开 **相册实况识图**（或在 KernelSU 管理器中点击 **Action**），检查顶部 Root 状态是否为绿色。若提示 **需要 Root 权限**，请在 Root 管理器的超级用户列表中为 `io.github.inify.gallerylivelens` 授权。
- **反馈机型/系统兼容问题（如 HyperOS 1–3 或国行版）**：提交 Issue 时请附上你的 HyperOS / Android / 小米相册版本号，以及 `su -c "ls -ld /data/user/0/com.miui.gallery/files/debug_log"` 的输出结果。

## 致谢与第三方许可

- [PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR)（Apache-2.0）— PP-OCRv6 Small 模型
- [ONNX Runtime](https://github.com/microsoft/onnxruntime)（MIT）— 端侧推理引擎
- [Google ML Kit Barcode Scanning](https://developers.google.com/ml-kit/vision/barcode-scanning) — 离线二维码与条码识别

完整第三方组件许可说明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## 支持项目

如果这个小工具对你有帮助，欢迎请我喝杯咖啡！

[![Buy Me A Coffee](https://img.shields.io/badge/Buy%20Me%20a%20Coffee-FFDD00?style=for-the-badge&logo=buy-me-a-coffee&logoColor=black)](https://buymeacoffee.com/inify)

## 开源协议

[MIT](LICENSE)
