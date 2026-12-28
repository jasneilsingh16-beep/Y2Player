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
 * The Shabad page: one tuk, its pad arth, then its English, always in that order and
 * always all three where there is text for them. A long tuk is set smaller so that they
 * fit. The wheel moves one tuk at a time. The Ang and who wrote it sit at the foot.
 */
class ShabadView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density.coerceAtLeast(1f)
    private val fonts = Y2Fonts(context.assets)
    // Holds Gurmukhi and Latin letters both, so one paint sets either kind of pad arth.
    private val gurmukhi = load(context, "gurmukhi_medium.ttf")
    private val gurmukhiFocus = load(context, "gurmukhi_semibold.ttf")
    private var palette = Y2Palette.LIGHT

    private fun text(face: Typeface, sp: Float) = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = face
        textSize = sp * density
        hinting = Paint.HINTING_OFF
    }

    private val tukPaint = text(gurmukhiFocus, ReadingLayout.SIZES.first().tuk)
    private val padPaint = text(gurmukhi, ReadingLayout.SIZES.first().pad)
    private val englishPaint = text(fonts.regular, ReadingLayout.SIZES.first().english)
    private val footPaint = text(fonts.medium, 15f)
    private val messagePaint = text(fonts.regular, 19f)
    private val menuPaint = text(fonts.medium, 19f)
    private val menuGurmukhi = text(gurmukhi, 21f)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    /** One choice: a tuk or a sentence, and a short note at its end. */
    class MenuItem(val text: String, val note: String = "", val gurmukhi: Boolean = false)

    /** Choices over the page (another shabad, a part of the bani, none), or null. */
    var menu: List<MenuItem>? = null
        private set
    var menuFocus = 0
        private set

    private var passage: GurbaniText.Passage? = null
    private var message: String? = null
    var focus = 0
        private set
    private var page: Page? = null

    private class Page(val tuk: StaticLayout, val pad: StaticLayout?, val english: StaticLayout?)

    fun setLook(value: Y2Palette) {
        if (value == palette) return
        palette = value
        refresh()
    }

    fun show(value: GurbaniText.Passage) {
        passage = value
        message = null
        menu = null
        focus = value.focus.coerceIn(0, value.lines.lastIndex)
        refresh()
    }

    fun openMenu(items: List<MenuItem>, start: Int = 0) {
        menu = items
        menuFocus = start.coerceIn(0, items.lastIndex)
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
        val shown = page ?: layoutPage(lines[focus]).also { page = it }
        val left = SIDE * density
        var y = TOP * density
        drawLayout(canvas, shown.tuk, left, y)
        y += shown.tuk.height
        shown.pad?.let {
            y += PAD_GAP * density
            drawLayout(canvas, it, left, y)
            y += it.height
        }
        shown.english?.let {
            y += ENGLISH_GAP * density
            drawLayout(canvas, it, left, y)
        }
        drawFoot(canvas, lines[focus])
        menu?.let { drawMenu(canvas, it) }
    }

    /** The largest type at which the tuk, its pad arth and its English all fit; the pad arth gives way last of all. */
    private fun layoutPage(line: GurbaniText.Line): Page {
        val room = height - (TOP + FOOT) * density
        val width = (this.width - 2 * SIDE * density).toInt().coerceAtLeast(1)
        val source = ReadingLayout.tuk(line.gurmukhi)
        val english = ReadingLayout.english(line.english).takeIf { it.isNotBlank() }
        val pad = ReadingLayout.pad(line.pad).takeIf { it.isNotBlank() }
        tukPaint.color = palette.primaryText
        padPaint.color = palette.mutedText
        englishPaint.color = palette.secondaryText
        englishPaint.textSkewX = if (line.noSource) -.2f else 0f

        fun set(text: String, paint: TextPaint, size: Float, spacing: Float): StaticLayout {
            paint.textSize = size * density
            return StaticLayout(text, TextPaint(paint), width, Layout.Alignment.ALIGN_NORMAL, spacing, 0f, false)
        }
        fun build(size: ReadingLayout.Size) = Page(
            set(source, tukPaint, if (line.isHeading) minOf(size.tuk, 30f) else size.tuk, 1.04f),
            pad?.let { set(it, padPaint, size.pad, 1.04f) },
            english?.let { set(it, englishPaint, size.english, 1.06f) }
        )
        fun tall(page: Page): Float = page.tuk.height +
            (page.pad?.let { it.height + PAD_GAP * density } ?: 0f) +
            (page.english?.let { it.height + ENGLISH_GAP * density } ?: 0f)

        var smallest: Page? = null
        ReadingLayout.SIZES.forEach { size ->
            val page = build(size)
            if (tall(page) <= room) return page
            smallest = page
        }
        // A pad arth longer than any type can hold keeps its first lines; the tuk and the English stay whole.
        val page = smallest!!
        val layout = page.pad ?: return page
        val over = tall(page) - room
        val rowHeight = layout.height.toFloat() / layout.lineCount
        val rows = layout.lineCount - kotlin.math.ceil(over / rowHeight).toInt()
        if (rows < 1) return Page(page.tuk, null, page.english)
        val kept = pad!!.substring(0, layout.getLineEnd(rows - 1)).trimEnd()
        return Page(page.tuk, set(ReadingLayout.shortened(kept), padPaint, ReadingLayout.SIZES.last().pad, 1.04f), page.english)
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
        canvas.drawText(line.source, left, baseline, footPaint)
        val taken = footPaint.measureText(line.source) + 16f * density
        val current = passage
        val right = when {
            current?.confident == false && current.candidates.size > 1 -> "Best guess: Centre for ${current.candidates.size} choices"
            current?.confident == false -> "Best guess: Centre if it is wrong"
            current != null && !current.follows && current.parts.isNotEmpty() ->
                "${line.author.ifEmpty { "Centre for parts" }}  ·  ${current.partAt(focus) + 1} of ${current.parts.size}"
            else -> line.author
        }
        if (current?.confident == false) footPaint.color = palette.warning
        val shown = TextUtils.ellipsize(right, footPaint, width - 2 * left - taken, TextUtils.TruncateAt.END).toString()
        canvas.drawText(shown, width - left - footPaint.measureText(shown), baseline, footPaint)
    }

    private fun drawMenu(canvas: Canvas, items: List<MenuItem>) {
        fill.color = 0x66000000
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
        val row = 50f * density
        val pad = 10f * density
        val rows = minOf(items.size, MENU_ROWS)
        // The focus stays in the middle of a long list, with the ends reached at the ends.
        val first = (menuFocus - rows / 2).coerceIn(0, items.size - rows)
        val cardHeight = rows * row + 2 * pad
        val left = 14f * density
        val right = width - left
        val top = (height - cardHeight) / 2f
        fill.color = palette.surfaceRaised
        rect.set(left, top, right, top + cardHeight)
        canvas.drawRoundRect(rect, 16f * density, 16f * density, fill)
        for (index in first until first + rows) {
            val item = items[index]
            val y = top + pad + (index - first) * row
            val focused = index == menuFocus
            if (focused) {
                fill.color = palette.focusFill
                rect.set(left + pad, y, right - pad, y + row)
                canvas.drawRoundRect(rect, 8f * density, 8f * density, fill)
            }
            val colour = if (focused) palette.onFocus else palette.primaryText
            val start = left + 2 * pad
            val end = right - 2 * pad
            var room = end - start
            val base = y + row * .5f
            if (item.note.isNotEmpty()) {
                footPaint.color = colour
                val noteWidth = footPaint.measureText(item.note)
                canvas.drawText(item.note, end - noteWidth, base + footPaint.textSize * .35f, footPaint)
                room -= noteWidth + pad
            }
            val paint = if (item.gurmukhi) menuGurmukhi else menuPaint
            paint.color = colour
            val shown = TextUtils.ellipsize(item.text, paint, room, TextUtils.TruncateAt.END).toString()
            canvas.drawText(shown, start, base + paint.textSize * .35f, paint)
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
        private const val TOP = 16f
        private const val FOOT = 38f
        private const val PAD_GAP = 8f
        private const val ENGLISH_GAP = 9f
        private const val MENU_ROWS = 6

        private fun load(context: Context, name: String): Typeface =
            runCatching { Typeface.createFromAsset(context.assets, "fonts/$name") }.getOrDefault(Typeface.DEFAULT)
    }
}

