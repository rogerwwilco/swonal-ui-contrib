package com.swonal.kiosk.ui

import android.graphics.Canvas
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import kotlin.math.min

/** Touches choose a stock view on its scaled drawing. They never dispatch to a workout action. */
internal class WorkoutElementPicker(
    private val source: ViewGroup,
    private val choose: (String) -> Unit
) : View(source.context) {
    private var zoom = 1f
    private var leftEdge = 0f
    private var topEdge = 0f

    init {
        contentDescription = "Workout layout preview. You can also choose an element from the list."
        isClickable = true
    }

    override fun onDraw(canvas: Canvas) {
        if (source.width <= 0 || source.height <= 0) return
        zoom = min(width.toFloat() / source.width, height.toFloat() / source.height)
        leftEdge = (width - source.width * zoom) / 2
        topEdge = (height - source.height * zoom) / 2
        val save = canvas.save()
        canvas.translate(leftEdge, topEdge)
        canvas.scale(zoom, zoom)
        source.draw(canvas)
        canvas.restoreToCount(save)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP && zoom > 0) {
            performClick()
            val x = ((event.x - leftEdge) / zoom).toInt()
            val y = ((event.y - topEdge) / zoom).toInt()
            fun find(view: View): String? {
                if (!view.isShown || view.width == 0 || view.height == 0) return null
                val bounds = Rect(0, 0, view.width, view.height)
                if (view !== source) source.offsetDescendantRectToMyCoords(view, bounds)
                if (!bounds.contains(x, y)) return null
                if (view is ViewGroup) {
                    for (i in view.childCount - 1 downTo 0) find(view.getChildAt(i))?.let { return it }
                }
                if (view.id == NO_ID) return null
                return runCatching { resources.getResourceEntryName(view.id) }.getOrNull()
            }
            find(source)?.let(choose)
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}
