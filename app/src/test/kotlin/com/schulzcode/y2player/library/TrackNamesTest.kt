package com.schulzcode.y2player.library

import com.schulzcode.y2player.core.model.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class TrackNamesTest {
    private fun track(path: String, title: String, volume: String = "sdcard") = Track(
        id = path.hashCode().toLong(), volumeId = volume, absolutePath = "/s/$path", relativePath = path, title = title,
        artist = "Bhai Ravinder SIngh", album = null, albumArtist = null, trackNumber = null, discNumber = null,
        durationMs = 1, fileSize = 1, modifiedAt = 1
    )

    private val names = TrackNames.parse(
        "\uFEFF# path\ttitle\tartist\r\nKirtan/x.mp3\tAukhi Ghari Na Dekhan Deyi\tBhai Ravinder Singh\r\nKirtan/y.mp3\tZeher\r\nbroken line\nKirtan/z.mp3\t\n"
    )

    @Test fun `a corrected name shows, the path stays, and the order follows the new names`() {
        val shown = names.apply(listOf(track("Kirtan/y.mp3", "aaa"), track("Kirtan/x.mp3", "bbb"), track("Kirtan/z.mp3", "mmm")))
        assertEquals(listOf("Aukhi Ghari Na Dekhan Deyi", "mmm", "Zeher"), shown.map { it.title })
        assertEquals("Kirtan/x.mp3", shown[0].relativePath)
        assertEquals("Bhai Ravinder Singh", shown[0].artist)
        assertEquals("no artist in the list leaves the file's", "Bhai Ravinder SIngh", shown[2].artist)
    }

    @Test fun `another volume and an empty list change nothing`() {
        val tracks = listOf(track("Kirtan/x.mp3", "bbb", "internal"))
        assertSame(tracks, names.apply(tracks))
        assertSame(tracks, TrackNames.parse("").apply(tracks))
    }
}
