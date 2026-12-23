package io.github.inify.gallerylivelens.service

import android.app.Service
import android.content.Intent
import android.os.IBinder
import io.github.inify.gallerylivelens.ILiveLensService
import org.json.JSONObject

class LiveLensService : Service() {

    companion object {
        const val PREFS_NAME = "live_lens_prefs"
        const val KEY_AUTO_QR = "auto_qr"
        const val KEY_DIRECT_TAP_OCR = "direct_tap_ocr"
        const val KEY_SHOW_LIVETEXT_BTN = "show_livetext_btn"
        const val KEY_SCAN_DELAY_MS = "scan_delay_ms"
    }

    private val binder = object : ILiveLensService.Stub() {
        override fun analyzeImage(
            jpegBytes: ByteArray?,
            screenWidth: Int,
            screenHeight: Int,
            imgWidth: Int,
            imgHeight: Int
        ): String = JSONObject().toString()

        override fun getConfigJson(): String = "{}"
    }

    override fun onBind(intent: Intent?): IBinder = binder
}
