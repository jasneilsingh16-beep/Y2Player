package com.schulzcode.y2player.library

import com.schulzcode.y2player.core.model.Track
import java.io.File

/**
 * Corrected names for recordings, kept in a list on the card (Y2Player/names.tsv:
 * path, title and, where it is wrong too, artist, with tabs between). The files keep
 * their own names and tags: playlists, history, places and shabads all know a
 * recording by its path, so renaming thousands of files would lose them.
 */
internal class TrackNames private constructor(private val names: Map<String, Name>) {
    class Name(val title: String, val artist: String?)

    val size: Int get() = names.size

    /** The same tracks, by their corrected names; the order by title is made again when any changed. */
    fun apply(tracks: List<Track>): List<Track> {
        if (names.isEmpty()) return tracks
        var changed = false
        val named = tracks.map { track ->
            val name = if (track.volumeId == CARD) names[track.relativePath.trimStart('/')] else null
            if (name == null) track else {
                changed = true
                track.copy(title = name.title, artist = name.artist ?: track.artist)
            }
        }
        return if (changed) named.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title }) else tracks
    }

    fun apply(track: Track): Track = apply(listOf(track)).single()

    companion object {
        const val RELATIVE_PATH = "Y2Player/names.tsv"
        private const val CARD = "sdcard"
        val NONE = TrackNames(emptyMap())

        fun parse(text: String): TrackNames {
            val names = HashMap<String, Name>()
            text.lineSequence().forEach { raw ->
                val line = raw.removePrefix("\uFEFF").trimEnd('\r')
                if (line.isBlank() || line.startsWith("#")) return@forEach
                val parts = line.split('\t')
                val title = parts.getOrNull(1)?.trim().orEmpty()
                if (title.isNotEmpty()) names[parts[0].replace('\\', '/').trimStart('/')] =
                    Name(title, parts.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() })
            }
            return TrackNames(names)
        }
    }

    /** Reads the list again only when the file has changed. */
    class Source(private val file: () -> File?) {
        private var stamp = ""
        private var names = NONE

        @Synchronized
        fun current(): TrackNames {
            val list = file()?.takeIf { it.isFile }
            val now = if (list == null) "" else "${list.path}|${list.length()}|${list.lastModified()}"
            if (now != stamp) {
                names = if (list == null) NONE else runCatching { parse(list.readText(Charsets.UTF_8)) }.getOrDefault(NONE)
                stamp = now
            }
            return names
        }
    }
}
