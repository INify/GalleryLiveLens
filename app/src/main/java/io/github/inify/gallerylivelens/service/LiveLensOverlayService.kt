package io.github.inify.gallerylivelens.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ArgbEvaluator
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.CornerPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import io.github.inify.gallerylivelens.i18n.AppStrings
import io.github.inify.gallerylivelens.ocr.DetectedTextBox
import io.github.inify.gallerylivelens.ocr.OcrLineResult
import io.github.inify.gallerylivelens.ocr.PaddleOcrEngine
import io.github.inify.gallerylivelens.root.PassiveTouchMonitor
import io.github.inify.gallerylivelens.root.RootHelper
import io.github.inify.gallerylivelens.root.TouchDeviceInfo
import io.github.inify.gallerylivelens.ui.HyperOsMotion
import io.github.inify.gallerylivelens.ui.HyperOsTheme
import io.github.inify.gallerylivelens.ui.MainActivity
import io.github.inify.gallerylivelens.ui.SquircleDrawable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern

data class DetectedQr(
    val raw: String,
    val display: String,
    val type: String,
    val rect: RectF,
    val corners: List<PointF>,
    val wifiSsid: String = "",
    val wifiPass: String = ""
)

data class DetectedWord(
    val text: String,
    val rect: RectF,
    val lineIndex: Int,
    val spaceBefore: Boolean = false,
    val uStart: Float = 0f,
    val uEnd: Float = 1f
)

data class DetectedLine(
    val text: String,
    val rect: RectF,
    val wordStart: Int,
    val wordEnd: Int,
    val centerX: Float = rect.centerX(),
    val centerY: Float = rect.centerY(),
    val obWidth: Float = rect.width(),
    val obHeight: Float = rect.height(),
    val angleDeg: Float = 0f
)

class LiveLensOverlayService : Service() {

    companion object {
        private const val TAG = "LiveLensOverlaySvc"
        private const val CHANNEL_ID = "gallery_live_lens_channel"
        private const val NOTIF_ID = 1001
        const val ACTION_STOP = "io.github.inify.gallerylivelens.ACTION_STOP"
        const val ACTION_GALLERY_ENTER = "io.github.inify.gallerylivelens.ACTION_GALLERY_ENTER"
        const val EXTRA_AUTO_TRIGGERED = "extra_auto_triggered"
        const val KEY_LAST_AUTO_WAKE_MS = "last_auto_wake_ms"
        private const val AUTO_SLEEP_DELAY_MS = 6000L
        private const val CACHE_MAX_ENTRIES = 32

        private data class CachedScanResult(
            val qrs: List<DetectedQr>,
            val lines: List<DetectedLine>,
            val words: List<DetectedWord>
        )

        @Volatile
        var isRunning = false
            private set

        @Volatile
        private var cachedTouchDevice: TouchDeviceInfo? = null

        // Process-level warm singletons: kept in RAM while Android freezes the idle process
        // (0% CPU, 0 notification, instant warm start on next Gallery open; LMKD reclaims if needed).
        @Volatile
        private var sharedBarcodeScanner: com.google.mlkit.vision.barcode.BarcodeScanner? = null

        @Volatile
        private var sharedPaddleOcr: PaddleOcrEngine? = null

        private val scanCache = object : LinkedHashMap<String, CachedScanResult>(CACHE_MAX_ENTRIES + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedScanResult>?): Boolean {
                return size > CACHE_MAX_ENTRIES
            }
        }
        private val scanCacheLock = Any()

        private fun getCachedScan(key: String): CachedScanResult? = synchronized(scanCacheLock) {
            scanCache[key]
        }

