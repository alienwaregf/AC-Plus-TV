package com.acplus.tv.system

import android.view.KeyEvent

/**
 * Presses that reach Home long after they were made, and the repeats Android adds to them.
 *
 * When a bound accessibility service that filters keys stops answering within Android's 500 ms
 * timeout, a short press arrives ~505 ms late while its lift is still queued, so Android treats
 * the key as held and injects repeats. After a late press, repeats are dropped until the key has
 * been held for [holdMs].
 */
class LatePress(private val holdMs: Long) {
    private var lateKey = -1
    private var lateAt = 0L

    /** Presses in a row that came late. */
    var inARow = 0
        private set

    /** Notes a key; true when it is a repeat to drop. [now] and [eventTime] in uptime. */
    fun drops(action: Int, keyCode: Int, repeat: Int, eventTime: Long, now: Long): Boolean {
        if (action == KeyEvent.ACTION_UP) {
            if (keyCode == lateKey) lateKey = -1
            return false
        }
        if (repeat == 0) {
            val late = now - eventTime >= LATE_MS
            lateKey = if (late) keyCode else -1
            lateAt = now
            inARow = if (late) inARow + 1 else 0
            return false
        }
        return keyCode == lateKey && now - lateAt < holdMs
    }

    companion object {
        /** Under the 500 ms Android waits for a filtering service, over any local UI delay. */
        const val LATE_MS = 450L
    }
}
