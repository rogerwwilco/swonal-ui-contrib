package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't run the overlay's View, so these guard its source: every frame (onDraw and what
 * it calls) must allocate nothing and never clip with a path (the Tonal's GPU draws HW clip paths
 * through the stencil, slowly and jagged), the medal is rasterized outside the frame, and the safety
 * properties (touch-through, keep-clear bands, deferred first show) are still in place.
 */
class PrCelebrationOverlaySourceTest {

    private val src = source("PrCelebrationOverlay.kt")
    private val modelSrc = source("PrCelebration.kt")

    /** A source with LF line ends, so the matching below holds on a CRLF (Windows autocrlf) checkout too. */
    private fun source(name: String): String =
        File("src/main/java/com/swonal/kiosk/ui/history/$name").readText().replace("\r\n", "\n")

    /** The body of `fun <name>(`: its `{ ... }` block, or the expression after `=` up to the blank line. */
    private fun body(name: String, src: String = this.src): String {
        val m = Regex("""fun $name\(""").find(src) ?: error("no fun $name")
        var i = m.range.last
        var depth = 0
        while (true) { // Skip the parameter list.
            when (src[i]) {
                '(' -> depth++
                ')' -> if (--depth == 0) break
            }
            i++
        }
        val brace = src.indexOf('{', i)
        val eq = src.indexOf('=', i)
        if (eq in 0 until brace) {
            val end = src.indexOf("\n\n", eq).takeIf { it >= 0 } ?: src.length
            return src.substring(eq, end)
        }
        depth = 0
        for (j in brace until src.length) {
            when (src[j]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return src.substring(brace, j + 1)
            }
        }
        error("unbalanced $name")
    }

    /** The `{ ... }` block of every `when (<subject>)` in the file. */
    private fun whenBlocks(subject: String): List<String> =
        Regex("""when \($subject\) \{""").findAll(src).map { m ->
            var depth = 0
            var end = m.range.last
            for (j in m.range.last until src.length) {
                when (src[j]) {
                    '{' -> depth++
                    '}' -> if (--depth == 0) { end = j; break }
                }
            }
            src.substring(m.range.last, end + 1)
        }.toList()

    private val declared: Set<String> =
        Regex("""fun (\w+)\(""").findAll(src).map { it.groupValues[1] }.toSet()

    /** onDraw and every function of this file it reaches. */
    private fun frameFunctions(): Map<String, String> {
        val seen = LinkedHashMap<String, String>()
        val todo = ArrayDeque(listOf("onDraw"))
        while (todo.isNotEmpty()) {
            val name = todo.removeFirst()
            if (name in seen) continue
            val b = body(name)
            seen[name] = b
            Regex("""(?<![.\w])(\w+)\(""").findAll(b).map { it.groupValues[1] }
                .filter { it in declared && it !in seen }
                .forEach { todo.addLast(it) }
        }
        return seen
    }

    @Test
    fun `the frame reaches the drawing helpers`() {
        val names = frameFunctions().keys
        for (expected in listOf("onDraw", "drawConfetti", "drawTrophy", "drawMedal", "drawShine", "drawCard", "withAlpha")) {
            assertTrue(expected in names, "$expected not reached from onDraw: $names")
        }
        // Rasterizing and layout are never part of a frame.
        assertFalse("prepareMedal" in names)
        assertFalse("layoutFor" in names)
        assertFalse("seedConfetti" in names)
    }