        private fun putCachedScan(key: String, value: CachedScanResult) = synchronized(scanCacheLock) {
            scanCache[key] = value
        }
    }

    private lateinit var wm: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scanExecutor = Executors.newSingleThreadExecutor()
    private val urgentExecutor = Executors.newSingleThreadExecutor()
    private val pollExecutor = Executors.newSingleThreadExecutor()

    private val running = AtomicBoolean(false)
    private val scanGen = AtomicInteger(0)
    private val isScanning = AtomicBoolean(false)
    private val pendingRescan = AtomicBoolean(false)

    private var screenW = 1200
    private var screenH = 2608
    private var dp = 3f
    private var lastTickMs = 0L
    private val charMeasurePaint = Paint().apply {
        textSize = 100f
        typeface = Typeface.SANS_SERIF
    }
    private var touchDevice: TouchDeviceInfo? = null
    private var touchMonitor: PassiveTouchMonitor? = null

    @Volatile private var inPhotoView = false
    @Volatile private var lastPhotoKey = ""
    @Volatile private var autoManaged = false
    @Volatile private var lastGallerySeenMs = 0L
    @Volatile private var currentQrs: List<DetectedQr> = emptyList()
    @Volatile private var currentDetBoxes: List<DetectedTextBox> = emptyList()
    @Volatile private var currentLines: List<DetectedLine> = emptyList()
    @Volatile private var currentWords: List<DetectedWord> = emptyList()
    @Volatile private var stage2Pending = false
    @Volatile private var pendingOpenFullSelection = false
    @Volatile private var lastScreenBitmap: Bitmap? = null
    @Volatile private var lastBitmapRect = RectF(0f, 0f, 1200f, 2608f)
    @Volatile private var lastBitmapPhotoKey = ""
    @Volatile private var lastBitmapIsDirectPhoto = false
    @Volatile private var photoPossiblyZoomed = false
    @Volatile private var lastGalleryChromeVisible = false
    private val glowedTextPhotoKeys = LinkedHashSet<String>()

    // Overlay Windows (Clean Apple Style)
    private var liveTextBtnView: LiveTextBtnView? = null
    private var liveTextBtnRect = RectF()
    private var activeModalView: View? = null
    private var exitingModalView: View? = null
    private var activeQrPeek: QrPeekController? = null

    private val barcodeScanner: com.google.mlkit.vision.barcode.BarcodeScanner
        get() = sharedBarcodeScanner ?: synchronized(LiveLensOverlayService::class.java) {
            sharedBarcodeScanner ?: run {
                val options = BarcodeScannerOptions.Builder()
                    .setBarcodeFormats(
                        Barcode.FORMAT_QR_CODE,
                        Barcode.FORMAT_DATA_MATRIX,
                        Barcode.FORMAT_AZTEC,
                        Barcode.FORMAT_PDF417,
                        Barcode.FORMAT_EAN_13,
                        Barcode.FORMAT_EAN_8,
                        Barcode.FORMAT_CODE_128
                    )
                    .build()
                BarcodeScanning.getClient(options).also { sharedBarcodeScanner = it }
            }
        }

    private val paddleOcr: PaddleOcrEngine
        get() = sharedPaddleOcr ?: synchronized(LiveLensOverlayService::class.java) {
            sharedPaddleOcr ?: PaddleOcrEngine(applicationContext).also { sharedPaddleOcr = it }
        }

    private val scheduledScanRunnable = Runnable { triggerScan() }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        dp = resources.displayMetrics.density
        val bounds = wm.maximumWindowMetrics.bounds
        screenW = bounds.width().coerceAtLeast(1)
        screenH = bounds.height().coerceAtLeast(1)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val isAutoWake = intent?.action == ACTION_GALLERY_ENTER ||
            intent?.getBooleanExtra(EXTRA_AUTO_TRIGGERED, false) == true
        if (isAutoWake) {
            lastGallerySeenMs = System.currentTimeMillis()
            if (!running.get()) {
                autoManaged = true
            }
            getSharedPreferences(LiveLensService.PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_AUTO_WAKE_MS, lastGallerySeenMs)
                .apply()
        } else {
            // Manual start from MainActivity keeps service alive until user taps Stop
            autoManaged = false
        }

        startForeground(NOTIF_ID, buildNotification())
        if (running.compareAndSet(false, true)) {
            isRunning = true
            if (lastGallerySeenMs == 0L) lastGallerySeenMs = System.currentTimeMillis()
            startMonitorLoop()
        }
        return if (autoManaged) START_NOT_STICKY else START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        isRunning = false
        mainHandler.removeCallbacksAndMessages(null)
        stopTouchMonitor()
        mainHandler.post {
            hideAllOverlays()
            recycleLastBitmap()
        }
        RootHelper.closeShell()
        scanExecutor.shutdownNow()
        urgentExecutor.shutdownNow()
        pollExecutor.shutdownNow()
        // Intentionally keep sharedPaddleOcr & sharedBarcodeScanner warm in process memory.
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startMonitorLoop() {
        pollExecutor.execute {
            RootHelper.ensureStorageAccess(packageName)
            touchDevice = cachedTouchDevice ?: RootHelper.detectTouchDevice()?.also { cachedTouchDevice = it }
            Log.i(TAG, "Detected touch device: $touchDevice, screen=${screenW}x${screenH}, autoManaged=$autoManaged")

            while (running.get()) {
                try {
                    val state = RootHelper.queryGalleryState()
                    val now = System.currentTimeMillis()
                    if (state.isGalleryForeground) {
                        lastGallerySeenMs = now
                    }

                    if (!state.isGalleryForeground || !state.isPhotoView) {
                        if (inPhotoView) {
                            inPhotoView = false
                            lastPhotoKey = ""
                            currentQrs = emptyList()
                            currentDetBoxes = emptyList()
                            currentLines = emptyList()
                            currentWords = emptyList()
                            stage2Pending = false
                            pendingOpenFullSelection = false
                            photoPossiblyZoomed = false
                            lastBitmapPhotoKey = ""
                            lastBitmapIsDirectPhoto = false
                            scanGen.incrementAndGet()
                            stopTouchMonitor()
                            mainHandler.post {
                                mainHandler.removeCallbacks(scheduledScanRunnable)
                                hideAllOverlays()
                                recycleLastBitmap()
                            }
                        }

                        if (autoManaged &&
                            !state.isGalleryForeground &&
                            activeModalView == null &&
                            activeQrPeek == null &&
                            now - lastGallerySeenMs >= AUTO_SLEEP_DELAY_MS
                        ) {
                            Log.i(TAG, "Gallery left for ${now - lastGallerySeenMs}ms in auto mode -> auto-stopping service")
                            mainHandler.post { stopSelf() }
                            break
                        }

                        Thread.sleep(if (state.isGalleryForeground) 300L else 700L)
                    } else {
                        val justEntered = !inPhotoView
                        val keyChanged = state.photoKey.isNotEmpty() && state.photoKey != lastPhotoKey
                        inPhotoView = true
                        lastGalleryChromeVisible = state.isChromeVisible
                        if (state.photoKey.isNotEmpty()) lastPhotoKey = state.photoKey

                        if (justEntered) {
                            photoPossiblyZoomed = false
                            Log.i(TAG, "Entered PhotoView! key=${state.photoKey}, canDrawOverlays=${Settings.canDrawOverlays(this)}")
                            startTouchMonitor()
                            scheduleScan(140L)
                        } else if (keyChanged) {
                            photoPossiblyZoomed = false
                            stage2Pending = false
                            Log.i(TAG, "Photo changed -> key=${state.photoKey}")
                            scanGen.incrementAndGet()
                            mainHandler.post { hideAllOverlays() }
                            scheduleScan(120L)
                        }
                        Thread.sleep(180L)
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (t: Throwable) {
                    Log.e(TAG, "Monitor loop error: ${t.message}")
                    try { Thread.sleep(800L) } catch (_: InterruptedException) { break }
                }
            }
        }
    }

    private fun startTouchMonitor() {
        val dev = touchDevice ?: return
        if (touchMonitor != null) return
        touchMonitor = PassiveTouchMonitor(
            device = dev,
            screenWidth = screenW,
            screenHeight = screenH,
            onDragOrPinchStart = {
                if (activeModalView == null) {
                    stage2Pending = false
                    scanGen.incrementAndGet()
                    mainHandler.post {
                        mainHandler.removeCallbacks(scheduledScanRunnable)
                        activeQrPeek?.cancelPreview()
                        hideLiveTextButton(animated = true)
                    }
                }
            },
            onCleanTap = { x, y ->
                mainHandler.post { handlePhotoTouch(x, y, isLongHold = false) }
            },
            onHoldPreviewStart = { x, y ->
                mainHandler.post { handleQrHoldPreviewStart(x, y) }
            },
            onHoldPreviewCancel = {
                mainHandler.post { activeQrPeek?.cancelPreview() }
            },
            onLongHold = { x, y ->
                mainHandler.post { handlePhotoTouch(x, y, isLongHold = true) }
            },
            onTouchSettled = {
                if (activeModalView == null && activeQrPeek == null && inPhotoView) {
                    // When unzoomed, a drag is usually a swipe to another photo; wait 520ms so
                    // startMonitorLoop catches keyChanged first and never flashes the previous photo's button.
                    scheduleScan(if (photoPossiblyZoomed) 260L else 520L)
                }
            },
            onZoomGesture = {
                photoPossiblyZoomed = true
            },
            isIgnoredPoint = { x, y ->
                activeModalView != null ||
                    activeQrPeek != null ||
                    (!liveTextBtnRect.isEmpty && padRect(liveTextBtnRect, 18f * dp).contains(x, y))
            }
        ).also { it.start() }
    }

    private fun stopTouchMonitor() {
        touchMonitor?.stop()
        touchMonitor = null
    }

    private fun scheduleScan(delayMs: Long) {
        mainHandler.removeCallbacks(scheduledScanRunnable)
        mainHandler.postDelayed(scheduledScanRunnable, delayMs)
    }

    private fun triggerScan() {
        if (!running.get() || !inPhotoView || activeModalView != null || activeQrPeek != null) return
        if (!Settings.canDrawOverlays(this)) return
        val gen = scanGen.incrementAndGet()
        if (!isScanning.compareAndSet(false, true)) {
            pendingRescan.set(true)
            return
        }
        pendingRescan.set(false)

        scanExecutor.execute {
            var bmp: Bitmap? = null
            var keptBmp = false
            try {
                val prefs = getSharedPreferences(LiveLensService.PREFS_NAME, MODE_PRIVATE)
                val enableQr = prefs.getBoolean(LiveLensService.KEY_AUTO_QR, true)
                val enableOcr = prefs.getBoolean(LiveLensService.KEY_DIRECT_TAP_OCR, true) ||
                    prefs.getBoolean(LiveLensService.KEY_SHOW_LIVETEXT_BTN, true)
                if (!enableQr && !enableOcr) return@execute

                val t0 = System.currentTimeMillis()
                val curBounds = wm.maximumWindowMetrics.bounds
                screenW = curBounds.width().coerceAtLeast(1)
                screenH = curBounds.height().coerceAtLeast(1)
                // Always verify live photoKey right before cache lookup so a settled swipe never flashes the previous photo.
                val freshState = RootHelper.queryGalleryState()
                if (!freshState.isGalleryForeground || !freshState.isPhotoView || gen != scanGen.get() || !inPhotoView) {
                    return@execute
                }
                lastGalleryChromeVisible = freshState.isChromeVisible
                if (freshState.photoKey.isNotEmpty() && freshState.photoKey != lastPhotoKey) {
                    lastPhotoKey = freshState.photoKey
                    photoPossiblyZoomed = false
                }
                val photoKeySnap = lastPhotoKey

                var isDirectPhoto = false
                var isDirectPhoneScreenshot = false
                var offsetX = 0f
                var offsetY = 0f
                var scaleX = 1f
                var scaleY = 1f
                var bmpRect = RectF(0f, 0f, screenW.toFloat(), screenH.toFloat())
                var cacheKey = ""

                // Primary path: scan the ORIGINAL photo file directly (zero Gallery top/bottom chrome,
                // zero status bar, zero full-screen edge clipping) whenever the photo is unzoomed.
                if (!photoPossiblyZoomed && photoKeySnap.isNotEmpty()) {
                    val fileCacheKey = "file:${photoKeySnap}#${screenW}x${screenH}#${if (enableQr) 1 else 0}${if (enableOcr) 1 else 0}"
                    val cachedDirect = getCachedScan(fileCacheKey)
                    val meta = RootHelper.resolvePhotoMeta(applicationContext, photoKeySnap)
                    if (cachedDirect != null && meta != null && !meta.mimeType.startsWith("video/", ignoreCase = true)) {
                        val reuseExisting = lastScreenBitmap != null &&
                            !lastScreenBitmap!!.isRecycled &&
                            lastBitmapPhotoKey == photoKeySnap &&
                            lastBitmapIsDirectPhoto
                        val directBmp = if (reuseExisting) null else RootHelper.decodeGalleryPhotoBitmap(meta, maxSide = 2608)
                        val directRect = if (directBmp != null) {
                            val fit = minOf(screenW.toFloat() / directBmp.width.coerceAtLeast(1), screenH.toFloat() / directBmp.height.coerceAtLeast(1))
                            val dw = directBmp.width * fit
                            val dh = directBmp.height * fit
                            val ox = (screenW - dw) * 0.5f
                            val oy = (screenH - dh) * 0.5f
                            RectF(ox, oy, ox + dw, oy + dh)
                        } else {
                            lastBitmapRect
                        }
                        Log.i(TAG, "Scan DIRECT CACHE HIT in ${System.currentTimeMillis() - t0}ms (key=$photoKeySnap, reuseBmp=$reuseExisting): qrs=${cachedDirect.qrs.size}, lines=${cachedDirect.lines.size}, chars=${cachedDirect.words.size}")
                        if (gen == scanGen.get() && inPhotoView && activeModalView == null && activeQrPeek == null) {
                            val shouldOpenFull = pendingOpenFullSelection
                            currentQrs = cachedDirect.qrs
                            currentDetBoxes = cachedDirect.lines.map {
                                DetectedTextBox(it.rect, it.centerX, it.centerY, it.obWidth, it.obHeight, it.angleDeg)
                            }
                            currentLines = cachedDirect.lines
                            currentWords = cachedDirect.words
                            stage2Pending = false
                            pendingOpenFullSelection = false
                            mainHandler.post {
                                if (gen == scanGen.get() && inPhotoView && activeModalView == null && activeQrPeek == null) {
                                    if (directBmp != null) {
                                        lastBitmapRect = directRect
                                        lastBitmapPhotoKey = photoKeySnap
                                        lastBitmapIsDirectPhoto = true
                                        replaceLastBitmap(directBmp)
                                    }
                                    renderCleanLiveTextButton(cachedDirect.qrs.isNotEmpty() || cachedDirect.lines.isNotEmpty())
                                    if (shouldOpenFull && (cachedDirect.qrs.isNotEmpty() || cachedDirect.lines.isNotEmpty())) {
                                        openSelectionOverlay(fullMode = true, initialWordIndex = -1)
                                    }
                                } else {
                                    if (directBmp != null && !directBmp.isRecycled) directBmp.recycle()
                                }
                            }
                        } else {
                            if (directBmp != null && !directBmp.isRecycled) directBmp.recycle()
                        }
                        return@execute
                    }

                    if (meta != null && !meta.mimeType.startsWith("video/", ignoreCase = true)) {
                        val decoded = RootHelper.decodeGalleryPhotoBitmap(meta, maxSide = 2608)
                        if (decoded != null) {
                            val imgAspect = decoded.height.toFloat() / decoded.width.coerceAtLeast(1).toFloat()
                            val screenAspect = screenH.toFloat() / screenW.coerceAtLeast(1).toFloat()
                            if (imgAspect <= screenAspect * 1.15f) {
                                bmp = decoded
                                isDirectPhoto = true
                                isDirectPhoneScreenshot =
                                    meta.localFile.contains("/Screenshots/", ignoreCase = true) ||
                                    meta.localFile.substringAfterLast('/').startsWith("Screenshot", ignoreCase = true) ||
                                    (decoded.width == screenW && decoded.height == screenH)
                                val fit = minOf(screenW.toFloat() / decoded.width.coerceAtLeast(1), screenH.toFloat() / decoded.height.coerceAtLeast(1))
                                val dispW = decoded.width * fit
                                val dispH = decoded.height * fit
                                offsetX = (screenW - dispW) * 0.5f
                                offsetY = (screenH - dispH) * 0.5f
                                scaleX = fit
                                scaleY = fit
                                bmpRect = RectF(offsetX, offsetY, offsetX + dispW, offsetY + dispH)
                                cacheKey = fileCacheKey
                            } else {
                                // Ultra-tall scrolling screenshot: Gallery displays fitted to width, use screencap
                                decoded.recycle()
                            }
                        }
                    }
                }

                // Fallback path: screencap for zoomed/panned views, videos, ultra-tall screenshots, or cloud-only items
                if (bmp == null) {
                    bmp = RootHelper.captureScreenBitmap() ?: return@execute
                    if (gen != scanGen.get() || !inPhotoView) return@execute
                    offsetX = 0f
                    offsetY = 0f
                    scaleX = screenW.toFloat() / bmp.width.coerceAtLeast(1).toFloat()
                    scaleY = screenH.toFloat() / bmp.height.coerceAtLeast(1).toFloat()
                    bmpRect = RectF(0f, 0f, screenW.toFloat(), screenH.toFloat())
                    val frameHash = computeFrameFingerprint(bmp)
                    cacheKey = "cap:${photoKeySnap}#${frameHash}#${if (enableQr) 1 else 0}${if (enableOcr) 1 else 0}"

                    val cached = getCachedScan(cacheKey)
                    if (cached != null) {
                        Log.i(TAG, "Scan CAP CACHE HIT in ${System.currentTimeMillis() - t0}ms (key=$photoKeySnap): qrs=${cached.qrs.size}, lines=${cached.lines.size}, chars=${cached.words.size}")
                        if (gen == scanGen.get() && inPhotoView && activeModalView == null && activeQrPeek == null) {
                            val shouldOpenFull = pendingOpenFullSelection
                            currentQrs = cached.qrs
                            currentDetBoxes = cached.lines.map {
                                DetectedTextBox(it.rect, it.centerX, it.centerY, it.obWidth, it.obHeight, it.angleDeg)
                            }
                            currentLines = cached.lines
                            currentWords = cached.words
                            stage2Pending = false
                            pendingOpenFullSelection = false
                            val captured = bmp
                            keptBmp = true
                            mainHandler.post {
                                if (gen == scanGen.get() && inPhotoView && activeModalView == null && activeQrPeek == null) {
                                    lastBitmapRect = bmpRect
                                    lastBitmapPhotoKey = photoKeySnap
                                    lastBitmapIsDirectPhoto = false
                                    replaceLastBitmap(captured)
                                    renderCleanLiveTextButton(cached.qrs.isNotEmpty() || cached.lines.isNotEmpty())
                                    if (shouldOpenFull && (cached.qrs.isNotEmpty() || cached.lines.isNotEmpty())) {
                                        openSelectionOverlay(fullMode = true, initialWordIndex = -1)
                                    }
                                } else {
                                    if (!captured.isRecycled) captured.recycle()
                                }
                            }
                        }
                        return@execute
                    }
                }

                if (gen != scanGen.get() || !inPhotoView) return@execute

                // Stage 1: QR detection + DBNet text-box detection (~200-350ms total)
                val qrTask = if (enableQr) barcodeScanner.process(InputImage.fromBitmap(bmp, 0)) else null

                var bandTop = 0
                var bandBmp: Bitmap? = null
                val rawDetBoxes: List<DetectedTextBox>
                val screenDetBoxes: List<DetectedTextBox>
                val chromeVisible = if (isDirectPhoto) false else (RootHelper.isStatusBarVisible() || hasGalleryTopHeaderBar(bmp))
                val topCut = when {
                    isDirectPhoto && isDirectPhoneScreenshot -> screenH * 0.045f
                    chromeVisible -> screenH * 0.122f
                    else -> 0f
                }
                val botCut = if (chromeVisible) screenH * 0.90f else screenH.toFloat()

                if (enableOcr) {
                    if (isDirectPhoto) {
                        bandTop = 0
                        bandBmp = bmp
                    } else {
                        val (bTop, bBot) = detectNonBlackVerticalBand(bmp)
                        bandTop = bTop
                        val bandH = (bBot - bTop).coerceAtLeast(1)
                        bandBmp = Bitmap.createBitmap(bmp, 0, bTop, bmp.width, bandH)
                    }
                    val allBoxes = paddleOcr.detectBoxes(bandBmp)
                    val filteredRaw = mutableListOf<DetectedTextBox>()
                    val filteredScreen = mutableListOf<DetectedTextBox>()
                    for (b in allBoxes) {
                        val sr = RectF(
                            offsetX + b.rect.left * scaleX,
                            offsetY + (b.rect.top + bandTop) * scaleY,
                            offsetX + b.rect.right * scaleX,
                            offsetY + (b.rect.bottom + bandTop) * scaleY
                        )
                        val cy = sr.centerY()
                        if (cy in topCut..botCut) {
                            filteredRaw.add(b)
                            filteredScreen.add(
                                DetectedTextBox(
                                    rect = sr,
                                    centerX = offsetX + b.centerX * scaleX,
                                    centerY = offsetY + (b.centerY + bandTop) * scaleY,
                                    width = b.width * scaleX,
                                    height = b.height * scaleY,
                                    angleDeg = b.angleDeg
                                )
                            )
                        }
                    }
                    rawDetBoxes = filteredRaw
                    screenDetBoxes = filteredScreen
                } else {
                    rawDetBoxes = emptyList()
                    screenDetBoxes = emptyList()
                }

                val qrs = mutableListOf<DetectedQr>()
                if (qrTask != null) {
                    val barcodes = Tasks.await(qrTask, 4, TimeUnit.SECONDS)
                    for (b in barcodes) {
                        val raw = b.rawValue ?: continue
                        val box = b.boundingBox ?: continue
                        val rect = RectF(
                            offsetX + box.left * scaleX,
                            offsetY + box.top * scaleY,
                            offsetX + box.right * scaleX,
                            offsetY + box.bottom * scaleY
                        )
                        val pts = b.cornerPoints?.map { PointF(offsetX + it.x * scaleX, offsetY + it.y * scaleY) }
                            ?: listOf(
                                PointF(rect.left, rect.top),
                                PointF(rect.right, rect.top),
                                PointF(rect.right, rect.bottom),
                                PointF(rect.left, rect.bottom)
                            )
                        qrs.add(
                            DetectedQr(
                                raw = raw,
                                display = b.displayValue ?: raw,
                                type = mapBarcodeType(b.valueType, raw),
                                rect = rect,
                                corners = pts,
                                wifiSsid = b.wifi?.ssid ?: "",
                                wifiPass = b.wifi?.password ?: ""
                            )
                        )
                    }
                }

                val tStage1 = System.currentTimeMillis() - t0
                if (gen != scanGen.get() || !inPhotoView) {
                    if (bandBmp != null && bandBmp !== bmp) {
                        try { bandBmp.recycle() } catch (_: Throwable) {}
                    }
                    return@execute
                }

                // Publish Stage 1 immediately: QR Peek & Live Text button appear right away!
                val hasBoxes = rawDetBoxes.isNotEmpty()
                currentQrs = qrs
                currentDetBoxes = screenDetBoxes
                currentLines = emptyList()
                currentWords = emptyList()
                stage2Pending = hasBoxes

                val captured = bmp
                keptBmp = true
                mainHandler.post {
                    if (gen == scanGen.get() && inPhotoView && activeModalView == null && activeQrPeek == null) {
                        lastBitmapRect = bmpRect
                        lastBitmapPhotoKey = photoKeySnap
                        lastBitmapIsDirectPhoto = isDirectPhoto
                        replaceLastBitmap(captured)
                        renderCleanLiveTextButton(qrs.isNotEmpty() || screenDetBoxes.isNotEmpty())
                    } else if (!hasBoxes) {
                        if (!captured.isRecycled) captured.recycle()
                    }
                }

                if (!hasBoxes) {
                    putCachedScan(cacheKey, CachedScanResult(qrs, emptyList(), emptyList()))
                    Log.i(TAG, "Scan done (stage1 only, direct=$isDirectPhoto) in ${tStage1}ms: qrs=${qrs.size}, boxes=0")
                    if (bandBmp != null && bandBmp !== captured) {
                        try { bandBmp.recycle() } catch (_: Throwable) {}
                    }
                    return@execute
                }

                // Stage 2: Abortable batched recognition on detected boxes
                val ocrRawResults = try {
                    val bBmp = bandBmp
                    if (bBmp != null && !bBmp.isRecycled) {
                        paddleOcr.recognizeBoxes(
                            srcBmp = bBmp,
                            boxes = rawDetBoxes,
                            isCancelled = { gen != scanGen.get() || !inPhotoView }
                        ).map { res ->
                            val r = RectF(
                                offsetX + res.rect.left * scaleX,
                                offsetY + (res.rect.top + bandTop) * scaleY,
                                offsetX + res.rect.right * scaleX,
                                offsetY + (res.rect.bottom + bandTop) * scaleY
                            )
                            val avgScale = (scaleX + scaleY) * 0.5f
                            OcrLineResult(
                                text = res.text,
                                rect = r,
                                confidence = res.confidence,
                                centerX = offsetX + res.centerX * scaleX,
                                centerY = offsetY + (res.centerY + bandTop) * scaleY,
                                obWidth = res.obWidth * avgScale,
                                obHeight = res.obHeight * avgScale,
                                angleDeg = res.angleDeg
                            )
                        }
                    } else {
                        emptyList()
                    }
                } finally {
                    if (bandBmp != null && bandBmp !== captured) {
                        try { bandBmp.recycle() } catch (_: Throwable) {}
                    }
                }

                if (gen != scanGen.get() || !inPhotoView) {
                    if (gen == scanGen.get()) stage2Pending = false
                    return@execute
                }

                val lines = mutableListOf<DetectedLine>()
                val words = mutableListOf<DetectedWord>()
                if (ocrRawResults.isNotEmpty() && !captured.isRecycled) {
                    buildLinesAndWords(
                        bmp = captured,
                        ocrRawResults = ocrRawResults,
                        offsetX = offsetX,
                        offsetY = offsetY,
                        scaleX = scaleX,
                        scaleY = scaleY,
                        topCut = topCut,
                        botCut = botCut,
                        filterGalleryHeader = chromeVisible,
                        lines = lines,
                        words = words
                    )
                }

                val tTotal = System.currentTimeMillis() - t0
                Log.i(TAG, "Scan done (direct=$isDirectPhoto, key=$photoKeySnap, bmp=${captured.width}x${captured.height}): stage1=${tStage1}ms, total=${tTotal}ms: qrs=${qrs.size}, lines=${lines.size}, chars=${words.size}")

                putCachedScan(cacheKey, CachedScanResult(qrs, lines, words))
                stage2Pending = false

                if (gen == scanGen.get() && inPhotoView) {
                    currentLines = lines
                    currentWords = words
                    val shouldOpenFull = pendingOpenFullSelection
                    pendingOpenFullSelection = false
                    mainHandler.post {
                        val activeSv = activeModalView as? InteractiveSelectionView
                        if (gen == scanGen.get() && inPhotoView && activeSv != null) {
                            activeSv.updateRecognitionResults(lines, words)
                        } else if (gen == scanGen.get() && inPhotoView && activeModalView == null && activeQrPeek == null) {
                            renderCleanLiveTextButton(qrs.isNotEmpty() || lines.isNotEmpty())
                            if (shouldOpenFull && lines.isNotEmpty()) {
                                openSelectionOverlay(fullMode = true, initialWordIndex = -1)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Scan error: ${t.message}", t)
                pendingOpenFullSelection = false
                mainHandler.post {
                    val activeSv = activeModalView as? InteractiveSelectionView
                    if (gen == scanGen.get() && activeSv != null) {
                        activeSv.updateRecognitionResults(currentLines, currentWords)
                    }
                }
            } finally {
                if (!keptBmp) {
                    try { bmp?.recycle() } catch (_: Throwable) {}
                }
                stage2Pending = false
                isScanning.set(false)
                if (pendingRescan.getAndSet(false) && running.get() && inPhotoView && activeModalView == null) {
                    mainHandler.post { scheduleScan(120L) }
                }
            }
        }
    }

    /**
     * Fast 64-bit perceptual hash over the center 76% of the frame (avoids Gallery top/bottom chrome).
     * Distinguishes zoomed/panned views and different video frames while hitting cache on clean taps
     * or revisited photos (<0.1ms).
     */
    private fun computeFrameFingerprint(bmp: Bitmap): Long {
        val w = bmp.width
        val h = bmp.height
        if (w < 16 || h < 16) return 0L
        val xStart = (w * 0.12f).toInt()
        val xEnd = (w * 0.88f).toInt()
        val yStart = (h * 0.12f).toInt()
        val yEnd = (h * 0.88f).toInt()
        val cols = 12
        val rows = 12
        val dx = ((xEnd - xStart) / cols).coerceAtLeast(1)
        val dy = ((yEnd - yStart) / rows).coerceAtLeast(1)
        var hash = -3750763034362895579L // FNV-1a 64-bit offset basis
        for (r in 0 until rows) {
            val py = (yStart + r * dy).coerceIn(0, h - 1)
            for (c in 0 until cols) {
                val px = (xStart + c * dx).coerceIn(0, w - 1)
                val p = bmp.getPixel(px, py)
                val q = (((p ushr 20) and 0xF) shl 8) or (((p ushr 12) and 0xF) shl 4) or ((p ushr 4) and 0xF)
                hash = (hash xor q.toLong()) * 1099511628211L
            }
        }
        return hash
    }

    /**
     * Detects whether Xiaomi Gallery's top date/location header bar (y=5.5%..11.5%) is visible.
     * Samples the empty margin band (x=76%..86%) right of the date text: if uniform near-black
     * or near-white, excludes the header so "December 22, 2026 | Malaysia..." is never OCR'd.
     */
    private fun hasGalleryTopHeaderBar(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w < 64 || h < 128) return false
        val y1 = (h * 0.068f).toInt().coerceIn(0, h - 1)
        val y2 = (h * 0.105f).toInt().coerceIn(0, h - 1)
        val xs = intArrayOf(
            (w * 0.76f).toInt(),
            (w * 0.80f).toInt(),
            (w * 0.84f).toInt(),
            (w * 0.02f).toInt()
        )
        var minLum = 255
        var maxLum = 0
        for (py in intArrayOf(y1, y2)) {
            for (px in xs) {
                val p = bmp.getPixel(px.coerceIn(0, w - 1), py)
                val lum = (((p ushr 16) and 0xFF) * 77 + ((p ushr 8) and 0xFF) * 150 + (p and 0xFF) * 29) ushr 8
                if (lum < minLum) minLum = lum
                if (lum > maxLum) maxLum = lum
            }
        }
        return (maxLum - minLum <= 16) && (maxLum <= 32 || minLum >= 232)
    }

    /**
     * Filters Xiaomi Gallery's top date/time/location header bar even when rendered
     * as a semi-transparent gray scrim over bright white screenshots (e.g. DevCheck).
     */
    private fun isGalleryHeaderText(text: String, rect: RectF): Boolean {
        if (rect.centerY() > screenH * 0.125f || rect.left > screenW * 0.45f) return false
        val t = text.trim()
        if (t.matches(Regex("^\\d{1,2}:\\d{2}(\\s*[|｜·Il1/]\\s*.*)?$"))) return true
        if (t.matches(Regex("^(January|February|March|April|May|June|July|August|September|October|November|December)\\s+\\d{1,2},\\s*\\d{4}$", RegexOption.IGNORE_CASE))) return true
        if (t.matches(Regex("^\\d{4}年\\d{1,2}月\\d{1,2}日$"))) return true
        if (t.equals("Today", ignoreCase = true) || t.equals("Yesterday", ignoreCase = true) || t == "今天" || t == "昨天") return true
        return false
    }

    private fun buildLinesAndWords(
        bmp: Bitmap,
        ocrRawResults: List<OcrLineResult>,
        offsetX: Float,
        offsetY: Float,
        scaleX: Float,
        scaleY: Float,
        topCut: Float,
        botCut: Float,
        filterGalleryHeader: Boolean,
        lines: MutableList<DetectedLine>,
        words: MutableList<DetectedWord>
    ) {

        data class RawToken(
            val text: String,
            val rect: RectF,
            val spaceBefore: Boolean,
            val uStart: Float,
            val uEnd: Float
        )

        data class RawLine(
            val res: OcrLineResult,
            val tokens: List<RawToken>
        )

        val rawLines = mutableListOf<RawLine>()
        for (res in ocrRawResults) {
            val text = res.text
            val r = res.rect
            val cy = r.centerY()
            if (cy < topCut || cy > botCut) continue
            if (filterGalleryHeader && isGalleryHeaderText(text, r)) continue
            val isTilted = kotlin.math.abs(res.angleDeg) > 3f && res.obWidth > 4f && res.obHeight > 4f
            val tokens = if (isTilted) {
                segmentOrientedLine(res)
                    .map { (chStr, chRect, spBefore, u0, u1) -> RawToken(chStr, chRect, spBefore, u0, u1) }
            } else {
                val rw = r.width().coerceAtLeast(1f)
                segmentElementByPixels(
                    bmp = bmp,
                    rawRect = r,
                    text = text,
                    offsetX = offsetX,
                    offsetY = offsetY,
                    scaleX = scaleX,
                    scaleY = scaleY,
                    spaceBeforeFirst = false
                ).map { (chStr, chRect, spBefore) ->
                    val u0 = ((chRect.left - r.left) / rw).coerceIn(0f, 1f)
                    val u1 = ((chRect.right - r.left) / rw).coerceIn(u0, 1f)
                    RawToken(chStr, chRect, spBefore, u0, u1)
                }
            }
            rawLines.add(RawLine(res, tokens))
        }

        // Sort lines in natural reading order (group horizontal rows safely, then left-to-right)
        val byY = rawLines.sortedBy { it.res.rect.centerY() }
        val ordered = mutableListOf<RawLine>()
        var rowStart = 0
        while (rowStart < byY.size) {
            val base = byY[rowStart]
            val thresh = base.res.rect.height().coerceAtLeast(12f * dp) * 0.55f
            var rowEnd = rowStart + 1
            while (rowEnd < byY.size && kotlin.math.abs(byY[rowEnd].res.rect.centerY() - base.res.rect.centerY()) <= thresh) {
                rowEnd++
            }
            val row = byY.subList(rowStart, rowEnd).sortedBy { it.res.rect.left }
            ordered.addAll(row)
            rowStart = rowEnd
        }

        for (rl in ordered) {
            val res = rl.res
            val lineIdx = lines.size
            val wStart = words.size
            if (rl.tokens.isNotEmpty()) {
                for (tk in rl.tokens) {
                    words.add(DetectedWord(tk.text, tk.rect, lineIdx, tk.spaceBefore, tk.uStart, tk.uEnd))
                }
            } else {
                val n = res.text.length.coerceAtLeast(1)
                val cw = res.rect.width() / n.toFloat()
                for (ci in res.text.indices) {
                    val cr = RectF(res.rect.left + ci * cw, res.rect.top, res.rect.left + (ci + 1) * cw, res.rect.bottom)
                    words.add(DetectedWord(res.text[ci].toString(), cr, lineIdx, spaceBefore = false, uStart = ci.toFloat() / n, uEnd = (ci + 1).toFloat() / n))
                }
            }
            val wEnd = words.size - 1
            lines.add(
                DetectedLine(
                    text = res.text,
                    rect = res.rect,
                    wordStart = wStart,
                    wordEnd = wEnd,
                    centerX = res.centerX,
                    centerY = res.centerY,
                    obWidth = res.obWidth,
                    obHeight = res.obHeight,
                    angleDeg = res.angleDeg
                )
            )
        }
    }

    private fun handleQrHoldPreviewStart(x: Float, y: Float) {
        if (!inPhotoView || activeModalView != null) return
        if (!liveTextBtnRect.isEmpty && padRect(liveTextBtnRect, 10f * dp).contains(x, y)) return
        val prefs = getSharedPreferences(LiveLensService.PREFS_NAME, MODE_PRIVATE)
        if (!prefs.getBoolean(LiveLensService.KEY_AUTO_QR, true)) return
        if (currentQrs.isEmpty()) return
        val bmp = lastScreenBitmap
        if (bmp == null || bmp.isRecycled) {
            scheduleScan(60L)
            return
        }

        val hitQr = currentQrs.firstOrNull { padRect(it.rect, 18f * dp).contains(x, y) } ?: return
        // If a previous peek is still finishing its dismiss animation, clean it up cleanly first
        activeQrPeek?.let { prev ->
            if (prev.isDismissing) {
                prev.cleanupImmediate(restoreButton = false)
            } else {
                return
            }
        }
        val ctrl = QrPeekController(hitQr)
        activeQrPeek = ctrl
        ctrl.startPreview()
    }

    private fun handlePhotoTouch(x: Float, y: Float, isLongHold: Boolean) {
        if (!inPhotoView || activeModalView != null) return
        if (!liveTextBtnRect.isEmpty && padRect(liveTextBtnRect, 10f * dp).contains(x, y)) return

        val prefs = getSharedPreferences(LiveLensService.PREFS_NAME, MODE_PRIVATE)
        val enableQr = prefs.getBoolean(LiveLensService.KEY_AUTO_QR, true)
        val directTapOcr = prefs.getBoolean(LiveLensService.KEY_DIRECT_TAP_OCR, true)

        // 1. QR code: ONLY touch-and-hold triggers Apple Peek & Pop menu (single tap passes through)
        if (enableQr && currentQrs.isNotEmpty()) {
            val hitQr = currentQrs.firstOrNull { padRect(it.rect, 18f * dp).contains(x, y) }
            if (hitQr != null) {
                if (isLongHold) {
                    hapticPop()
                    openIosQrContextMenu(hitQr)
                }
                return
            }
        }

        // 2. ONLY touch-and-hold on a word triggers Apple Live Text selection (single tap passes through)
        if (isLongHold && directTapOcr) {
            if (currentWords.isNotEmpty()) {
                var hitWordIdx = currentWords.indexOfFirst { padRect(it.rect, 8f * dp).contains(x, y) }
                if (hitWordIdx == -1 && currentLines.isNotEmpty()) {
                    val hitLineIdx = currentLines.indexOfFirst { padRect(it.rect, 12f * dp).contains(x, y) }
                    if (hitLineIdx != -1) {
                        val line = currentLines[hitLineIdx]
                        hitWordIdx = (line.wordStart..line.wordEnd)
                            .filter { it in currentWords.indices }
                            .minByOrNull { kotlin.math.abs(currentWords[it].rect.centerX() - x) }
                            ?: -1
                    }
                }
                if (hitWordIdx != -1) {
                    hapticTextPop()
                    openSelectionOverlay(fullMode = false, initialWordIndex = hitWordIdx)
                    return
                }
            } else if (stage2Pending && currentDetBoxes.isNotEmpty()) {
                // Stage 2 still running: urgent single-line recognition (~25ms) for instant hold-to-select!
                val hitBox = currentDetBoxes.firstOrNull { padRect(it.rect, 12f * dp).contains(x, y) }
                val bmp = lastScreenBitmap
                val bmRect = RectF(lastBitmapRect)
                val direct = lastBitmapIsDirectPhoto
                if (hitBox != null && bmp != null && !bmp.isRecycled) {
                    val scaleX = bmRect.width().coerceAtLeast(1f) / bmp.width.coerceAtLeast(1).toFloat()
                    val scaleY = bmRect.height().coerceAtLeast(1f) / bmp.height.coerceAtLeast(1).toFloat()
                    val bmpBox = DetectedTextBox(
                        rect = RectF(
                            (hitBox.rect.left - bmRect.left) / scaleX,
                            (hitBox.rect.top - bmRect.top) / scaleY,
                            (hitBox.rect.right - bmRect.left) / scaleX,
                            (hitBox.rect.bottom - bmRect.top) / scaleY
                        ),
                        centerX = (hitBox.centerX - bmRect.left) / scaleX,
                        centerY = (hitBox.centerY - bmRect.top) / scaleY,
                        width = hitBox.width / scaleX,
                        height = hitBox.height / scaleY,
                        angleDeg = hitBox.angleDeg
                    )
                    val lineCrop = paddleOcr.cropOrientedBox(bmp, bmpBox, flip180 = bmpBox.angleDeg > 45f) ?: return
                    val tryFlip = kotlin.math.abs(bmpBox.angleDeg) > 35f
                    val reqGen = scanGen.get()
                    urgentExecutor.execute {
                        try {
                            val res = paddleOcr.recognizeSingleCrop(lineCrop, hitBox, tryFlip180 = tryFlip) ?: return@execute
                            val singleLines = mutableListOf<DetectedLine>()
                            val singleWords = mutableListOf<DetectedWord>()
                            val fullBmp = lastScreenBitmap
                            if (fullBmp != null && !fullBmp.isRecycled) {
                                buildLinesAndWords(
                                    bmp = fullBmp,
                                    ocrRawResults = listOf(res),
                                    offsetX = bmRect.left,
                                    offsetY = bmRect.top,
                                    scaleX = scaleX,
                                    scaleY = scaleY,
                                    topCut = 0f,
                                    botCut = screenH.toFloat(),
                                    filterGalleryHeader = !direct,
                                    lines = singleLines,
                                    words = singleWords
                                )
                            }
                            if (singleWords.isEmpty()) return@execute
                            val targetIdx = singleWords.indices.minByOrNull {
                                kotlin.math.abs(singleWords[it].rect.centerX() - x)
                            } ?: 0
                            mainHandler.post {
                                if (reqGen == scanGen.get() && inPhotoView && activeModalView == null && activeQrPeek == null) {
                                    if (currentWords.isEmpty()) {
                                        currentLines = singleLines
                                        currentWords = singleWords
                                    }
                                    val idx = currentWords.indices.minByOrNull {
                                        val r = currentWords[it].rect
                                        val dx = r.centerX() - x
                                        val dy = r.centerY() - y
                                        dx * dx + dy * dy
                                    } ?: targetIdx
                                    hapticTextPop()
                                    openSelectionOverlay(fullMode = false, initialWordIndex = idx)
                                }
                            }
                        } finally {
                            if (!lineCrop.isRecycled) lineCrop.recycle()
                        }
                    }
                    return
                }
            }
        }

        // 3. Clean tap on non-text area (e.g. pausing a video or toggling Gallery UI) -> rescan paused frame
        if (!isLongHold) {
            scheduleScan(450L)
        }
    }

    private fun renderCleanLiveTextButton(hasContent: Boolean, animate: Boolean = true) {
        if (!hasContent || !Settings.canDrawOverlays(this)) {
            hideLiveTextButton(animated = animate)
            return
        }
        val prefs = getSharedPreferences(LiveLensService.PREFS_NAME, MODE_PRIVATE)
        if (!prefs.getBoolean(LiveLensService.KEY_SHOW_LIVETEXT_BTN, true)) {
            hideLiveTextButton(animated = false)
            return
        }

        // Keep existing visible button alive so Stage 2 completion never destroys it mid-tap!
        val existing = liveTextBtnView
        if (existing != null && !existing.isExiting) {
            return
        }
        if (existing != null) {
            hideLiveTextButton(animated = false)
        }

        val visualSize = (44 * dp).toInt()
        val hitPad = (10 * dp).toInt()
        val winSize = visualSize + hitPad * 2
        val visualX = screenW - visualSize - (18 * dp).toInt()
        val visualY = screenH - visualSize - (142 * dp).toInt()
        val winX = visualX - hitPad
        val winY = visualY - hitPad

        val btn = LiveTextBtnView(this, visualSize.toFloat()) {
            Log.i(
                TAG,
                "LiveText button tapped: lines=${currentLines.size}, detBoxes=${currentDetBoxes.size}, qrs=${currentQrs.size}, stage2Pending=$stage2Pending, modal=${activeModalView != null}"
            )
            hapticTextPop()
            when {
                activeModalView != null -> {
                    dismissModal(animated = true)
                }
                currentLines.isEmpty() && currentQrs.size == 1 && !stage2Pending -> {
                    openIosQrContextMenu(currentQrs.first())
                }
                currentLines.isNotEmpty() || currentQrs.isNotEmpty() -> {
                    openSelectionOverlay(fullMode = true, initialWordIndex = -1)
                }
                stage2Pending && isScanning.get() && currentDetBoxes.isNotEmpty() -> {
                    // Stage 2 still actively running: open immediately with detected contours + live shimmer!
                    openSelectionOverlay(fullMode = true, initialWordIndex = -1, scanningStage2 = true)
                }
                else -> {
                    // Stage 2 was aborted or hasn't finished yet: force immediate scan and auto-open
                    pendingOpenFullSelection = true
                    if (!isScanning.get()) {
                        triggerScan()
                    }
                }
            }
        }
        val blp = createOverlayParams(winSize, winSize, winX, winY, touchable = true)
        addOverlaySafe(btn, blp)
        liveTextBtnView = btn
        liveTextBtnRect.set(
            visualX.toFloat(),
            visualY.toFloat(),
            (visualX + visualSize).toFloat(),
            (visualY + visualSize).toFloat()
        )
        if (animate) {
            btn.animateIn()
        }
    }

    /**
     * Apple iOS-style Peek & Pop QR Context Menu:
     * - Stage 1 (Hold Preview): Seamless 0px -> 18px progressive blur + gentle lift & shadow build-up
     * - Stage 2 (Pop): Haptic pop + blur 18px -> 52px + spring lift + iOS menu card spring unfold
     * - Stage 3 (Dismiss): Smooth reverse collapse back into the live photo
     */
    private fun openIosQrContextMenu(qr: DetectedQr) {
        if (!Settings.canDrawOverlays(this)) return
        val existing = activeQrPeek
        if (existing != null && existing.qr == qr && existing.isPreviewing) {
            existing.popToMenu()
            return
        }
        hideAllOverlays()
        val ctrl = QrPeekController(qr)
        activeQrPeek = ctrl
        ctrl.openDirectly()
    }

    private inner class QrPeekController(val qr: DetectedQr) {
        private val bgBmp: Bitmap? = lastScreenBitmap?.takeIf { !it.isRecycled }
        private var backCallback: android.window.OnBackInvokedCallback? = null
        private val container = object : FrameLayout(this@LiveLensOverlayService) {
            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    val cb = android.window.OnBackInvokedCallback {
                        if (isPopped && !isDismissing) dismissAnimated()
                    }
                    backCallback = cb
                    try {
                        findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                            android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                            cb
                        )
                    } catch (_: Throwable) {}
                }
            }

            override fun onDetachedFromWindow() {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    backCallback?.let { cb ->
                        try {
                            findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(cb)
                        } catch (_: Throwable) {}
                    }
                    backCallback = null
                }
                super.onDetachedFromWindow()
            }

            override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
                if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
                    if (isPopped && !isDismissing) {
                        dismissAnimated()
                        return true
                    }
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            isFocusable = true
            isFocusableInTouchMode = true
        }
        private val ownedBitmaps = mutableListOf<Bitmap>()

        // iOS-style 1/4 downsampled GPU blur layers (30x less VRAM, silky creamy blur, zero stutter)
        private val smallBlurBmp: Bitmap? = bgBmp?.let { src ->
            val dw = (src.width / 4).coerceAtLeast(64)
            val dh = (src.height / 4).coerceAtLeast(64)
            Bitmap.createScaledBitmap(src, dw, dh, true).also { ownedBitmaps.add(it) }
        }

        private val midBlurBg = ImageView(this@LiveLensOverlayService).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            if (smallBlurBmp != null) {
                setImageBitmap(smallBlurBmp)
                setRenderEffect(RenderEffect.createBlurEffect(6f, 6f, Shader.TileMode.CLAMP))
            } else {
                setBackgroundColor(Color.argb(110, 0, 0, 0))
            }
            alpha = 0f
        }
        private val fullBlurBg = ImageView(this@LiveLensOverlayService).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            if (smallBlurBmp != null) {
                setImageBitmap(smallBlurBmp)
                setRenderEffect(RenderEffect.createBlurEffect(15f, 15f, Shader.TileMode.CLAMP))
            } else {
                setBackgroundColor(Color.argb(170, 0, 0, 0))
            }
            alpha = 0f
        }
        // Subtle iOS frosted veil (light enough to keep bright photos clean, not muddy gray)
        private val veil = View(this@LiveLensOverlayService).apply {
            setBackgroundColor(Color.argb(24, 0, 0, 0))
            alpha = 0f
        }

        // Compact hardware-accelerated QR cutout + separate shadow layer (zero software layer!)
        private val liftedQrGroup = FrameLayout(this@LiveLensOverlayService)
        private val qrShadowView: ImageView
        private val qrCutoutView: ImageView

        private val cardW = (256 * dp).toInt().coerceAtMost(screenW - (32 * dp).toInt())
        private val card: LinearLayout
        private val cardBelow: Boolean
        private var currentAnim: AnimatorSet? = null
        private var addedToWindow = false
        var isDismissing = false
            private set
        var isPreviewing = false
            private set
        private var isPopped = false

        init {
            // Note: No sharpBg needed — the live Xiaomi Gallery photo underneath IS the sharp background!
            container.addView(midBlurBg, FrameLayout.LayoutParams(screenW, screenH))
            container.addView(fullBlurBg, FrameLayout.LayoutParams(screenW, screenH))
            container.addView(veil, FrameLayout.LayoutParams(screenW, screenH))

            // Build compact local bitmaps for the QR cutout and its soft drop shadow
            val pad = (28 * dp).toInt()
            val localLeft = (qr.rect.left.toInt() - pad).coerceAtLeast(0)
            val localTop = (qr.rect.top.toInt() - pad).coerceAtLeast(0)
            val localRight = (qr.rect.right.toInt() + pad).coerceAtMost(screenW)
            val localBottom = (qr.rect.bottom.toInt() + pad).coerceAtMost(screenH)
            val localW = (localRight - localLeft).coerceAtLeast(4)
            val localH = (localBottom - localTop).coerceAtLeast(4)

            val localQuad = buildLocalQuadPath(qr, localLeft.toFloat(), localTop.toFloat())

            // 1) Pre-rendered soft shadow bitmap (small local size, drawn once on CPU, animated on GPU)
            val shadowBmp = Bitmap.createBitmap(localW, localH, Bitmap.Config.ARGB_8888)
            ownedBitmaps.add(shadowBmp)
            Canvas(shadowBmp).apply {
                val sp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(135, 0, 0, 0)
                    style = Paint.Style.FILL
                    maskFilter = android.graphics.BlurMaskFilter(14f * dp, android.graphics.BlurMaskFilter.Blur.NORMAL)
                }
                save()
                translate(0f, 6f * dp)
                drawPath(localQuad, sp)
                restore()
            }
            qrShadowView = ImageView(this@LiveLensOverlayService).apply {
                scaleType = ImageView.ScaleType.FIT_XY
                setImageBitmap(shadowBmp)
                alpha = 0f
            }

            // 2) Pre-rendered crisp perspective-clipped QR bitmap (small local size, 100% GPU animated)
            val cutoutBmp = Bitmap.createBitmap(localW, localH, Bitmap.Config.ARGB_8888)
            ownedBitmaps.add(cutoutBmp)
            if (bgBmp != null && !bgBmp.isRecycled) {
                val bmRect = lastBitmapRect
                val m = Matrix().apply {
                    postScale(
                        bmRect.width().coerceAtLeast(1f) / bgBmp.width.coerceAtLeast(1).toFloat(),
                        bmRect.height().coerceAtLeast(1f) / bgBmp.height.coerceAtLeast(1).toFloat()
                    )
                    postTranslate(bmRect.left - localLeft, bmRect.top - localTop)
                }
                Canvas(cutoutBmp).apply {
                    save()
                    clipPath(localQuad)
                    drawBitmap(bgBmp, m, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
                    restore()
                }
            }
            val centerPx = cutoutBmp.getPixel(localW / 2, localH / 2)
            Log.i(TAG, "QrPeek init: hasBg=${bgBmp != null}, local=($localLeft,$localTop ${localW}x${localH}), centerPx=0x${Integer.toHexString(centerPx)}")

            qrCutoutView = ImageView(this@LiveLensOverlayService).apply {
                scaleType = ImageView.ScaleType.FIT_XY
                setImageBitmap(cutoutBmp)
            }

            liftedQrGroup.addView(qrShadowView, FrameLayout.LayoutParams(localW, localH))
            liftedQrGroup.addView(qrCutoutView, FrameLayout.LayoutParams(localW, localH))
            liftedQrGroup.pivotX = qr.rect.centerX() - localLeft
            liftedQrGroup.pivotY = qr.rect.centerY() - localTop
            val qrLp = FrameLayout.LayoutParams(localW, localH).apply {
                leftMargin = localLeft
                topMargin = localTop
            }
            container.addView(liftedQrGroup, qrLp)

            card = buildIosMenuCard(qr) { action ->
                dismissAnimated(fast = true, onFinished = action)
            }
            card.measure(
                View.MeasureSpec.makeMeasureSpec(cardW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(screenH, View.MeasureSpec.AT_MOST)
            )
            val cardH = card.measuredHeight
            val cardX = (qr.rect.centerX() - cardW / 2f).toInt()
                .coerceIn((16 * dp).toInt(), (screenW - cardW - 16 * dp).toInt().coerceAtLeast(0))
            var cardY = (qr.rect.bottom + 20 * dp).toInt()
            if (cardY + cardH > screenH - (60 * dp).toInt()) {
                cardY = (qr.rect.top - cardH - 20 * dp).toInt().coerceAtLeast((72 * dp).toInt())
                cardBelow = false
            } else {
                cardBelow = true
            }

            val cardLp = FrameLayout.LayoutParams(cardW, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = cardX
                topMargin = cardY
            }
            card.alpha = 0f
            card.scaleX = 0.76f
            card.scaleY = 0.76f
            card.pivotX = cardW / 2f
            card.pivotY = if (cardBelow) 0f else cardH.toFloat()
            card.translationY = if (cardBelow) -16f * dp else 16f * dp
            card.visibility = View.INVISIBLE
            container.addView(card, cardLp)
        }

        private fun buildLocalQuadPath(q: DetectedQr, offsetX: Float, offsetY: Float): Path {
            val path = Path()
            val pts = q.corners
            if (pts.size < 4) {
                path.addRoundRect(
                    RectF(
                        q.rect.left - offsetX - 6 * dp,
                        q.rect.top - offsetY - 6 * dp,
                        q.rect.right - offsetX + 6 * dp,
                        q.rect.bottom - offsetY + 6 * dp
                    ),
                    10 * dp, 10 * dp, Path.Direction.CW
                )
                return path
            }
            val cx = pts.map { it.x }.average().toFloat()
            val cy = pts.map { it.y }.average().toFloat()
            val expand = 1.06f
            val expanded = pts.map { p ->
                PointF(cx + (p.x - cx) * expand - offsetX, cy + (p.y - cy) * expand - offsetY)
            }
            path.moveTo(expanded[0].x, expanded[0].y)
            for (i in 1 until expanded.size) {
                path.lineTo(expanded[i].x, expanded[i].y)
            }
            path.close()
            return path
        }

        fun startPreview() {
            if (isDismissing || !Settings.canDrawOverlays(this@LiveLensOverlayService)) return
            isPreviewing = true
            hideLiveTextButton()

            val lp = createOverlayParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                0,
                0,
                touchable = false
            )
            addOverlaySafe(container, lp)
            addedToWindow = true

            val ease = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
            currentAnim?.cancel()
            currentAnim = AnimatorSet().apply {
                playTogether(
                    ObjectAnimator.ofFloat(midBlurBg, View.ALPHA, midBlurBg.alpha, 0.82f).apply {
                        duration = 300L
                        interpolator = ease
                    },
                    ObjectAnimator.ofFloat(fullBlurBg, View.ALPHA, fullBlurBg.alpha, 0.22f).apply {
                        duration = 300L
                        interpolator = ease
                    },
                    ObjectAnimator.ofFloat(veil, View.ALPHA, veil.alpha, 0.38f).apply {
                        duration = 300L
                        interpolator = ease
                    },
                    ObjectAnimator.ofFloat(qrShadowView, View.ALPHA, qrShadowView.alpha, 0.52f).apply {
                        duration = 300L
                        interpolator = ease
                    },
                    ObjectAnimator.ofFloat(liftedQrGroup, View.SCALE_X, liftedQrGroup.scaleX, 1.035f).apply {
                        duration = 300L
                        interpolator = ease
                    },
                    ObjectAnimator.ofFloat(liftedQrGroup, View.SCALE_Y, liftedQrGroup.scaleY, 1.035f).apply {
                        duration = 300L
                        interpolator = ease
                    }
                )
                start()
            }
        }

        fun popToMenu() {
            if (isDismissing || isPopped) return
            isPreviewing = false
            isPopped = true

            val touchableLp = createOverlayParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                0,
                0,
                touchable = true,
                focusable = true
            )
            if (!addedToWindow) {
                addOverlaySafe(container, touchableLp)
                addedToWindow = true
            } else {
                try {
                    wm.updateViewLayout(container, touchableLp)
                } catch (_: Throwable) {}
            }
            activeModalView = container
            container.requestFocus()
            container.setOnClickListener { dismissAnimated() }
            card.visibility = View.VISIBLE

            val iosEaseOut = PathInterpolator(0.20f, 0.90f, 0.25f, 1.0f)
            val iosSpring = IosSpringInterpolator(damping = 0.76f, omega = 9.5f)
            currentAnim?.cancel()
            currentAnim = AnimatorSet().apply {
                playTogether(
                    ObjectAnimator.ofFloat(midBlurBg, View.ALPHA, midBlurBg.alpha, 1f).apply {
                        duration = 420L
                        interpolator = iosEaseOut
                    },
                    ObjectAnimator.ofFloat(fullBlurBg, View.ALPHA, fullBlurBg.alpha, 1f).apply {
                        duration = 500L
                        interpolator = iosEaseOut
                    },
                    ObjectAnimator.ofFloat(veil, View.ALPHA, veil.alpha, 1f).apply {
                        duration = 460L
                        interpolator = iosEaseOut
                    },
                    ObjectAnimator.ofFloat(qrShadowView, View.ALPHA, qrShadowView.alpha, 1f).apply {
                        duration = 420L
                        interpolator = iosEaseOut
                    },
                    ObjectAnimator.ofFloat(liftedQrGroup, View.SCALE_X, liftedQrGroup.scaleX, 1.06f).apply {
                        duration = 500L
                        interpolator = iosSpring
                    },
                    ObjectAnimator.ofFloat(liftedQrGroup, View.SCALE_Y, liftedQrGroup.scaleY, 1.06f).apply {
                        duration = 500L
                        interpolator = iosSpring
                    },
                    ObjectAnimator.ofFloat(card, View.ALPHA, 0f, 1f).apply {
                        startDelay = 85L
                        duration = 320L
                        interpolator = iosEaseOut
                    },
                    ObjectAnimator.ofFloat(card, View.SCALE_X, 0.76f, 1f).apply {
                        startDelay = 85L
                        duration = 520L
                        interpolator = iosSpring
                    },
                    ObjectAnimator.ofFloat(card, View.SCALE_Y, 0.76f, 1f).apply {
                        startDelay = 85L
                        duration = 520L
                        interpolator = iosSpring
                    },
                    ObjectAnimator.ofFloat(card, View.TRANSLATION_Y, card.translationY, 0f).apply {
                        startDelay = 85L
                        duration = 520L
                        interpolator = iosSpring
                    }
                )
                start()
            }
        }

        fun openDirectly() {
            hideLiveTextButton()
            popToMenu()
        }

        fun cancelPreview() {
            if (!isPreviewing || isPopped || isDismissing) return
            dismissAnimated(fast = true)
        }

        fun dismissAnimated(fast: Boolean = false, onFinished: (() -> Unit)? = null) {
            if (isDismissing) return
            isDismissing = true
            isPreviewing = false
            container.setOnClickListener(null)
            currentAnim?.cancel()

            // Immediately release touch & focus so Gallery stays responsive at 0ms while fade-out plays
            if (addedToWindow && container.isAttachedToWindow) {
                try {
                    val passThroughLp = createOverlayParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        0,
                        0,
                        touchable = false,
                        focusable = false
                    )
                    wm.updateViewLayout(container, passThroughLp)
                } catch (_: Throwable) {}
            }

            val dur = if (fast) 170L else 260L
            val iosEaseOut = PathInterpolator(0.25f, 0.1f, 0.25f, 1.0f)
            val anims = mutableListOf<Animator>(
                ObjectAnimator.ofFloat(fullBlurBg, View.ALPHA, fullBlurBg.alpha, 0f).apply {
                    duration = (dur * 0.9f).toLong()
                    interpolator = iosEaseOut
                },
                ObjectAnimator.ofFloat(midBlurBg, View.ALPHA, midBlurBg.alpha, 0f).apply {
                    duration = dur
                    interpolator = iosEaseOut
                },
                ObjectAnimator.ofFloat(veil, View.ALPHA, veil.alpha, 0f).apply {
                    duration = dur
                    interpolator = iosEaseOut
                },
                ObjectAnimator.ofFloat(qrShadowView, View.ALPHA, qrShadowView.alpha, 0f).apply {
                    duration = dur
                    interpolator = iosEaseOut
                },
                ObjectAnimator.ofFloat(liftedQrGroup, View.SCALE_X, liftedQrGroup.scaleX, 1f).apply {
                    duration = dur
                    interpolator = iosEaseOut
                },
                ObjectAnimator.ofFloat(liftedQrGroup, View.SCALE_Y, liftedQrGroup.scaleY, 1f).apply {
                    duration = dur
                    interpolator = iosEaseOut
                }
            )
            if (isPopped) {
                val cardDur = if (fast) 130L else 190L
                val collapseDy = if (cardBelow) -10f * dp else 10f * dp
                anims.add(ObjectAnimator.ofFloat(card, View.ALPHA, card.alpha, 0f).apply {
                    duration = cardDur
                    interpolator = iosEaseOut
                })
                anims.add(ObjectAnimator.ofFloat(card, View.SCALE_X, card.scaleX, 0.80f).apply {
                    duration = cardDur
                    interpolator = iosEaseOut
                })
                anims.add(ObjectAnimator.ofFloat(card, View.SCALE_Y, card.scaleY, 0.80f).apply {
                    duration = cardDur
                    interpolator = iosEaseOut
                })
                anims.add(ObjectAnimator.ofFloat(card, View.TRANSLATION_Y, card.translationY, collapseDy).apply {
                    duration = cardDur
                    interpolator = iosEaseOut
                })
            }
            currentAnim = AnimatorSet().apply {
                playTogether(anims)
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        cleanupImmediate(restoreButton = true)
                        if (onFinished != null) {
                            mainHandler.post { onFinished() }
                        }
                    }
                })
                start()
            }
        }

        fun cleanupImmediate(restoreButton: Boolean = false) {
            isDismissing = true
            isPreviewing = false
            currentAnim?.cancel()
            currentAnim = null
            if (addedToWindow) {
                removeOverlaySafe(container)
                addedToWindow = false
            }
            for (b in ownedBitmaps) {
                if (!b.isRecycled) {
                    try { b.recycle() } catch (_: Throwable) {}
                }
            }
            ownedBitmaps.clear()
            if (activeModalView === container) activeModalView = null
            if (activeQrPeek === this) activeQrPeek = null
            if (restoreButton && inPhotoView && activeModalView == null) {
                renderCleanLiveTextButton(currentQrs.isNotEmpty() || currentLines.isNotEmpty())
            }
        }
    }

    private fun buildIosMenuCard(qr: DetectedQr, onAction: (() -> Unit) -> Unit): LinearLayout {
        val pal = HyperOsTheme.palette(this)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = SquircleDrawable(
                fillColor = pal.popupSurface,
                cornerRadiusPx = 22f * dp,
                strokeColor = pal.edgeStroke,
                strokeWidthPx = 0.6f * dp
            )
            elevation = 18f * dp
            outlineSpotShadowColor = pal.shadowSpot
            outlineAmbientShadowColor = pal.shadowAmbient
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
            setPadding(0, (4 * dp).toInt(), 0, (6 * dp).toInt())
            isClickable = true
        }

        // Header preview (URL / QR text)
        val header = TextView(this).apply {
            text = qr.display
            textSize = 12.5f
            setTextColor(pal.onSurfaceSecondary)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding((20 * dp).toInt(), (11 * dp).toInt(), (20 * dp).toInt(), (10 * dp).toInt())
        }
        card.addView(header)

        // Subtle inset divider separating preview header from HyperOS clean action rows
        val headerDiv = View(this).apply {
            setBackgroundColor(pal.divider)
        }
        card.addView(
            headerDiv,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (0.6f * dp).toInt().coerceAtLeast(1)
            ).apply {
                setMargins((20 * dp).toInt(), 0, (20 * dp).toInt(), (4 * dp).toInt())
            }
        )

        fun addRow(label: String, iconType: IosIconView.IconType, action: () -> Unit) {
            val pressBg = SquircleDrawable(
                fillColor = pal.pressOverlay,
                cornerRadiusPx = 13f * dp
            )
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((14 * dp).toInt(), (13 * dp).toInt(), (14 * dp).toInt(), (13 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins((6 * dp).toInt(), 0, (6 * dp).toInt(), 0)
                }
                isClickable = true
                setOnTouchListener { v, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> v.background = pressBg
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.background = null
                    }
                    false
                }
                setOnClickListener {
                    onAction(action)
                }
            }
            // MIUIX OverlayListPopup standard: leading icon (19dp) + 14dp gap + medium body label
            val iconSize = (19 * dp).toInt()
            val icon = IosIconView(this, iconType, pal.onSurface).apply {
                layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply {
                    rightMargin = (14 * dp).toInt()
                }
            }
            val tv = TextView(this).apply {
                text = label
                textSize = 15.5f
                setTextColor(pal.onSurface)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(icon)
            row.addView(tv)
            card.addView(row)
        }

        val s = AppStrings.of(this)
        when (qr.type) {
            "URL" -> {
                addRow(s.openInBrowser, IosIconView.IconType.COMPASS) { openUrl(qr.raw) }
                addRow(s.copyLink, IosIconView.IconType.COPY) { copyText(qr.raw, s.copiedLink) }
                addRow(s.shareEllipsis, IosIconView.IconType.SHARE) { shareText(qr.raw) }
            }
            "WIFI" -> {
                val ssid = qr.wifiSsid.ifEmpty { "Wi-Fi" }
                addRow(s.joinWifiFmt(ssid), IosIconView.IconType.WIFI) {
                    if (qr.wifiPass.isNotEmpty()) copyText(qr.wifiPass, s.copiedWifiPass)
                    try {
                        startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Throwable) {}
                }
                if (qr.wifiPass.isNotEmpty()) {
                    addRow(s.copyPassword, IosIconView.IconType.COPY) { copyText(qr.wifiPass, s.copiedPass) }
                }
                addRow(s.shareEllipsis, IosIconView.IconType.SHARE) { shareText(qr.display) }
            }
            "PHONE" -> {
                val num = qr.raw.removePrefix("tel:")
                addRow(s.callPhone, IosIconView.IconType.PHONE) { dialPhone(num) }
                addRow(s.copyNumber, IosIconView.IconType.COPY) { copyText(num, s.copiedNumber) }
                addRow(s.shareEllipsis, IosIconView.IconType.SHARE) { shareText(num) }
            }
            "EMAIL" -> {
                addRow(s.sendEmail, IosIconView.IconType.SHARE) {
                    try {
                        val uri = if (qr.raw.startsWith("mailto:", true)) qr.raw else "mailto:${qr.raw}"
                        startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Throwable) {
                        copyText(qr.raw, s.copiedEmail)
                    }
                }
                addRow(s.copyEmail, IosIconView.IconType.COPY) { copyText(qr.raw, s.copiedEmail) }
            }
            else -> {
                addRow(s.copyContent, IosIconView.IconType.COPY) { copyText(qr.raw, s.copiedQr) }
                addRow(s.searchInBrowser, IosIconView.IconType.COMPASS) {
                    openUrl("https://www.google.com/search?q=${Uri.encode(qr.raw)}")
                }
                addRow(s.shareEllipsis, IosIconView.IconType.SHARE) { shareText(qr.raw) }
            }
        }
        return card
    }

    private fun openSelectionOverlay(
        fullMode: Boolean,
        initialWordIndex: Int,
        scanningStage2: Boolean = false
    ) {
        val initialLines = if (scanningStage2 && currentLines.isEmpty()) {
            currentDetBoxes.map { b ->
                DetectedLine(
                    text = "",
                    rect = b.rect,
                    wordStart = -1,
                    wordEnd = -1,
                    centerX = b.centerX,
                    centerY = b.centerY,
                    obWidth = b.width,
                    obHeight = b.height,
                    angleDeg = b.angleDeg
                )
            }
        } else {
            currentLines
        }
        if ((currentWords.isEmpty() && initialLines.isEmpty() && currentQrs.isEmpty()) || !Settings.canDrawOverlays(this)) return
        val savedBtnRect = RectF(liveTextBtnRect)
        hideAllOverlays()
        val clipTop = if (lastGalleryChromeVisible) screenH * 0.118f else 0f
        val clipBottom = if (lastGalleryChromeVisible) screenH * 0.890f else screenH.toFloat()
        val playContourGlowOnce = fullMode && (lastPhotoKey.isEmpty() || glowedTextPhotoKeys.add(lastPhotoKey))
        val sv = InteractiveSelectionView(
            context = this,
            initialWords = currentWords,
            initialLines = initialLines,
            qrs = currentQrs,
            liveTextBtnRect = savedBtnRect,
            contentClipTop = clipTop,
            contentClipBottom = clipBottom,
            initialFullMode = fullMode,
            initialWordIndex = initialWordIndex,
            initialScanningStage2 = scanningStage2 && currentLines.isEmpty(),
            playContourGlowOnce = playContourGlowOnce,
            onCopy = { txt -> copyText(txt) },
            onShare = { txt ->
                dismissModal(animated = false)
                mainHandler.post { shareText(txt) }
            },
            onOpenUrl = { url ->
                dismissModal(animated = false)
                mainHandler.post { openUrl(url) }
            },
            onDial = { phone ->
                dismissModal(animated = false)
                mainHandler.post { dialPhone(phone) }
            },
            onQrTapped = { qr ->
                hapticPop()
                openIosQrContextMenu(qr)
            },
            onTickHaptic = { hapticTick() },
            onClose = { dismissModal(animated = true) },
            onCloseImmediate = { dismissModal(animated = false) }
        )
        val lp = createOverlayParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            0,
            0,
            touchable = true,
            focusable = true
        )
        addOverlaySafe(sv, lp)
        activeModalView = sv
        sv.requestFocus()
        sv.playEnterAnimation()
    }

    private fun dismissModal(animated: Boolean = true) {
        val modal = activeModalView ?: return
        activeModalView = null
        val sv = modal as? InteractiveSelectionView
        if (animated && sv != null && sv.isAttachedToWindow) {
            // Immediately release touch & focus so Xiaomi Gallery responds at 0ms while fade-out finishes
            try {
                val passThroughLp = createOverlayParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    0,
                    0,
                    touchable = false,
                    focusable = false
                )
                wm.updateViewLayout(sv, passThroughLp)
            } catch (_: Throwable) {}
            exitingModalView = sv
            sv.playExitAnimation {
                if (exitingModalView === sv) exitingModalView = null
                removeOverlaySafe(sv)
                if (inPhotoView && activeModalView == null && activeQrPeek == null) {
                    renderCleanLiveTextButton(
                        currentQrs.isNotEmpty() || currentLines.isNotEmpty() || currentDetBoxes.isNotEmpty(),
                        animate = false
                    )
                }
            }
        } else {
            sv?.cancelAnimations()
            removeOverlaySafe(modal)
            if (inPhotoView && activeModalView == null && activeQrPeek == null) {
                renderCleanLiveTextButton(
                    currentQrs.isNotEmpty() || currentLines.isNotEmpty() || currentDetBoxes.isNotEmpty(),
                    animate = false
                )
            }
        }
    }

    private fun hideLiveTextButton(animated: Boolean = false) {
        val btn = liveTextBtnView ?: return
        liveTextBtnView = null
        liveTextBtnRect.setEmpty()
        if (animated && btn.isAttachedToWindow && !btn.isExiting) {
            btn.animateOut { removeOverlaySafe(btn) }
        } else {
            btn.cancelAnimations()
            removeOverlaySafe(btn)
        }
    }

    private fun hideAllOverlays() {
        hideLiveTextButton(animated = false)
        activeQrPeek?.cleanupImmediate(restoreButton = false)
        activeQrPeek = null
        (exitingModalView as? InteractiveSelectionView)?.cancelAnimations()
        removeOverlaySafe(exitingModalView)
        exitingModalView = null
        (activeModalView as? InteractiveSelectionView)?.cancelAnimations()
        removeOverlaySafe(activeModalView)
        activeModalView = null
    }

    private fun createOverlayParams(
        w: Int,
        h: Int,
        x: Int,
        y: Int,
        touchable: Boolean,
        focusable: Boolean = false
    ): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!focusable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return WindowManager.LayoutParams(
            w,
            h,
            x,
            y,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        }
    }

    private fun addOverlaySafe(v: View, lp: WindowManager.LayoutParams) {
        try { wm.addView(v, lp) } catch (t: Throwable) { Log.e(TAG, "addView failed: ${t.message}") }
    }

    private fun removeOverlaySafe(v: View?) {
        if (v == null) return
        try { wm.removeView(v) } catch (_: Throwable) {}
    }

    private fun replaceLastBitmap(newBmp: Bitmap) {
        val old = lastScreenBitmap
        lastScreenBitmap = newBmp
        if (old != null && old !== newBmp && !old.isRecycled) {
            try { old.recycle() } catch (_: Throwable) {}
        }
    }

    private fun recycleLastBitmap() {
        val old = lastScreenBitmap
        lastScreenBitmap = null
        if (old != null && !old.isRecycled) {
            try { old.recycle() } catch (_: Throwable) {}
        }
    }

    private fun hapticPop() {
        try {
            val vib = getSystemService(Vibrator::class.java) ?: return
            if (vib.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK)) {
                val eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.55f)
                    .compose()
                vib.vibrate(eff)
            } else {
                vib.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
            }
        } catch (_: Throwable) {}
    }

    private fun hapticTextPop() {
        try {
            val vib = getSystemService(Vibrator::class.java) ?: return
            if (vib.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK)) {
                val eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.32f)
                    .compose()
                vib.vibrate(eff)
            } else if (vib.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK)) {
                val eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.25f)
                    .compose()
                vib.vibrate(eff)
            } else {
                vib.vibrate(VibrationEffect.createOneShot(7L, 32))
            }
        } catch (_: Throwable) {}
    }

    private fun hapticTick() {
        try {
            val now = System.currentTimeMillis()
            if (now - lastTickMs < 20L) return
            lastTickMs = now
            val vib = getSystemService(Vibrator::class.java) ?: return
            if (vib.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK)) {
                val eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.20f)
                    .compose()
                vib.vibrate(eff)
            } else if (vib.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK)) {
                val eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.16f)
                    .compose()
                vib.vibrate(eff)
            } else {
                vib.vibrate(VibrationEffect.createOneShot(5L, 22))
            }
        } catch (_: Throwable) {}
    }

    private fun openUrl(url: String) {
        try {
            val fixed = if (url.startsWith("http://", true) || url.startsWith("https://", true)) url else "https://$url"
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fixed)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
            copyText(url, AppStrings.of(this).copiedLink)
        }
    }

    private fun dialPhone(phone: String) {
        try {
            startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
            copyText(phone, AppStrings.of(this).copiedNumber)
        }
    }

    private fun shareText(text: String) {
        val s = AppStrings.of(this)
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(send, s.shareTitle).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
            copyText(text, s.copiedQr)
        }
    }

    private fun copyText(text: String, msg: String? = null) {
        if (text.isEmpty()) return
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("LiveLens", text))
        Toast.makeText(this, msg ?: AppStrings.of(this).copiedText, Toast.LENGTH_SHORT).show()
    }

    private fun mapBarcodeType(valueType: Int, raw: String): String {
        return when {
            valueType == Barcode.TYPE_URL ||
                raw.startsWith("http://", true) ||
                raw.startsWith("https://", true) -> "URL"
            valueType == Barcode.TYPE_WIFI -> "WIFI"
            valueType == Barcode.TYPE_PHONE -> "PHONE"
            valueType == Barcode.TYPE_EMAIL -> "EMAIL"
            else -> "TEXT"
        }
    }

    /**
     * Detects the vertical non-black content band in a Gallery screenshot so solid black
     * letterbox bars are cropped out before feeding to ML Kit (prevents internal downscaling).
     */
    private fun detectNonBlackVerticalBand(bmp: Bitmap): Pair<Int, Int> {
        val bw = bmp.width
        val bh = bmp.height
        val minY = (bh * 0.045f).toInt().coerceIn(0, bh - 1)
        val maxY = (bh * 0.915f).toInt().coerceIn(minY + 1, bh)
        val sampleCols = 14
        val stepX = (bw / (sampleCols + 1)).coerceAtLeast(1)

        fun rowIsBlack(y: Int): Boolean {
            var x = stepX
            while (x < bw - stepX) {
                val p = bmp.getPixel(x, y)
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                if (r > 18 || g > 18 || b > 18) return false
                x += stepX
            }
            return true
        }

        var top = minY
        while (top < maxY - 32 && rowIsBlack(top)) top += 4
        var bot = maxY - 1
        while (bot > top + 32 && rowIsBlack(bot)) bot -= 4

        val pad = 16
        val finalTop = (top - pad).coerceAtLeast(minY)
        val finalBot = (bot + pad).coerceAtMost(maxY)
        return if (finalBot - finalTop < 80) (minY to maxY) else (finalTop to finalBot)
    }

    private data class OrientedToken(
        val text: String,
        val rect: RectF,
        val spaceBefore: Boolean,
        val uStart: Float,
        val uEnd: Float
    )

    private fun segmentOrientedLine(res: OcrLineResult): List<OrientedToken> {
        val compactBuilder = StringBuilder()
        val hadSpaceBefore = ArrayList<Boolean>(res.text.length)
        var pendingSpace = false
        for (ch in res.text) {
            if (ch.isWhitespace()) {
                if (compactBuilder.isNotEmpty()) pendingSpace = true
            } else {
                compactBuilder.append(ch)
                hadSpaceBefore.add(pendingSpace)
                pendingSpace = false
            }
        }
        val compact = compactBuilder.toString()
        if (compact.isEmpty()) return emptyList()
        val hasCjk = compact.any { isCjkChar(it) }
        val weights = FloatArray(compact.length) { ci ->
            val extra = if (hadSpaceBefore[ci]) 34f else 0f
            charVisualWeight(compact, ci, hasCjk) + extra
        }
        val totalW = weights.sum().coerceAtLeast(1f)
        val rad = Math.toRadians(res.angleDeg.toDouble())
        val cosA = kotlin.math.cos(rad).toFloat()
        val sinA = kotlin.math.sin(rad).toFloat()
        val halfH = res.obHeight * 0.5f

        val out = ArrayList<OrientedToken>(compact.length)
        var acc = 0f
        for (ci in compact.indices) {
            val spExtra = if (hadSpaceBefore[ci]) 34f else 0f
            val u0 = ((acc + spExtra * 0.65f) / totalW).coerceIn(0f, 1f)
            acc += weights[ci]
            val u1 = (acc / totalW).coerceIn(u0, 1f)
            val l0 = -res.obWidth * 0.5f + u0 * res.obWidth
            val l1 = -res.obWidth * 0.5f + u1 * res.obWidth
            // Screen-space AABB of this rotated character (used for drag proximity & fallbacks)
            val x0 = res.centerX + l0 * cosA - (-halfH) * sinA
            val y0 = res.centerY + l0 * sinA + (-halfH) * cosA
            val x1 = res.centerX + l1 * cosA - (-halfH) * sinA
            val y1 = res.centerY + l1 * sinA + (-halfH) * cosA
            val x2 = res.centerX + l1 * cosA - halfH * sinA
            val y2 = res.centerY + l1 * sinA + halfH * cosA
            val x3 = res.centerX + l0 * cosA - halfH * sinA
            val y3 = res.centerY + l0 * sinA + halfH * cosA
            val cr = RectF(
                minOf(x0, x1, x2, x3),
                minOf(y0, y1, y2, y3),
                maxOf(x0, x1, x2, x3),
                maxOf(y0, y1, y2, y3)
            )
            out.add(OrientedToken(compact[ci].toString(), cr, hadSpaceBefore[ci], u0, u1))
        }
        return out
    }

    private fun isCjkChar(ch: Char): Boolean {
        val code = ch.code
        return (code in 0x4E00..0x9FFF) ||
            (code in 0x3400..0x4DBF) ||
            (code in 0x3000..0x303F) ||
            (code in 0xFF00..0xFFEF)
    }

    private fun charVisualWeight(text: String, idx: Int, hasCjk: Boolean): Float {
        val ch = text[idx]
        if (hasCjk && ch in ",.:;!?()\"'") {
            val prevCjk = idx > 0 && isCjkChar(text[idx - 1])
            val nextCjk = idx + 1 < text.length && isCjkChar(text[idx + 1])
            if (prevCjk || nextCjk) {
                // ML Kit often emits ASCII punctuation for full-width Chinese punctuation (e.g. ，、：)
                return 96f
            }
        }
        return charMeasurePaint.measureText(ch.toString()).coerceAtLeast(18f)
    }

    /**
     * Pixel-accurate character segmentation inside an ML Kit element:
     * 1. Computes 1D horizontal ink density profile from the actual screen bitmap.
     * 2. Splits wide blank gaps (> 0.55 * lineHeight, e.g. two columns merged into one Element)
     *    into separate visual ink runs so internal whitespace never stretches character widths.
     * 3. Snaps every internal character boundary to the nearest zero-ink (or minimum-ink) valley
     *    between glyphs so highlights align cleanly to real character edges.
     */
    private fun segmentElementByPixels(
        bmp: Bitmap,
        rawRect: RectF,
        text: String,
        offsetX: Float,
        offsetY: Float,
        scaleX: Float,
        scaleY: Float,
        spaceBeforeFirst: Boolean
    ): List<Triple<String, RectF, Boolean>> {
        val compactBuilder = StringBuilder()
        val hadSpaceBefore = ArrayList<Boolean>(text.length)
        var pendingSpace = spaceBeforeFirst
        for (ch in text) {
            if (ch.isWhitespace()) {
                if (compactBuilder.isNotEmpty()) pendingSpace = true
            } else {
                compactBuilder.append(ch)
                hadSpaceBefore.add(pendingSpace)
                pendingSpace = false
            }
        }
        val compact = compactBuilder.toString()
        if (compact.isEmpty()) return emptyList()
        val hasCjk = compact.any { isCjkChar(it) }
        val weights = FloatArray(compact.length) { ci -> charVisualWeight(compact, ci, hasCjk) }

        fun fallbackProportional(rect: RectF): List<Triple<String, RectF, Boolean>> {
            val totalW = weights.sum().coerceAtLeast(1f)
            val out = ArrayList<Triple<String, RectF, Boolean>>(compact.length)
            var curL = rect.left
            for (ci in compact.indices) {
                val segW = rect.width() * (weights[ci] / totalW)
                val nextR = if (ci == compact.lastIndex) rect.right else (curL + segW)
                out.add(Triple(compact[ci].toString(), RectF(curL, rect.top, nextR, rect.bottom), hadSpaceBefore[ci]))
                curL = nextR
            }
            return out
        }

        if (bmp.isRecycled || scaleX <= 0f || scaleY <= 0f) return fallbackProportional(rawRect)
        val bw = bmp.width
        val bh = bmp.height
        val x0 = ((rawRect.left - offsetX) / scaleX).toInt().coerceIn(0, bw - 1)
        val x1 = ((rawRect.right - offsetX) / scaleX).toInt().coerceIn(x0 + 1, bw)
        val y0 = ((rawRect.top - offsetY) / scaleY).toInt().coerceIn(0, bh - 1)
        val y1 = ((rawRect.bottom - offsetY) / scaleY).toInt().coerceIn(y0 + 1, bh)
        val w = x1 - x0
        val h = y1 - y0
        if (w < 6 || h < 4) return fallbackProportional(rawRect)

        val pixels = IntArray(w * h)
        try {
            bmp.getPixels(pixels, 0, w, x0, y0, w, h)
        } catch (_: Throwable) {
            return fallbackProportional(rawRect)
        }

        // Estimate background luminance from top & bottom border rows
        val bgSamples = IntArray(16)
        var nBg = 0
        val stepX = (w / 7).coerceAtLeast(1)
        var sx = 0
        while (sx < w && nBg < 8) {
            bgSamples[nBg++] = luma(pixels[sx])
            sx += stepX
        }
        val botRowOff = (h - 1) * w
        sx = 0
        while (sx < w && nBg < 16) {
            bgSamples[nBg++] = luma(pixels[botRowOff + sx])
            sx += stepX
        }
        bgSamples.sort(0, nBg)
        val bgLuma = bgSamples[nBg / 2]

        // 1D vertical ink projection across full glyph height (only skip 1px outer border if tall enough)
        // so top/bottom strokes of glyphs like 可/丁/一/二/T are never clipped.
        val sy0 = if (h >= 12) 1 else 0
        val sy1 = if (h >= 12) h - 1 else h
        val colInk = IntArray(w)
        val inkThresh = 22
        for (y in sy0 until sy1) {
            val rowOff = y * w
            for (x in 0 until w) {
                if (kotlin.math.abs(luma(pixels[rowOff + x]) - bgLuma) >= inkThresh) {
                    colInk[x]++
                }
            }
        }

        // Find tight outer ink bounds
        var firstInk = 0
        while (firstInk < w && colInk[firstInk] == 0) firstInk++
        var lastInk = w - 1
        while (lastInk > firstInk && colInk[lastInk] == 0) lastInk--
        if (lastInk - firstInk < 3) return fallbackProportional(rawRect)

        // Split wide blank gaps (> 1.10 * h, e.g. two columns like "申请原因      包装/商品破损")
        // into separate visual ink runs. Keep threshold > 1.0 * h so full-width CJK punctuation
        // trailing whitespace (e.g. ，、。 which is ~0.6-0.8 * h) never falsely splits a sentence.
        val bigGapThresh = (h * 1.10f).toInt().coerceAtLeast(8)
        val runs = mutableListOf<IntRange>()
        var runStart = firstInk
        var x = firstInk
        while (x <= lastInk) {
            if (colInk[x] == 0) {
                var gapEnd = x
                while (gapEnd <= lastInk && colInk[gapEnd] == 0) gapEnd++
                val gapLen = gapEnd - x
                if (gapLen >= bigGapThresh && x > runStart) {
                    runs.add(runStart until x)
                    runStart = gapEnd
                }
                x = gapEnd
            } else {
                x++
            }
        }
        if (runStart <= lastInk) runs.add(runStart..lastInk)
        if (runs.isEmpty()) return fallbackProportional(rawRect)

        // When a short token splits into more ink runs than characters (e.g. disconnected strokes or noise),
        // merge the closest adjacent runs until each run can hold at least 1 character.
        while (runs.size > compact.length) {
            var bestIdx = 0
            var bestGap = Int.MAX_VALUE
            for (i in 0 until runs.size - 1) {
                val gap = runs[i + 1].first - runs[i].last
                if (gap < bestGap) {
                    bestGap = gap
                    bestIdx = i
                }
            }
            runs[bestIdx] = runs[bestIdx].first..runs[bestIdx + 1].last
            runs.removeAt(bestIdx + 1)
        }

        // Allocate characters across runs proportionally by visual ink width vs char weight
        val totalRunW = runs.sumOf { (it.last - it.first + 1).toDouble() }.toFloat().coerceAtLeast(1f)
        val totalCharW = weights.sum().coerceAtLeast(1f)
        val runCharRanges = mutableListOf<Pair<IntRange, IntRange>>() // (pixelRange, charRange)
        var charCursor = 0
        var accRunW = 0f
        var accCharW = 0f
        for (ri in runs.indices) {
            val run = runs[ri]
            accRunW += (run.last - run.first + 1).toFloat()
            val targetCharEnd = if (ri == runs.lastIndex) {
                compact.length
            } else {
                val targetW = totalCharW * (accRunW / totalRunW)
                val minAllowed = (charCursor + 1).coerceAtMost(compact.length)
                val maxAllowed = (compact.length - (runs.size - 1 - ri)).coerceAtLeast(minAllowed)
                var bestEnd = minAllowed
                var bestDiff = Float.MAX_VALUE
                var wSum = accCharW
                for (c in charCursor until maxAllowed) {
                    wSum += weights[c]
                    val diff = kotlin.math.abs(wSum - targetW)
                    if (diff < bestDiff) {
                        bestDiff = diff
                        bestEnd = c + 1
                    }
                }
                bestEnd.coerceIn(minAllowed, maxAllowed)
            }
            for (c in charCursor until targetCharEnd) accCharW += weights[c]
            runCharRanges.add(run to (charCursor until targetCharEnd))
            charCursor = targetCharEnd
        }

        // Inside each ink run, place weighted boundaries and snap each internal boundary to the nearest ink valley
        val out = ArrayList<Triple<String, RectF, Boolean>>(compact.length)
        for ((ri, pair) in runCharRanges.withIndex()) {
            val (pxRange, chRange) = pair
            val nChars = chRange.last - chRange.first + 1
            if (nChars <= 0) continue
            val runL = pxRange.first
            val runR = pxRange.last + 1
            val runW = (runR - runL).toFloat().coerceAtLeast(1f)

            // Adjust outer punctuation ink weight: firstInk/lastInk trims the empty half of
            // full-width CJK punctuation at the start/end of a run, so its actual ink width is ~0.35x.
            val runWeights = FloatArray(nChars) { k ->
                val ci = chRange.first + k
                val ch = compact[ci]
                var wt = weights[ci]
                if (k == nChars - 1 && ch in "，、。：；！？）》】”’") {
                    wt *= 0.35f
                } else if (k == 0 && ch in "（《【“‘") {
                    wt *= 0.35f
                }
                wt
            }

            var subTotalW = 0f
            for (k in 0 until nChars) subTotalW += runWeights[k]
            subTotalW = subTotalW.coerceAtLeast(1f)

            val bounds = IntArray(nChars + 1)
            bounds[0] = runL
            bounds[nChars] = runR
            var cumW = 0f
            for (k in 1 until nChars) {
                cumW += runWeights[k - 1]
                bounds[k] = if (runR - runL >= 2) {
                    (runL + runW * (cumW / subTotalW)).toInt().coerceIn(runL + 1, runR - 1)
                } else {
                    runL
                }
            }

            // Snap each internal boundary to the nearest minimum-ink / zero-ink valley
            for (k in 1 until nChars) {
                val expected = bounds[k]
                val prevW = (expected - bounds[k - 1]).coerceAtLeast(4)
                val nextW = (bounds[k + 1] - expected).coerceAtLeast(4)
                val radius = (minOf(prevW, nextW) * 0.22f).toInt().coerceAtLeast(2)
                val sMin = (expected - radius).coerceAtLeast(bounds[k - 1] + 2)
                val sMax = (expected + radius).coerceAtMost(bounds[k + 1] - 2)
                if (sMin < sMax) {
                    var minInk = Int.MAX_VALUE
                    for (c in sMin..sMax) {
                        if (colInk[c] < minInk) minInk = colInk[c]
                    }
                    // Pick the valley closest to expected; when true zero-ink gaps exist, never merge 1px strokes into the gap
                    val valleyThresh = if (minInk == 0) 0 else minInk + 1
                    var bestCol = expected
                    var bestDist = Int.MAX_VALUE
                    var c = sMin
                    while (c <= sMax) {
                        if (colInk[c] <= valleyThresh) {
                            var vEnd = c
                            while (vEnd <= sMax && colInk[vEnd] <= valleyThresh) vEnd++
                            val center = (c + vEnd - 1) / 2
                            val dist = kotlin.math.abs(center - expected)
                            if (dist < bestDist) {
                                bestDist = dist
                                bestCol = center
                            }
                            c = vEnd
                        } else {
                            c++
                        }
                    }
                    bounds[k] = bestCol
                }
            }

            for (k in 0 until nChars) {
                val ci = chRange.first + k
                val cLeft = offsetX + (x0 + bounds[k]) * scaleX
                val cRight = offsetX + (x0 + bounds[k + 1]) * scaleX
                val spBefore = hadSpaceBefore[ci] || ((k == 0) && ri > 0)
                out.add(Triple(compact[ci].toString(), RectF(cLeft, rawRect.top, cRight, rawRect.bottom), spBefore))
            }
        }
        return out
    }

    private fun luma(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (r * 77 + g * 150 + b * 29) ushr 8
    }

    private fun padRect(r: RectF, pad: Float) = RectF(r.left - pad, r.top - pad, r.right + pad, r.bottom + pad)

    private fun createNotificationChannel() {
        val s = AppStrings.of(this)
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, s.notifChannelName, NotificationManager.IMPORTANCE_MIN).apply {
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val s = AppStrings.of(this)
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(s.notifTitle)
            .setContentText(s.notifText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    // ==================== HyperOS / MIUIX Custom Views ====================

    private class IosIconView(
        ctx: Context,
        private val type: IconType,
        tintColor: Int = Color.parseColor("#191919")
    ) : View(ctx) {
        enum class IconType { COMPASS, COPY, SHARE, WIFI, PHONE }

        private val dp = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tintColor
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * dp
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h / 2f
            val r = minOf(w, h) * 0.42f
            when (type) {
                IconType.COMPASS -> {
                    canvas.drawCircle(cx, cy, r, paint)
                    val p = Path().apply {
                        moveTo(cx + r * 0.42f, cy - r * 0.42f)
                        lineTo(cx + r * 0.14f, cy + r * 0.14f)
                        lineTo(cx - r * 0.42f, cy + r * 0.42f)
                        lineTo(cx - r * 0.14f, cy - r * 0.14f)
                        close()
                    }
                    canvas.drawPath(p, paint)
                }
                IconType.COPY -> {
                    canvas.drawRoundRect(RectF(cx - r * 0.8f, cy - r * 0.4f, cx + r * 0.35f, cy + r * 0.85f), 2.5f * dp, 2.5f * dp, paint)
                    val back = Path().apply {
                        moveTo(cx - r * 0.35f, cy - r * 0.4f)
                        lineTo(cx - r * 0.35f, cy - r * 0.85f)
                        lineTo(cx + r * 0.8f, cy - r * 0.85f)
                        lineTo(cx + r * 0.8f, cy + r * 0.4f)
                        lineTo(cx + r * 0.35f, cy + r * 0.4f)
                    }
                    canvas.drawPath(back, paint)
                }
                IconType.SHARE -> {
                    // Box with upward arrow (iOS share icon)
                    val box = Path().apply {
                        moveTo(cx - r * 0.35f, cy - r * 0.15f)
                        lineTo(cx - r * 0.75f, cy - r * 0.15f)
                        lineTo(cx - r * 0.75f, cy + r * 0.85f)
                        lineTo(cx + r * 0.75f, cy + r * 0.85f)
                        lineTo(cx + r * 0.75f, cy - r * 0.15f)
                        lineTo(cx + r * 0.35f, cy - r * 0.15f)
                    }
                    canvas.drawPath(box, paint)
                    canvas.drawLine(cx, cy + r * 0.3f, cx, cy - r * 0.85f, paint)
                    canvas.drawLine(cx - r * 0.35f, cy - r * 0.5f, cx, cy - r * 0.85f, paint)
                    canvas.drawLine(cx + r * 0.35f, cy - r * 0.5f, cx, cy - r * 0.85f, paint)
                }
                IconType.WIFI -> {
                    canvas.drawArc(RectF(cx - r * 0.9f, cy - r * 0.5f, cx + r * 0.9f, cy + r * 1.1f), 225f, 90f, false, paint)
                    canvas.drawArc(RectF(cx - r * 0.55f, cy - r * 0.1f, cx + r * 0.55f, cy + r * 0.9f), 225f, 90f, false, paint)
                    canvas.drawCircle(cx, cy + r * 0.55f, 1.2f * dp, paint)
                }
                IconType.PHONE -> {
                    canvas.drawRoundRect(RectF(cx - r * 0.5f, cy - r * 0.85f, cx + r * 0.5f, cy + r * 0.85f), 3f * dp, 3f * dp, paint)
                    canvas.drawLine(cx - r * 0.15f, cy + r * 0.55f, cx + r * 0.15f, cy + r * 0.55f, paint)
                }
            }
        }
    }

    private class LiveTextBtnView(
        ctx: Context,
        private val visualDiameterPx: Float,
        private val onClick: () -> Unit
    ) : View(ctx) {
        private val dp = resources.displayMetrics.density
        private val pal = HyperOsTheme.palette(ctx)
        private var currentAnim: AnimatorSet? = null
        private var touchDownX = 0f
        private var touchDownY = 0f
        private var trackingTouch = false
        var isExiting = false
            private set

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (pal.isDark) Color.parseColor("#E0262628") else Color.parseColor("#EEFFFFFF")
            style = Paint.Style.FILL
            setShadowLayer(
                8f * dp,
                0f,
                2.5f * dp,
                if (pal.isDark) Color.argb(105, 0, 0, 0) else Color.argb(42, 0, 0, 0)
            )
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.edgeStroke
            style = Paint.Style.STROKE
            strokeWidth = 0.7f * dp
        }
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.onSurface
            style = Paint.Style.STROKE
            strokeWidth = 1.75f * dp
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        init {
            isClickable = true
        }

        fun animateIn() {
            isExiting = false
            currentAnim?.cancel()
            alpha = 0f
            scaleX = 0.65f
            scaleY = 0.65f
            val spring = OvershootInterpolator(1.7f)
            val decel = DecelerateInterpolator(1.6f)
            currentAnim = AnimatorSet().apply {
                playTogether(
                    ObjectAnimator.ofFloat(this@LiveTextBtnView, View.ALPHA, 0f, 1f).apply {
                        duration = 200L
                        interpolator = decel
                    },
                    ObjectAnimator.ofFloat(this@LiveTextBtnView, View.SCALE_X, 0.65f, 1f).apply {
                        duration = 280L
                        interpolator = spring
                    },
                    ObjectAnimator.ofFloat(this@LiveTextBtnView, View.SCALE_Y, 0.65f, 1f).apply {
                        duration = 280L
                        interpolator = spring
                    }
                )
                start()
            }
        }

        fun animateOut(onEnd: () -> Unit) {
            if (isExiting) return
            isExiting = true
            isClickable = false
            currentAnim?.cancel()
            val decel = DecelerateInterpolator(1.4f)
            currentAnim = AnimatorSet().apply {
                playTogether(
                    ObjectAnimator.ofFloat(this@LiveTextBtnView, View.ALPHA, alpha, 0f).apply {
                        duration = 120L
                        interpolator = decel
                    },
                    ObjectAnimator.ofFloat(this@LiveTextBtnView, View.SCALE_X, scaleX, 0.72f).apply {
                        duration = 120L
                        interpolator = decel
                    },
                    ObjectAnimator.ofFloat(this@LiveTextBtnView, View.SCALE_Y, scaleY, 0.72f).apply {
                        duration = 120L
                        interpolator = decel
                    }
                )
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        onEnd()
                    }
                })
                start()
            }
        }

        fun cancelAnimations() {
            isExiting = true
            currentAnim?.cancel()
            currentAnim = null
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (isExiting) return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    trackingTouch = true
                    touchDownX = ev.x
                    touchDownY = ev.y
                    currentAnim?.cancel()
                    currentAnim = null
                    alpha = 1f
                    animate().cancel()
                    animate()
                        .scaleX(0.86f)
                        .scaleY(0.86f)
                        .setDuration(85L)
                        .setInterpolator(DecelerateInterpolator(1.5f))
                        .start()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    return trackingTouch
                }
                MotionEvent.ACTION_UP -> {
                    val wasTracking = trackingTouch
                    trackingTouch = false
                    animate().cancel()
                    animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(220L)
                        .setInterpolator(OvershootInterpolator(1.8f))
                        .start()
                    if (wasTracking) {
                        val dx = ev.x - touchDownX
                        val dy = ev.y - touchDownY
                        val slop = 28f * dp
                        if (dx * dx + dy * dy <= slop * slop) {
                            onClick()
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    trackingTouch = false
                    animate().cancel()
                    animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(180L)
                        .setInterpolator(OvershootInterpolator(1.5f))
                        .start()
                    return true
                }
            }
            return super.onTouchEvent(ev)
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val rad = visualDiameterPx / 2f - 2.5f * dp
            canvas.drawCircle(cx, cy, rad, bgPaint)
            canvas.drawCircle(cx, cy, rad, strokePaint)

            val r = 9f * dp
            val c = 4f * dp
            canvas.drawLine(cx - r, cy - r + c, cx - r, cy - r, iconPaint)
            canvas.drawLine(cx - r, cy - r, cx - r + c, cy - r, iconPaint)
            canvas.drawLine(cx + r - c, cy - r, cx + r, cy - r, iconPaint)
            canvas.drawLine(cx + r, cy - r, cx + r, cy - r + c, iconPaint)
            canvas.drawLine(cx - r, cy + r - c, cx - r, cy + r, iconPaint)
            canvas.drawLine(cx - r, cy + r, cx - r + c, cy + r, iconPaint)
            canvas.drawLine(cx + r - c, cy + r, cx + r, cy + r, iconPaint)
            canvas.drawLine(cx + r, cy + r, cx + r, cy + r - c, iconPaint)
            canvas.drawLine(cx - 4.8f * dp, cy - 3.3f * dp, cx + 4.8f * dp, cy - 3.3f * dp, iconPaint)
            canvas.drawLine(cx - 4.8f * dp, cy, cx + 4.8f * dp, cy, iconPaint)
            canvas.drawLine(cx - 4.8f * dp, cy + 3.3f * dp, cx + 2f * dp, cy + 3.3f * dp, iconPaint)
        }
    }

    private class InteractiveSelectionView(
        context: Context,
        initialWords: List<DetectedWord>,
        initialLines: List<DetectedLine>,
        private val qrs: List<DetectedQr>,
        private val liveTextBtnRect: RectF,
        private val contentClipTop: Float,
        private val contentClipBottom: Float,
        initialFullMode: Boolean,
        initialWordIndex: Int,
        initialScanningStage2: Boolean = false,
        private val playContourGlowOnce: Boolean = true,
        private val onCopy: (String) -> Unit,
        private val onShare: (String) -> Unit,
        private val onOpenUrl: (String) -> Unit,
        private val onDial: (String) -> Unit,
        private val onQrTapped: (DetectedQr) -> Unit,
        private val onTickHaptic: () -> Unit,
        private val onClose: () -> Unit,
        private val onCloseImmediate: () -> Unit = onClose
    ) : View(context) {

        private enum class DragHandle { NONE, START, END }

        private val dp = resources.displayMetrics.density
        private var words: List<DetectedWord> = initialWords
        private var lines: List<DetectedLine> = initialLines
        private var isScanningStage2: Boolean = initialScanningStage2
        private var fullMode = initialFullMode
        private var selStart = -1
        private var selEnd = -1
        private var everHadWindowFocus = false
        private var isClosing = false
        private var backCallback: android.window.OnBackInvokedCallback? = null

        // Animation states (GPU-friendly ValueAnimators)
        private var enterProgress = 0f
        private var boxesEnterProgress = 0f
        private var qrFocusProgress = 0f
        private var barEnterProgress = 0f
        private var btnPopScale = 1f
        private var selAnimProgress = 1f
        private var calloutAnimProgress = 1f
        private var contourGlowProgress = 0f
        private var shimmerPhase = 0f
        private var enterAnim: AnimatorSet? = null
        private var exitAnim: ValueAnimator? = null
        private var selAnim: ValueAnimator? = null
        private var calloutAnim: ValueAnimator? = null
        private var shimmerAnim: ValueAnimator? = null
        private val argbEval = ArgbEvaluator()
        private val shimmerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val shimmerMatrix = Matrix()
        private val glowSegmentPath = Path()
        private val contourGlowOuter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * dp
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.parseColor("#C8E8FF")
        }
        private val contourGlowInner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.05f * dp
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }

        // Pre-fused union silhouette of all detected line pills: overlapping lines merge cleanly
        // into one translucent contour with zero double-alpha stacking and zero internal borders.
        private var mergedLinesPath: Path = buildMergedLinesPath()
        private val qrCutoutPath: Path = buildQrCutoutPath()

        init {
            isFocusable = true
            isFocusableInTouchMode = true
            if (initialWordIndex in words.indices) {
                selectInitialAt(initialWordIndex)
            }
            if (isScanningStage2) {
                startShimmer()
            }
        }

        fun playEnterAnimation() {
            enterAnim?.cancel()
            val iosEaseOut = PathInterpolator(0.20f, 0.90f, 0.25f, 1.0f)
            val iosSoftFade = PathInterpolator(0.25f, 0.10f, 0.25f, 1.0f)
            val iosBarSpring = IosSpringInterpolator(damping = 0.78f, omega = 9.5f)
            val iosQrFocusSpring = IosSpringInterpolator(damping = 0.76f, omega = 9.2f)
            val iosCalloutSpring = IosSpringInterpolator(damping = 0.72f, omega = 10.5f)
            val iosSelSpring = IosSpringInterpolator(damping = 0.82f, omega = 11.0f)
            contourGlowProgress = 0f
            boxesEnterProgress = 0f
            qrFocusProgress = 0f
            val anims = mutableListOf<Animator>(
                ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 520L
                    interpolator = iosSoftFade
                    addUpdateListener {
                        enterProgress = it.animatedValue as Float
                        invalidate()
                    }
                },
                ValueAnimator.ofFloat(0f, 1f).apply {
                    startDelay = 60L
                    duration = 540L
                    interpolator = iosEaseOut
                    addUpdateListener {
                        boxesEnterProgress = it.animatedValue as Float
                        invalidate()
                    }
                },
                ValueAnimator.ofFloat(0f, 1f).apply {
                    startDelay = 60L
                    duration = 560L
                    interpolator = iosQrFocusSpring
                    addUpdateListener {
                        qrFocusProgress = it.animatedValue as Float
                        invalidate()
                    }
                },
                ValueAnimator.ofFloat(0f, 1f).apply {
                    startDelay = 80L
                    duration = 480L
                    interpolator = iosBarSpring
                    addUpdateListener {
                        barEnterProgress = it.animatedValue as Float
                        invalidate()
                    }
                },
                ValueAnimator.ofFloat(0.86f, 1f).apply {
                    duration = 420L
                    interpolator = iosBarSpring
                    addUpdateListener {
                        btnPopScale = it.animatedValue as Float
                        invalidate()
                    }
                }
            )
            if (fullMode && playContourGlowOnce) {
                anims.add(ValueAnimator.ofFloat(0f, 1f).apply {
                    startDelay = 100L
                    duration = 2800L
                    interpolator = PathInterpolator(0.25f, 0.1f, 0.25f, 1.0f)
                    addUpdateListener {
                        contourGlowProgress = it.animatedValue as Float
                        invalidate()
                    }
                })
            }
            if (hasSelection()) {
                selAnimProgress = 0f
                calloutAnimProgress = 0f
                anims.add(ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 260L
                    interpolator = iosSelSpring
                    addUpdateListener {
                        selAnimProgress = it.animatedValue as Float
                        invalidate()
                    }
                })
                anims.add(ValueAnimator.ofFloat(0f, 1f).apply {
                    startDelay = 60L
                    duration = 340L
                    interpolator = iosCalloutSpring
                    addUpdateListener {
                        calloutAnimProgress = it.animatedValue as Float
                        invalidate()
                    }
                })
            }
            enterAnim = AnimatorSet().apply {
                playTogether(anims)
                start()
            }
        }

        fun playExitAnimation(onEnd: () -> Unit) {
            if (isClosing) return
            isClosing = true
            cancelAnimations()
            val startEnter = enterProgress.coerceIn(0f, 1f)
            val startBoxes = boxesEnterProgress.coerceIn(0f, 1f)
            val startQrFocus = qrFocusProgress.coerceIn(0f, 1f)
            val startBar = barEnterProgress.coerceIn(0f, 1f)
            val startSel = selAnimProgress.coerceIn(0f, 1f)
            val startCallout = calloutAnimProgress.coerceIn(0f, 1f)
            exitAnim = ValueAnimator.ofFloat(1f, 0f).apply {
                duration = 280L
                interpolator = PathInterpolator(0.25f, 0.1f, 0.25f, 1.0f)
                addUpdateListener {
                    val t = it.animatedValue as Float
                    enterProgress = startEnter * t
                    boxesEnterProgress = startBoxes * t
                    qrFocusProgress = startQrFocus * t
                    barEnterProgress = startBar * t
                    selAnimProgress = startSel * t
                    calloutAnimProgress = startCallout * t
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        onEnd()
                    }
                })
                start()
            }
        }

        fun updateRecognitionResults(newLines: List<DetectedLine>, newWords: List<DetectedWord>) {
            if (isClosing) return
            isScanningStage2 = false
            stopShimmer()
            lines = newLines
            words = newWords
            mergedLinesPath = buildMergedLinesPath()
            // Subtle pop on bottom bar when "Copy All | Select All | Done" becomes ready
            ValueAnimator.ofFloat(0.92f, 1f).apply {
                duration = 200L
                interpolator = OvershootInterpolator(1.1f)
                addUpdateListener {
                    barEnterProgress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
            invalidate()
        }

        fun cancelAnimations() {
            enterAnim?.cancel()
            enterAnim = null
            exitAnim?.cancel()
            exitAnim = null
            selAnim?.cancel()
            selAnim = null
            calloutAnim?.cancel()
            calloutAnim = null
            stopShimmer()
        }

        private fun startShimmer() {
            shimmerAnim?.cancel()
            shimmerAnim = ValueAnimator.ofFloat(-0.4f, 1.4f).apply {
                duration = 950L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    shimmerPhase = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        private fun stopShimmer() {
            shimmerAnim?.cancel()
            shimmerAnim = null
        }

        private fun animateSelectionPop() {
            selAnim?.cancel()
            selAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 240L
                interpolator = IosSpringInterpolator(damping = 0.82f, omega = 11.0f)
                addUpdateListener {
                    selAnimProgress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
            animateCalloutPop()
        }

        private fun animateCalloutPop() {
            calloutAnim?.cancel()
            calloutAnimProgress = 0f
            calloutAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                startDelay = 45L
                duration = 330L
                interpolator = IosSpringInterpolator(damping = 0.72f, omega = 10.5f)
                addUpdateListener {
                    calloutAnimProgress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        private fun buildMergedLinesPath(): Path {
            val union = Path()
            val rotMatrix = Matrix()
            for (line in lines) {
                val p = Path()
                if (kotlin.math.abs(line.angleDeg) > 3f && line.obWidth > 4f && line.obHeight > 4f) {
                    val hw = line.obWidth * 0.5f + 2.5f * dp
                    val hh = line.obHeight * 0.5f + 1.5f * dp
                    val rr = RectF(line.centerX - hw, line.centerY - hh, line.centerX + hw, line.centerY + hh)
                    p.addRoundRect(rr, 5.5f * dp, 5.5f * dp, Path.Direction.CW)
                    rotMatrix.reset()
                    rotMatrix.setRotate(line.angleDeg, line.centerX, line.centerY)
                    p.transform(rotMatrix)
                } else {
                    val r = pad(line.rect, 2.5f * dp)
                    p.addRoundRect(r, 6f * dp, 6f * dp, Path.Direction.CW)
                }
                if (union.isEmpty) {
                    union.set(p)
                } else {
                    union.op(p, Path.Op.UNION)
                }
            }
            return union
        }

        private fun buildQrCutoutPath(): Path {
            val path = Path()
            for (qr in qrs) {
                if (qr.corners.size == 4) {
                    val cx = qr.corners.map { it.x }.average().toFloat()
                    val cy = qr.corners.map { it.y }.average().toFloat()
                    val padPx = 5f * dp
                    val q = Path()
                    for (i in 0 until 4) {
                        val pt = qr.corners[i]
                        val dx = pt.x - cx
                        val dy = pt.y - cy
                        val len = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
                        val ex = pt.x + (dx / len) * padPx
                        val ey = pt.y + (dy / len) * padPx
                        if (i == 0) q.moveTo(ex, ey) else q.lineTo(ex, ey)
                    }
                    q.close()
                    if (path.isEmpty) path.set(q) else path.op(q, Path.Op.UNION)
                } else {
                    val q = Path().apply {
                        addRoundRect(pad(qr.rect, 4f * dp), 8f * dp, 8f * dp, Path.Direction.CW)
                    }
                    if (path.isEmpty) path.set(q) else path.op(q, Path.Op.UNION)
                }
            }
            return path
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                val cb = android.window.OnBackInvokedCallback { onClose() }
                backCallback = cb
                try {
                    findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                        cb
                    )
                } catch (_: Throwable) {}
            }
        }

        override fun onDetachedFromWindow() {
            cancelAnimations()
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                backCallback?.let { cb ->
                    try {
                        findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(cb)
                    } catch (_: Throwable) {}
                }
                backCallback = null
            }
            super.onDetachedFromWindow()
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) {
                    onClose()
                }
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (hasWindowFocus) {
                everHadWindowFocus = true
            } else if (everHadWindowFocus && !isClosing) {
                // User swiped Home / Recents / pulled Notification Shade -> dismiss immediately (0ms)
                onCloseImmediate()
            }
        }

        private fun selectInitialAt(idx: Int) {
            if (idx !in words.indices) {
                selStart = -1
                selEnd = -1
                return
            }
            val ch = words[idx].text.firstOrNull()
            // For English/digits, select the whole word initially; for Chinese/CJK/symbols, select that single char!
            if (ch != null && (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9')) {
                val lineIdx = words[idx].lineIndex
                var s = idx
                while (s > 0 && words[s - 1].lineIndex == lineIdx && !words[s].spaceBefore && isAsciiWordChar(words[s - 1].text.firstOrNull())) {
                    s--
                }
                var e = idx
                while (e < words.lastIndex && words[e + 1].lineIndex == lineIdx && !words[e + 1].spaceBefore && isAsciiWordChar(words[e + 1].text.firstOrNull())) {
                    e++
                }
                selStart = s
                selEnd = e
            } else {
                selStart = idx
                selEnd = idx
            }
        }

        private fun isAsciiWordChar(ch: Char?): Boolean {
            if (ch == null) return false
            return ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-'
        }
        private var activeHandle = DragHandle.NONE
        private val buttons = mutableListOf<Pair<RectF, () -> Unit>>()
        private var pressedButtonIdx = -1

        private val startHandleDot = PointF(-1000f, -1000f)
        private val endHandleDot = PointF(-1000f, -1000f)
        private val startBarRect = RectF()
        private val endBarRect = RectF()

        private val pal = HyperOsTheme.palette(context)

        private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(88, 0, 0, 0) }
        private val unselFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(28, 52, 130, 255) }
        private val unselOuterHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(72, 0, 0, 0)
            style = Paint.Style.STROKE
            strokeWidth = 2.6f * dp
            strokeJoin = Paint.Join.ROUND
        }
        private val unselStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(205, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 1.15f * dp
            strokeJoin = Paint.Join.ROUND
        }
        private val qrSpotlightFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(24, 255, 255, 255)
            style = Paint.Style.FILL
        }
        private val qrHintShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(64, 0, 0, 0)
            style = Paint.Style.STROKE
            strokeWidth = 2.8f * dp
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            pathEffect = CornerPathEffect(7f * dp)
        }
        private val qrHintStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFCC00")
            style = Paint.Style.STROKE
            strokeWidth = 1.55f * dp
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            pathEffect = CornerPathEffect(7f * dp)
        }
        private val selFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(76, 52, 130, 255) }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.primary
            style = Paint.Style.FILL
        }
        private val handleBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.primary
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * dp
            strokeCap = Paint.Cap.ROUND
        }
        private val handleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * dp
        }
        private val activeBtnBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.primary
            style = Paint.Style.FILL
            setShadowLayer(8f * dp, 0f, 2.5f * dp, Color.argb(80, 52, 130, 255))
        }
        private val activeBtnIcon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.75f * dp
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        // HyperOS native floating pill action bar (matches system Paste / Auto-fill bar)
        private val barBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.pillSurface
            setShadowLayer(
                14f * dp,
                0f,
                4f * dp,
                if (pal.isDark) Color.argb(115, 0, 0, 0) else Color.argb(38, 0, 0, 0)
            )
        }
        private val barStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.edgeStroke
            style = Paint.Style.STROKE
            strokeWidth = 0.7f * dp
        }
        private val barPressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.pressOverlay
            style = Paint.Style.FILL
        }
        private val barText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pal.onSurface
            textSize = 14.5f * dp
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }

        private fun hasSelection(): Boolean =
            selStart in words.indices && selEnd in words.indices && selStart <= selEnd

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            val x = ev.x
            val y = ev.y
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activeHandle = DragHandle.NONE
                    pressedButtonIdx = -1

                    // 1. Floating menu / bottom bar buttons (highlight on press, fire on release)
                    val btnIdx = buttons.indexOfFirst { it.first.contains(x, y) }
                    if (btnIdx != -1) {
                        pressedButtonIdx = btnIdx
                        invalidate()
                        return true
                    }

                    // 2. Active blue bottom-right Live Text button toggles off
                    if (fullMode && !liveTextBtnRect.isEmpty && pad(liveTextBtnRect, 10f * dp).contains(x, y)) {
                        onClose()
                        return true
                    }

                    // 3. Check iOS grab points (handles) with generous thumb radius
                    if (hasSelection()) {
                        val hitRadius = 30f * dp
                        val dStart = distToHandle(x, y, startHandleDot, startBarRect)
                        val dEnd = distToHandle(x, y, endHandleDot, endBarRect)
                        if (dStart <= hitRadius || dEnd <= hitRadius) {
                            activeHandle = if (dStart <= dEnd) DragHandle.START else DragHandle.END
                            onTickHaptic()
                            invalidate()
                            return true
                        }
                    }

                    // 4. QR tap in Highlight All mode (ignore taps occluded by Gallery top/bottom chrome)
                    val inVisibleContent = y in contentClipTop..contentClipBottom
                    if (fullMode && inVisibleContent) {
                        val hitQr = qrs.firstOrNull { pad(it.rect, 10f * dp).contains(x, y) }
                        if (hitQr != null) {
                            onQrTapped(hitQr)
                            return true
                        }
                    }

                    // 5. Tap any char/word to select it (only within visible un-occluded content area)
                    val hitWord = if (inVisibleContent) findHitWord(x, y) else -1
                    if (hitWord != -1) {
                        selectInitialAt(hitWord)
                        onTickHaptic()
                        animateSelectionPop()
                        return true
                    }

                    // 6. Tap empty space: clear word selection first if in fullMode, otherwise close
                    if (fullMode && hasSelection()) {
                        selStart = -1
                        selEnd = -1
                        invalidate()
                    } else {
                        onClose()
                    }
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (activeHandle != DragHandle.NONE && hasSelection()) {
                        // Compensate for lollipop dot offset (START dot is above line, END dot is below line)
                        val targetY = when (activeHandle) {
                            DragHandle.START -> y + 10f * dp
                            DragHandle.END -> y - 10f * dp
                            DragHandle.NONE -> y
                        }
                        val idx = findNearestWordForDrag(x, targetY)
                        if (idx != -1) {
                            val prevStart = selStart
                            val prevEnd = selEnd
                            when (activeHandle) {
                                DragHandle.START -> {
                                    if (idx > selEnd) {
                                        selStart = selEnd
                                        selEnd = idx
                                        activeHandle = DragHandle.END
                                    } else {
                                        selStart = idx
                                    }
                                }
                                DragHandle.END -> {
                                    if (idx < selStart) {
                                        selEnd = selStart
                                        selStart = idx
                                        activeHandle = DragHandle.START
                                    } else {
                                        selEnd = idx
                                    }
                                }
                                DragHandle.NONE -> {}
                            }
                            if (selStart != prevStart || selEnd != prevEnd) {
                                onTickHaptic()
                                invalidate()
                            }
                        }
                    }
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (pressedButtonIdx != -1) {
                        val idx = pressedButtonIdx
                        pressedButtonIdx = -1
                        invalidate()
                        if (ev.actionMasked == MotionEvent.ACTION_UP && idx in buttons.indices && buttons[idx].first.contains(x, y)) {
                            buttons[idx].second.invoke()
                        }
                        return true
                    }
                    if (activeHandle != DragHandle.NONE) {
                        activeHandle = DragHandle.NONE
                        animateCalloutPop()
                    }
                    return true
                }
            }
            return true
        }

        private fun distToHandle(x: Float, y: Float, dot: PointF, bar: RectF): Float {
            val dDot = kotlin.math.hypot((x - dot.x).toDouble(), (y - dot.y).toDouble()).toFloat()
            val clampedX = x.coerceIn(bar.left, bar.right)
            val clampedY = y.coerceIn(bar.top, bar.bottom)
            val dBar = kotlin.math.hypot((x - clampedX).toDouble(), (y - clampedY).toDouble()).toFloat()
            return minOf(dDot, dBar)
        }

        private fun findHitWord(x: Float, y: Float): Int {
            // 1. Check oriented lines in their local rotated frame first (accurate for tilted/vertical text)
            val padU = 10f * dp
            val padV = 10f * dp
            for (line in lines) {
                if (line.wordStart !in words.indices || line.wordEnd !in words.indices) continue
                if (kotlin.math.abs(line.angleDeg) > 3f && line.obWidth > 4f && line.obHeight > 4f) {
                    val rad = Math.toRadians(line.angleDeg.toDouble())
                    val cosA = kotlin.math.cos(rad).toFloat()
                    val sinA = kotlin.math.sin(rad).toFloat()
                    val dx = x - line.centerX
                    val dy = y - line.centerY
                    val localU = dx * cosA + dy * sinA
                    val localV = -dx * sinA + dy * cosA
                    if (kotlin.math.abs(localU) <= line.obWidth * 0.5f + padU &&
                        kotlin.math.abs(localV) <= line.obHeight * 0.5f + padV
                    ) {
                        val uNorm = ((localU + line.obWidth * 0.5f) / line.obWidth).coerceIn(0f, 1f)
                        return (line.wordStart..line.wordEnd)
                            .minByOrNull { kotlin.math.abs((words[it].uStart + words[it].uEnd) * 0.5f - uNorm) }
                            ?: -1
                    }
                }
            }
            // 2. Fallback for horizontal lines
            val p = 8f * dp
            val direct = words.indexOfFirst { pad(it.rect, p).contains(x, y) }
            if (direct != -1) return direct
            val lineIdx = lines.indexOfFirst { pad(it.rect, 10f * dp).contains(x, y) }
            if (lineIdx != -1) {
                val line = lines[lineIdx]
                return (line.wordStart..line.wordEnd)
                    .filter { it in words.indices }
                    .minByOrNull { kotlin.math.abs(words[it].rect.centerX() - x) }
                    ?: -1
            }
            return -1
        }

        private fun findNearestWordForDrag(x: Float, y: Float): Int {
            if (words.isEmpty()) return -1
            var bestIdx = -1
            var bestScore = Float.MAX_VALUE
            for (i in words.indices) {
                val r = words[i].rect
                val dx = when {
                    x < r.left -> r.left - x
                    x > r.right -> x - r.right
                    else -> 0f
                }
                val dy = when {
                    y < r.top -> r.top - y
                    y > r.bottom -> y - r.bottom
                    else -> 0f
                }
                // Prioritize vertical line proximity so cross-line dragging feels crisp and predictable
                val score = dy * 2.8f + dx
                if (score < bestScore) {
                    bestScore = score
                    bestIdx = i
                }
            }
            return bestIdx
        }

        override fun onDraw(canvas: Canvas) {
            buttons.clear()
            val w = width.toFloat()
            val h = height.toFloat()
            val ep = enterProgress.coerceIn(0f, 1f)

            // 1. Highlight All Mode: iOS-style spotlight cutout clipped strictly between Gallery chrome bars
            if (fullMode) {
                val bp = boxesEnterProgress.coerceIn(0f, 1f)
                val smoothEp = ep * ep * (3f - 2f * ep)
                val smoothBp = bp * bp * (3f - 2f * bp)
                scrimPaint.alpha = (132f * smoothEp).toInt()
                unselFill.alpha = (38f * smoothBp).toInt()
                qrSpotlightFill.alpha = (24f * smoothBp).toInt()
                unselOuterHalo.alpha = (76f * smoothBp).toInt()
                unselStroke.alpha = (215f * smoothBp).toInt()
                qrHintShadow.alpha = (64f * smoothBp).toInt()
                qrHintStroke.alpha = (255f * smoothBp).toInt()

                canvas.save()
                canvas.clipRect(0f, contentClipTop, w, contentClipBottom)
                // Dim everything EXCEPT detected text contours AND detected QR codes (spotlight cutout)
                canvas.save()
                if (!mergedLinesPath.isEmpty) canvas.clipOutPath(mergedLinesPath)
                if (!qrCutoutPath.isEmpty) canvas.clipOutPath(qrCutoutPath)
                canvas.drawRect(0f, contentClipTop, w, contentClipBottom, scrimPaint)
                canvas.restore()

                if (!qrCutoutPath.isEmpty) {
                    canvas.drawPath(qrCutoutPath, qrSpotlightFill)
                }

                if (!mergedLinesPath.isEmpty) {
                    // Gentle breathing bloom for text contours (0.978x -> 1.0x) instead of flat pop-in
                    val contourScale = 0.978f + 0.022f * smoothBp
                    val midY = (contentClipTop + contentClipBottom) * 0.5f
                    canvas.save()
                    canvas.scale(contourScale, contourScale, w * 0.5f, midY)
                    canvas.drawPath(mergedLinesPath, unselFill)
                    if (isScanningStage2) {
                        // Subtle Apple-style diagonal shimmer sweep while Stage 2 OCR finishes
                        val grad = LinearGradient(
                            0f, 0f, w * 0.45f, h * 0.25f,
                            intArrayOf(
                                Color.argb(0, 255, 255, 255),
                                Color.argb((125f * smoothBp).toInt(), 255, 255, 255),
                                Color.argb(0, 255, 255, 255)
                            ),
                            floatArrayOf(0f, 0.5f, 1f),
                            Shader.TileMode.CLAMP
                        )
                        shimmerMatrix.reset()
                        shimmerMatrix.setTranslate(shimmerPhase * w, shimmerPhase * h * 0.35f)
                        grad.setLocalMatrix(shimmerMatrix)
                        shimmerPaint.shader = grad
                        canvas.drawPath(mergedLinesPath, shimmerPaint)
                    }
                    canvas.drawPath(mergedLinesPath, unselOuterHalo)
                    canvas.drawPath(mergedLinesPath, unselStroke)
                    drawOrbitingGlowOnPath(
                        canvas = canvas,
                        sourcePath = mergedLinesPath,
                        progress = contourGlowProgress,
                        arcFraction = 0.26f,
                        dp = dp,
                        segmentPath = glowSegmentPath,
                        outerPaint = contourGlowOuter,
                        innerPaint = contourGlowInner
                    )
                    canvas.restore()
                }
                for (qr in qrs) {
                    drawOrientedQrOutline(canvas, qr)
                }
                canvas.restore()
                drawActiveLiveTextButton(canvas, ep)
            }

            // 2. Active Word Range Selection + iOS Grab Points (supports tilted & vertical lines!)
            if (hasSelection()) {
                val sp = selAnimProgress.coerceIn(0f, 1f)
                selFill.alpha = (76f * sp).toInt()
                handlePaint.alpha = (255f * sp).toInt()
                handleBarPaint.alpha = (255f * sp).toInt()
                handleRingPaint.alpha = (235f * sp).toInt()

                data class LineSelSpan(
                    val rect: RectF,
                    var minU: Float,
                    var maxU: Float
                )
                val lineSpans = LinkedHashMap<Int, LineSelSpan>()
                var unionAnchor: RectF? = null
                for (i in selStart..selEnd) {
                    val word = words[i]
                    val existing = lineSpans[word.lineIndex]
                    if (existing == null) {
                        lineSpans[word.lineIndex] = LineSelSpan(RectF(word.rect), word.uStart, word.uEnd)
                    } else {
                        existing.rect.union(word.rect)
                        if (word.uStart < existing.minU) existing.minU = word.uStart
                        if (word.uEnd > existing.maxU) existing.maxU = word.uEnd
                    }
                }
                canvas.save()
                canvas.clipRect(0f, contentClipTop, w, contentClipBottom)
                for ((lineIdx, span) in lineSpans) {
                    val line = lines.getOrNull(lineIdx)
                    if (line != null && kotlin.math.abs(line.angleDeg) > 3f && line.obWidth > 4f && line.obHeight > 4f) {
                        val l0 = -line.obWidth * 0.5f + span.minU * line.obWidth
                        val l1 = -line.obWidth * 0.5f + span.maxU * line.obWidth
                        val halfH = line.obHeight * 0.5f + 1.5f * dp
                        val localRect = RectF(
                            line.centerX + l0,
                            line.centerY - halfH,
                            line.centerX + l1,
                            line.centerY + halfH
                        )
                        canvas.save()
                        canvas.rotate(line.angleDeg, line.centerX, line.centerY)
                        canvas.drawRoundRect(localRect, 3.5f * dp, 3.5f * dp, selFill)
                        canvas.restore()

                        val anchorBox = orientedRectScreenBounds(line, l0, l1, -halfH, halfH)
                        if (unionAnchor == null) unionAnchor = anchorBox else unionAnchor.union(anchorBox)
                    } else {
                        val padded = RectF(span.rect.left, span.rect.top - 1.5f * dp, span.rect.right, span.rect.bottom + 1.5f * dp)
                        canvas.drawRoundRect(padded, 3.5f * dp, 3.5f * dp, selFill)
                        if (unionAnchor == null) unionAnchor = RectF(padded) else unionAnchor.union(padded)
                    }
                }
                canvas.restore()

                // Draw Start Handle (perpendicular bar + top lollipop dot; tilts with text line)
                val firstWord = words[selStart]
                val firstLine = lines.getOrNull(firstWord.lineIndex)
                val startDotR = 5.5f * dp * (if (activeHandle == DragHandle.START) 1.24f else 1f) * (0.75f + 0.25f * sp)
                if (firstLine != null && kotlin.math.abs(firstLine.angleDeg) > 3f && firstLine.obWidth > 4f && firstLine.obHeight > 4f) {
                    val u = -firstLine.obWidth * 0.5f + firstWord.uStart * firstLine.obWidth
                    val halfH = firstLine.obHeight * 0.5f + 1.5f * dp
                    val pTop = localToScreen(firstLine, u, -halfH)
                    val pBot = localToScreen(firstLine, u, halfH)
                    val pDot = localToScreen(firstLine, u, -halfH - startDotR + 0.5f * dp)
                    startBarRect.set(
                        minOf(pTop.x, pBot.x) - 2f * dp,
                        minOf(pTop.y, pBot.y),
                        maxOf(pTop.x, pBot.x) + 2f * dp,
                        maxOf(pTop.y, pBot.y)
                    )
                    startHandleDot.set(pDot.x, pDot.y)
                    canvas.drawLine(pTop.x, pTop.y, pBot.x, pBot.y, handleBarPaint)
                    canvas.drawCircle(startHandleDot.x, startHandleDot.y, startDotR, handlePaint)
                    canvas.drawCircle(startHandleDot.x, startHandleDot.y, startDotR, handleRingPaint)
                } else {
                    val firstR = firstWord.rect
                    val sx = firstR.left
                    val sTop = firstR.top - 1.5f * dp
                    val sBot = firstR.bottom + 1.5f * dp
                    startBarRect.set(sx - 2f * dp, sTop, sx + 2f * dp, sBot)
                    startHandleDot.set(sx, sTop - startDotR + 0.5f * dp)
                    canvas.drawLine(sx, sTop, sx, sBot, handleBarPaint)
                    canvas.drawCircle(startHandleDot.x, startHandleDot.y, startDotR, handlePaint)
                    canvas.drawCircle(startHandleDot.x, startHandleDot.y, startDotR, handleRingPaint)
                }

                // Draw End Handle (perpendicular bar + bottom lollipop dot; tilts with text line)
                val lastWord = words[selEnd]
                val lastLine = lines.getOrNull(lastWord.lineIndex)
                val endDotR = 5.5f * dp * (if (activeHandle == DragHandle.END) 1.24f else 1f) * (0.75f + 0.25f * sp)
                if (lastLine != null && kotlin.math.abs(lastLine.angleDeg) > 3f && lastLine.obWidth > 4f && lastLine.obHeight > 4f) {
                    val u = -lastLine.obWidth * 0.5f + lastWord.uEnd * lastLine.obWidth
                    val halfH = lastLine.obHeight * 0.5f + 1.5f * dp
                    val pTop = localToScreen(lastLine, u, -halfH)
                    val pBot = localToScreen(lastLine, u, halfH)
                    val pDot = localToScreen(lastLine, u, halfH + endDotR - 0.5f * dp)
                    endBarRect.set(
                        minOf(pTop.x, pBot.x) - 2f * dp,
                        minOf(pTop.y, pBot.y),
                        maxOf(pTop.x, pBot.x) + 2f * dp,
                        maxOf(pTop.y, pBot.y)
                    )
                    endHandleDot.set(pDot.x, pDot.y)
                    canvas.drawLine(pTop.x, pTop.y, pBot.x, pBot.y, handleBarPaint)
                    canvas.drawCircle(endHandleDot.x, endHandleDot.y, endDotR, handlePaint)
                    canvas.drawCircle(endHandleDot.x, endHandleDot.y, endDotR, handleRingPaint)
                } else {
                    val lastR = lastWord.rect
                    val ex = lastR.right
                    val eTop = lastR.top - 1.5f * dp
                    val eBot = lastR.bottom + 1.5f * dp
                    endBarRect.set(ex - 2f * dp, eTop, ex + 2f * dp, eBot)
                    endHandleDot.set(ex, eBot + endDotR - 0.5f * dp)
                    canvas.drawLine(ex, eTop, ex, eBot, handleBarPaint)
                    canvas.drawCircle(endHandleDot.x, endHandleDot.y, endDotR, handlePaint)
                    canvas.drawCircle(endHandleDot.x, endHandleDot.y, endDotR, handleRingPaint)
                }

                // Floating iOS Callout Menu (hidden while actively dragging a handle)
                if (activeHandle == DragHandle.NONE && unionAnchor != null) {
                    drawSelectionCalloutBar(canvas, unionAnchor, w, h)
                }
            } else if (fullMode) {
                drawBottomFullBar(canvas, w, h)
            }
        }

        private fun localToScreen(line: DetectedLine, u: Float, v: Float): PointF {
            val rad = Math.toRadians(line.angleDeg.toDouble())
            val cosA = kotlin.math.cos(rad).toFloat()
            val sinA = kotlin.math.sin(rad).toFloat()
            return PointF(
                line.centerX + u * cosA - v * sinA,
                line.centerY + u * sinA + v * cosA
            )
        }

        private fun orientedRectScreenBounds(line: DetectedLine, u0: Float, u1: Float, v0: Float, v1: Float): RectF {
            val p0 = localToScreen(line, u0, v0)
            val p1 = localToScreen(line, u1, v0)
            val p2 = localToScreen(line, u1, v1)
            val p3 = localToScreen(line, u0, v1)
            return RectF(
                minOf(p0.x, p1.x, p2.x, p3.x),
                minOf(p0.y, p1.y, p2.y, p3.y),
                maxOf(p0.x, p1.x, p2.x, p3.x),
                maxOf(p0.y, p1.y, p2.y, p3.y)
            )
        }

        private fun drawOrientedQrOutline(canvas: Canvas, qr: DetectedQr) {
            val basePts: List<PointF> = if (qr.corners.size == 4) {
                val cx = qr.corners.map { it.x }.average().toFloat()
                val cy = qr.corners.map { it.y }.average().toFloat()
                val padPx = 5f * dp
                qr.corners.map { pt ->
                    val dx = pt.x - cx
                    val dy = pt.y - cy
                    val len = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
                    PointF(pt.x + (dx / len) * padPx, pt.y + (dy / len) * padPx)
                }
            } else {
                val r = pad(qr.rect, 4f * dp)
                listOf(
                    PointF(r.left, r.top),
                    PointF(r.right, r.top),
                    PointF(r.right, r.bottom),
                    PointF(r.left, r.bottom)
                )
            }
            // Camera-style focus-lock animation: corners smoothly contract from 1.15x -> 1.0x on enter,
            // and gently expand outward while fading on exit.
            val qcx = basePts.map { it.x }.average().toFloat()
            val qcy = basePts.map { it.y }.average().toFloat()
            val focusExpand = 1f + (1f - qrFocusProgress) * (if (isClosing) 0.08f else 0.15f)
            val pts = basePts.map { pt ->
                PointF(qcx + (pt.x - qcx) * focusExpand, qcy + (pt.y - qcy) * focusExpand)
            }

            // Draw only 4 crisp iOS-style rounded corner brackets (scanner look, no closed box)
            val bracketsPath = Path()
            val maxArm = 20f * dp
            for (i in 0 until 4) {
                val cur = pts[i]
                val prev = pts[(i + 3) % 4]
                val next = pts[(i + 1) % 4]

                val dxP = prev.x - cur.x
                val dyP = prev.y - cur.y
                val lenP = kotlin.math.hypot(dxP.toDouble(), dyP.toDouble()).toFloat().coerceAtLeast(1f)
                val armP = (lenP * 0.22f).coerceAtMost(maxArm)

                val dxN = next.x - cur.x
                val dyN = next.y - cur.y
                val lenN = kotlin.math.hypot(dxN.toDouble(), dyN.toDouble()).toFloat().coerceAtLeast(1f)
                val armN = (lenN * 0.22f).coerceAtMost(maxArm)

                bracketsPath.moveTo(cur.x + (dxP / lenP) * armP, cur.y + (dyP / lenP) * armP)
                bracketsPath.lineTo(cur.x, cur.y)
                bracketsPath.lineTo(cur.x + (dxN / lenN) * armN, cur.y + (dyN / lenN) * armN)
            }
            canvas.drawPath(bracketsPath, qrHintShadow)
            canvas.drawPath(bracketsPath, qrHintStroke)
        }

        private fun drawActiveLiveTextButton(canvas: Canvas, ep: Float) {
            if (liveTextBtnRect.isEmpty) return
            val cx = liveTextBtnRect.centerX()
            val cy = liveTextBtnRect.centerY()
            val rad = minOf(liveTextBtnRect.width(), liveTextBtnRect.height()) / 2f - 2.5f * dp
            val neutralBg = if (pal.isDark) Color.parseColor("#E0262628") else Color.parseColor("#EEFFFFFF")
            activeBtnBg.color = argbEval.evaluate(ep, neutralBg, pal.primary) as Int
            activeBtnIcon.color = argbEval.evaluate(ep, pal.onSurface, Color.WHITE) as Int

            canvas.save()
            canvas.scale(btnPopScale, btnPopScale, cx, cy)
            canvas.drawCircle(cx, cy, rad, activeBtnBg)
            val r = 9f * dp
            val c = 4f * dp
            canvas.drawLine(cx - r, cy - r + c, cx - r, cy - r, activeBtnIcon)
            canvas.drawLine(cx - r, cy - r, cx - r + c, cy - r, activeBtnIcon)
            canvas.drawLine(cx + r - c, cy - r, cx + r, cy - r, activeBtnIcon)
            canvas.drawLine(cx + r, cy - r, cx + r, cy - r + c, activeBtnIcon)
            canvas.drawLine(cx - r, cy + r - c, cx - r, cy + r, activeBtnIcon)
            canvas.drawLine(cx - r, cy + r, cx - r + c, cy + r, activeBtnIcon)
            canvas.drawLine(cx + r - c, cy + r, cx + r, cy + r, activeBtnIcon)
            canvas.drawLine(cx + r, cy + r, cx + r, cy + r - c, activeBtnIcon)
            canvas.drawLine(cx - 4.8f * dp, cy - 3.3f * dp, cx + 4.8f * dp, cy - 3.3f * dp, activeBtnIcon)
            canvas.drawLine(cx - 4.8f * dp, cy, cx + 4.8f * dp, cy, activeBtnIcon)
            canvas.drawLine(cx - 4.8f * dp, cy + 3.3f * dp, cx + 2f * dp, cy + 3.3f * dp, activeBtnIcon)
            canvas.restore()
        }

        private fun drawSelectionCalloutBar(canvas: Canvas, anchor: RectF, w: Float, h: Float) {
            val s = AppStrings.of(context)
            val txt = selectedText()
            val items = mutableListOf<Pair<String, () -> Unit>>()
            val url = URL_PAT.matcher(txt).let { if (it.find()) it.group() else null }
            val phone = if (url == null) {
                PHONE_PAT.matcher(txt).let { if (it.find()) it.group().replace(Regex("[\\s-]"), "") else null }
            } else null

            if (url != null) items.add(s.openLink to { onOpenUrl(url) })
            else if (phone != null) items.add(s.dial to { onDial(phone) })

            items.add(s.copy to { onCopy(txt); onClose() })
            if (!(selStart == 0 && selEnd == words.lastIndex)) {
                items.add(s.selectAll to {
                    selStart = 0
                    selEnd = words.lastIndex
                    onTickHaptic()
                    animateSelectionPop()
                })
            }
            items.add(s.share to { onShare(txt) })

            val barH = 46f * dp
            val endPad = 10f * dp
            val widths = items.map { barText.measureText(it.first) + 26f * dp }
            val totalW = (widths.sum() + endPad * 2f).coerceAtMost(w - 24f * dp)
            val cx = anchor.centerX().coerceIn(totalW / 2f + 12f * dp, w - totalW / 2f - 12f * dp)
            var top = anchor.top - barH - 22f * dp
            val placedBelow = top < 74f * dp
            if (placedBelow) {
                top = (anchor.bottom + 22f * dp).coerceAtMost(h - 145f * dp)
            }
            val barRect = RectF(cx - totalW / 2f, top, cx + totalW / 2f, top + barH)
            val cp = calloutAnimProgress
            val alphaFrac = cp.coerceIn(0f, 1f)
            val scale = 0.88f + 0.12f * cp
            val dy = (1f - cp) * (if (placedBelow) -8f * dp else 8f * dp)
            canvas.save()
            canvas.translate(0f, dy)
            canvas.scale(scale, scale, barRect.centerX(), barRect.centerY())
            drawStrip(canvas, barRect, items, widths, endPad, alphaFrac)
            canvas.restore()
        }

        private fun drawBottomFullBar(canvas: Canvas, w: Float, h: Float) {
            val s = AppStrings.of(context)
            val items = mutableListOf<Pair<String, () -> Unit>>()
            if (isScanningStage2) {
                items.add(s.scanning to {})
            } else if (words.isNotEmpty()) {
                items.add(s.copyAll to { onCopy(buildRangeText(0, words.lastIndex)); onClose() })
                items.add(s.selectAll to {
                    selStart = 0
                    selEnd = words.lastIndex
                    onTickHaptic()
                    animateSelectionPop()
                })
            }
            items.add(s.done to { onClose() })

            val barH = 46f * dp
            val endPad = 10f * dp
            val widths = items.map { barText.measureText(it.first) + 28f * dp }
            val totalW = (widths.sum() + endPad * 2f).coerceAtMost(w - 32f * dp)
            val left = (w - totalW) / 2f
            val top = h - 185f * dp
            val barRect = RectF(left, top, left + totalW, top + barH)

            val bp = barEnterProgress
            val alphaFrac = bp.coerceIn(0f, 1f)
            val scale = 0.90f + 0.10f * bp
            val dy = (1f - bp) * 16f * dp
            canvas.save()
            canvas.translate(0f, dy)
            canvas.scale(scale, scale, barRect.centerX(), barRect.centerY())
            drawStrip(canvas, barRect, items, widths, endPad, alphaFrac)
            canvas.restore()
        }

        private fun drawStrip(
            canvas: Canvas,
            r: RectF,
            items: List<Pair<String, () -> Unit>>,
            widths: List<Float>,
            endPad: Float = 10f * dp,
            alphaFrac: Float = 1f
        ) {
            val a = alphaFrac.coerceIn(0f, 1f)
            barBg.alpha = ((pal.pillSurface ushr 24) * a).toInt()
            barStroke.alpha = ((pal.edgeStroke ushr 24) * a).toInt()
            barText.alpha = (255f * a).toInt()

            // Full pill radius like HyperOS native floating action mode
            val rad = r.height() / 2f
            canvas.drawRoundRect(r, rad, rad, barBg)
            canvas.drawRoundRect(r, rad, rad, barStroke)

            val innerW = (r.width() - endPad * 2f).coerceAtLeast(1f)
            val scale = innerW / widths.sum().coerceAtLeast(1f)
            val fm = barText.fontMetrics
            val baseline = r.centerY() - (fm.ascent + fm.descent) / 2f
            var curX = r.left + endPad
            for (i in items.indices) {
                val bw = widths[i] * scale
                val hitLeft = if (i == 0) r.left else curX
                val hitRight = if (i == items.lastIndex) r.right else curX + bw
                val br = RectF(hitLeft, r.top, hitRight, r.bottom)
                val idx = buttons.size
                buttons.add(br to items[i].second)
                if (idx == pressedButtonIdx) {
                    val inset = 4f * dp
                    val pressRect = RectF(
                        br.left + inset,
                        br.top + inset,
                        br.right - inset,
                        br.bottom - inset
                    )
                    val pRad = pressRect.height() / 2f
                    canvas.drawRoundRect(pressRect, pRad, pRad, barPressPaint)
                }
                val tw = barText.measureText(items[i].first)
                canvas.drawText(items[i].first, curX + (bw - tw) / 2f, baseline, barText)
                curX += bw
            }
        }

        private fun selectedText(): String = buildRangeText(selStart, selEnd)

        private fun buildRangeText(start: Int, end: Int): String {
            if (start !in words.indices || end !in words.indices || start > end) return ""
            val sb = StringBuilder()
            for (i in start..end) {
                val w = words[i]
                if (i > start) {
                    val prev = words[i - 1]
                    if (prev.lineIndex != w.lineIndex) {
                        val prevLine = lines.getOrNull(prev.lineIndex)
                        val curLine = lines.getOrNull(w.lineIndex)
                        val merged = prevLine != null && curLine != null &&
                            (i - 1 == prevLine.wordEnd) && (i == curLine.wordStart) &&
                            shouldMergeWrappedLines(prevLine, curLine)
                        if (merged) {
                            val pCh = prev.text.lastOrNull()
                            val cCh = w.text.firstOrNull()
                            val pIsAscii = pCh != null && pCh.code in 0x21..0x7E
                            val cIsLatin = cCh != null && (cCh in 'a'..'z' || cCh in 'A'..'Z' || cCh in '0'..'9')
                            if (pIsAscii && cIsLatin) sb.append(' ')
                        } else {
                            sb.append('\n')
                        }
                    } else if (w.spaceBefore) {
                        val pCh = prev.text.lastOrNull()
                        val cCh = w.text.firstOrNull()
                        val pIsAscii = pCh != null && pCh.code in 0x21..0x7E
                        val cIsLatin = cCh != null && (cCh in 'a'..'z' || cCh in 'A'..'Z' || cCh in '0'..'9')
                        if (pIsAscii && cIsLatin) {
                            sb.append(' ')
                        }
                    }
                }
                sb.append(w.text)
            }
            return sb.toString()
        }

        private fun shouldMergeWrappedLines(prevLine: DetectedLine, curLine: DetectedLine): Boolean {
            val h1 = prevLine.rect.height().coerceAtLeast(1f)
            val h2 = curLine.rect.height().coerceAtLeast(1f)
            val maxH = maxOf(h1, h2)
            val minH = minOf(h1, h2)
            // 1. Similar font size
            if (maxH / minH > 1.30f) return false
            // 2. Tight vertical paragraph spacing
            val vGap = curLine.rect.top - prevLine.rect.bottom
            if (vGap < -maxH * 0.35f || vGap > maxH * 1.10f) return false
            // 3. Same left margin (left-aligned paragraph)
            if (kotlin.math.abs(curLine.rect.left - prevLine.rect.left) > maxH * 1.40f) return false

            val prevTxt = prevLine.text.trimEnd()
            val curTxt = curLine.text.trimStart()
            val lastCh = prevTxt.lastOrNull() ?: return false

            // 4. Never merge after sentence-ending punctuation, list chevrons, ellipsis, or action tags
            if (lastCh in "。！？.!?:：>›…") return false
            if (prevTxt.endsWith("...") || prevTxt.endsWith("复制")) return false

            // 5. Never merge when the next line starts a new key-value field (e.g. "商品快照：") or date/time
            if (LABEL_START_PAT.matcher(curTxt).find()) return false
            if (DATE_START_PAT.matcher(curTxt).find()) return false

            // 6. Previous line was long enough to wrap
            if (prevLine.rect.width() < maxH * 6.5f) return false
            return prevLine.rect.width() >= curLine.rect.width() * 0.85f ||
                prevLine.rect.right >= curLine.rect.right - maxH * 1.5f
        }

        private fun isCjk(ch: Char?): Boolean {
            if (ch == null) return false
            val code = ch.code
            return (code in 0x4E00..0x9FFF) ||
                (code in 0x3400..0x4DBF) ||
                (code in 0x3000..0x303F) ||
                (code in 0xFF00..0xFFEF)
        }

        private fun pad(r: RectF, p: Float) = RectF(r.left - p, r.top - p, r.right + p, r.bottom + p)

        companion object {
            private val URL_PAT = Pattern.compile("(https?://[\\w\\-._~:/?#\\[\\]@!$&'()*+,;=%]+)")
            private val PHONE_PAT = Pattern.compile("(\\+?\\d[\\d\\s-]{7,15}\\d)")
            private val LABEL_START_PAT = Pattern.compile("^[\\u4e00-\\u9fa5A-Za-z0-9]{1,8}[：:]")
            private val DATE_START_PAT = Pattern.compile("^\\d{4}[-/.]\\d{1,2}[-/.]\\d{1,2}")
        }
    }
}

