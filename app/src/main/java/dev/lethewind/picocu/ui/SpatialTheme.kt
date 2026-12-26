package dev.lethewind.picocu.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue

/**
 * Obsidian-glass color tokens. Plain ARGB ints (no framework calls) so contrast is unit-testable.
 *
 * Usage contract: teal = live, ice blue = interactive/observing, neutral glass = everything else.
 * Amber and crimson are reserved for degraded states and high-risk actions.
 */
object SpatialColors {
    // Obsidian canvas
    const val BG_DEEP: Int = 0xFF07090D.toInt()
    const val BG_MID: Int = 0xFF0B0F15.toInt()
    const val BG_ELEVATED: Int = 0xFF111821.toInt()

    // Glass layers: white veils over the canvas rather than flat blue slabs
    const val GLASS_RAIL: Int = 0x0AFFFFFF
    const val GLASS_CARD: Int = 0x12E4F1FF
    const val GLASS_CARD_HOVER: Int = 0x1AE4F1FF
    const val GLASS_CARD_ELEVATED: Int = 0x1BDDF0FF
    const val GLASS_SUBSURFACE: Int = 0x40000000
    const val GLASS_INPUT: Int = 0x59000000

    // Overlay surfaces float over arbitrary apps, so they stay near-opaque
    const val GLASS_OVERLAY_PILL: Int = 0xF010151C.toInt()
    const val GLASS_OVERLAY_MENU: Int = 0xF5121820.toInt()
    const val GLASS_OVERLAY_BALL_CORE: Int = 0xF0182029.toInt()
    const val GLASS_TOAST: Int = 0xFA1C2630.toInt()

    // Hairlines; SpatialGlassDrawable lights these from above
    const val BORDER_SUBTLE: Int = 0x17FFFFFF
    const val BORDER_GLASS: Int = 0x26FFFFFF
    const val BORDER_TOP_SHEEN: Int = 0x0FFFFFFF
    const val BORDER_HOVER: Int = 0x66CFE8F2
    const val BORDER_ACCENT: Int = 0x598FD0EA
    const val BORDER_ONLINE: Int = 0x4D6FD6C0
    const val BORDER_WARNING: Int = 0x59E9B765
    const val BORDER_DANGER: Int = 0x66F08089

    // Semantic accents
    const val ACCENT_PRIMARY: Int = 0xFF8FD0EA.toInt()
    const val ACCENT_DEEP: Int = 0xFF5FAFCF.toInt()
    const val ACCENT_BUTTON: Int = 0xFFD3EAF4.toInt()
    const val ACCENT_BUTTON_HOVER: Int = 0xFFEAF6FB.toInt()
    const val ACCENT_SOFT: Int = 0x1F8FD0EA

    const val ONLINE: Int = 0xFF6FD6C0.toInt()
    const val ONLINE_BUTTON: Int = 0x246FD6C0
    const val ONLINE_BUTTON_HOVER: Int = 0x386FD6C0
    const val ONLINE_SOFT: Int = 0x1A6FD6C0

    const val WARNING: Int = 0xFFE9B765.toInt()
    const val WARNING_BUTTON: Int = 0x1FE9B765
    const val WARNING_BUTTON_HOVER: Int = 0x33E9B765
    const val WARNING_SOFT: Int = 0x17E9B765

    const val DANGER: Int = 0xFFF5949B.toInt()
    const val DANGER_BUTTON: Int = 0x33E5505C
    const val DANGER_BUTTON_HOVER: Int = 0x52E5505C
    const val DANGER_SOFT: Int = 0x1FE5505C

    const val SECONDARY_BUTTON: Int = 0x14FFFFFF
    const val SECONDARY_BUTTON_HOVER: Int = 0x24FFFFFF
    const val GHOST_BUTTON: Int = 0x00FFFFFF
    const val GHOST_BUTTON_HOVER: Int = 0x17FFFFFF
    const val NAV_SELECTED: Int = 0x1FE4F1FF

    // Typography
    const val TEXT_PRIMARY: Int = 0xFFF4F7FA.toInt()
    const val TEXT_SECONDARY: Int = 0xFFBAC5D0.toInt()
    const val TEXT_MUTED: Int = 0xFF8D9AA7.toInt()
    const val TEXT_HINT: Int = 0xFF77838F.toInt()
    const val TEXT_ON_SOLID: Int = 0xFF0C151B.toInt()

    // Ripples
    const val RIPPLE_LIGHT: Int = 0x33FFFFFF
    const val RIPPLE_DARK: Int = 0x26000000
    const val RIPPLE_ACCENT: Int = 0x338FD0EA

    fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)
}

object SpatialDimens {
    const val CARD_RADIUS_DP = 20
    const val SUBCARD_RADIUS_DP = 13
    const val BUTTON_RADIUS_DP = 14
    const val PILL_RADIUS_DP = 999
    const val MIN_TOUCH_TARGET_DP = 48

    /** Buttons keep a 48dp ray target but paint a 40dp body, so rows look light. */
    const val BUTTON_VISUAL_INSET_DP = 4
    const val CARD_PADDING_DP = 16
    const val SECTION_GAP_DP = 10
}

/** System sans at explicit weights; numerals always go through [tabular] so they never jitter. */
object SpatialType {
    val REGULAR: Typeface by lazy { Typeface.create(Typeface.DEFAULT, 400, false) }
    val MEDIUM: Typeface by lazy { Typeface.create(Typeface.DEFAULT, 500, false) }
    val SEMIBOLD: Typeface by lazy { Typeface.create(Typeface.DEFAULT, 600, false) }
    const val TABULAR_FEATURES = "'tnum' 1, 'lnum' 1"
}

/**
 * One rounded glass surface: vertical fill gradient plus a hairline that is brightest on the top
 * edge and fades toward the bottom, which reads as light coming from above.
 * [insetPx] shrinks only the painted body and never leaks into view padding.
 */