/** How a tuk is set. The pause marks in the file are for reading, not part of Gurbani, so none is shown. */
internal object ReadingLayout {
    /** The three type sizes of a page, which shrink together. */
    class Size(val tuk: Float, val pad: Float, val english: Float)
    val SIZES = listOf(
        Size(34f, 19f, 20f), Size(32f, 18f, 19f), Size(30f, 17f, 18f), Size(27f, 16f, 17f),
        Size(25f, 15f, 16f), Size(23f, 14f, 15f)
    )

    /** Pad arth on one run of lines, without the verse marks the tuk already carries. */
    fun pad(text: String): String = text.replace(PAD_MARK, "").replace('\n', ' ').replace(SPACES, " ").trim()

    /** Ends at the last whole meaning rather than in the middle of one. */
    fun shortened(text: String): String {
        val end = maxOf(text.lastIndexOf('।'), text.lastIndexOf(". ") , if (text.endsWith('.')) text.length - 1 else -1)
        return if (end > text.length / 2) text.substring(0, end + 1) else "$text…"
    }

    /** The main pause becomes a new line. */
    fun tuk(gurmukhi: String): String = gurmukhi.split(';').joinToString("\n") { clean(it) }.trim()

    fun oneLine(gurmukhi: String): String = gurmukhi.split(';').joinToString("   ") { clean(it) }.trim()

    /** The verse marks stand in the Gurmukhi; the English reads without them. */
    fun english(text: String): String = text.replace(VERSE_MARK, "").replace(SPACES, " ").trim()

    // A closing mark never stands alone on a line of its own.
    private fun clean(part: String): String =
        part.replace(",", "").replace(".", "").replace(SPACES, " ").trim().replace(" ॥", "\u00A0॥").replace(" ।", "\u00A0।")
    private val PAD_MARK = Regex("\\s*(॥[^॥]{0,8}॥|\\|\\|[^|]{0,8}\\|\\||॥)")
    private val VERSE_MARK = Regex("\\s*॥[^॥]*॥(\\s*Rahao\\.?)?|॥")
    private val SPACES = Regex(" {2,}")
}