    @Test
    fun `nothing in a frame allocates or clips with a path`() {
        val forbidden = listOf(
            "Bitmap.createBitmap", "clipPath", "String.format", ".format(", "toString(", "intArrayOf",
            "floatArrayOf", "listOf(", "arrayOf(", "buildString", "StringBuilder", "TextUtils.ellipsize",
            "getDrawable", "\${", "+ \"", "\" +"
        )
        // Constructors (not drawRect / clipRect and friends).
        val constructors = Regex("""(?<![\w.])(LinearGradient|RadialGradient|Shader|Path|Matrix|RectF|Rect|Paint|TextPaint|Canvas|String|Bitmap)\(""")
        // The model's helpers a frame calls are held to the same rule.
        val modelHelpers = Regex("""PrCelebration\.(\w+)\(""").findAll(frameFunctions().values.joinToString("\n"))
            .map { it.groupValues[1] }.toSet()
        assertEquals(setOf("countedScore", "writeScore"), modelHelpers)
        val bodies = frameFunctions() + modelHelpers.associate { "PrCelebration.$it" to body(it, modelSrc) }
        for ((name, b) in bodies) {
            for (f in forbidden) assertFalse(b.contains(f), "$name must not use $f in a frame")
            assertFalse(constructors.containsMatchIn(b), "$name constructs ${constructors.find(b)?.value} in a frame")
            // No string templates: a quote followed by text with a $ before the closing quote.
            assertFalse(Regex(""""[^"\n]*\$\w""").containsMatchIn(b), "$name builds a String per frame")
        }
    }

    @Test
    fun `the medal is rasterized once, outside show and the frame`() {
        val prepare = body("prepareMedal")
        assertTrue(prepare.contains("Bitmap.createBitmap"))
        assertTrue(prepare.contains("prepareToDraw()"))
        assertTrue(prepare.contains("PrCelebration.MEDAL_RASTER_SCALE"))
        assertTrue(prepare.contains("medalBitmap?.width == px"), "re-rasterize only when the size changes")
        assertTrue(prepare.contains("LinearGradient("), "the shine gradient is built with the bitmap")
        assertTrue(prepare.contains("d.setTint(AwardColors.GOLD)"), "the medal's gold comes from the theme layer")
        assertTrue(prepare.contains("PorterDuff.Mode.MULTIPLY"))
        assertTrue(body("onAttachedToWindow").contains("prepareMedal()"))
        assertFalse(body("show").contains("prepareMedal"))
        assertFalse(body("show").contains("createBitmap"))
        assertEquals(1, Regex("""Bitmap\.createBitmap""").findAll(src).count())
        assertEquals(1, Regex("""LinearGradient\(""").findAll(src).count())
    }

    @Test
    fun `the shine moves a prebuilt gradient and is drawn as a circle`() {
        val shine = body("drawShine")
        assertTrue(shine.contains("canvas.translate(bandX, cy)"))
        assertTrue(shine.contains("drawCircle("))
        // The shader is slanted and attached once, after its matrix (API < 26 swaps the native shader).
        val prepare = body("prepareMedal")
        val matrixAt = prepare.indexOf("gradient.setLocalMatrix(")
        val attachAt = prepare.indexOf("shinePaint.shader = gradient")
        assertTrue(matrixAt in 0 until attachAt)
        for ((name, b) in frameFunctions()) {
            assertFalse(b.contains("setLocalMatrix"), "$name changes a shader per frame")
            assertFalse(b.contains(".shader ="), "$name changes a shader per frame")
        }
        assertFalse(src.contains("clipPath"))
    }

    @Test
    fun `every style decision is one exhaustive when over Style`() {
        assertFalse(Regex("""\bisPr\b""").containsMatchIn(src), "style booleans replaced by Style")
        assertTrue(body("onDraw").contains("val st = style"))
        assertTrue(body("show").contains("style = PrCelebration.styleOf(event)"))
        assertTrue(body("show").contains("PrCelebration.durationOf(style)"))
        assertTrue(body("layoutFor").contains("PrCelebration.styleOf(event)"))
        // No `else` in a when over a Style: a new kind must be handled everywhere, or not compile.
        val blocks = whenBlocks("st") + whenBlocks("style")
        assertTrue(blocks.size >= 6, "expected the style whens, found ${blocks.size}")
        for (b in blocks) assertFalse(Regex("""\belse\s*->""").containsMatchIn(b), "else branch in: $b")
    }

