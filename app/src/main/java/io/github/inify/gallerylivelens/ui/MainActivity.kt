package io.github.inify.gallerylivelens.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import io.github.inify.gallerylivelens.i18n.AppStrings
import io.github.inify.gallerylivelens.root.RootHelper
import io.github.inify.gallerylivelens.service.LiveLensOverlayService
import io.github.inify.gallerylivelens.service.LiveLensService

class MainActivity : AppCompatActivity() {

    private var dp = 3f
    private lateinit var pal: HyperOsPalette
    @Volatile private var hasRootAccess: Boolean? = null

    // Dynamic text views for live language switching
    private lateinit var titleTv: TextView
    private lateinit var subtitleTv: TextView
    private lateinit var statusDot: View
    private lateinit var statusBadgeTv: TextView
    private lateinit var statusDescTv: TextView
    private lateinit var serviceActionBtn: TextView

    private lateinit var secFeaturesTv: TextView
    private lateinit var qrTitleTv: TextView
    private lateinit var qrDescTv: TextView
    private lateinit var ocrTitleTv: TextView
    private lateinit var ocrDescTv: TextView
    private lateinit var btnTitleTv: TextView
    private lateinit var btnDescTv: TextView

    private lateinit var secGeneralTv: TextView
    private lateinit var langTitleTv: TextView
    private lateinit var langDescTv: TextView
    private val langButtons = mutableMapOf<String, TextView>()
    private lateinit var batteryTitleTv: TextView
    private lateinit var batteryDescTv: TextView
    private lateinit var footerTv: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dp = resources.displayMetrics.density
        pal = HyperOsTheme.palette(this)