/**
 * Analytical underdamped spring curve matching iOS CASpringAnimation
 * (fast initial velocity, subtle ~3% overshoot, silky long settle).
 */
private class IosSpringInterpolator(
    private val damping: Float = 0.75f,
    private val omega: Float = 10.5f
) : android.view.animation.Interpolator {
    private val zeta = damping.coerceIn(0.4f, 0.99f)
    private val omegaD = omega * kotlin.math.sqrt(1f - zeta * zeta)
    private val sinCoeff = zeta / kotlin.math.sqrt(1f - zeta * zeta)
    private val endVal = raw(1f).coerceAtLeast(0.001f)

    private fun raw(t: Float): Float {
        val decay = kotlin.math.exp(-zeta * omega * t)
        val angle = omegaD * t
        return 1f - decay * (kotlin.math.cos(angle) + sinCoeff * kotlin.math.sin(angle))
    }

    override fun getInterpolation(input: Float): Float {
        if (input <= 0f) return 0f
        if (input >= 1f) return 1f
        return raw(input) / endVal
    }
}

/**
 * Draws a delicate, feathered iOS-style glowing light comet gliding smoothly along every closed contour of [sourcePath].
 */
private fun drawOrbitingGlowOnPath(
    canvas: Canvas,
    sourcePath: Path,
    progress: Float,
    arcFraction: Float,
    dp: Float,
    segmentPath: Path,
    outerPaint: Paint,
    innerPaint: Paint
) {
    if (progress <= 0.001f || progress >= 0.999f || sourcePath.isEmpty) return
    val env = when {
        progress < 0.20f -> progress / 0.20f
        progress > 0.72f -> ((1f - progress) / 0.28f).coerceIn(0f, 1f)
        else -> 1f
    }
    if (env <= 0.01f) return

    val steps = 6
    val pm = android.graphics.PathMeasure(sourcePath, false)
    do {
        val len = pm.length
        if (len < 12f * dp) continue
        val arcLen = (len * arcFraction).coerceAtLeast(16f * dp).coerceAtMost(len * 0.85f)
        val tailStart = (progress * 0.65f * len) % len
        val subLen = arcLen / steps
        for (i in 0 until steps) {
            // Smooth bell-shaped intensity: soft fading tail -> luminous near head -> soft leading edge
            val frac = (i + 0.5f) / steps
            val bell = kotlin.math.sin(frac * kotlin.math.PI).toFloat()
            val weight = (bell * bell) * env
            if (weight <= 0.01f) continue

            val s0 = (tailStart + i * subLen) % len
            val s1 = s0 + subLen
            segmentPath.reset()
            if (s1 <= len) {
                pm.getSegment(s0, s1, segmentPath, true)
            } else {
                pm.getSegment(s0, len, segmentPath, true)
                pm.getSegment(0f, s1 - len, segmentPath, true)
            }
            outerPaint.alpha = (88f * weight).toInt()
            innerPaint.alpha = (225f * weight).toInt()
            canvas.drawPath(segmentPath, outerPaint)
            canvas.drawPath(segmentPath, innerPaint)
        }
    } while (pm.nextContour())
}
