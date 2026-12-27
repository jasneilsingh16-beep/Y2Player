package com.schulzcode.y2player.input

import android.os.SystemClock
import android.view.KeyEvent

/**
 * After the screen has been off, the buttons wait for Centre to be held for a
 * second, so nothing in a pocket or a bed can start, skip or change anything.
 * Volume, the power button and headphone remotes are never held back.
 */
object PocketLock {
    const val HOLD_MS = 1_000L
    /** A screen that only timed out while in use opens straight away. */
    const val GRACE_MS = 8_000L

    enum class Result { PASS, SWALLOW, UNLOCKED }

    @Volatile var locked = false
        private set
    private var screenOffAt = 0L
    private var releasePending = false

    /** Locked as it goes dark, so a press that beats the news of the screen coming on is caught too. */
    fun onScreenOff(enabled: Boolean, nowMs: Long = SystemClock.elapsedRealtime()) {
        if (enabled && locked) return
        screenOffAt = nowMs
        locked = enabled
        releasePending = false
    }

    fun onScreenOn(enabled: Boolean, nowMs: Long = SystemClock.elapsedRealtime()) {
        if (!enabled || nowMs - screenOffAt <= GRACE_MS) locked = false
        releasePending = false
    }

    /** Turned off in Settings, or a video that is already playing takes over. */
    fun release() { locked = false; releasePending = false }

    fun handle(event: KeyEvent): Result = handle(event.keyCode, event.action, event.eventTime - event.downTime)

    @Synchronized
    internal fun handle(keyCode: Int, action: Int, heldMs: Long): Result {
        if (keyCode == KeyEvent.KEYCODE_POWER) return Result.PASS
        val centre = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
        if (!locked) {
            // The rest of the hold that unlocked must not press anything.
            if (releasePending && centre) {
                if (action == KeyEvent.ACTION_UP) releasePending = false
                return Result.SWALLOW
            }
            return Result.PASS
        }
        if (centre && heldMs >= HOLD_MS) {
            locked = false
            releasePending = action != KeyEvent.ACTION_UP
            return Result.UNLOCKED
        }
        return Result.SWALLOW
    }
}
