package com.swonal.kiosk.ui.history

import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ScrollView

/*
 * View helpers shared by the awards shown in History's pages (workout detail's card, the Lifetime line).
 */

/**
 * Makes [view] one TalkBack stop that reads [sentence]. A group's children are hidden from accessibility,
 * so their pieces aren't read again one by one. Nothing is made focusable: neither view is tappable.
 */
internal fun readAsOneStop(view: View, sentence: String) {
    view.contentDescription = sentence
    view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    if (view is ViewGroup) {
        for (i in 0 until view.childCount) {
            view.getChildAt(i).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
    }
}

/** [shown] as TalkBack should hear it: without the " · " separators, which it would read out. */
internal fun spokenText(shown: String): String = shown.replace(" · ", ", ")

/**
 * Where a view sat before a change: its top within the enclosing [ScrollView]'s content ([top], null when it
 * wasn't shown, so the top is taken after the change) and the space it took ([occupied], 0 when not shown).
 */
internal class Placement(val top: Int?, val occupied: Int) {
    companion object {
        /** A view that wasn't shown: it took no space. */
        val NOT_SHOWN = Placement(null, 0)
    }
}

/**
 * [view]'s [Placement] now, taken just before a change to it, for [keepContentInPlace]. Null when it can't
 * be measured: shown but not laid out since it was attached (nothing on screen has moved for it yet), or
 * outside a [ScrollView].
 */
internal fun placementOf(view: View): Placement? = when {
    view.visibility == View.GONE -> Placement.NOT_SHOWN
    !view.isLaidOut -> null
    else -> contentTop(view)?.let { Placement(it, occupiedOf(view)) }
}

/**
 * Keeps what the lifter is looking at in place when [view] has just changed above it: it appeared, changed
 * height or went. Once laid out (just before the next draw), if [view] starts above the top of the enclosing
 * [ScrollView]'s viewport ([before]'s top, or its new one when it wasn't shown), the page scrolls by the
 * change in the space it takes, margins included ([scrolledAfterChange]): down when it grew or appeared, up
 * when it shrank or went. Content the lifter can see the change from (or nothing scrolled) moves as usual.
 * Call it right after [view] is changed, before the next layout, with its [placementOf] from just before; a
 * view just added or shown passes [Placement.NOT_SHOWN]. It checks once: the listener goes at the first
 * pre-draw, or when [view] leaves the window before one.
 */
internal fun keepContentInPlace(view: View, before: Placement = Placement.NOT_SHOWN) {
    val observer = view.viewTreeObserver
    // Where the page was before the change: a layout that shortens the page clamps the scroll to its new end.
    val scrollYAtChange = enclosingScrollView(view)?.scrollY ?: 0
    val once = object : ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener {
        override fun onPreDraw(): Boolean {
            stop()
            scrollByChange(view, before, scrollYAtChange)
            return true
        }

        override fun onViewAttachedToWindow(v: View) = Unit

        override fun onViewDetachedFromWindow(v: View) = stop()

        fun stop() {
            view.removeOnAttachStateChangeListener(this)
            // The observer it was added to; once merged into the window's (dead), the live one holds it.
            (if (observer.isAlive) observer else view.viewTreeObserver).removeOnPreDrawListener(this)
        }
    }
    observer.addOnPreDrawListener(once)
    view.addOnAttachStateChangeListener(once)
}

private fun scrollByChange(view: View, before: Placement, scrollYAtChange: Int) {
    val scroll = enclosingScrollView(view) ?: return
    val top = before.top ?: contentTop(view) ?: return
    val y = scrolledAfterChange(top, before.occupied, occupiedOf(view), scrollYAtChange, scroll.scrollY, maxScrollY(scroll))
    // scrollTo keeps the page within its ends.
    if (y != scroll.scrollY) scroll.scrollTo(scroll.scrollX, y)
}

/** The space [view] takes in its parent: [occupiedHeight] of what it shows now. */
private fun occupiedOf(view: View): Int {
    val lp = view.layoutParams as? ViewGroup.MarginLayoutParams
    return occupiedHeight(
        shown = view.visibility != View.GONE && view.isLaidOut,
        height = view.height,
        topMargin = lp?.topMargin ?: 0,
        bottomMargin = lp?.bottomMargin ?: 0
    )
}

private fun enclosingScrollView(view: View): ScrollView? {
    var parent = view.parent
    while (parent is View) {
        if (parent is ScrollView) return parent
        parent = parent.parent
    }
    return null
}

/**
 * How far [scroll] can scroll now: its content's height past its own, as ScrollView clamps to. It assumes
 * the content has no vertical margins, which is how both History pages add it.
 */
private fun maxScrollY(scroll: ScrollView): Int {
    val content = scroll.getChildAt(0) ?: return 0
    return maxOf(0, content.height - (scroll.height - scroll.paddingTop - scroll.paddingBottom))
}

/** [view]'s top within the content of the [ScrollView] around it; null outside one. */
private fun contentTop(view: View): Int? {
    var top = 0
    var child: View = view
    while (true) {
        top += child.top
        val parent = child.parent as? View ?: return null
        if (parent is ScrollView) return top
        child = parent
    }
}

/**
 * The space a view takes in a vertical list: its [height] and margins when [shown], else 0. A height of 0
 * (not laid out yet) takes nothing too.
 */
internal fun occupiedHeight(shown: Boolean, height: Int, topMargin: Int, bottomMargin: Int): Int =
    if (shown && height > 0) height + topMargin + bottomMargin else 0

/**
 * Where the page should be scrolled so the content in view stays put, after a view at [top] within the
 * scrolled content went from taking [occupiedBefore] px to [occupiedAfter] px. [scrollYAtChange] is where the
 * page was when the view changed, [scrollYNow] where it is after the layout and [maxScrollY] how far it can
 * scroll now. When the view starts above the viewport's top, the page moves by the difference (negative when
 * it shrank or went); else it stays at [scrollYNow]. The move starts from where the page is now, keeping any
 * scrolling the lifter did meanwhile, except when a view that shrank or went shortened the page so much that
 * the layout clamped the scroll to the page's new end ([scrollYNow] at [maxScrollY], below [scrollYAtChange]):
 * it then starts from where the page was, so the shrink isn't counted twice. The caller keeps the result
 * within the page's ends.
 */
internal fun scrolledAfterChange(
    top: Int,
    occupiedBefore: Int,
    occupiedAfter: Int,
    scrollYAtChange: Int,
    scrollYNow: Int,
    maxScrollY: Int
): Int {
    val by = occupiedAfter - occupiedBefore
    val clamped = by < 0 && scrollYNow == maxScrollY && scrollYNow < scrollYAtChange
    val from = if (clamped) scrollYAtChange else scrollYNow
    return if (top < from) from + by else scrollYNow
}
