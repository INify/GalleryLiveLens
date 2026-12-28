package io.github.inify.gallerylivelens.root

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.File
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

data class GalleryState(
    val isGalleryForeground: Boolean,
    val isPhotoView: Boolean,
    val photoKey: String,
    val isChromeVisible: Boolean = false
)

data class GalleryPhotoMeta(
    val photoKey: String,
    val localFile: String,
    val thumbnailFile: String,
    val mimeType: String,
    val exifOrientation: Int
)

data class TouchDeviceInfo(
    val path: String,
    val maxX: Int,
    val maxY: Int
)

object RootHelper {
    private const val TAG = "LiveLensRoot"
    private const val SENTINEL = "__LL_EOF__"

    private var shellProc: Process? = null
    private var shellIn: DataOutputStream? = null
    private var shellOut: BufferedReader? = null
    private val shellLock = Any()
    private var lastLoggedRes: String = "__init__"
    private val dbLock = Any()
    private val photoMetaCache = object : LinkedHashMap<String, GalleryPhotoMeta>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, GalleryPhotoMeta>?): Boolean {
            return size > 256
        }
    }
    @Volatile private var storagePermissionGranted = false

    fun checkRootAccess(): Boolean {
        return try {
            val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            out.contains("uid=0")
        } catch (_: Throwable) {
            false
        }
    }

    private fun ensureShell(): Boolean {
        synchronized(shellLock) {
            if (shellProc != null && shellProc!!.isAlive) return true
            return try {
                val p = ProcessBuilder("su", "-mm").redirectErrorStream(true).start()
                shellProc = p
                shellIn = DataOutputStream(p.outputStream)
                shellOut = BufferedReader(InputStreamReader(p.inputStream))
                true
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start su shell", t)
                false
            }
        }
    }

    fun exec(cmd: String): String {
        synchronized(shellLock) {
            if (!ensureShell()) return ""
            return try {
                val out = shellIn!!
                val reader = shellOut!!
                out.writeBytes("$cmd\necho $SENTINEL\n")
                out.flush()
                val sb = StringBuilder()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line == SENTINEL) break
                    sb.append(line).append('\n')
                }
                sb.toString()
            } catch (t: Throwable) {
                Log.e(TAG, "exec failed: ${t.message}")
                closeShell()
                ""
            }
        }
    }

    fun closeShell() {
        synchronized(shellLock) {
            try { shellIn?.close() } catch (_: Throwable) {}
            try { shellOut?.close() } catch (_: Throwable) {}
            try { shellProc?.destroy() } catch (_: Throwable) {}
            shellProc = null
            shellIn = null
            shellOut = null
        }
    }

    /**
     * Checks if com.miui.gallery is foreground and currently on /photoViewPage.
     */
    fun queryGalleryState(): GalleryState {
        // Strictly inspect Display 0 (ignore VirtualDisplays created by screen recording / casting),
        // and read both mCurrentFocus and mFocusedApp so screen recorder floating overlays never
        // falsely mark Gallery as backgrounded.
        val script =
            "INFO=\$(dumpsys window displays 2>/dev/null | awk '/Display: mDisplayId=0/{in0=1;next} /Display: mDisplayId=/{in0=0} in0 && /mCurrentFocus=|mFocusedApp=/{print}')\n" +
            "FOC=\$(echo \"\$INFO\" | grep 'mCurrentFocus=' | head -n 1)\n" +
            "APP=\$(echo \"\$INFO\" | grep 'mFocusedApp=' | head -n 1)\n" +
            "echo \"FOC:\$FOC\"\n" +
            "echo \"APP:\$APP\"\n" +
            "if echo \"\$FOC\" | grep -q 'com.miui.gallery/' || echo \"\$APP\" | grep -q 'com.miui.gallery/'; then\n" +
            "  LOGF=\$(ls -t /data/user/0/com.miui.gallery/files/debug_log/dart_*_main.txt 2>/dev/null | head -n 1)\n" +
            "  LOGF2=\$(ls -t /data/user/0/com.miui.gallery/files/debug_log/dart_*_main.txt 2>/dev/null | sed -n '2p')\n" +
            "  if [ -n \"\$LOGF\" ]; then\n" +
            "    R=\$(grep '==>RouteManagerObserver' \"\$LOGF\" 2>/dev/null | tail -n 1)\n" +
            "    if [ -z \"\$R\" ] && [ -n \"\$LOGF2\" ]; then\n" +
            "      R=\$(grep '==>RouteManagerObserver' \"\$LOGF2\" 2>/dev/null | tail -n 1)\n" +
            "    fi\n" +
            "    K=\$(grep 'PhotoViewPage ProcessingCapsule' \"\$LOGF\" 2>/dev/null | grep 'isCurrent=true' | tail -n 1)\n" +
            "    if [ -z \"\$K\" ] && [ -n \"\$LOGF2\" ]; then\n" +
            "      K=\$(grep 'PhotoViewPage ProcessingCapsule' \"\$LOGF2\" 2>/dev/null | grep 'isCurrent=true' | tail -n 1)\n" +
            "    fi\n" +
            "    echo \"ROUTE:\$R\"\n" +
            "    echo \"KEY:\$K\"\n" +
            "  fi\n" +
            "  SB=\$(dumpsys window windows 2>/dev/null | awk '/Window #.*StatusBar/{f=1} f && /isVisible=/{print; exit}')\n" +
            "  echo \"SB:\$SB\"\n" +
            "fi"

        val res = exec(script)
        if (res != lastLoggedRes) {
            lastLoggedRes = res
            Log.i(TAG, "stateRaw: ${res.replace("\n", " | ").take(260)}")
        }
        var foc = ""
        var app = ""
        var routeLine = ""
        var keyLine = ""
        var sbLine = ""
        for (line in res.lineSequence()) {
            when {
                line.startsWith("FOC:") -> foc = line.substring(4)
                line.startsWith("APP:") -> app = line.substring(4)
                line.startsWith("ROUTE:") -> routeLine = line.substring(6)
                line.startsWith("KEY:") -> keyLine = line.substring(4)
                line.startsWith("SB:") -> sbLine = line.substring(3)
            }
        }

        val isBlockedShareOrEdit: (String) -> Boolean = { s ->
            s.contains("com.miui.mediaeditor/") ||
                s.contains("com.miuix.editor/") ||
                s.contains("com.android.intentresolver/") ||
                s.contains("com.miui.mishare") ||
                s.contains("GallerySystemShareDialogActivity") ||
                s.contains("ChooserActivity") ||
                s.contains("ResolverActivity") ||
                s.contains("ShareDialog") ||
                s.contains("ShareActivity") ||
                s.contains("ShareSheet") ||
                s.contains("PhotoEditor") ||
                s.contains("VideoEditor") ||
                s.contains("CropperActivity") ||
                s.contains("PickGalleryActivity")
        }
        if (isBlockedShareOrEdit(foc) || isBlockedShareOrEdit(app)) {
            return GalleryState(false, false, "")
        }

        // Match package prefix "com.miui.gallery/" (never activity class names such as
        // com.miui.mediaeditor/com.miui.gallery.editor.photo.app.PhotoEditor).
        val focusIsGallery = foc.contains("com.miui.gallery/")
        val appIsGallery = app.contains("com.miui.gallery/")
        val focusIsOverlayOrTransition = foc.isBlank() ||
            foc.contains("mCurrentFocus=null") ||
            foc.contains("io.github.inify.gallerylivelens") ||
            foc.contains("com.miui.screenrecorder")
        val isGallery = focusIsGallery || (appIsGallery && focusIsOverlayOrTransition)
        if (!isGallery) return GalleryState(false, false, "")

        val isExternalPhoto = foc.contains("PhotoPageActivity") || app.contains("PhotoPageActivity")
        var isPhotoView = isExternalPhoto
        if (!isExternalPhoto) {
            if (routeLine.isNotEmpty()) {
                val stackIdx = routeLine.indexOf("stack: [")
                if (stackIdx != -1) {
                    val endIdx = routeLine.indexOf(']', stackIdx)
                    if (endIdx > stackIdx) {
                        val parts = routeLine.substring(stackIdx + 8, endIdx)
                            .split(",")
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                        isPhotoView = (parts.lastOrNull() == "/photoViewPage")
                    }
                } else if (routeLine.contains("didPush: /photoViewPage")) {
                    isPhotoView = true
                }
            }
            // Fallback only when Gallery rotated dart_*_main.txt and routeLine is missing.
            // Never override an explicit non-/photoViewPage route stack (e.g. a modal/share sheet).
            if (!isPhotoView && routeLine.isEmpty() && keyLine.isNotEmpty()) {
                isPhotoView = true
            }
        }

        var photoKey = ""
        val keyIdx = keyLine.indexOf("curKey=")
        if (keyIdx != -1) {
            val after = keyLine.substring(keyIdx + 7)
            val end = after.indexOf(' ').let { if (it == -1) after.length else it }
            photoKey = after.substring(0, end).trim()
        }

        val isChromeVisible = sbLine.contains("isVisible=true")
        return GalleryState(true, isPhotoView, photoKey, isChromeVisible)
    }

    /**
     * Grants MANAGE_EXTERNAL_STORAGE via root appops once so the app can read original
     * Gallery image files directly via BitmapFactory (~15-30ms, zero su pipe overhead).
     */
    fun ensureStorageAccess(packageName: String) {
        if (storagePermissionGranted) return
        exec("appops set $packageName MANAGE_EXTERNAL_STORAGE allow 2>/dev/null; pm grant $packageName android.permission.READ_MEDIA_IMAGES 2>/dev/null")
        storagePermissionGranted = true
    }

    /**
     * Resolves a Xiaomi Gallery photoKey (cloud._id) to its local file path & metadata
     * using a fast local read-only snapshot of gallery.db (~29ms snapshot on cache miss, <1ms hit).
     */
    fun resolvePhotoMeta(context: Context, photoKey: String): GalleryPhotoMeta? {
        val id = photoKey.trim().toLongOrNull() ?: return null
        synchronized(dbLock) {
            photoMetaCache[photoKey]?.let { cached ->
                val f = cached.localFile.takeIf { it.isNotEmpty() } ?: cached.thumbnailFile
                if (f.isNotEmpty() && File(f).isFile) return cached
            }

            val snapDir = File(context.cacheDir, "gallery_db_snap")
            val snapDb = File(snapDir, "gallery.db")

            fun querySnapshot(): GalleryPhotoMeta? {
                if (!snapDb.isFile || snapDb.length() <= 0L) return null
                var db: SQLiteDatabase? = null
                return try {
                    db = SQLiteDatabase.openDatabase(snapDb.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
                    db.rawQuery(
                        "SELECT localFile, thumbnailFile, mimeType, exifOrientation FROM cloud WHERE _id = ? LIMIT 1",
                        arrayOf(id.toString())
                    ).use { c ->
                        if (c.moveToFirst()) {
                            GalleryPhotoMeta(
                                photoKey = photoKey,
                                localFile = c.getString(0) ?: "",
                                thumbnailFile = c.getString(1) ?: "",
                                mimeType = c.getString(2) ?: "",
                                exifOrientation = if (c.isNull(3)) 0 else c.getInt(3)
                            )
                        } else {
                            null
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "querySnapshot($id) failed: ${t.message}")
                    null
                } finally {
                    try { db?.close() } catch (_: Throwable) {}
                }
            }

            // Fast path: query existing snapshot (<1ms)
            querySnapshot()?.let { meta ->
                photoMetaCache[photoKey] = meta
                return meta
            }

            // Refresh snapshot from Xiaomi Gallery's SQLite database (~29ms)
            if (!snapDir.exists()) snapDir.mkdirs()
            val dirPath = snapDir.absolutePath
            exec(
                "rm -f \"$dirPath/gallery.db\" \"$dirPath/gallery.db-wal\" \"$dirPath/gallery.db-shm\" && " +
                "cp /data/user/0/com.miui.gallery/databases/gallery.db \"$dirPath/gallery.db\" 2>/dev/null && " +
                "cp /data/user/0/com.miui.gallery/databases/gallery.db-wal \"$dirPath/gallery.db-wal\" 2>/dev/null; " +
                "cp /data/user/0/com.miui.gallery/databases/gallery.db-shm \"$dirPath/gallery.db-shm\" 2>/dev/null; " +
                "chmod 644 \"$dirPath\"/gallery.db* 2>/dev/null"
            )

            return querySnapshot()?.also { meta ->
                photoMetaCache[photoKey] = meta
            }
        }
    }

    /**
     * Decodes the original photo file with EXIF orientation applied and smart downsampling
     * so we scan ONLY the actual image content (never Gallery top/bottom bars or status bar).
     */
    fun decodeGalleryPhotoBitmap(meta: GalleryPhotoMeta, maxSide: Int = 2608): Bitmap? {
        if (meta.mimeType.startsWith("video/", ignoreCase = true)) return null
        val path = listOf(meta.localFile, meta.thumbnailFile)
            .firstOrNull { it.isNotEmpty() && File(it).let { f -> f.isFile && f.canRead() } }
            ?: return null

        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val rawW = bounds.outWidth
            val rawH = bounds.outHeight
            if (rawW <= 0 || rawH <= 0) return null

            var sample = 1
            while ((rawW / (sample * 2)) >= maxSide || (rawH / (sample * 2)) >= maxSide) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(path, opts) ?: return null

            val exifOrient = try {
                ExifInterface(path).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_UNDEFINED
                )
            } catch (_: Throwable) {
                ExifInterface.ORIENTATION_UNDEFINED
            }
            val orient = if (exifOrient != ExifInterface.ORIENTATION_UNDEFINED && exifOrient != ExifInterface.ORIENTATION_NORMAL) {
                exifOrient
            } else {
                meta.exifOrientation
            }

            val m = Matrix()
            when (orient) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> { m.setRotate(180f); m.postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_TRANSPOSE -> { m.setRotate(90f); m.postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(270f)
                else -> return decoded
            }
            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
            if (rotated !== decoded) decoded.recycle()
            rotated
        } catch (t: Throwable) {
            Log.w(TAG, "decodeGalleryPhotoBitmap($path) failed: ${t.message}")
            null
        }
    }

    /**
     * Checks whether the Android StatusBar window is currently visible (used in screencap fallback
     * mode to distinguish Gallery immersive fullscreen from chrome-visible mode).
     */
    fun isStatusBarVisible(): Boolean {
        val out = exec(
            "dumpsys window windows 2>/dev/null | awk '/Window #.*StatusBar/{f=1} f && /isVisible=/{print; exit}'"
        )
        return out.contains("isVisible=true")
    }

    /**
     * Captures screen directly via raw `screencap` over stdout (zero disk writes, ~150-200ms).
     */
    fun captureScreenBitmap(): Bitmap? {
        var proc: Process? = null
        return try {
            proc = ProcessBuilder("su", "-c", "screencap 2>/dev/null").start()
            val bis = BufferedInputStream(proc.inputStream, 131072)
            val header = ByteArray(16)
            if (!readFully(bis, header, 16)) return null

            val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val width = bb.int
            val height = bb.int
            val format = bb.int
            // colorspace = bb.int
            if (width <= 0 || height <= 0 || width > 4096 || height > 8192) {
                Log.w(TAG, "Unexpected screencap header: ${width}x${height} fmt=$format")
                return null
            }

            val totalBytes = width * height * 4
            val pixels = ByteArray(totalBytes)
            if (!readFully(bis, pixels, totalBytes)) return null

            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
            bmp
        } catch (t: Throwable) {
            Log.e(TAG, "captureScreenBitmap failed", t)
            null
        } finally {
            try { proc?.destroy() } catch (_: Throwable) {}
        }
    }

    private fun readFully(stream: BufferedInputStream, dst: ByteArray, len: Int): Boolean {
        var offset = 0
        while (offset < len) {
            val n = stream.read(dst, offset, len - offset)
            if (n <= 0) return false
            offset += n
        }
        return true
    }

    /**
     * Auto-detects the touchscreen evdev node and its ABS_MT_POSITION_X/Y max values.
     */
    fun detectTouchDevice(): TouchDeviceInfo? {
        val out = exec("getevent -pl 2>/dev/null")
        var currentDev = ""
        var maxX = 0
        var maxY = 0
        for (line in out.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("add device")) {
                if (currentDev.isNotEmpty() && maxX > 0 && maxY > 0) {
                    return TouchDeviceInfo(currentDev, maxX, maxY)
                }
                val idx = trimmed.indexOf("/dev/input/event")
                currentDev = if (idx != -1) trimmed.substring(idx).trim() else ""
                maxX = 0
                maxY = 0
            } else if (trimmed.contains("ABS_MT_POSITION_X")) {
                maxX = parseMax(trimmed)
            } else if (trimmed.contains("ABS_MT_POSITION_Y")) {
                maxY = parseMax(trimmed)
            }
        }
        if (currentDev.isNotEmpty() && maxX > 0 && maxY > 0) {
            return TouchDeviceInfo(currentDev, maxX, maxY)
        }
        return null
    }

    private fun parseMax(line: String): Int {
        val m = Regex("max\\s+(\\d+)").find(line)
        return m?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }
}

