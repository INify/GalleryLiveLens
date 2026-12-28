package io.github.inify.gallerylivelens.i18n

import android.content.Context
import io.github.inify.gallerylivelens.service.LiveLensService
import java.util.Locale

object AppStrings {
    const val KEY_LANGUAGE = "app_language"
    const val LANG_AUTO = "auto"
    const val LANG_EN = "en"
    const val LANG_ZH = "zh"

    fun getLanguagePref(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(LiveLensService.PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LANGUAGE, LANG_AUTO) ?: LANG_AUTO
    }

    fun setLanguagePref(ctx: Context, lang: String) {
        val prefs = ctx.getSharedPreferences(LiveLensService.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_LANGUAGE, lang).apply()
    }

    fun isChinese(ctx: Context): Boolean {
        return when (getLanguagePref(ctx)) {
            LANG_ZH -> true
            LANG_EN -> false
            else -> {
                val sysLocale = ctx.resources.configuration.locales.let {
                    if (!it.isEmpty) it[0] else Locale.getDefault()
                }
                sysLocale?.language?.startsWith("zh", ignoreCase = true) == true
            }
        }
    }

    data class Strings(
        // MainActivity
        val appTitle: String,
        val appSubtitle: String,
        val statusNoOverlay: String,
        val statusNoRoot: String,
        val statusRunning: String,
        val statusStopped: String,
        val btnGrantOverlay: String,
        val btnRetryRoot: String,
        val btnStopService: String,
        val btnStartService: String,
        val toggleQrTitle: String,
        val toggleQrDesc: String,
        val toggleOcrTitle: String,
        val toggleOcrDesc: String,
        val toggleBtnTitle: String,
        val toggleBtnDesc: String,
        val langCardTitle: String,
        val langCardDesc: String,
        val langAuto: String,
        val langEn: String,
        val langZh: String,
        val sectionFeatures: String,
        val sectionGeneral: String,
        val batteryRowTitle: String,
        val batteryRowDesc: String,
        val footerNote: String,
        val statusBadgeRunning: String,
        val statusBadgeStopped: String,
        val statusBadgePerm: String,
        val statusBadgeNoRoot: String,

        // QR Context Menu
        val openInBrowser: String,
        val copyLink: String,
        val shareEllipsis: String,
        val joinWifiFmt: (String) -> String,
        val copyPassword: String,
        val callPhone: String,
        val copyNumber: String,
        val sendEmail: String,
        val copyEmail: String,
        val copyContent: String,
        val searchInBrowser: String,

        // Selection Bar
        val openLink: String,
        val dial: String,
        val copy: String,
        val selectAll: String,
        val share: String,
        val selectMode: String,
        val copySelectedFmt: (Int) -> String,
        val copyAll: String,
        val done: String,
        val scanning: String,

        // Toasts & Notification
        val copiedText: String,
        val copiedLink: String,
        val copiedWifiPass: String,
        val copiedPass: String,
        val copiedNumber: String,
        val copiedEmail: String,
        val copiedQr: String,
        val shareTitle: String,
        val notifChannelName: String,
        val notifTitle: String,
        val notifText: String
    )

    private val EN = Strings(
        appTitle = "Gallery Live Lens",
        appSubtitle = "HyperOS 4.0 Xiaomi Gallery · Offline PP-OCRv6 Small & QR Peek",
        statusNoOverlay = "Overlay permission required",
        statusNoRoot = "Grant Superuser (Root) access in KernelSU / Magisk Manager",
        statusRunning = "Open any photo in Xiaomi Gallery",
        statusStopped = "Standby · Auto-wakes via KernelSU / Magisk module",
        btnGrantOverlay = "Grant",
        btnRetryRoot = "Retry",
        btnStopService = "Stop",
        btnStartService = "Start",
        toggleQrTitle = "QR & Barcode Recognition",
        toggleQrDesc = "Touch and hold any QR code on a photo for a blurred HyperOS context menu",
        toggleOcrTitle = "Live Text (Hold to Select)",
        toggleOcrDesc = "Touch and hold any word on a photo or paused video to select, drag grab points, copy, or share. Single tap passes through",
        toggleBtnTitle = "Show Live Text Button",
        toggleBtnDesc = "Show a subtle floating Live Text button in the bottom-right corner to highlight all text or drag-select",
        langCardTitle = "Language",
        langCardDesc = "Applies to app settings, QR context menu, and Live Text action bar",
        langAuto = "Auto",
        langEn = "English",
        langZh = "中文",
        sectionFeatures = "LIVE LENS FEATURES",
        sectionGeneral = "GENERAL",
        batteryRowTitle = "Background Keep-Alive",
        batteryRowDesc = "Open App Info to set Battery to No restrictions",
        footerNote = "Active only in Xiaomi Gallery · 100% Offline",
        statusBadgeRunning = "Running",
        statusBadgeStopped = "Standby",
        statusBadgePerm = "Permission Needed",
        statusBadgeNoRoot = "Root Required",

        openInBrowser = "Open in Browser",
        copyLink = "Copy Link",
        shareEllipsis = "Share...",
        joinWifiFmt = { ssid -> "Join $ssid" },
        copyPassword = "Copy Password",
        callPhone = "Call",
        copyNumber = "Copy Number",
        sendEmail = "Send Email",
        copyEmail = "Copy Email",
        copyContent = "Copy",
        searchInBrowser = "Search Web",

        openLink = "Open",
        dial = "Call",
        copy = "Copy",
        selectAll = "Select All",
        share = "Share",
        selectMode = "Select",
        copySelectedFmt = { n -> "Copy ($n)" },
        copyAll = "Copy All",
        done = "Done",
        scanning = "Scanning…",

        copiedText = "Copied",
        copiedLink = "Link copied",
        copiedWifiPass = "Wi-Fi password copied",
        copiedPass = "Password copied",
        copiedNumber = "Number copied",
        copiedEmail = "Email copied",
        copiedQr = "QR content copied",
        shareTitle = "Share",
        notifChannelName = "Gallery Live Lens",
        notifTitle = "Gallery Live Lens Ready",
        notifText = "Active only when viewing photos in Xiaomi Gallery"
    )

