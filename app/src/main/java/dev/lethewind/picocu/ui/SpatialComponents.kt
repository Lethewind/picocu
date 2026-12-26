package dev.lethewind.picocu.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.Switch
import android.widget.TextView

enum class SpatialButtonTone {
    PRIMARY,
    SUCCESS,
    WARNING,
    DANGER,
    SECONDARY,
    GHOST,
}

/**
 * Raycast pointer hover + tactile scale feedback helpers for PICO OS spatial interaction.
 */
object SpatialInteractions {

    fun attachHoverBackground(
        view: View,
        normalBg: () -> Drawable,
        hoverBg: () -> Drawable,
        hoverScale: Float = 1.0f,
    ) {
        view.setOnHoverListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER -> {
                    v.background = hoverBg()
                    if (hoverScale != 1.0f) {
                        v.animate().scaleX(hoverScale).scaleY(hoverScale).setDuration(110L).start()
                    }
                    true
                }
                MotionEvent.ACTION_HOVER_EXIT -> {
                    v.background = normalBg()
                    if (hoverScale != 1.0f) {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    }
                    true
                }
                else -> false
            }
        }
    }

    /**
     * Adds subtle press scale micro-feedback while returning false so native click & ripple
     * handling continue uninterrupted.
     */
    fun attachPressScale(view: View, pressedScale: Float = 0.97f) {
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(pressedScale).scaleY(pressedScale).setDuration(75L).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
                }
            }
            false
        }
    }
}

/**
 * Breathing luminous status indicator dot painted directly on Canvas.
 */
class SpatialPulseDotView(
    context: Context,
    initialColor: Int = SpatialColors.ONLINE,
) : View(context) {

    private var dotColor: Int = initialColor
    private var pulsing: Boolean = true
    private var pulsePhase: Float = 0f

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val midPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var animator: ValueAnimator? = null

    init {
        applyColor(initialColor)
    }

    fun setStatusColor(color: Int, enablePulse: Boolean = true) {
        dotColor = color
        pulsing = enablePulse
        applyColor(color)
        if (isAttachedToWindow) {
            if (enablePulse) startPulse() else stopPulse()
        }
        invalidate()
    }

    private fun applyColor(color: Int) {
        corePaint.color = color
        midPaint.color = Color.argb(95, Color.red(color), Color.green(color), Color.blue(color))
        haloPaint.color = Color.argb(48, Color.red(color), Color.green(color), Color.blue(color))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (pulsing) startPulse()
    }

    override fun onDetachedFromWindow() {
        stopPulse()
        super.onDetachedFromWindow()
    }

    private fun startPulse() {
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1_800L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                pulsePhase = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopPulse() {
        animator?.cancel()
        animator = null
        pulsePhase = 0f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val maxRadius = (minOf(width, height) / 2f).coerceAtLeast(1f)
        val coreRadius = maxRadius * 0.42f
        val midRadius = maxRadius * (0.64f + 0.12f * pulsePhase)
        val haloRadius = maxRadius * (0.78f + 0.22f * pulsePhase)

        val haloAlpha = ((58f - 28f * pulsePhase).toInt()).coerceIn(14, 72)
        haloPaint.color = Color.argb(haloAlpha, Color.red(dotColor), Color.green(dotColor), Color.blue(dotColor))

        canvas.drawCircle(cx, cy, haloRadius, haloPaint)
        canvas.drawCircle(cx, cy, midRadius, midPaint)
        canvas.drawCircle(cx, cy, coreRadius, corePaint)
    }
}

/**
 * Glass card. Only its border reacts to ray hover, so buttons inside stay the brightest target.
 */
class SpatialGlassCard(
    context: Context,
    private val elevated: Boolean = false,
    private val accentBorderColor: Int? = null,
) : LinearLayout(context) {

    private var currentBorderColor: Int = accentBorderColor ?: SpatialColors.BORDER_GLASS
    private val fillColor: Int = if (elevated) SpatialColors.GLASS_CARD_ELEVATED else SpatialColors.GLASS_CARD

    init {
        orientation = VERTICAL
        val pad = SpatialDrawables.dp(context, SpatialDimens.CARD_PADDING_DP)
        setPadding(pad, pad, pad, pad)
        background = makeDrawable(hovered = false)
        SpatialInteractions.attachHoverBackground(
            view = this,
            normalBg = { makeDrawable(hovered = false) },
            hoverBg = { makeDrawable(hovered = true) },
        )
    }

    fun setAccentBorder(color: Int?) {
        val next = color ?: SpatialColors.BORDER_GLASS
        if (next == currentBorderColor) return
        currentBorderColor = next
        background = makeDrawable(hovered = false)
    }

    private fun makeDrawable(hovered: Boolean): Drawable = SpatialDrawables.glassCard(
        context = context,
        fillColor = if (hovered) SpatialColors.GLASS_CARD_HOVER else fillColor,
        strokeColor = currentBorderColor,
        radiusDp = SpatialDimens.CARD_RADIUS_DP,
    )
}

/**
 * Status pill. Always give it its natural width (siblings carry the layout weight); its label is
 * a fixed short string and must never be ellipsized.
 */
class SpatialStatusPill(context: Context) : LinearLayout(context) {
    private val dotView: View
    private val labelView: TextView

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val vPad = SpatialDrawables.dp(context, 5)
        setPadding(SpatialDrawables.dp(context, 8), vPad, SpatialDrawables.dp(context, 11), vPad)

        dotView = View(context).apply {
            val size = SpatialDrawables.dp(context, 12)
            layoutParams = LayoutParams(size, size).apply {
                marginEnd = SpatialDrawables.dp(context, 5)
            }
        }
        labelView = SpatialWidgets.text(context, "", 12f, SpatialColors.TEXT_MUTED, SpatialType.MEDIUM).apply {
            isSingleLine = true
        }
        addView(dotView)
        addView(labelView)
        setStatus("待机中", StatusTone.NEUTRAL)
    }

    fun setStatus(status: StatusLabel) = setStatus(status.text, status.tone)

    fun setStatus(text: String, tone: StatusTone) {
        val c = SpatialToneColors.of(tone)
        setStatus(text, c.main, c.soft, c.border)
    }

    fun setStatus(
        text: String,
        dotAndTextColor: Int,
        bgColor: Int,
        borderColor: Int,
    ) {
        dotView.background = SpatialDrawables.statusDot(context, dotAndTextColor)
        labelView.text = text
        labelView.setTextColor(dotAndTextColor)
        background = SpatialDrawables.pillBadge(context, bgColor, borderColor)
    }
}