/**
 * Passively reads touchscreen evdev events via `su -c getevent -q <dev>` without blocking or
 * interfering with any gestures in Xiaomi Gallery.
 */
class PassiveTouchMonitor(
    private val device: TouchDeviceInfo,
    private val screenWidth: Int,
    private val screenHeight: Int,
    private val onDragOrPinchStart: () -> Unit,
    private val onCleanTap: (x: Float, y: Float) -> Unit,
    private val onHoldPreviewStart: (x: Float, y: Float) -> Unit,
    private val onHoldPreviewCancel: () -> Unit,
    private val onLongHold: (x: Float, y: Float) -> Unit,
    private val onTouchSettled: () -> Unit,
    private val onZoomGesture: () -> Unit = {},
    private val isIgnoredPoint: (x: Float, y: Float) -> Boolean = { _, _ -> false }
) {
    private val running = AtomicBoolean(false)
    private var proc: Process? = null
    private var thread: Thread? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({
            try {
                val p = ProcessBuilder("su", "-c", "getevent -q ${device.path}")
                    .redirectErrorStream(true)
                    .start()
                proc = p
                val reader = BufferedReader(InputStreamReader(p.inputStream))

                var downX = -1f
                var downY = -1f
                var curX = -1f
                var curY = -1f
                var downTime = 0L
                var isDown = false
                var moved = false
                var multiTouch = false
                var previewFired = false
                var longHoldFired = false
                var ignoredGesture = false
                var ignoredChecked = false
                var slot = 0
                var lastTapTime = 0L
                var lastTapX = -1f
                var lastTapY = -1f

                val previewRunnable = Runnable {
                    if (isDown && !ignoredGesture && !moved && !multiTouch && !longHoldFired && curX >= 0f && curY >= 0f) {
                        previewFired = true
                        onHoldPreviewStart(curX, curY)
                    }
                }

                val holdRunnable = Runnable {
                    if (isDown && !ignoredGesture && !moved && !multiTouch && curX >= 0f && curY >= 0f) {
                        longHoldFired = true
                        onLongHold(curX, curY)
                    }
                }

                fun cancelPendingHolds() {
                    mainHandler.removeCallbacks(previewRunnable)
                    mainHandler.removeCallbacks(holdRunnable)
                    if (previewFired && !longHoldFired) {
                        previewFired = false
                        onHoldPreviewCancel()
                    }
                }

                val scaleX = screenWidth.toFloat() / device.maxX.coerceAtLeast(1).toFloat()
                val scaleY = screenHeight.toFloat() / device.maxY.coerceAtLeast(1).toFloat()

                while (running.get()) {
                    val line = reader.readLine() ?: break
                    val parts = line.trim().split(Regex("\\s+"))
                    if (parts.size < 3) continue
                    val type = parts[0].toIntOrNull(16) ?: continue
                    val code = parts[1].toIntOrNull(16) ?: continue
                    val value = parts[2].toLongOrNull(16)?.toInt() ?: continue

                    when (type) {
                        // EV_KEY
                        0x01 -> {
                            // BTN_TOUCH = 0x14a
                            if (code == 0x14a) {
                                if (value == 1) {
                                    isDown = true
                                    moved = false
                                    multiTouch = false
                                    previewFired = false
                                    longHoldFired = false
                                    ignoredGesture = false
                                    ignoredChecked = false
                                    downTime = System.currentTimeMillis()
                                    downX = -1f
                                    downY = -1f
                                    curX = -1f
                                    curY = -1f
                                    mainHandler.removeCallbacks(previewRunnable)
                                    mainHandler.removeCallbacks(holdRunnable)
                                    mainHandler.postDelayed(previewRunnable, 105L)
                                    mainHandler.postDelayed(holdRunnable, 360L)
                                } else if (value == 0 && isDown) {
                                    isDown = false
                                    val wasIgnored = ignoredGesture
                                    ignoredGesture = false
                                    ignoredChecked = false
                                    val wasPreview = previewFired && !longHoldFired
                                    mainHandler.removeCallbacks(previewRunnable)
                                    mainHandler.removeCallbacks(holdRunnable)
                                    if (wasPreview) {
                                        previewFired = false
                                        onHoldPreviewCancel()
                                    }
                                    if (wasIgnored) continue
                                    val dur = System.currentTimeMillis() - downTime
                                    if (!longHoldFired && !moved && !multiTouch && dur < 300L && curX >= 0f && curY >= 0f) {
                                        val nowTap = System.currentTimeMillis()
                                        val dtTap = nowTap - lastTapTime
                                        val tdx = curX - lastTapX
                                        val tdy = curY - lastTapY
                                        if (lastTapTime > 0L && dtTap in 30L..340L && (tdx * tdx + tdy * tdy) < 90f * 90f) {
                                            // Double-tap toggles zoom in Xiaomi Gallery
                                            lastTapTime = 0L
                                            onZoomGesture()
                                            onTouchSettled()
                                        } else {
                                            lastTapTime = nowTap
                                            lastTapX = curX
                                            lastTapY = curY
                                            onCleanTap(curX, curY)
                                        }
                                    } else if (!longHoldFired) {
                                        onTouchSettled()
                                    }
                                }
                            }
                        }
                        // EV_ABS
                        0x03 -> {
                            when (code) {
                                // ABS_MT_SLOT = 0x2f
                                0x2f -> {
                                    slot = value
                                    if (slot > 0 && isDown && !multiTouch && !ignoredGesture) {
                                        multiTouch = true
                                        cancelPendingHolds()
                                        onZoomGesture()
                                        onDragOrPinchStart()
                                    }
                                }
                                // ABS_MT_POSITION_X = 0x35
                                0x35 -> if (slot == 0) {
                                    val px = value * scaleX
                                    if (downX < 0f) downX = px
                                    curX = px
                                    if (isDown && !ignoredChecked && downX >= 0f && downY >= 0f) {
                                        ignoredChecked = true
                                        if (isIgnoredPoint(downX, downY)) {
                                            ignoredGesture = true
                                            cancelPendingHolds()
                                        }
                                    }
                                    if (isDown && !ignoredGesture && !moved && downY >= 0f) {
                                        val dx = curX - downX
                                        val dy = curY - downY
                                        if (dx * dx + dy * dy > 28f * 28f) {
                                            moved = true
                                            cancelPendingHolds()
                                            onDragOrPinchStart()
                                        }
                                    }
                                }
                                // ABS_MT_POSITION_Y = 0x36
                                0x36 -> if (slot == 0) {
                                    val py = value * scaleY
                                    if (downY < 0f) downY = py
                                    curY = py
                                    if (isDown && !ignoredChecked && downX >= 0f && downY >= 0f) {
                                        ignoredChecked = true
                                        if (isIgnoredPoint(downX, downY)) {
                                            ignoredGesture = true
                                            cancelPendingHolds()
                                        }
                                    }
                                    if (isDown && !ignoredGesture && !moved && downX >= 0f) {
                                        val dx = curX - downX
                                        val dy = curY - downY
                                        if (dx * dx + dy * dy > 28f * 28f) {
                                            moved = true
                                            cancelPendingHolds()
                                            onDragOrPinchStart()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                mainHandler.removeCallbacks(previewRunnable)
                mainHandler.removeCallbacks(holdRunnable)
            } catch (t: Throwable) {
                if (running.get()) {
                    Log.e("PassiveTouchMonitor", "monitor error: ${t.message}")
                }
            }
        }, "LiveLensTouchMon").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        try { proc?.destroy() } catch (_: Throwable) {}
        proc = null
        thread?.interrupt()
        thread = null
    }
}
