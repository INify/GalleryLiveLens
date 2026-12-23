package io.github.inify.gallerylivelens.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import android.view.animation.PathInterpolator

/**
 * Unified Xiaomi HyperOS / MIUIX design tokens, G2 continuous-curvature squircle geometry,
 * motion curves, and native-styled controls shared across MainActivity and overlay surfaces.
 */
object HyperOsMotion {
    /** MIUIX physics-like ease-out curve for popups, cards, and switches. */
    val EASE_OUT = PathInterpolator(0.18f, 0.90f, 0.20f, 1.00f)

    /** Smooth deceleration for blur and veil transitions. */
    val SOFT_EASE = PathInterpolator(0.25f, 0.10f, 0.25f, 1.00f)
}

data class HyperOsPalette(
    val isDark: Boolean,
    val background: Int,
    val surface: Int,
    val popupSurface: Int,
    val pillSurface: Int,
    val surfaceContainer: Int,
    val segActiveSurface: Int,
    val onSurface: Int,
    val onSurfaceSecondary: Int,
    val onSurfaceMuted: Int,
    val primary: Int,
    val primaryContainer: Int,
    val success: Int,
    val warning: Int,
    val danger: Int,
    val dangerContainer: Int,
    val divider: Int,
    val edgeStroke: Int,
    val pressOverlay: Int,
    val shadowSpot: Int,
    val shadowAmbient: Int
)

object HyperOsTheme {
    fun isDark(ctx: Context): Boolean {
        return (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    fun palette(ctx: Context): HyperOsPalette = palette(isDark(ctx))

    fun palette(dark: Boolean): HyperOsPalette {
        return if (dark) {
            HyperOsPalette(
                isDark = true,
                background = Color.parseColor("#000000"),
                surface = Color.parseColor("#1A1A1C"),
                popupSurface = Color.parseColor("#FA262628"),
                pillSurface = Color.parseColor("#FC2B2B2E"),
                surfaceContainer = Color.parseColor("#2B2B2E"),
                segActiveSurface = Color.parseColor("#3E3E42"),
                onSurface = Color.parseColor("#F2F2F7"),
                onSurfaceSecondary = Color.parseColor("#8E8E93"),
                onSurfaceMuted = Color.parseColor("#78787E"),
                primary = Color.parseColor("#3482FF"),
                primaryContainer = Color.parseColor("#293482FF"),
                success = Color.parseColor("#1FC78E"),
                warning = Color.parseColor("#FFA033"),
                danger = Color.parseColor("#FF5C5C"),
                dangerContainer = Color.parseColor("#26FF5C5C"),
                divider = Color.parseColor("#1AFFFFFF"),
                edgeStroke = Color.parseColor("#1EFFFFFF"),
                pressOverlay = Color.parseColor("#16FFFFFF"),
                shadowSpot = Color.argb(120, 0, 0, 0),
                shadowAmbient = Color.argb(56, 0, 0, 0)
            )
        } else {
            HyperOsPalette(
                isDark = false,
                background = Color.parseColor("#F7F7F7"),
                surface = Color.parseColor("#FFFFFF"),
                popupSurface = Color.parseColor("#FCFFFFFF"),
                pillSurface = Color.parseColor("#FEFFFFFF"),
                surfaceContainer = Color.parseColor("#F0F0F3"),
                segActiveSurface = Color.parseColor("#FFFFFF"),
                onSurface = Color.parseColor("#191919"),
                onSurfaceSecondary = Color.parseColor("#757575"),
                onSurfaceMuted = Color.parseColor("#8C8C8C"),
                primary = Color.parseColor("#3482FF"),
                primaryContainer = Color.parseColor("#1A3482FF"),
                success = Color.parseColor("#00B578"),
                warning = Color.parseColor("#FF8F1F"),
                danger = Color.parseColor("#FA5151"),
                dangerContainer = Color.parseColor("#17FA5151"),
                divider = Color.parseColor("#12000000"),
                edgeStroke = Color.parseColor("#12000000"),
                pressOverlay = Color.parseColor("#0C000000"),
                shadowSpot = Color.argb(52, 0, 0, 0),
                shadowAmbient = Color.argb(22, 0, 0, 0)
            )
        }
    }

    /**
     * Builds a G2 continuous-curvature smooth rounded rect (HyperOS / MiInk squircle approximation).
     */
    fun buildSquirclePath(rect: RectF, radius: Float, outPath: Path = Path()): Path {
        outPath.reset()
        val w = rect.width()
        val h = rect.height()
        if (w <= 0f || h <= 0f) return outPath

        val maxR = minOf(w, h) / 2f
        val r = radius.coerceIn(0f, maxR)
        if (r <= 0.5f) {
            outPath.addRect(rect, Path.Direction.CW)
            return outPath
        }
        // If nearly a full pill, standard roundRect is already G2-smooth at semicircular ends
        if (r >= maxR * 0.92f) {
            outPath.addRoundRect(rect, r, r, Path.Direction.CW)
            return outPath
        }

        // Smoothness extension (HyperOS continuous-curvature feel)
        val ext = (r * 1.24f).coerceAtMost(maxR)
        val c1 = r * 0.42f // control point pull toward corner

        val l = rect.left
        val t = rect.top
        val ri = rect.right
        val b = rect.bottom

        outPath.moveTo(l + ext, t)
        // Top edge -> Top-Right corner
        outPath.lineTo(ri - ext, t)
        outPath.cubicTo(ri - c1, t, ri, t + c1, ri, t + ext)
        // Right edge -> Bottom-Right corner
        outPath.lineTo(ri, b - ext)
        outPath.cubicTo(ri, b - c1, ri - c1, b, ri - ext, b)
        // Bottom edge -> Bottom-Left corner
        outPath.lineTo(l + ext, b)
        outPath.cubicTo(l + c1, b, l, b - c1, l, b - ext)
        // Left edge -> Top-Left corner
        outPath.lineTo(l, t + ext)
        outPath.cubicTo(l, t + c1, l + c1, t, l + ext, t)
        outPath.close()
        return outPath
    }
}

/**
 * HyperOS G2 continuous-curvature squircle drawable with optional crisp EdgeStroke.
 */
class SquircleDrawable(
    fillColor: Int,
    private val cornerRadiusPx: Float,
    strokeColor: Int = Color.TRANSPARENT,
    private val strokeWidthPx: Float = 0f
) : Drawable() {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = fillColor
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = strokeColor
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }
    private val rectF = RectF()
    private val strokeRectF = RectF()
    private val fillPath = Path()
    private val strokePath = Path()

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        rectF.set(bounds)
        HyperOsTheme.buildSquirclePath(rectF, cornerRadiusPx, fillPath)
        if (strokeWidthPx > 0f && strokePaint.color != Color.TRANSPARENT) {
            val half = strokeWidthPx / 2f
            strokeRectF.set(
                rectF.left + half,
                rectF.top + half,
                rectF.right - half,
                rectF.bottom - half
            )
            HyperOsTheme.buildSquirclePath(strokeRectF, (cornerRadiusPx - half).coerceAtLeast(0f), strokePath)
        }
    }

