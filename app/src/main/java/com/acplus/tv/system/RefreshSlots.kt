package com.acplus.tv.system

import java.util.Calendar

/**
 * Shared 6-hour wall-clock refresh slots at local 00:00, 06:00, 12:00, and 18:00.
 *
 * Checking `fetchedAt >= latestSlotMs()` ensures:
 * - Within the same 6-hour slot, cached data is served immediately without redundant requests.
 * - If the TV was off during a slot boundary (e.g. off at 06:00, powered on at 09:30), the next
 *   open/resume sees `fetchedAt < latestSlotMs()` and immediately catches up once.
 */
object RefreshSlots {
    fun latestSlotMs(nowMs: Long = System.currentTimeMillis()): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = nowMs
        cal.set(Calendar.HOUR_OF_DAY, (cal.get(Calendar.HOUR_OF_DAY) / 6) * 6)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    fun nextSlotMs(nowMs: Long = System.currentTimeMillis()): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = latestSlotMs(nowMs)
        cal.add(Calendar.HOUR_OF_DAY, 6)
        return cal.timeInMillis
    }

    fun isFresh(fetchedAt: Long, nowMs: Long = System.currentTimeMillis()): Boolean =
        fetchedAt >= latestSlotMs(nowMs)
}