class SpatialGlassDrawable(
    private val fillTop: Int,
    private val fillBottom: Int,
    private val strokeColor: Int,
    private val radiusPx: Float,
    private val strokePx: Float,
    private val insetPx: Float = 0f,
) : Drawable() {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
    }
    private val body = RectF()
    private val edge = RectF()

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        body.set(bounds)
        body.inset(0f, insetPx)
        edge.set(body)
        edge.inset(strokePx / 2f, strokePx / 2f)
        fillPaint.shader = LinearGradient(
            0f, body.top, 0f, body.bottom, fillTop, fillBottom, Shader.TileMode.CLAMP,
        )
        val a = Color.alpha(strokeColor)
        strokePaint.shader = LinearGradient(
            0f, body.top, 0f, body.bottom,
            intArrayOf(
                SpatialColors.withAlpha(strokeColor, (a * 1.7f).toInt()),
                SpatialColors.withAlpha(strokeColor, (a * 0.75f).toInt()),
                SpatialColors.withAlpha(strokeColor, (a * 0.4f).toInt()),
            ),
            floatArrayOf(0f, 0.35f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    private fun radiusFor(rect: RectF): Float = minOf(radiusPx, rect.height() / 2f, rect.width() / 2f)

    override fun draw(canvas: Canvas) {
        val r = radiusFor(body)
        canvas.drawRoundRect(body, r, r, fillPaint)
        if (Color.alpha(strokeColor) > 0) {
            val er = radiusFor(edge)
            canvas.drawRoundRect(edge, er, er, strokePaint)
        }
    }

    override fun getOutline(outline: Outline) {
        outline.setRoundRect(
            body.left.toInt(), body.top.toInt(), body.right.toInt(), body.bottom.toInt(), radiusFor(body),
        )
        outline.alpha = 0f
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        strokePaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Obsidian gradient with one cool light source above the top-left corner. */
private class SpatialBackdropDrawable : Drawable() {
    private val base = Paint()
    private val glow = Paint()

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        base.shader = LinearGradient(
            bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(),
            intArrayOf(SpatialColors.BG_ELEVATED, SpatialColors.BG_MID, SpatialColors.BG_DEEP),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
        glow.shader = android.graphics.RadialGradient(
            bounds.left + bounds.width() * 0.3f,
            bounds.top.toFloat(),
            (maxOf(bounds.width(), bounds.height()) * 0.7f).coerceAtLeast(1f),
            SpatialColors.withAlpha(SpatialColors.ACCENT_DEEP, 30),
            SpatialColors.withAlpha(SpatialColors.ACCENT_DEEP, 0),
            Shader.TileMode.CLAMP,
        )
    }

    override fun draw(canvas: Canvas) {
        canvas.drawRect(bounds, base)
        canvas.drawRect(bounds, glow)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}

object SpatialDrawables {

    fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics,
        ).toInt()

    fun dpF(context: Context, value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            context.resources.displayMetrics,
        )

    fun spatialBackdrop(): Drawable = SpatialBackdropDrawable()

    /** Raised glass surface lit from above. */
    fun glassCard(
        context: Context,
        fillColor: Int = SpatialColors.GLASS_CARD,
        strokeColor: Int = SpatialColors.BORDER_GLASS,
        radiusDp: Int = SpatialDimens.CARD_RADIUS_DP,
        withTopSheen: Boolean = true,
    ): Drawable = surface(
        context = context,
        fillTop = if (withTopSheen) lift(fillColor) else fillColor,
        fillBottom = fillColor,
        strokeColor = strokeColor,
        radiusDp = radiusDp,
    )

    /** Recessed well for metrics, token preview and list rows. */
    fun glassSubsurface(
        context: Context,
        fillColor: Int = SpatialColors.GLASS_SUBSURFACE,
        strokeColor: Int = SpatialColors.BORDER_SUBTLE,
        radiusDp: Int = SpatialDimens.SUBCARD_RADIUS_DP,
    ): Drawable = surface(context, fillColor, fillColor, strokeColor, radiusDp)

    /** Rounded button with a native ripple clipped to the painted body. */
    fun interactiveButton(
        context: Context,
        fillColor: Int,
        strokeColor: Int = SpatialColors.BORDER_SUBTLE,
        radiusDp: Int = SpatialDimens.BUTTON_RADIUS_DP,
        rippleColor: Int = SpatialColors.RIPPLE_LIGHT,
        insetDp: Int = 0,
    ): Drawable = RippleDrawable(
        ColorStateList.valueOf(rippleColor),
        surface(context, fillColor, fillColor, strokeColor, radiusDp, insetDp),
        surface(context, Color.WHITE, Color.WHITE, Color.TRANSPARENT, radiusDp, insetDp),
    )

    fun pillBadge(context: Context, fillColor: Int, strokeColor: Int): Drawable =
        surface(context, fillColor, fillColor, strokeColor, SpatialDimens.PILL_RADIUS_DP)

    /** Semantic dot with a soft halo. */
    fun statusDot(context: Context, coreColor: Int, haloAlpha: Int = 56): Drawable {
        val halo = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(SpatialColors.withAlpha(coreColor, haloAlpha))
        }
        val core = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(coreColor)
        }
        val inset = dp(context, 3)
        return LayerDrawable(arrayOf(halo, core)).apply {
            setLayerInset(1, inset, inset, inset, inset)
        }
    }

    /** Floating copilot orb with translucent halo, dark glass core and semantic rim. */
    fun floatingOrb(context: Context, accentColor: Int, highlighted: Boolean = false): Drawable {
        val outerRing = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(SpatialColors.withAlpha(accentColor, if (highlighted) 110 else 64))
        }
        val core = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(SpatialColors.GLASS_OVERLAY_BALL_CORE, SpatialColors.BG_DEEP),
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke(
                dp(context, if (highlighted) 2 else 1).coerceAtLeast(1),
                if (highlighted) accentColor else SpatialColors.withAlpha(accentColor, 200),
            )
        }
        val inset = dp(context, 3)
        return LayerDrawable(arrayOf(outerRing, core)).apply {
            setLayerInset(1, inset, inset, inset, inset)
        }
    }

    fun inputField(context: Context, focused: Boolean = false, insetDp: Int = 0): Drawable = surface(
        context,
        SpatialColors.GLASS_INPUT,
        SpatialColors.GLASS_INPUT,
        if (focused) SpatialColors.ACCENT_PRIMARY else SpatialColors.BORDER_SUBTLE,
        SpatialDimens.SUBCARD_RADIUS_DP,
        insetDp,
    )

    fun icon(context: Context, resId: Int, color: Int, sizeDp: Int): Drawable? =
        context.getDrawable(resId)?.mutate()?.apply {
            setTint(color)
            val px = dp(context, sizeDp)
            setBounds(0, 0, px, px)
        }

    private fun surface(
        context: Context,
        fillTop: Int,
        fillBottom: Int,
        strokeColor: Int,
        radiusDp: Int,
        insetDp: Int = 0,
    ): Drawable = SpatialGlassDrawable(
        fillTop = fillTop,
        fillBottom = fillBottom,
        strokeColor = strokeColor,
        radiusPx = dpF(context, radiusDp.toFloat()),
        strokePx = dpF(context, 1f).coerceAtLeast(1f),
        insetPx = dpF(context, insetDp.toFloat()),
    )

    /** Slightly stronger veil for the top of a surface; opaque overlay fills get lightened instead. */
    private fun lift(color: Int): Int {
        val a = Color.alpha(color)
        if (a < 0x80) return SpatialColors.withAlpha(color, (a * 1.55f).toInt())
        fun up(c: Int) = (c + 10).coerceAtMost(255)
        return Color.argb(a, up(Color.red(color)), up(Color.green(color)), up(Color.blue(color)))
    }
}