data class ToneColors(val main: Int, val soft: Int, val border: Int)

object SpatialToneColors {
    fun of(tone: StatusTone): ToneColors = when (tone) {
        StatusTone.ACTIVE -> ToneColors(SpatialColors.ONLINE, SpatialColors.ONLINE_SOFT, SpatialColors.BORDER_ONLINE)
        StatusTone.INFO -> ToneColors(SpatialColors.ACCENT_PRIMARY, SpatialColors.ACCENT_SOFT, SpatialColors.BORDER_ACCENT)
        StatusTone.NEUTRAL -> ToneColors(SpatialColors.TEXT_SECONDARY, SpatialColors.SECONDARY_BUTTON, SpatialColors.BORDER_SUBTLE)
        StatusTone.WARNING -> ToneColors(SpatialColors.WARNING, SpatialColors.WARNING_SOFT, SpatialColors.BORDER_WARNING)
        StatusTone.DANGER -> ToneColors(SpatialColors.DANGER, SpatialColors.DANGER_SOFT, SpatialColors.BORDER_DANGER)
    }
}

/**
 * Glass action button: 48dp ray target around a lighter 40dp body, optional leading icon that is
 * centered together with the label.
 */
class SpatialActionButton(
    context: Context,
    label: String,
    tone: SpatialButtonTone = SpatialButtonTone.SECONDARY,
    private val radiusDp: Int = SpatialDimens.BUTTON_RADIUS_DP,
    private var iconRes: Int? = null,
    onClick: () -> Unit,
) : Button(context) {

    private var currentTone: SpatialButtonTone = tone

    init {
        text = label
        textSize = 13f
        isAllCaps = false
        typeface = SpatialType.MEDIUM
        includeFontPadding = false
        stateListAnimator = null
        minHeight = SpatialDrawables.dp(context, SpatialDimens.MIN_TOUCH_TARGET_DP)
        minimumHeight = minHeight
        minWidth = SpatialDrawables.dp(context, SpatialDimens.MIN_TOUCH_TARGET_DP)
        minimumWidth = minWidth
        val hPad = SpatialDrawables.dp(context, 13)
        val vPad = SpatialDrawables.dp(context, 8)
        setPadding(hPad, vPad, hPad, vPad)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        compoundDrawablePadding = SpatialDrawables.dp(context, 6)
        gravity = if (iconRes == null) Gravity.CENTER else Gravity.CENTER_VERTICAL or Gravity.START
        applyTone(tone)

        SpatialInteractions.attachHoverBackground(
            view = this,
            normalBg = { drawableForTone(currentTone, hovered = false) },
            hoverBg = { drawableForTone(currentTone, hovered = true) },
            hoverScale = 1.015f,
        )
        SpatialInteractions.attachPressScale(this, pressedScale = 0.97f)
        setOnClickListener { onClick() }
    }

    fun update(label: String, tone: SpatialButtonTone = currentTone, icon: Int? = iconRes) {
        val toneChanged = tone != currentTone || icon != iconRes
        if (text.toString() != label) text = label
        iconRes = icon
        if (toneChanged) applyTone(tone)
    }

    private fun applyTone(tone: SpatialButtonTone) {
        currentTone = tone
        val ink = when (tone) {
            SpatialButtonTone.PRIMARY -> SpatialColors.TEXT_ON_SOLID
            SpatialButtonTone.SUCCESS -> SpatialColors.ONLINE
            SpatialButtonTone.WARNING -> SpatialColors.WARNING
            SpatialButtonTone.DANGER -> SpatialColors.DANGER
            SpatialButtonTone.SECONDARY -> SpatialColors.TEXT_PRIMARY
            SpatialButtonTone.GHOST -> SpatialColors.TEXT_SECONDARY
        }
        setTextColor(ink)
        iconRes?.let { setCompoundDrawablesRelative(SpatialDrawables.icon(context, it, ink, ICON_DP), null, null, null) }
        background = drawableForTone(tone, hovered = false)
    }

    private fun iconSpan(): Int =
        if (iconRes == null) 0 else SpatialDrawables.dp(context, ICON_DP) + compoundDrawablePadding

    /** With an icon the label is start-aligned, so shift icon + label as one group to the center. */
    override fun onDraw(canvas: Canvas) {
        if (iconRes == null) {
            super.onDraw(canvas)
            return
        }
        val textWidth = layout?.let { l -> if (l.lineCount > 0) l.getLineWidth(0) else 0f } ?: 0f
        val free = width - paddingLeft - paddingRight - iconSpan() - textWidth
        canvas.save()
        canvas.translate((free / 2f).coerceAtLeast(0f), 0f)
        super.onDraw(canvas)
        canvas.restore()
    }

    private fun drawableForTone(tone: SpatialButtonTone, hovered: Boolean): Drawable {
        fun pick(normal: Int, hover: Int) = if (hovered) hover else normal
        val (fill, stroke) = when (tone) {
            SpatialButtonTone.PRIMARY ->
                pick(SpatialColors.ACCENT_BUTTON, SpatialColors.ACCENT_BUTTON_HOVER) to SpatialColors.BORDER_GLASS
            SpatialButtonTone.SUCCESS ->
                pick(SpatialColors.ONLINE_BUTTON, SpatialColors.ONLINE_BUTTON_HOVER) to SpatialColors.BORDER_ONLINE
            SpatialButtonTone.WARNING ->
                pick(SpatialColors.WARNING_BUTTON, SpatialColors.WARNING_BUTTON_HOVER) to SpatialColors.BORDER_WARNING
            SpatialButtonTone.DANGER ->
                pick(SpatialColors.DANGER_BUTTON, SpatialColors.DANGER_BUTTON_HOVER) to SpatialColors.BORDER_DANGER
            SpatialButtonTone.SECONDARY ->
                pick(SpatialColors.SECONDARY_BUTTON, SpatialColors.SECONDARY_BUTTON_HOVER) to SpatialColors.BORDER_SUBTLE
            SpatialButtonTone.GHOST ->
                pick(SpatialColors.GHOST_BUTTON, SpatialColors.GHOST_BUTTON_HOVER) to
                    pick(SpatialColors.GHOST_BUTTON, SpatialColors.BORDER_GLASS)
        }
        return SpatialDrawables.interactiveButton(
            context = context,
            fillColor = fill,
            strokeColor = stroke,
            radiusDp = radiusDp,
            rippleColor = if (tone == SpatialButtonTone.PRIMARY) SpatialColors.RIPPLE_DARK else SpatialColors.RIPPLE_LIGHT,
            insetDp = SpatialDimens.BUTTON_VISUAL_INSET_DP,
        )
    }

    private companion object {
        const val ICON_DP = 17
    }
}