    @Test
    fun `the safety properties are kept`() {
        // Touch-through: never consumes a touch.
        val touch = body("onTouchEvent")
        assertTrue(touch.contains("return false"))
        assertFalse(Regex("""return true""").containsMatchIn(touch))
        assertTrue(src.contains("isClickable = false"))
        assertTrue(src.contains("isFocusable = false"))
        // Keep-clear bands are cut out of every frame.
        assertTrue(body("onDraw").contains("canvas.clipRect(clearRect, Region.Op.DIFFERENCE)"))
        // First show waits for a size.
        assertTrue(body("show").contains("if (width == 0 || height == 0)"))
        assertTrue(body("show").contains("post {"))
        // Keyed updates go through the pure decision.
        assertTrue(body("show").contains("PrCelebration.updateAction("))
    }

    @Test
    fun `award lines shorten only the title, never the points or "+K more"`() {
        val layout = body("layoutFor")
        assertTrue(layout.contains("fitTitle(PrCelebration.AWARD_LINE_PREFIX, it, linePaint, textWidth)"), "PR award line")
        assertTrue(layout.contains("fitTitle(\"\", event.summary, detailPaint, textWidth)"), "award card detail (big and small)")
        assertFalse(layout.contains("ellipsize(event.awardLine"))
        assertFalse(layout.contains("ellipsize(it,"))
        val fit = body("fitTitle")
        assertTrue(fit.contains("paint.measureText(award.suffix)"))
        assertTrue(fit.contains("TextUtils.ellipsize(award.title, paint, room, TextUtils.TruncateAt.END) + award.suffix"))
    }

    @Test
    fun `colors come from the theme layer, not inline literals`() {
        assertFalse(Regex("""0x[Ff]{2}[0-9A-Fa-f]{6}""").containsMatchIn(src), "inline ARGB color literal")
        assertFalse(Regex("""Color\.(a?rgb)\(\s*\d""").containsMatchIn(src), "inline Color.rgb/argb literal")
        assertFalse(src.contains("parseColor"))
        assertTrue(src.contains("AwardColors.goldInk(palette.isDark)"))
        assertTrue(src.contains("AwardColors.SHINE"))
    }

    @Test
    fun `the playback state machine keeps its guards`() {
        val show = body("show")
        // A deferred first start plays only the latest show, and only if not dismissed meanwhile.
        assertTrue(show.contains("val generation = ++showGeneration"))
        assertTrue(show.contains("post { if (generation == showGeneration && this.event != null) startAnimation() }"))
        // A fresh show clears the old clock, so a pending start counts as playing.
        assertTrue(Regex("""animator\?\.cancel\(\)\s*animator = null\s*elapsedMs = 0f""").containsMatchIn(show))
        assertEquals("= event != null && (animator == null || elapsedMs < durationMs - FADE_MS)",
            body("isPlaying").replace(Regex("""\s+"""), " ").trim())
        // A replaced animator is cancelled and never dismisses the overlay; only the current one ends it.
        val run = body("runAnimator")
        assertTrue(run.contains("val previous = animator"))
        assertTrue(run.contains("previous?.cancel()"))
        assertTrue(run.contains("if (!canceled && animator === animation) dismiss()"))
        // In place: a repeat is ignored, and a not-yet-started show is left to its pending start.
        val update = body("updateInPlace")
        assertTrue(update.contains("if (event == this.event) return"))
        assertTrue(update.contains("if (animator == null) return"))
        assertTrue(update.contains("layoutFor(event, keepAnchor = true)"))
        // In place, the block is re-checked against the band read afresh (both edges, pure helper).
        val layout = body("layoutFor")
        assertTrue(layout.contains("PrCelebration.blockTop(bandTop, bandBottom, dp(BAND_MARGIN_DP), block, anchorTop)"))
        assertTrue(Regex("""if \(keepAnchor\) return""").containsMatchIn(layout), "an in-place update keeps the burst point")
        assertFalse(update.contains("startAnimation"), "an in-place update never restarts")
        // dismiss keeps the key, so a late same-key update is dropped.
        assertFalse(body("dismiss").contains("lastKey"))
    }
}
