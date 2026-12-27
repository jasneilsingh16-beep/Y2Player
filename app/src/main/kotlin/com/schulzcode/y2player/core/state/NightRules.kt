package com.schulzcode.y2player.core.state

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

/** What changes between Bedtime and the wake time, for the parts that have no AppState. */
object NightRules {
    /** Playback at night stops this long after the last press. */
    const val TIMER_MINUTES = 30
    /** A video at night lets the screen go dark this long after the last press; the sound goes on. */
    const val SCREEN_OFF_MS = 15L * 60_000L

    fun isNight(startHour: Int, endHour: Int, nowMs: Long, zone: TimeZone = TimeZone.getDefault()): Boolean {
        if (startHour < 0) return false
        val calendar = GregorianCalendar(zone).apply { timeInMillis = nowMs }
        if (calendar.get(Calendar.YEAR) < ClockPresentation.FIRST_PLAUSIBLE_YEAR) return false
        val hour = calendar.get(Calendar.HOUR_OF_DAY)
        return hour >= startHour || hour < endHour
    }

    fun isNight(preferences: PlayerPreferencesState, nowMs: Long = System.currentTimeMillis()): Boolean =
        isNight(preferences.bedtimeStartHour, preferences.bedtimeEndHour, nowMs)
}