/** Icon-only control with a 48dp ray target; [label] feeds TalkBack and the hover tooltip. */
class SpatialIconButton(
    context: Context,
    iconRes: Int,
    label: String,
    onClick: () -> Unit,
) : ImageView(context) {
    init {
        scaleType = ScaleType.CENTER
        isClickable = true
        isFocusable = true
        minimumWidth = SpatialDrawables.dp(context, SpatialDimens.MIN_TOUCH_TARGET_DP)
        minimumHeight = minimumWidth
        background = bg(hovered = false)
        SpatialInteractions.attachHoverBackground(this, { bg(false) }, { bg(true) }, hoverScale = 1.04f)
        SpatialInteractions.attachPressScale(this, pressedScale = 0.94f)
        setOnClickListener { onClick() }
        update(iconRes, label)
    }

    fun update(iconRes: Int, label: String, tint: Int = SpatialColors.TEXT_SECONDARY) {
        setImageDrawable(SpatialIconDrawable(SpatialDrawables.icon(context, iconRes, tint, 20), SpatialDrawables.dp(context, 20)))
        contentDescription = label
        tooltipText = label
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    private fun bg(hovered: Boolean): Drawable = SpatialDrawables.interactiveButton(
        context = context,
        fillColor = if (hovered) SpatialColors.SECONDARY_BUTTON_HOVER else SpatialColors.GHOST_BUTTON,
        strokeColor = if (hovered) SpatialColors.BORDER_GLASS else SpatialColors.GHOST_BUTTON,
        insetDp = SpatialDimens.BUTTON_VISUAL_INSET_DP,
    )
}

/** Gives a vector an exact intrinsic size so ImageView centers it at the requested scale. */
private class SpatialIconDrawable(private val icon: Drawable?, private val sizePx: Int) :
    android.graphics.drawable.InsetDrawable(icon, 0) {
    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx
}

/** Navigation entry for the wide rail (icon + label) or the narrow tab strip (icon over label). */
class SpatialNavItem(
    context: Context,
    private val iconRes: Int,
    label: String,
    stacked: Boolean,
    onClick: () -> Unit,
) : LinearLayout(context) {
    private val icon = ImageView(context)
    private val labelView = SpatialWidgets.text(
        context, label, if (stacked) 11.5f else 13.5f, SpatialColors.TEXT_SECONDARY, SpatialType.MEDIUM,
    ).apply { isSingleLine = true }
    private val attentionDot = View(context).apply {
        background = SpatialDrawables.statusDot(context, SpatialColors.WARNING, haloAlpha = 40)
        visibility = GONE
    }

    init {
        orientation = if (stacked) VERTICAL else HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL or if (stacked) Gravity.CENTER_HORIZONTAL else Gravity.START
        isClickable = true
        isFocusable = true
        contentDescription = label
        minimumHeight = SpatialDrawables.dp(context, if (stacked) 54 else SpatialDimens.MIN_TOUCH_TARGET_DP)
        val iconPx = SpatialDrawables.dp(context, 20)
        val gap = SpatialDrawables.dp(context, if (stacked) 3 else 11)
        if (!stacked) setPadding(SpatialDrawables.dp(context, 12), 0, SpatialDrawables.dp(context, 8), 0)
        addView(icon, LayoutParams(iconPx, iconPx).apply { if (stacked) bottomMargin = gap else marginEnd = gap })
        if (stacked) {
            addView(labelView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        } else {
            addView(labelView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            val dot = SpatialDrawables.dp(context, 11)
            addView(attentionDot, LayoutParams(dot, dot))
        }
        SpatialInteractions.attachHoverBackground(this, { bg(false) }, { bg(true) })
        setOnClickListener { onClick() }
        isSelected = false
    }

    override fun setSelected(selected: Boolean) {
        super.setSelected(selected)
        val ink = if (selected) SpatialColors.TEXT_PRIMARY else SpatialColors.TEXT_SECONDARY
        labelView.setTextColor(ink)
        icon.setImageDrawable(
            SpatialDrawables.icon(context, iconRes, if (selected) SpatialColors.ACCENT_PRIMARY else SpatialColors.TEXT_MUTED, 20),
        )
        background = bg(hovered = false)
    }

    fun setNeedsAttention(needed: Boolean) {
        attentionDot.visibility = if (needed) VISIBLE else GONE
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    private fun bg(hovered: Boolean): Drawable = SpatialDrawables.interactiveButton(
        context = context,
        fillColor = when {
            isSelected -> SpatialColors.NAV_SELECTED
            hovered -> SpatialColors.GHOST_BUTTON_HOVER
            else -> SpatialColors.GHOST_BUTTON
        },
        strokeColor = if (isSelected) SpatialColors.BORDER_GLASS else SpatialColors.GHOST_BUTTON,
        insetDp = 2,
    )
}

/** Metric readout: muted label over a tabular value. */
class SpatialMetricTile(
    context: Context,
    label: String,
    initialValue: String = "--",
    accentColor: Int = SpatialColors.TEXT_PRIMARY,
) : LinearLayout(context) {

    private val valueTv: TextView

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        background = SpatialDrawables.glassSubsurface(context)
        val hPad = SpatialDrawables.dp(context, 10)
        val vPad = SpatialDrawables.dp(context, 9)
        setPadding(hPad, vPad, hPad, vPad)
        addView(SpatialWidgets.text(context, label, 11.5f, SpatialColors.TEXT_MUTED).apply { isSingleLine = true })
        valueTv = SpatialWidgets.text(context, initialValue, 14.5f, accentColor, SpatialType.SEMIBOLD, tabular = true).apply {
            setPadding(0, SpatialDrawables.dp(context, 2), 0, 0)
        }
        addView(valueTv)
    }

    fun setValue(value: String, valueColor: Int = SpatialColors.TEXT_PRIMARY) {
        valueTv.text = value
        valueTv.setTextColor(valueColor)
    }
}

/** Title + explanation + animated switch; the whole row is the 48dp+ target. */
class SpatialSwitchRow(
    context: Context,
    title: String,
    private val onToggle: () -> Unit,
) : LinearLayout(context) {
    private val descView = SpatialWidgets.text(context, "", 11.5f, SpatialColors.TEXT_MUTED)
    private val track = SwitchTrack(context)
    private val titleText = title

    var checked: Boolean = false
        private set

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        minimumHeight = SpatialDrawables.dp(context, SpatialDimens.MIN_TOUCH_TARGET_DP)
        val hPad = SpatialDrawables.dp(context, 12)
        val vPad = SpatialDrawables.dp(context, 8)
        setPadding(hPad, vPad, hPad, vPad)
        val col = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(SpatialWidgets.text(context, title, 13f, SpatialColors.TEXT_PRIMARY, SpatialType.MEDIUM))
            addView(descView)
        }
        addView(col, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = SpatialDrawables.dp(context, 10) })
        addView(track, LayoutParams(SpatialDrawables.dp(context, 42), SpatialDrawables.dp(context, 25)))
        background = bg(false)
        SpatialInteractions.attachHoverBackground(this, { bg(false) }, { bg(true) })
        setOnClickListener { onToggle() }
    }

    fun setState(on: Boolean, desc: String, tone: StatusTone = StatusTone.ACTIVE) {
        checked = on
        descView.text = desc
        track.set(on, SpatialToneColors.of(tone).main)
        contentDescription = "$titleText，$desc"
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = Switch::class.java.name
        info.isCheckable = true
        @Suppress("DEPRECATION")
        info.isChecked = checked
    }

    private fun bg(hovered: Boolean): Drawable = SpatialDrawables.interactiveButton(
        context = context,
        fillColor = if (hovered) SpatialColors.GHOST_BUTTON_HOVER else SpatialColors.GLASS_SUBSURFACE,
        strokeColor = SpatialColors.BORDER_SUBTLE,
        radiusDp = SpatialDimens.SUBCARD_RADIUS_DP,
    )

    private class SwitchTrack(context: Context) : View(context) {
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var position = 0f
        private var target = 0f
        private var onColor = SpatialColors.ONLINE
        private var animator: ValueAnimator? = null

        fun set(on: Boolean, color: Int) {
            val next = if (on) 1f else 0f
            val changed = next != target
            target = next
            onColor = color
            animator?.takeIf { changed }?.cancel()
            if (changed && isLaidOut) {
                animator = ValueAnimator.ofFloat(position, next).apply {
                    duration = 170L
                    interpolator = AccelerateDecelerateInterpolator()
                    addUpdateListener { position = it.animatedValue as Float; invalidate() }
                    start()
                }
            } else if (animator?.isRunning != true) {
                position = next
            }
            invalidate()
        }

        override fun onDetachedFromWindow() {
            animator?.cancel()
            position = target
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            val r = height / 2f
            trackPaint.color = SpatialColors.withAlpha(Color.WHITE, 40)
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, trackPaint)
            trackPaint.color = SpatialColors.withAlpha(onColor, (210 * position).toInt())
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, trackPaint)
            val pad = height * 0.13f
            knobPaint.color = if (target > 0.5f) SpatialColors.TEXT_PRIMARY else SpatialColors.TEXT_SECONDARY
            canvas.drawCircle(r + (width - height) * position, r, r - pad, knobPaint)
        }
    }
}

