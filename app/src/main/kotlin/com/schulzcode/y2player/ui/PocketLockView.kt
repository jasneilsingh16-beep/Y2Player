package com.schulzcode.y2player.ui

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import com.schulzcode.y2player.input.PocketLock

/**
 * A quiet strip along the foot of the screen while the buttons are locked: the page
 * behind stays readable, and the strip fills as Centre is held.
 */
class PocketLockView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density.coerceAtLeast(1f)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = Y2Fonts(context.assets).medium
        textSize = 17f * density
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()
    private var palette = Y2Palette.LIGHT
    private var heldSince = 0L

    init { visibility = GONE }

    fun refresh(palette: Y2Palette) {
        this.palette = palette
        if (!PocketLock.locked) heldSince = 0L
        visibility = if (PocketLock.locked) VISIBLE else GONE
        invalidate()
    }

    /** True when the lock took the key; the page underneath must not see it. */
    fun handle(event: KeyEvent, palette: Y2Palette): Boolean {
        val centre = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER
        if (PocketLock.locked && centre) {
            heldSince = if (event.action == KeyEvent.ACTION_DOWN) event.downTime else 0L
        }
        return when (PocketLock.handle(event)) {
            PocketLock.Result.PASS -> false
            PocketLock.Result.SWALLOW, PocketLock.Result.UNLOCKED -> { refresh(palette); true }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val height = 44f * density
        val margin = 12f * density
        rect.set(margin, this.height - height - margin, width - margin, this.height - margin)
        paint.color = palette.surfaceRaised
        canvas.drawRoundRect(rect, height / 2, height / 2, paint)
        val held = if (heldSince == 0L) 0L else android.os.SystemClock.uptimeMillis() - heldSince
        if (held > 0L) {
            canvas.save()
            canvas.clipRect(rect.left, rect.top, rect.left + rect.width() * (held.toFloat() / PocketLock.HOLD_MS).coerceAtMost(1f), rect.bottom)
            paint.color = palette.focusSurface
            canvas.drawRoundRect(rect, height / 2, height / 2, paint)
            canvas.restore()
            if (held < PocketLock.HOLD_MS) postInvalidateDelayed(33)
        }
        paint.color = palette.primaryText
        canvas.drawText("Hold Centre to unlock", rect.centerX(), rect.centerY() + paint.textSize * .35f, paint)
    }

    companion object {
        /** Laid over an activity's own content. */
        fun attach(activity: Activity): PocketLockView = PocketLockView(activity).also {
            activity.addContentView(it, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }
}