        // Edge-to-edge immersive system bars matching HyperOS Settings
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !pal.isDark
            isAppearanceLightNavigationBars = !pal.isDark
        }

        val prefs = getSharedPreferences(LiveLensService.PREFS_NAME, MODE_PRIVATE)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(pal.background)
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_ALWAYS
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val side = (16 * dp).toInt()
            setPadding(side, (20 * dp).toInt(), side, (32 * dp).toInt())
        }

        // Apply real status bar & gesture navigation insets
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val side = (16 * dp).toInt()
            root.setPadding(
                side,
                sys.top + (18 * dp).toInt(),
                side,
                sys.bottom + (28 * dp).toInt()
            )
            insets
        }

        // 1. HyperOS Large Title Header
        val headerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((6 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt(), (18 * dp).toInt())
        }
        titleTv = TextView(this).apply {
            textSize = 30f
            setTextColor(pal.onSurface)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = -0.02f
        }
        subtitleTv = TextView(this).apply {
            textSize = 13.5f
            setTextColor(pal.onSurfaceSecondary)
            setLineSpacing(2.5f * dp, 1f)
            setPadding(0, (6 * dp).toInt(), 0, 0)
        }
        headerBox.addView(titleTv)
        headerBox.addView(subtitleTv)
        root.addView(headerBox)

        // 2. Hero Service Status Card
        root.addView(buildServiceStatusCard())

        // 3. Section: Features (Grouped HyperOS Squircle Card)
        secFeaturesTv = buildSectionHeader()
        root.addView(secFeaturesTv)

        val featuresCard = buildHyperCard()
        val (qrT, qrD) = addMiuiToggleRow(featuresCard, prefs, LiveLensService.KEY_AUTO_QR, true)
        qrTitleTv = qrT; qrDescTv = qrD
        featuresCard.addView(buildHairlineDivider())

        val (ocrT, ocrD) = addMiuiToggleRow(featuresCard, prefs, LiveLensService.KEY_DIRECT_TAP_OCR, true)
        ocrTitleTv = ocrT; ocrDescTv = ocrD
        featuresCard.addView(buildHairlineDivider())

        val (btnT, btnD) = addMiuiToggleRow(featuresCard, prefs, LiveLensService.KEY_SHOW_LIVETEXT_BTN, true)
        btnTitleTv = btnT; btnDescTv = btnD
        root.addView(featuresCard)

        // 4. Section: General (Language + Battery Keep-Alive)
        secGeneralTv = buildSectionHeader()
        root.addView(secGeneralTv)

        val generalCard = buildHyperCard()
        generalCard.addView(buildLanguageRow())
        generalCard.addView(buildHairlineDivider())
        generalCard.addView(buildBatteryShortcutRow())
        root.addView(generalCard)

        // 5. Footer Caption
        footerTv = TextView(this).apply {
            textSize = 12f
            setTextColor(pal.onSurfaceMuted)
            gravity = Gravity.CENTER
            setPadding(0, (16 * dp).toInt(), 0, (4 * dp).toInt())
        }
        root.addView(footerTv)

        scroll.addView(root)
        setContentView(scroll)
        applyTexts()
    }

    private fun buildHyperCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = SquircleDrawable(
                fillColor = pal.surface,
                cornerRadiusPx = 20f * dp,
                strokeColor = if (pal.isDark) pal.edgeStroke else Color.TRANSPARENT,
                strokeWidthPx = if (pal.isDark) 0.5f * dp else 0f
            )
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (14 * dp).toInt()
            }
        }
    }

    private fun buildSectionHeader(): TextView {
        return TextView(this).apply {
            textSize = 12.5f
            setTextColor(pal.onSurfaceMuted)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
        }
    }

    private fun buildHairlineDivider(): View {
        return View(this).apply {
            setBackgroundColor(pal.divider)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (0.65f * dp).toInt().coerceAtLeast(1)
            ).apply {
                leftMargin = (18 * dp).toInt()
                rightMargin = (18 * dp).toInt()
            }
        }
    }

    private fun buildServiceStatusCard(): LinearLayout {
        val card = buildHyperCard()
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val px = (18 * dp).toInt()
            val py = (16 * dp).toInt()
            setPadding(px, py, px, py)
        }

        // Top row: status dot + badge + action pill
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val leftCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val badgeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams((8.5f * dp).toInt(), (8.5f * dp).toInt()).apply {
                rightMargin = (8 * dp).toInt()
            }
        }
        statusBadgeTv = TextView(this).apply {
            textSize = 17f
            setTextColor(pal.onSurface)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        badgeRow.addView(statusDot)
        badgeRow.addView(statusBadgeTv)

        statusDescTv = TextView(this).apply {
            textSize = 12.5f
            setTextColor(pal.onSurfaceSecondary)
            setPadding(0, (4 * dp).toInt(), (12 * dp).toInt(), 0)
        }
        leftCol.addView(badgeRow)
        leftCol.addView(statusDescTv)

        serviceActionBtn = TextView(this).apply {
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding((18 * dp).toInt(), (9 * dp).toInt(), (18 * dp).toInt(), (9 * dp).toInt())
            isClickable = true
            setOnClickListener { handleServiceActionClick() }
        }

        topRow.addView(leftCol)
        topRow.addView(serviceActionBtn)
        inner.addView(topRow)

        // Subtle HyperOS squircle spec chips
        val tagsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (13 * dp).toInt(), 0, 0)
        }
        val chips = listOf("PP-OCRv6", "ML Kit QR", "Auto-Wake")
        for (label in chips) {
            val chip = TextView(this).apply {
                text = label
                textSize = 11f
                setTextColor(pal.onSurfaceSecondary)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                background = SquircleDrawable(
                    fillColor = pal.surfaceContainer,
                    cornerRadiusPx = 7.5f * dp
                )
                setPadding((9 * dp).toInt(), (4.5f * dp).toInt(), (9 * dp).toInt(), (4.5f * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    rightMargin = (7 * dp).toInt()
                }
            }
            tagsRow.addView(chip)
        }
        inner.addView(tagsRow)
        card.addView(inner)
        return card
    }

    private fun handleServiceActionClick() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }
        if (hasRootAccess == false) {
            checkRootAsync()
            return
        }
        if (LiveLensOverlayService.isRunning) {
            val stopIntent = Intent(this, LiveLensOverlayService::class.java).apply {
                action = LiveLensOverlayService.ACTION_STOP
            }
            startService(stopIntent)
        } else {
            ContextCompat.startForegroundService(
                this,
                Intent(this, LiveLensOverlayService::class.java)
            )
        }
        window.decorView.postDelayed({ refreshStatus() }, 300L)
    }

    private fun addMiuiToggleRow(
        parent: LinearLayout,
        prefs: android.content.SharedPreferences,
        key: String,
        defaultVal: Boolean
    ): Pair<TextView, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val px = (18 * dp).toInt()
            val py = (15 * dp).toInt()
            setPadding(px, py, px, py)
            isClickable = true
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvTitle = TextView(this).apply {
            textSize = 16f
            setTextColor(pal.onSurface)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val tvDesc = TextView(this).apply {
            textSize = 12.5f
            setTextColor(pal.onSurfaceSecondary)
            setLineSpacing(2f * dp, 1f)
            setPadding(0, (3 * dp).toInt(), (16 * dp).toInt(), 0)
        }
        textCol.addView(tvTitle)
        textCol.addView(tvDesc)

        val sw = MiuiSwitchView(this, pal).apply {
            setChecked(prefs.getBoolean(key, defaultVal), animate = false)
            onCheckedChange = { checked ->
                prefs.edit().putBoolean(key, checked).apply()
            }
            layoutParams = LinearLayout.LayoutParams((48 * dp).toInt(), (28 * dp).toInt())
        }

        row.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.setBackgroundColor(pal.pressOverlay)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.setBackgroundColor(Color.TRANSPARENT)
            }
            false
        }
        row.setOnClickListener {
            sw.toggle()
        }

        row.addView(textCol)
        row.addView(sw)
        parent.addView(row)
        return tvTitle to tvDesc
    }

    private fun buildLanguageRow(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val px = (18 * dp).toInt()
            val py = (15 * dp).toInt()
            setPadding(px, py, px, py)
        }
        langTitleTv = TextView(this).apply {
            textSize = 16f
            setTextColor(pal.onSurface)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        langDescTv = TextView(this).apply {
            textSize = 12.5f
            setTextColor(pal.onSurfaceSecondary)
            setPadding(0, (3 * dp).toInt(), 0, (12 * dp).toInt())
        }
        box.addView(langTitleTv)
        box.addView(langDescTv)

        val segTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = SquircleDrawable(
                fillColor = pal.surfaceContainer,
                cornerRadiusPx = 13f * dp
            )
            val pad = (3.5f * dp).toInt()
            setPadding(pad, pad, pad, pad)
        }

        val options = listOf(AppStrings.LANG_AUTO, AppStrings.LANG_EN, AppStrings.LANG_ZH)
        for (code in options) {
            val btn = TextView(this).apply {
                gravity = Gravity.CENTER
                textSize = 13.5f
                setPadding(0, (9.5f * dp).toInt(), 0, (9.5f * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    AppStrings.setLanguagePref(this@MainActivity, code)
                    applyTexts()
                }
            }
            langButtons[code] = btn
            segTrack.addView(btn)
        }

        box.addView(
            segTrack,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        return box
    }

    private fun buildBatteryShortcutRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val px = (18 * dp).toInt()
            val py = (15 * dp).toInt()
            setPadding(px, py, px, py)
            isClickable = true
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> v.setBackgroundColor(pal.pressOverlay)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.setBackgroundColor(Color.TRANSPARENT)
                }
                false
            }
            setOnClickListener {
                try {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    )
                } catch (_: Throwable) {}
            }
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        batteryTitleTv = TextView(this).apply {
            textSize = 16f
            setTextColor(pal.onSurface)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        batteryDescTv = TextView(this).apply {
            textSize = 12.5f
            setTextColor(pal.onSurfaceSecondary)
            setPadding(0, (3 * dp).toInt(), (12 * dp).toInt(), 0)
        }
        col.addView(batteryTitleTv)
        col.addView(batteryDescTv)

        val chevron = TextView(this).apply {
            text = "›"
            textSize = 22f
            setTextColor(pal.onSurfaceMuted)
            setPadding((6 * dp).toInt(), 0, (2 * dp).toInt(), (2 * dp).toInt())
        }

        row.addView(col)
        row.addView(chevron)
        return row
    }

    private fun applyTexts() {
        val s = AppStrings.of(this)
        titleTv.text = s.appTitle
        subtitleTv.text = s.appSubtitle

        secFeaturesTv.text = s.sectionFeatures
        qrTitleTv.text = s.toggleQrTitle
        qrDescTv.text = s.toggleQrDesc
        ocrTitleTv.text = s.toggleOcrTitle
        ocrDescTv.text = s.toggleOcrDesc
        btnTitleTv.text = s.toggleBtnTitle
        btnDescTv.text = s.toggleBtnDesc

        secGeneralTv.text = s.sectionGeneral
        langTitleTv.text = s.langCardTitle
        langDescTv.text = s.langCardDesc
        batteryTitleTv.text = s.batteryRowTitle
        batteryDescTv.text = s.batteryRowDesc
        footerTv.text = s.footerNote

        val selected = AppStrings.getLanguagePref(this)
        val labels = mapOf(
            AppStrings.LANG_AUTO to s.langAuto,
            AppStrings.LANG_EN to s.langEn,
            AppStrings.LANG_ZH to s.langZh
        )
        for ((code, tv) in langButtons) {
            tv.text = labels[code] ?: code
            val isSel = (code == selected)
            if (isSel) {
                tv.background = SquircleDrawable(
                    fillColor = pal.segActiveSurface,
                    cornerRadiusPx = 10f * dp,
                    strokeColor = if (pal.isDark) Color.TRANSPARENT else pal.edgeStroke,
                    strokeWidthPx = if (pal.isDark) 0f else 0.5f * dp
                )
                tv.elevation = if (pal.isDark) 0f else 2f * dp
                tv.setTextColor(if (pal.isDark) Color.WHITE else pal.primary)
                tv.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            } else {
                tv.background = null
                tv.elevation = 0f
                tv.setTextColor(pal.onSurfaceSecondary)
                tv.typeface = Typeface.DEFAULT
            }
        }
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        applyTexts()
        checkRootAsync()
    }

    private fun checkRootAsync() {
        Thread {
            val ok = RootHelper.checkRootAccess()
            hasRootAccess = ok
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    refreshStatus()
                }
            }
        }.start()
    }

    private fun refreshStatus() {
        val s = AppStrings.of(this)
        val hasOverlay = Settings.canDrawOverlays(this)
        val running = LiveLensOverlayService.isRunning

        val dotColor: Int
        when {
            !hasOverlay -> {
                dotColor = pal.warning
                statusBadgeTv.text = s.statusBadgePerm
                statusDescTv.text = s.statusNoOverlay
                serviceActionBtn.text = s.btnGrantOverlay
                serviceActionBtn.setTextColor(Color.WHITE)
                serviceActionBtn.background = GradientDrawable().apply {
                    setColor(pal.primary)
                    cornerRadius = 100f * dp
                }
            }
            hasRootAccess == false -> {
                dotColor = pal.warning
                statusBadgeTv.text = s.statusBadgeNoRoot
                statusDescTv.text = s.statusNoRoot
                serviceActionBtn.text = s.btnRetryRoot
                serviceActionBtn.setTextColor(Color.WHITE)
                serviceActionBtn.background = GradientDrawable().apply {
                    setColor(pal.primary)
                    cornerRadius = 100f * dp
                }
            }
            running -> {
                dotColor = pal.success
                statusBadgeTv.text = s.statusBadgeRunning
                statusDescTv.text = s.statusRunning
                serviceActionBtn.text = s.btnStopService
                serviceActionBtn.setTextColor(pal.danger)
                serviceActionBtn.background = GradientDrawable().apply {
                    setColor(pal.dangerContainer)
                    cornerRadius = 100f * dp
                }
            }
            else -> {
                dotColor = pal.onSurfaceMuted
                statusBadgeTv.text = s.statusBadgeStopped
                statusDescTv.text = s.statusStopped
                serviceActionBtn.text = s.btnStartService
                serviceActionBtn.setTextColor(Color.WHITE)
                serviceActionBtn.background = GradientDrawable().apply {
                    setColor(pal.primary)
                    cornerRadius = 100f * dp
                }
            }
        }
        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
    }
}