    override fun draw(canvas: Canvas) {
        canvas.drawPath(fillPath, fillPaint)
        if (strokeWidthPx > 0f && strokePaint.color != Color.TRANSPARENT) {
            canvas.drawPath(strokePath, strokePaint)
        }
    }

    override fun getOutline(outline: Outline) {
        val b = bounds
        if (b.isEmpty) return
        val r = cornerRadiusPx.coerceAtMost(minOf(b.width(), b.height()) / 2f)
        outline.setRoundRect(b, r)
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Authentic HyperOS / MIUIX pill toggle switch with smooth physics-eased thumb animation.
 */
class MiuiSwitchView(
    context: Context,
    private val palette: HyperOsPalette
) : View(context) {

    var isChecked: Boolean = false
        private set
    var onCheckedChange: ((Boolean) -> Unit)? = null

    private var progress: Float = 0f
    private var anim: ValueAnimator? = null
    private val dp = resources.displayMetrics.density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        setShadowLayer(2.2f * dp, 0f, 1.0f * dp, Color.argb(46, 0, 0, 0))
    }
    private val trackRect = RectF()

    private val offColor = if (palette.isDark) Color.parseColor("#3A3A3D") else Color.parseColor("#DCDCE0")
    private val onColor = palette.primary

    init {
        isClickable = true
        setOnClickListener { toggle() }
    }

    fun toggle() {
        setChecked(!isChecked, animate = true)
        onCheckedChange?.invoke(isChecked)
    }

    fun setChecked(checked: Boolean, animate: Boolean) {
        isChecked = checked
        val target = if (checked) 1f else 0f
        anim?.cancel()
        if (!animate) {
            progress = target
            invalidate()
            return
        }
        anim = ValueAnimator.ofFloat(progress, target).apply {
            duration = 210L
            interpolator = HyperOsMotion.EASE_OUT
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val rad = h / 2f
        trackRect.set(0f, 0f, w, h)
        trackPaint.color = blendColor(offColor, onColor, progress)
        canvas.drawRoundRect(trackRect, rad, rad, trackPaint)

        val pad = 3.5f * dp
        val thumbR = (h - pad * 2f) / 2f
        val startCx = pad + thumbR
        val endCx = w - pad - thumbR
        val cx = startCx + (endCx - startCx) * progress
        canvas.drawCircle(cx, h / 2f, thumbR, thumbPaint)
    }

    private fun blendColor(from: Int, to: Int, ratio: Float): Int {
        val r = ratio.coerceIn(0f, 1f)
        val a = (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * r).toInt()
        val red = (Color.red(from) + (Color.red(to) - Color.red(from)) * r).toInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * r).toInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * r).toInt()
        return Color.argb(a, red, g, b)
    }
}
