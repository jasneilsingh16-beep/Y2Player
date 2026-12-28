package com.schulzcode.y2player.gurbani

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShabadPageTest {
    private fun line(ang: Int, part: Int = 0, kind: Char = 'T') =
        GurbaniText.Line(ang, ang, kind, "ਸਚੁ", "Truth", false, "Dasam Granth", "Guru Nanak Dev Ji", part = part)

    @Test fun `a long bani knows where each part begins and which one is on the page`() {
        val vaar = GurbaniText.Passage("a.mp3", GurbaniText.Kind.BANI,
            listOf(line(448, 1), line(462, 1), line(449, 2), line(463, 2), line(464, 3)), 0, "Asa Di Vaar", follows = false)
        assertEquals(listOf(0, 2, 4), vaar.parts)
        assertEquals(listOf(0, 0, 1, 1, 2), (0..4).map(vaar::partAt))
        assertFalse("sung with shabads between, so never followed", vaar.follows)
        assertTrue(GurbaniText.Passage("b.mp3", GurbaniText.Kind.BANI, listOf(line(1)), 0, null).parts.isEmpty())
    }

    @Test fun `the foot says where a line is from, inside the Granth and outside it`() {
        assertEquals("Ang 462", line(462).source)
        assertEquals("Dasam Granth", line(0).source)
    }

    @Test fun `pad arth reads without verse marks and is cut only between meanings`() {
        assertEquals("Karah = we make. Gur = by the Guru.", ReadingLayout.pad("Karah = we make.  Gur = by the Guru. ||3||"))
        assertEquals("ਗੋਬਿੰਦ = ਹੇ ਗੋਬਿੰਦ!", ReadingLayout.pad("ਗੋਬਿੰਦ = ਹੇ ਗੋਬਿੰਦ! ॥੧॥"))
        assertEquals("Sur = hero. Beta = wise.", ReadingLayout.shortened("Sur = hero. Beta = wise. Sadhu"))
        assertEquals("Sur = a hero who…", ReadingLayout.shortened("Sur = a hero who"))
    }

    @Test fun `each smaller setting is smaller in all three`() {
        ReadingLayout.SIZES.zipWithNext { a, b -> assertTrue(a.tuk > b.tuk && a.pad > b.pad && a.english > b.english) }
    }
}
