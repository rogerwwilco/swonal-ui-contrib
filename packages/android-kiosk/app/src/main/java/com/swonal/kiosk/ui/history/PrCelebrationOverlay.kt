package com.swonal.kiosk.ui.history

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import androidx.appcompat.content.res.AppCompatResources
import com.swonal.kiosk.R
import com.swonal.kiosk.theme.AwardColors
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.ui.history.PrCelebration.Style
import com.swonal.kiosk.ui.history.PrCelebration.UpdateAction
import java.util.Random
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The PR celebration (docs/history-design.md §14): a trophy pops in, confetti bursts in the lifter's
 * accent color and a card shows "New PR! Bench Press · 110 lb × 8 · +10 lb"; about 3 s, then it fades.
 * A "first time" set gets only a small note card. Awards: a gold medal pops with a quick shine over
 * gold-leaning confetti and the card counts the score up (a small award: just a short card); a PR that
 * also earned an award gets a third card line. Each kind is a [PrCelebration.Style], decided once per
 * show by [PrCelebration.styleOf]; an event whose key matches the one playing updates it in place
 * ([PrCelebration.updateAction]).
 *
 * Safety (AGENTS.md §2): it plays right after a set is logged, while the weight may still be on, so
 * it must never cover or block the WEIGHT OFF dial:
 *  - **Touch-through.** It is not clickable and never consumes a touch: on a down event it dismisses
 *    itself and returns false, so the same touch goes on to the view beneath (the dial, the rest
 *    timer, Complete Set). A tap anywhere "dismisses early" without being swallowed.
 *  - **Keeps clear of the dial.** Every frame it reads where the [keepClear] views are (the load dial
 *    and the rest timer on it, wherever a layout put them) and clips them out of its drawing, so
 *    nothing is ever painted over WEIGHT OFF. The trophy and card are placed in the free band above
 *    (or below) the dial.
 *  - **Never modal.** No dialog, no window, no focus: it can't hold up the rest timer or the next set,
 *    and nothing about it depends on weight state.
 *
 * Built-in animation only (one [ValueAnimator], API 23 safe). Drawing is allocation-free per frame:
 * particle state is in preallocated arrays and all paints/rects are reused. The medal is rasterized
 * once into a bitmap at [PrCelebration.MEDAL_RASTER_SCALE] (at least the pop's peak) and only scaled
 * down while drawing; its shine is one prebuilt, pre-slanted gradient, moved by translating the canvas
 * and drawn as a circle over the disc (no clip path, no per-frame shader change).
 */
@SuppressLint("ViewConstructor")
class PrCelebrationOverlay(
    context: Context,
    private val keepClear: List<View>
) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private var event: PrCelebration.Event? = null
    private var style: Style = Style.PR
    /** Key of the last event shown (kept after it ends, so a late same-key update is dropped). */
    private var lastKey: String? = null
    /** A few keys shown before [lastKey], oldest first: late updates for them are dropped too. */
    private val earlierKeys = ArrayDeque<String>(EARLIER_KEYS)
    /** Bumped by every fresh show, so a deferred first start never plays a replaced event. */
    private var showGeneration = 0
    private var durationMs: Long = PrCelebration.CELEBRATE_DURATION_MS
    private var animator: ValueAnimator? = null
    private var elapsedMs: Float = 0f

    private var accent: Int = Color.CYAN
    private var cardFill: Int = Color.BLACK
    private var cardText: Int = Color.WHITE
    private var cardMuted: Int = Color.LTGRAY
    /** Award gold for text and the card stroke: plain gold on dark, darkened for contrast on light. */
    private var goldInk: Int = AwardColors.GOLD

    // Text, laid out once per show (ellipsized to the card width).
    private val headlinePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val detailPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val linePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private var headlineText: CharSequence = ""
    private var detailText: CharSequence = ""
    /** A PR card's award line ("" when none). */
    private var awardLineText: CharSequence = ""
    /** When the award line arrived (elapsed ms), so one added in place fades in. */
    private var awardLineAtMs = 0f

    // The award card's counting score: rewritten into one buffer only when the shown number changes.
    private var scoreFrom = 0
    private var scoreTo = 0
    private val scoreChars = CharArray(PrCelebration.SCORE_BUFFER_CHARS)
    private var scoreStart = scoreChars.size
    private var shownScore = Int.MIN_VALUE
    /** When the count-up starts (elapsed ms): the card's fade-in, or the in-place update. */
    private var scoreCountFromMs = CARD_DELAY_MS

    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val confettiPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardRect = RectF()
    private val clearRect = RectF()
    private val overlayLoc = IntArray(2)
    private val viewLoc = IntArray(2)

    private val trophy: Drawable? = AppCompatResources.getDrawable(context, R.drawable.ic_trophy)?.mutate()

    // The award medal, rasterized once per size (never per frame or per show), and its shine.
    private var medalBitmap: Bitmap? = null
    private val medalPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var shine: LinearGradient? = null
    private val shinePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // Confetti, preallocated.
    private val random = Random()
    private val pX = FloatArray(PARTICLES)
    private val pY = FloatArray(PARTICLES)
    private val pVx = FloatArray(PARTICLES)
    private val pVy = FloatArray(PARTICLES)
    private val pSpin = FloatArray(PARTICLES)
    private val pW = FloatArray(PARTICLES)
    private val pH = FloatArray(PARTICLES)
    private val pWobble = FloatArray(PARTICLES)
    private val pColor = IntArray(PARTICLES)
    private var burstX = 0f
    private var burstY = 0f
    // Center of the trophy or medal.
    private var trophyCx = 0f
    private var trophyCy = 0f
    // The free band the celebration was laid out in (kept for in-place updates).
    private var bandTop = 0f
    private var bandBottom = 0f

    private val pop = OvershootInterpolator(PrCelebration.POP_TENSION)

    init {
        visibility = GONE
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** Adds the overlay to [root] full-size, just below [below] (e.g. the auth-lock scrim), or on top. */
    fun attachTo(root: ViewGroup, below: View?) {
        val lp = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        val idx = below?.let { root.indexOfChild(it) }?.takeIf { it >= 0 } ?: root.childCount
        root.addView(this, idx, lp)
    }

    /**
     * Plays [event] now; a newer one replaces one still playing (every PR in a workout celebrates).
     * An event with the key and style of the one still playing updates it in place instead (the award
     * line joining a PR card); one whose same-key, same-style celebration already ended, or whose key
     * a newer celebration replaced, is dropped ([PrCelebration.updateAction]). [lifterAccent] is the
     * accent to use when the event carries none.
     */
    fun show(event: PrCelebration.Event, palette: SwonalPalette, lifterAccent: Int) {
        when (PrCelebration.updateAction(lastKey, isPlaying(), lastKey?.let { style }, event, earlierKeys)) {
            UpdateAction.DROP -> return
            UpdateAction.UPDATE_IN_PLACE -> {
                updateInPlace(event, palette, lifterAccent)
                return
            }
            UpdateAction.SHOW -> Unit
        }
        animator?.cancel()
        animator = null
        elapsedMs = 0f
        this.event = event
        lastKey = PrCelebration.rememberKey(earlierKeys, lastKey, event.key, EARLIER_KEYS)
        style = PrCelebration.styleOf(event)
        applyColors(palette, lifterAccent)
        headlinePaint.typeface = SwonalFonts.interBlack(context)
        detailPaint.typeface = SwonalFonts.interBold(context)
        linePaint.typeface = SwonalFonts.interBold(context)
        durationMs = PrCelebration.durationOf(style)
        visibility = VISIBLE
        announceForAccessibility(event.announcement)
        val generation = ++showGeneration
        if (width == 0 || height == 0) {
            // First show: the overlay was GONE, so it has no size until this layout pass.
            post { if (generation == showGeneration && this.event != null) startAnimation() }
        } else {
            startAnimation()
        }
    }

    private fun applyColors(palette: SwonalPalette, lifterAccent: Int) {
        accent = lifterAccent
        cardFill = palette.bgDialog
        cardText = palette.textPrimary
        cardMuted = palette.textMuted
        goldInk = AwardColors.goldInk(palette.isDark)
        trophy?.setTint(accent)
    }

    /** On screen and not yet fading out (a deferred first start counts as playing). */
    private fun isPlaying(): Boolean =
        event != null && (animator == null || elapsedMs < durationMs - FADE_MS)

    /**
     * Same key, same style, still playing: swap the text in without restarting the animation. The card
     * grows downward and the trophy/medal stays put while the block still fits the free band (else it
     * is placed afresh, see [layoutFor]), and the card stays up long enough to read the new line.
     */
    private fun updateInPlace(event: PrCelebration.Event, palette: SwonalPalette, lifterAccent: Int) {
        if (event == this.event) return // Delivered twice: nothing new to show or say.
        this.event = event
        applyColors(palette, lifterAccent)
        announceForAccessibility(PrCelebration.updateAnnouncement(event))
        if (animator == null) return // Not started yet: the pending start lays the new event out.
        layoutFor(event, keepAnchor = true)
        awardLineAtMs = elapsedMs
        PrCelebration.extendedDurationMs(elapsedMs, durationMs, UPDATE_MIN_VISIBLE_MS, FADE_MS)?.let {
            durationMs = it
            runAnimator(from = elapsedMs)
        }
        invalidate()
    }

    fun dismiss() {
        animator?.cancel()
        animator = null
        event = null
        visibility = GONE
    }

    private fun startAnimation() {
        val event = event ?: return
        layoutFor(event, keepAnchor = false)
        seedConfetti()
        elapsedMs = 0f
        awardLineAtMs = 0f
        shownScore = Int.MIN_VALUE
        runAnimator(from = 0f)
    }

    /** Runs the clock from [from] to [durationMs]; the animator it replaces ends without dismissing. */
    private fun runAnimator(from: Float) {
        val previous = animator
        animator = ValueAnimator.ofFloat(from, durationMs.toFloat()).apply {
            duration = max(1L, durationMs - from.toLong())
            interpolator = LinearInterpolator()
            addUpdateListener {
                elapsedMs = it.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var canceled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { canceled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!canceled && animator === animation) dismiss()
                }
            })
            start()
        }
        previous?.cancel()
    }

    /**
     * Places the trophy (or medal) and card in the largest free band above or below the keep-clear
     * views, the band read afresh each time. [keepAnchor] (an in-place update): keep the trophy and
     * the card's top where they are and grow the card downward while the block still fits in the band,
     * else place it afresh ([PrCelebration.blockTop]); either way the confetti keeps its burst point.
     */
    private fun layoutFor(event: PrCelebration.Event, keepAnchor: Boolean) {
        val w = width.toFloat()
        val h = height.toFloat()
        var clearTop = h
        var clearBottom = 0f
        getLocationInWindow(overlayLoc)
        for (v in keepClear) {
            if (!v.isShown || v.width == 0) continue
            v.getLocationInWindow(viewLoc)
            val top = (viewLoc[1] - overlayLoc[1]).toFloat()
            clearTop = min(clearTop, top)
            clearBottom = max(clearBottom, top + v.height)
        }
        when {
            clearBottom <= clearTop -> { bandTop = 0f; bandBottom = h }
            clearTop >= h - clearBottom -> { bandTop = 0f; bandBottom = clearTop }
            else -> { bandTop = clearBottom; bandBottom = h }
        }
        val st = PrCelebration.styleOf(event)
        val wide = when (st) {
            Style.PR, Style.AWARD_BIG -> true
            Style.FIRST_TIME, Style.AWARD_SMALL -> false
        }
        headlinePaint.textSize = dp(when (st) {
            Style.PR -> HEADLINE_PR_DP
            Style.AWARD_BIG -> HEADLINE_AWARD_DP
            Style.FIRST_TIME, Style.AWARD_SMALL -> HEADLINE_SMALL_DP
        })
        detailPaint.textSize = dp(when (st) {
            Style.AWARD_SMALL -> DETAIL_SMALL_DP
            Style.PR, Style.FIRST_TIME, Style.AWARD_BIG -> DETAIL_DP
        })
        linePaint.textSize = dp(LINE_DP)
        val cardWidth = min(w - dp(CARD_SIDE_MARGIN_DP), dp(if (wide) CARD_WIDE_DP else CARD_NARROW_DP))
        val textWidth = cardWidth - dp(CARD_TEXT_INSET_DP)
        awardLineText = ""
        when (event) {
            is PrCelebration.Celebrate -> {
                headlineText = TextUtils.ellipsize(event.headline, headlinePaint, textWidth, TextUtils.TruncateAt.END)
                detailText = TextUtils.ellipsize(event.detail, detailPaint, textWidth, TextUtils.TruncateAt.END)
                event.award?.let {
                    awardLineText = fitTitle(PrCelebration.AWARD_LINE_PREFIX, it, linePaint, textWidth)
                }
            }
            is PrCelebration.FirstTime -> {
                headlineText = TextUtils.ellipsize(event.note, headlinePaint, textWidth, TextUtils.TruncateAt.END)
                detailText = ""
            }
            is PrCelebration.Award -> {
                headlineText = TextUtils.ellipsize(event.headline, headlinePaint, textWidth, TextUtils.TruncateAt.END)
                detailText = fitTitle("", event.summary, detailPaint, textWidth)
                if (keepAnchor && shownScore != Int.MIN_VALUE) {
                    // Updated in place: count on from the number on screen, starting now.
                    scoreFrom = shownScore
                    scoreCountFromMs = max(CARD_DELAY_MS, elapsedMs)
                } else {
                    scoreFrom = event.scoreFrom
                    scoreCountFromMs = CARD_DELAY_MS
                }
                scoreTo = event.scoreTo
            }
        }
        val cardHeight = dp(when (st) {
            Style.PR -> if (awardLineText.isEmpty()) CARD_PR_DP else CARD_TALL_DP
            Style.AWARD_BIG -> CARD_TALL_DP
            Style.FIRST_TIME -> CARD_NOTE_DP
            Style.AWARD_SMALL -> CARD_SMALL_DP
        })
        val trophySize = if (wide) dp(TROPHY_DP) else 0f
        val gap = if (wide) dp(ICON_GAP_DP) else 0f
        val left = (w - cardWidth) / 2f
        val block = trophySize + gap + cardHeight
        val anchorTop = if (keepAnchor) cardRect.top - trophySize - gap else null
        val blockTop = PrCelebration.blockTop(bandTop, bandBottom, dp(BAND_MARGIN_DP), block, anchorTop)
        trophyCx = w / 2f
        trophyCy = blockTop + trophySize / 2f
        val cardTop = blockTop + trophySize + gap
        cardRect.set(left, cardTop, left + cardWidth, cardTop + cardHeight)
        if (keepAnchor) return // The confetti keeps its burst point.
        burstX = trophyCx
        burstY = if (wide) trophyCy else cardRect.centerY()
    }

    /**
     * [prefix] + [award]'s title + its suffix in [width]: only the title is shortened, so the points
     * and "+K more" always show. If even the prefix and suffix don't fit, the whole line is ellipsized.
     */
    private fun fitTitle(prefix: String, award: PrCelebration.AwardSummary, paint: TextPaint, width: Float): CharSequence {
        val room = width - paint.measureText(prefix) - paint.measureText(award.suffix)
        if (room <= 0f) return TextUtils.ellipsize(prefix + award.text, paint, width, TextUtils.TruncateAt.END)
        return prefix + TextUtils.ellipsize(award.title, paint, room, TextUtils.TruncateAt.END) + award.suffix
    }

    private fun seedConfetti() {
        val gold = AwardColors.GOLD
        val shades = when (style) {
            // Awards: mostly gold and its shades, a little of the lifter's accent and white.
            Style.AWARD_BIG, Style.AWARD_SMALL ->
                intArrayOf(gold, blend(gold, Color.WHITE, SHADE_LIGHT), blend(gold, Color.BLACK, SHADE_DARK), accent, Color.WHITE)
            Style.PR, Style.FIRST_TIME ->
                intArrayOf(accent, blend(accent, Color.WHITE, SHADE_LIGHT), blend(accent, Color.BLACK, SHADE_DARK), gold, Color.WHITE)
        }
        for (i in 0 until PARTICLES) {
            pX[i] = burstX
            pY[i] = burstY
            pVx[i] = dp(-520f + random.nextFloat() * 1040f)
            pVy[i] = dp(-980f + random.nextFloat() * 620f)
            pSpin[i] = -540f + random.nextFloat() * 1080f
            pW[i] = dp(7f + random.nextFloat() * 7f)
            pH[i] = dp(4f + random.nextFloat() * 4f)
            pWobble[i] = random.nextFloat() * 6.28f
            // Mostly the first three shades; a little of the last two for sparkle.
            pColor[i] = shades[if (i % 5 == 0) 3 + (i / 5) % 2 else i % 3]
        }
    }

    // Touch-through: a down event only ends the celebration early; returning false passes the touch on
    // to whatever is beneath (the WEIGHT OFF dial included), so nothing is ever swallowed.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && event != null) dismiss()
        return false
    }

    override fun onDetachedFromWindow() {
        dismiss()
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        prepareMedal()
    }

    /**
     * Rasterizes the medal once into a bitmap at [PrCelebration.MEDAL_RASTER_SCALE] (again only if its
     * pixel size changes), so a frame only scales a bitmap down, and builds the shine for that size.
     * The medal's size depends only on the screen density, so attaching is enough. The vector is drawn
     * in greys and multiplied by [AwardColors.GOLD]: the gold is defined once, in the theme layer.
     */
    private fun prepareMedal() {
        val px = ceil(dp(TROPHY_DP) * PrCelebration.MEDAL_RASTER_SCALE).toInt()
        if (px <= 0 || medalBitmap?.width == px) return
        // A local, not a field: the vector keeps its own cache bitmap for as long as it is held.
        val d = AppCompatResources.getDrawable(context, R.drawable.ic_award_medal) ?: return
        val bmp = try {
            Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            return // No medal: the award card still shows.
        }
        d.setTint(AwardColors.GOLD)
        d.setTintMode(PorterDuff.Mode.MULTIPLY)
        d.setBounds(0, 0, px, px)
        d.draw(Canvas(bmp))
        bmp.prepareToDraw()
        medalBitmap = bmp
        // A band across x at the origin, slanted once here; a frame only translates the canvas.
        val band = px * SHINE_BAND
        val gradient = LinearGradient(
            -band / 2f, 0f, band / 2f, 0f,
            intArrayOf(Color.TRANSPARENT, AwardColors.SHINE, Color.TRANSPARENT),
            floatArrayOf(0f, SHINE_PEAK_AT, 1f),
            Shader.TileMode.CLAMP
        )
        gradient.setLocalMatrix(Matrix().apply { setRotate(SHINE_ANGLE) })
        // Set after the matrix: before API 26 setLocalMatrix replaces the native shader a paint holds.
        shinePaint.shader = gradient
        shine = gradient
    }

    @Suppress("DEPRECATION") // Region.Op.DIFFERENCE is allowed on every API level (only expanding ops are not).
    override fun onDraw(canvas: Canvas) {
        val ev = event ?: return
        val t = elapsedMs
        val fadeStart = durationMs - FADE_MS
        val alpha = if (t <= fadeStart) 1f else max(0f, 1f - (t - fadeStart) / FADE_MS)

        canvas.save()
        // Never paint over the dial / WEIGHT OFF or the rest timer, wherever they sit now.
        getLocationInWindow(overlayLoc)
        for (v in keepClear) {
            if (!v.isShown || v.width == 0) continue
            v.getLocationInWindow(viewLoc)
            val left = (viewLoc[0] - overlayLoc[0]).toFloat()
            val top = (viewLoc[1] - overlayLoc[1]).toFloat()
            clearRect.set(left - KEEP_CLEAR_MARGIN_PX, top - KEEP_CLEAR_MARGIN_PX,
                left + v.width + KEEP_CLEAR_MARGIN_PX, top + v.height + KEEP_CLEAR_MARGIN_PX)
            canvas.clipRect(clearRect, Region.Op.DIFFERENCE)
        }

        val st = style
        when (st) {
            Style.PR -> {
                drawConfetti(canvas, t, alpha)
                drawTrophy(canvas, t, alpha)
            }
            Style.AWARD_BIG -> {
                drawConfetti(canvas, t, alpha)
                drawMedal(canvas, t, alpha)
            }
            Style.FIRST_TIME, Style.AWARD_SMALL -> Unit
        }
        drawCard(canvas, t, alpha, st)
        canvas.restore()
    }

    private fun drawConfetti(canvas: Canvas, t: Float, alpha: Float) {
        val sec = (t - CONFETTI_DELAY_MS) / 1000f
        if (sec <= 0f) return
        val gravity = dp(1500f)
        for (i in 0 until PARTICLES) {
            val x = pX[i] + pVx[i] * sec + sin(pWobble[i] + sec * 7f) * dp(10f)
            val y = pY[i] + pVy[i] * sec + 0.5f * gravity * sec * sec
            if (y > height + dp(20f) || x < -dp(20f) || x > width + dp(20f)) continue
            confettiPaint.color = withAlpha(pColor[i], alpha)
            canvas.save()
            canvas.translate(x, y)
            canvas.rotate(pSpin[i] * sec)
            // Flip on its long axis as it falls, like paper.
            val flip = sin(pWobble[i] + sec * 9f)
            canvas.drawRect(-pW[i] / 2f, -pH[i] * flip / 2f, pW[i] / 2f, pH[i] * flip / 2f, confettiPaint)
            canvas.restore()
        }
    }

    /** How far the trophy / medal pop is (0..1) at [t] ms. */
    private fun popProgress(t: Float): Float = min(1f, t / TROPHY_POP_MS)

    /** The trophy / medal's 0..255 alpha: fades in over the first half of the pop, then follows [alpha]. */
    private fun popAlpha(popT: Float, alpha: Float): Int = (OPAQUE * alpha * min(1f, popT * POP_FADE_IN_RATE)).toInt()

    private fun drawTrophy(canvas: Canvas, t: Float, alpha: Float) {
        val d = trophy ?: return
        val popT = popProgress(t)
        val scale = pop.getInterpolation(popT)
        if (scale <= 0f) return
        val half = dp(TROPHY_DP) / 2f
        canvas.save()
        canvas.translate(trophyCx, trophyCy)
        canvas.scale(scale, scale)
        d.setBounds(-half.toInt(), -half.toInt(), half.toInt(), half.toInt())
        d.alpha = popAlpha(popT, alpha)
        d.draw(canvas)
        canvas.restore()
    }

    /** The medal pops like the trophy (scaled bitmap, never re-rasterized), then a shine sweeps it. */
    private fun drawMedal(canvas: Canvas, t: Float, alpha: Float) {
        val bmp = medalBitmap ?: return
        val popT = popProgress(t)
        val scale = pop.getInterpolation(popT)
        if (scale <= 0f) return
        val s = scale / PrCelebration.MEDAL_RASTER_SCALE
        val size = bmp.width.toFloat()
        canvas.save()
        canvas.translate(trophyCx, trophyCy)
        canvas.scale(s, s)
        medalPaint.alpha = popAlpha(popT, alpha)
        canvas.drawBitmap(bmp, -size / 2f, -size / 2f, medalPaint)
        drawShine(canvas, t, alpha, size)
        canvas.restore()
    }

    /**
     * A light band sweeping once across the disc: the canvas is moved to the band's position and the
     * prebuilt gradient drawn through a circle the size of the disc's face, so nothing needs clipping
     * and the shader never changes per frame. [size] is the bitmap's width; the canvas is centered on
     * the bitmap and in its pixels.
     */
    private fun drawShine(canvas: Canvas, t: Float, alpha: Float, size: Float) {
        if (shine == null) return
        val sweep = (t - SHINE_START_MS) / SHINE_MS
        if (sweep <= 0f || sweep >= 1f) return
        // The canvas is centered on the bitmap: offset the disc's center from the middle.
        val cx = (DISC_CX - HALF) * size
        val cy = (DISC_CY - HALF) * size
        val r = DISC_R * size
        val band = size * SHINE_BAND
        val bandX = cx - r - band + (2f * (r + band)) * sweep
        shinePaint.alpha = (OPAQUE * alpha).toInt()
        canvas.save()
        canvas.translate(bandX, cy)
        canvas.drawCircle(cx - bandX, 0f, r, shinePaint)
        canvas.restore()
    }

    private fun drawCard(canvas: Canvas, t: Float, alpha: Float, st: Style) {
        val start = when (st) {
            Style.PR, Style.AWARD_BIG -> CARD_DELAY_MS
            Style.FIRST_TIME, Style.AWARD_SMALL -> 0f
        }
        val inT = min(1f, max(0f, (t - start) / CARD_FADE_IN_MS))
        val a = alpha * inT
        if (a <= 0f) return
        val radius = dp(CARD_RADIUS_DP)
        cardPaint.color = withAlpha(cardFill, a * CARD_FILL_ALPHA)
        canvas.drawRoundRect(cardRect, radius, radius, cardPaint)
        cardStroke.strokeWidth = dp(CARD_STROKE_DP)
        cardStroke.color = withAlpha(when (st) {
            Style.PR, Style.FIRST_TIME -> accent
            Style.AWARD_BIG, Style.AWARD_SMALL -> goldInk
        }, a)
        canvas.drawRoundRect(cardRect, radius, radius, cardStroke)
        val cx = cardRect.centerX()
        when (st) {
            Style.PR -> {
                headlinePaint.color = withAlpha(accent, a)
                canvas.drawText(headlineText, 0, headlineText.length, cx, cardRect.top + dp(BASELINE_HEADLINE_DP), headlinePaint)
                detailPaint.color = withAlpha(cardText, a)
                canvas.drawText(detailText, 0, detailText.length, cx, cardRect.top + dp(BASELINE_DETAIL_DP), detailPaint)
                if (awardLineText.isNotEmpty()) {
                    val lineIn = min(1f, max(0f, (t - awardLineAtMs) / CARD_FADE_IN_MS))
                    linePaint.color = withAlpha(goldInk, a * lineIn)
                    canvas.drawText(awardLineText, 0, awardLineText.length, cx, cardRect.top + dp(BASELINE_LINE_DP), linePaint)
                }
            }
            Style.FIRST_TIME -> {
                headlinePaint.color = withAlpha(cardText, a)
                val baseline = cardRect.centerY() - (headlinePaint.descent() + headlinePaint.ascent()) / 2f
                canvas.drawText(headlineText, 0, headlineText.length, cx, baseline, headlinePaint)
            }
            Style.AWARD_BIG -> {
                headlinePaint.color = withAlpha(goldInk, a)
                canvas.drawText(headlineText, 0, headlineText.length, cx, cardRect.top + dp(BASELINE_AWARD_HEADLINE_DP), headlinePaint)
                detailPaint.color = withAlpha(cardText, a)
                canvas.drawText(detailText, 0, detailText.length, cx, cardRect.top + dp(BASELINE_AWARD_DETAIL_DP), detailPaint)
                val counted = PrCelebration.countedScore(scoreFrom, scoreTo, (t - scoreCountFromMs) / SCORE_COUNT_MS)
                if (counted != shownScore) {
                    shownScore = counted
                    scoreStart = PrCelebration.writeScore(counted, scoreChars)
                }
                linePaint.color = withAlpha(cardMuted, a)
                canvas.drawText(scoreChars, scoreStart, scoreChars.size - scoreStart, cx, cardRect.top + dp(BASELINE_LINE_DP), linePaint)
            }
            Style.AWARD_SMALL -> {
                headlinePaint.color = withAlpha(goldInk, a)
                canvas.drawText(headlineText, 0, headlineText.length, cx, cardRect.top + dp(BASELINE_SMALL_HEADLINE_DP), headlinePaint)
                detailPaint.color = withAlpha(cardText, a)
                canvas.drawText(detailText, 0, detailText.length, cx, cardRect.top + dp(BASELINE_SMALL_DETAIL_DP), detailPaint)
            }
        }
    }

    private fun withAlpha(color: Int, alpha: Float): Int =
        (((Color.alpha(color) * alpha).toInt().coerceIn(0, 255)) shl 24) or (color and 0x00FFFFFF)

    private fun blend(a: Int, b: Int, f: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * f).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * f).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f).toInt()
    )

    private companion object {
        const val PARTICLES = 72
        const val TROPHY_DP = 96f
        const val TROPHY_POP_MS = 450f
        const val CONFETTI_DELAY_MS = 180f
        const val CARD_DELAY_MS = 220f
        const val CARD_FADE_IN_MS = 220f
        const val FADE_MS = 400f
        const val KEEP_CLEAR_MARGIN_PX = 8f
        const val EARLIER_KEYS = 8
        /** An in-place update keeps the card up at least this long after the new line arrives. */
        const val UPDATE_MIN_VISIBLE_MS = 1200f
        const val SCORE_COUNT_MS = 1200f
        const val SHINE_START_MS = 300f
        const val SHINE_MS = 550f
        /** Shine band width, as a fraction of the medal bitmap, and its slant in degrees. */
        const val SHINE_BAND = 0.22f
        const val SHINE_ANGLE = 25f
        /** The disc's center and face radius in ic_award_medal, as fractions of its 24-unit box. */
        const val DISC_CX = 12f / 24f
        const val DISC_CY = 15f / 24f
        const val DISC_R = 6.5f / 24f
        const val SHINE_PEAK_AT = 0.5f
        const val OPAQUE = 255
        /** The pop is fully opaque halfway through. */
        const val POP_FADE_IN_RATE = 2f
        const val HALF = 0.5f

        // Card layout, in dp. PR and first-time values are the ones #144 shipped.
        const val HEADLINE_PR_DP = 40f
        const val HEADLINE_AWARD_DP = 36f
        const val HEADLINE_SMALL_DP = 22f
        const val DETAIL_DP = 22f
        const val DETAIL_SMALL_DP = 20f
        /** The third line: a PR's award line or the award card's score. */
        const val LINE_DP = 20f
        const val CARD_SIDE_MARGIN_DP = 48f
        const val CARD_TEXT_INSET_DP = 40f
        const val CARD_WIDE_DP = 640f
        const val CARD_NARROW_DP = 460f
        const val CARD_PR_DP = 124f
        const val CARD_TALL_DP = 156f
        const val CARD_NOTE_DP = 64f
        const val CARD_SMALL_DP = 96f
        const val CARD_RADIUS_DP = 20f
        const val CARD_STROKE_DP = 2.5f
        const val CARD_FILL_ALPHA = 0.94f
        const val ICON_GAP_DP = 16f
        const val BAND_MARGIN_DP = 8f
        // Text baselines from the card's top.
        const val BASELINE_HEADLINE_DP = 54f
        const val BASELINE_DETAIL_DP = 96f
        const val BASELINE_LINE_DP = 134f
        const val BASELINE_AWARD_HEADLINE_DP = 52f
        const val BASELINE_AWARD_DETAIL_DP = 94f
        const val BASELINE_SMALL_HEADLINE_DP = 40f
        const val BASELINE_SMALL_DETAIL_DP = 74f
        /** Confetti shades: the base color mixed toward white / black by these fractions. */
        const val SHADE_LIGHT = 0.45f
        const val SHADE_DARK = 0.3f
    }
}