    private val ZH = Strings(
        appTitle = "相册实况识图",
        appSubtitle = "HyperOS 4.0 小米相册 · 本地离线 PP-OCRv6 Small 与二维码长按识图",
        statusNoOverlay = "需要授予悬浮窗权限",
        statusNoRoot = "请在 KernelSU / Magisk 管理器中为本应用开启 Root 权限",
        statusRunning = "打开小米相册任意照片或暂停视频即可使用",
        statusStopped = "待机中 · 由 KernelSU / Magisk 模块无感自启",
        btnGrantOverlay = "去授权",
        btnRetryRoot = "重试",
        btnStopService = "停止",
        btnStartService = "启动",
        toggleQrTitle = "自动识别 QR 码 / 条码",
        toggleQrDesc = "长按照片上的二维码弹出背景模糊与快捷操作菜单",
        toggleOcrTitle = "实况文本（长按选字）",
        toggleOcrDesc = "在照片或暂停的视频上长按任意词语即可选中，拖拽两端蓝点自由调整选区并复制或分享；单点与滑动缩放 100% 原生穿透",
        toggleBtnTitle = "显示右下角实况文本图标",
        toggleBtnDesc = "检测到内容时在右下角显示悬浮实况文本按钮，点击可高亮全图文字、手指滑选或复制全部",
        langCardTitle = "语言设置 / Language",
        langCardDesc = "控制应用界面、QR 码弹出菜单与实况文本操作栏的显示语言",
        langAuto = "跟随系统",
        langEn = "English",
        langZh = "中文",
        sectionFeatures = "识图功能",
        sectionGeneral = "通用设置",
        batteryRowTitle = "后台保活与省电策略",
        batteryRowDesc = "跳转应用详情，建议将省电策略设为「无限制」",
        footerNote = "仅在小米相册看图页激活 · 100% 本地离线运行",
        statusBadgeRunning = "运行中",
        statusBadgeStopped = "待机中",
        statusBadgePerm = "需授权限",
        statusBadgeNoRoot = "需要 Root 权限",

        openInBrowser = "在浏览器中打开",
        copyLink = "复制链接",
        shareEllipsis = "分享...",
        joinWifiFmt = { ssid -> "连接 $ssid" },
        copyPassword = "复制密码",
        callPhone = "拨打电话",
        copyNumber = "复制号码",
        sendEmail = "发送邮件",
        copyEmail = "复制邮箱",
        copyContent = "复制内容",
        searchInBrowser = "在浏览器中搜索",

        openLink = "打开链接",
        dial = "拨号",
        copy = "复制",
        selectAll = "全选",
        share = "分享",
        selectMode = "选字",
        copySelectedFmt = { n -> "复制选中 ($n)" },
        copyAll = "复制全部",
        done = "完成",
        scanning = "识别中…",

        copiedText = "已复制文字",
        copiedLink = "已复制链接",
        copiedWifiPass = "已复制 Wi-Fi 密码",
        copiedPass = "已复制密码",
        copiedNumber = "已复制号码",
        copiedEmail = "已复制邮箱",
        copiedQr = "已复制二维码内容",
        shareTitle = "分享",
        notifChannelName = "相册实况识图",
        notifTitle = "相册实况识图已就绪",
        notifText = "仅在小米相册看图时自动识别 QR 码与文字"
    )

    fun of(ctx: Context): Strings = if (isChinese(ctx)) ZH else EN
}
