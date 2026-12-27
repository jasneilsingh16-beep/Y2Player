package com.schulzcode.y2player.gurbani

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import com.schulzcode.y2player.ui.Y2Fonts
import com.schulzcode.y2player.ui.Y2Palette

/**
 * The Shabad page: this tuk, as large as the screen allows, with its English; then the
 * next tuk below a hairline, smaller and fainter, so there is always somewhere to go.
 * A long tuk takes the whole screen. The wheel moves one tuk at a time. The Ang and
 * who wrote it sit at the foot; nothing else is on the page.
 */
class ShabadView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density.coerceAtLeast(1f)
    private val fonts = Y2Fonts(context.assets)
    private val gurmukhi = load(context, "gurmukhi_medium.ttf")
    private val gurmukhiFocus = load(context, "gurmukhi_semibold.ttf")
    private var palette = Y2Palette.LIGHT

    private fun text(face: Typeface, sp: Float) = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = face
        textSize = sp * density
        hinting = Paint.HINTING_OFF
    }

    private val tukPaint = text(gurmukhiFocus, ReadingLayout.TUK_SIZES.first())
    private val englishPaint = text(fonts.regular, 20f)
    private val nextPaint = text(gurmukhi, 25f)
    private val footPaint = text(fonts.medium, 15f)
    private val messagePaint = text(fonts.regular, 19f)
    private val menuPaint = text(fonts.medium, 19f)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    /** Choices over the page (confirm, another shabad, none), or null. */
    var menu: List<String>? = null
        private set
    var menuFocus = 0
        private set

    private var passage: GurbaniText.Passage? = null
    private var message: String? = null
    private var showEnglish = true
    var focus = 0
        private set
    private var page: Page? = null

    private class Page(val tuk: StaticLayout, val english: StaticLayout?, val next: String?)

    fun setLook(value: Y2Palette, english: Boolean) {
        if (value == palette && english == showEnglish) return
        palette = value
        showEnglish = english
        refresh()
    }

    fun show(value: GurbaniText.Passage) {
        passage = value
        message = null
        menu = null
        focus = value.focus.coerceIn(0, value.lines.lastIndex)
        refresh()
    }

    fun openMenu(items: List<String>) {
        menu = items
        menuFocus = 0
        invalidate()
    }

    fun moveMenu(delta: Int) {
        val items = menu ?: return
        menuFocus = (menuFocus + delta).coerceIn(0, items.lastIndex)
        invalidate()
    }

    fun closeMenu() {
        menu = null
        invalidate()
    }

    fun showMessage(text: String) {
        menu = null
        passage = null
        message = text
        refresh()
    }

    /** Moves the focus by [delta] tuks, passing over headings. */
    fun move(delta: Int) {
        val lines = passage?.lines ?: return
        var next = (focus + delta).coerceIn(0, lines.lastIndex)
        while (lines[next].isHeading && next + delta in lines.indices) next += delta
        if (lines[next].isHeading && !lines[focus].isHeading) return
        focusOn(next)
    }

    fun focusOn(index: Int) {
        val lines = passage?.lines ?: return
        val target = index.coerceIn(0, lines.lastIndex)
        if (target == focus) return
        focus = target
        refresh()
    }

    private fun refresh() {
        page = null
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = refresh()

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(palette.background)
        val lines = passage?.lines
        if (lines == null) {
            message?.let { drawMessage(canvas, it) }
            return
        }
        val shown = page ?: layoutPage(lines).also { page = it }
        val left = SIDE * density
        var y = TOP * density
        drawLayout(canvas, shown.tuk, left, y)
        y += shown.tuk.height
        shown.english?.let {
            y += ENGLISH_GAP * density
            drawLayout(canvas, it, left, y)
            y += it.height
        }
        shown.next?.let {
            y += NEXT_GAP * density
            fill.color = palette.divider
            canvas.drawRect(left, y, width - left, y + density, fill)
            nextPaint.color = palette.mutedText
            canvas.drawText(it, left, y + NEXT_HEIGHT * density * .72f, nextPaint)
        }
        drawFoot(canvas, lines[focus])
        menu?.let { drawMenu(canvas, it) }
    }

    /** The largest type that leaves room for the next tuk; failing that, the largest that fits alone. */
    private fun layoutPage(lines: List<GurbaniText.Line>): Page {
        val line = lines[focus]
        val room = height - (TOP + FOOT) * density
        val width = (this.width - 2 * SIDE * density).toInt().coerceAtLeast(1)
        val source = ReadingLayout.tuk(line.gurmukhi)
        val english = ReadingLayout.english(line.english).takeIf { showEnglish && it.isNotBlank() }
        val next = lines.drop(focus + 1).firstOrNull { !it.isHeading }?.let { ReadingLayout.oneLine(it.gurmukhi) }
        val nextRoom = if (next == null) 0f else (NEXT_GAP + NEXT_HEIGHT) * density

        fun build(size: Float): Pair<StaticLayout, StaticLayout?> {
            tukPaint.textSize = (if (line.isHeading) minOf(size, 32f) else size) * density
            tukPaint.color = palette.primaryText
            englishPaint.textSize = (if (size >= 32f) 20f else 18f) * density
            englishPaint.color = palette.secondaryText
            englishPaint.textSkewX = if (line.noSource) -.2f else 0f
            return StaticLayout(source, TextPaint(tukPaint), width, Layout.Alignment.ALIGN_NORMAL, 1.04f, 0f, false) to
                english?.let { StaticLayout(it, TextPaint(englishPaint), width, Layout.Alignment.ALIGN_NORMAL, 1.08f, 0f, false) }
        }
        fun tall(pair: Pair<StaticLayout, StaticLayout?>): Float =
            pair.first.height + (pair.second?.let { it.height + ENGLISH_GAP * density } ?: 0f)

        if (next != null) ReadingLayout.TUK_SIZES.filter { it >= ReadingLayout.SMALLEST_WITH_NEXT }.forEach { size ->
            val pair = build(size)
            if (tall(pair) + nextRoom <= room) {
                nextPaint.textSize = 25f * density
                while (nextPaint.measureText(next) > width && nextPaint.textSize > 21f * density) nextPaint.textSize -= density
                return Page(pair.first, pair.second, TextUtils.ellipsize(next, nextPaint, width.toFloat(), TextUtils.TruncateAt.END).toString())
            }
        }
        val alone = ReadingLayout.TUK_SIZES.firstOrNull { tall(build(it)) <= room } ?: ReadingLayout.TUK_SIZES.last()
        return build(alone).let { Page(it.first, it.second, null) }
    }

    private fun drawLayout(canvas: Canvas, layout: StaticLayout, left: Float, top: Float) {
        canvas.save()
        canvas.translate(left, top)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun drawFoot(canvas: Canvas, line: GurbaniText.Line) {
        val left = SIDE * density
        val baseline = height - 13f * density
        // A tuk too long even for the smallest type never runs into the foot.
        fill.color = palette.background
        canvas.drawRect(0f, height - FOOT * density, width.toFloat(), height.toFloat(), fill)
        footPaint.color = palette.mutedText
        canvas.drawText("Ang ${line.ang}", left, baseline, footPaint)
        val unsure = passage?.confident == false
        val right = if (unsure) "May be the wrong shabad · hold Centre" else line.author
        if (unsure) footPaint.color = palette.warning
        val shown = TextUtils.ellipsize(right, footPaint, width - 2 * left - 90f * density, TextUtils.TruncateAt.END).toString()
        canvas.drawText(shown, width - left - footPaint.measureText(shown), baseline, footPaint)
    }

    private fun drawMenu(canvas: Canvas, items: List<String>) {
        fill.color = 0x66000000
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
        val row = 50f * density
        val pad = 10f * density
        val cardHeight = items.size * row + 2 * pad
        val left = 20f * density
        val right = width - left
        val top = (height - cardHeight) / 2f
        fill.color = palette.surfaceRaised
        rect.set(left, top, right, top + cardHeight)
        canvas.drawRoundRect(rect, 16f * density, 16f * density, fill)
        items.forEachIndexed { index, item ->
            val y = top + pad + index * row
            val focused = index == menuFocus
            if (focused) {
                fill.color = palette.focusFill
                rect.set(left + pad, y, right - pad, y + row)
                canvas.drawRoundRect(rect, 8f * density, 8f * density, fill)
            }
            menuPaint.color = if (focused) palette.onFocus else palette.primaryText
            val shown = TextUtils.ellipsize(item, menuPaint, right - left - 4 * pad, TextUtils.TruncateAt.END).toString()
            canvas.drawText(shown, left + 2 * pad, y + row * .5f + menuPaint.textSize * .35f, menuPaint)
        }
    }

    private fun drawMessage(canvas: Canvas, text: String) {
        messagePaint.color = palette.primaryText
        val layout = StaticLayout(text, messagePaint, (width - 2 * SIDE * density).toInt().coerceAtLeast(1),
            Layout.Alignment.ALIGN_NORMAL, 1.25f, 0f, false)
        drawLayout(canvas, layout, SIDE * density, (height - layout.height) / 2f)
    }

    companion object {
        private const val SIDE = 24f
        private const val TOP = 20f
        private const val FOOT = 40f
        private const val ENGLISH_GAP = 10f
        private const val NEXT_GAP = 16f
        private const val NEXT_HEIGHT = 52f

        private fun load(context: Context, name: String): Typeface =
            runCatching { Typeface.createFromAsset(context.assets, "fonts/$name") }.getOrDefault(Typeface.DEFAULT)
    }
}

/** How a tuk is set. The pause marks in the file are for reading, not part of Gurbani, so none is shown. */
internal object ReadingLayout {
    val TUK_SIZES = listOf(42f, 38f, 35f, 32f, 29f, 26f, 23f)
    /** Below this the next tuk gives way, so this one stays large. */
    const val SMALLEST_WITH_NEXT = 35f

    /** The main pause becomes a new line. */
    fun tuk(gurmukhi: String): String = gurmukhi.split(';').joinToString("\n") { clean(it) }.trim()

    fun oneLine(gurmukhi: String): String = gurmukhi.split(';').joinToString("   ") { clean(it) }.trim()

    /** The verse marks stand in the Gurmukhi; the English reads without them. */
    fun english(text: String): String = text.replace(VERSE_MARK, "").replace(SPACES, " ").trim()

    // A closing mark never stands alone on a line of its own.
    private fun clean(part: String): String =
        part.replace(",", "").replace(".", "").replace(SPACES, " ").trim().replace(" ॥", "\u00A0॥").replace(" ।", "\u00A0।")
    private val VERSE_MARK = Regex("\\s*॥[^॥]*॥(\\s*Rahao\\.?)?|॥")
    private val SPACES = Regex(" {2,}")
}
