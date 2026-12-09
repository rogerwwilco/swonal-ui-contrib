package com.swonal.kiosk.ui

/** Retries requested growth only when the fallback layout has different space or permission returns. */
internal class StockLayoutGrowth {
    enum class Change { NONE, GROW, FALL_BACK }

    private var growing = false
    private var trial = false
    private var recordFailure = false
    private var failedSpace: IntArray? = null
    var waitingForPermission = false
        private set

    fun reset() {
        growing = false
        trial = false
        recordFailure = false
        failedSpace = null
        waitingForPermission = false
    }

    fun afterLayout(mayGrow: () -> Boolean, fits: () -> Boolean, space: () -> IntArray): Change {
        if (growing) {
            val permitted = !trial || mayGrow()
            trial = false
            if (permitted && fits()) return Change.NONE
            growing = false
            recordFailure = permitted
            waitingForPermission = !permitted
            return Change.FALL_BACK
        }

        val current = space()
        if (recordFailure) {
            failedSpace = current
            recordFailure = false
        }
        if (failedSpace?.contentEquals(current) == true) {
            waitingForPermission = false
            return Change.NONE
        }
        waitingForPermission = !mayGrow()
        if (waitingForPermission) return Change.NONE
        growing = true
        trial = true
        return Change.GROW
    }
}