/**
 * Wrapping row. Children keep their natural width and flow to the next line instead of being
 * clipped; with [stretch] each line is then widened to fill, giving button rows that never overflow.
 */
class SpatialFlowLayout(
    context: Context,
    private val gapDp: Int = 8,
    private val rowGapDp: Int = gapDp,
    private val stretch: Boolean = false,
) : ViewGroup(context) {
    private var rows: List<IntRange> = emptyList()
    private var shown: List<View> = emptyList()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val bounded = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
        val avail = if (bounded) {
            (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        } else {
            Int.MAX_VALUE / 2
        }
        val gap = SpatialDrawables.dp(context, gapDp)
        val rowGap = SpatialDrawables.dp(context, rowGapDp)
        val wrap = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        shown = (0 until childCount).map(::getChildAt).filter { it.visibility != GONE }
        for (c in shown) {
            c.measure(MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST), wrap)
        }
        rows = SpatialUiLogic.packRows(shown.map { it.measuredWidth }, avail, gap)
        var height = 0
        var widest = 0
        for (row in rows) {
            val natural = row.sumOf { shown[it].measuredWidth } + gap * (row.count() - 1)
            if (stretch && bounded) {
                val widths = SpatialUiLogic.stretchRow(row.map { shown[it].measuredWidth }, avail, gap)
                row.forEachIndexed { i, idx ->
                    shown[idx].measure(MeasureSpec.makeMeasureSpec(widths[i], MeasureSpec.EXACTLY), wrap)
                }
            }
            val rowHeight = row.maxOf { shown[it].measuredHeight }
            for (idx in row) {
                val c = shown[idx]
                if (stretch && c.measuredHeight != rowHeight) {
                    c.measure(
                        MeasureSpec.makeMeasureSpec(c.measuredWidth, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(rowHeight, MeasureSpec.EXACTLY),
                    )
                }
            }
            widest = maxOf(widest, natural)
            height += rowHeight + if (row.first > 0) rowGap else 0
        }
        val wantWidth = if (stretch && bounded) avail else widest
        setMeasuredDimension(
            resolveSize(wantWidth + paddingLeft + paddingRight, widthMeasureSpec),
            resolveSize(height + paddingTop + paddingBottom, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val gap = SpatialDrawables.dp(context, gapDp)
        val rowGap = SpatialDrawables.dp(context, rowGapDp)
        var y = paddingTop
        for (row in rows) {
            var x = paddingLeft
            val rowHeight = row.maxOf { shown[it].measuredHeight }
            for (idx in row) {
                val c = shown[idx]
                val top = y + (rowHeight - c.measuredHeight) / 2
                c.layout(x, top, x + c.measuredWidth, top + c.measuredHeight)
                x += c.measuredWidth + gap
            }
            y += rowHeight + rowGap
        }
    }
}

/** Factory methods for recurring typography and composite blocks. */
object SpatialWidgets {

    fun text(
        context: Context,
        value: CharSequence,
        sizeSp: Float,
        color: Int = SpatialColors.TEXT_PRIMARY,
        face: android.graphics.Typeface = SpatialType.REGULAR,
        tabular: Boolean = false,
    ): TextView = TextView(context).apply {
        text = value
        textSize = sizeSp
        typeface = face
        setTextColor(color)
        if (tabular) fontFeatureSettings = SpatialType.TABULAR_FEATURES
    }

    fun sectionHeader(
        context: Context,
        title: String,
        subtitle: String? = null,
        trailingView: View? = null,
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = fullWidth(bottomMarginPx = SpatialDrawables.dp(context, 10))
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (trailingView != null) marginEnd = SpatialDrawables.dp(context, 10)
            }
        }
        textCol.addView(text(context, title, 15f, SpatialColors.TEXT_PRIMARY, SpatialType.SEMIBOLD))
        if (!subtitle.isNullOrBlank()) {
            textCol.addView(text(context, subtitle, 11.5f, SpatialColors.TEXT_MUTED).apply {
                setPadding(0, SpatialDrawables.dp(context, 1), 0, 0)
            })
        }
        row.addView(textCol)
        trailingView?.let(row::addView)
        return row
    }

    fun glassDivider(context: Context, verticalMarginDp: Int = 12): View = View(context).apply {
        setBackgroundColor(SpatialColors.BORDER_SUBTLE)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            SpatialDrawables.dp(context, 1).coerceAtLeast(1),
        ).apply {
            topMargin = SpatialDrawables.dp(context, verticalMarginDp)
            bottomMargin = SpatialDrawables.dp(context, verticalMarginDp)
        }
    }

    fun glassInput(context: Context, hintText: String): EditText = EditText(context).apply {
        hint = hintText
        textSize = 13f
        typeface = SpatialType.REGULAR
        setTextColor(SpatialColors.TEXT_PRIMARY)
        setHintTextColor(SpatialColors.TEXT_HINT)
        isSingleLine = true
        minHeight = SpatialDrawables.dp(context, SpatialDimens.MIN_TOUCH_TARGET_DP)
        background = SpatialDrawables.inputField(context, focused = false)
        val hPad = SpatialDrawables.dp(context, 13)
        val vPad = SpatialDrawables.dp(context, 8)
        setPadding(hPad, vPad, hPad, vPad)
        setOnFocusChangeListener { v, hasFocus ->
            v.background = SpatialDrawables.inputField(context, focused = hasFocus)
        }
    }

    fun blocklistEntryRow(
        context: Context,
        pattern: String,
        onRemove: () -> Unit,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = SpatialDrawables.glassSubsurface(context)
        setPadding(SpatialDrawables.dp(context, 12), 0, SpatialDrawables.dp(context, 2), 0)
        layoutParams = fullWidth(bottomMarginPx = SpatialDrawables.dp(context, 6))
        val info = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(context, pattern, 13f).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            addView(text(context, SpatialUiLogic.formatBlocklistEntryType(pattern), 11f, SpatialColors.TEXT_MUTED))
        }
        addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(SpatialIconButton(context, dev.lethewind.picocu.R.drawable.ic_spatial_close, "从屏蔽名单移除 $pattern", onRemove))
    }

    fun badge(context: Context, label: String, tone: StatusTone): TextView {
        val c = SpatialToneColors.of(tone)
        return text(context, label, 10f, c.main, SpatialType.SEMIBOLD).apply {
            isSingleLine = true
            background = SpatialDrawables.pillBadge(context, c.soft, c.border)
            val hPad = SpatialDrawables.dp(context, 7)
            val vPad = SpatialDrawables.dp(context, 2)
            setPadding(hPad, vPad, hPad, vPad)
        }
    }

    fun capabilityChip(context: Context, label: String, active: Boolean): SpatialStatusPill =
        SpatialStatusPill(context).apply {
            setStatus(label, if (active) StatusTone.ACTIVE else StatusTone.NEUTRAL)
            contentDescription = if (active) "$label 可用" else "$label 不可用"
        }

    fun fullWidth(bottomMarginPx: Int = 0, topMarginPx: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = bottomMarginPx
            topMargin = topMarginPx
        }

    /**
     * Takes leftover card height so actions sit on the bottom edge. Must be a [Space]: a plain View
     * claims the whole parent during the wrap-content pass and pushes sibling rows out.
     */
    fun spacer(context: Context): View = Space(context).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
    }
}
