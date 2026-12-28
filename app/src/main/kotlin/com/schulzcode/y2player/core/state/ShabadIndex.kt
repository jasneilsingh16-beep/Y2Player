package com.schulzcode.y2player.core.state

import com.schulzcode.y2player.core.model.LibraryState
import com.schulzcode.y2player.core.model.Track
import java.util.Locale

/**
 * Which shabad each recording is, and the first letters of every line of it, read
 * once from the Gurbani file on the card. Lets Search find a recording by the first
 * letter of each word of any of its tuks, and lists the same shabad by other ragis.
 */
class ShabadIndex(
    /** Card path in lower case to shabad number. */
    private val shabadByPath: Map<String, Int>,
    /** Shabad number to its lines' first letters: "|mmgan|sstk|". */
    private val lettersByShabad: Map<Int, String>,
    /** Recordings of a whole bani, in lower case: Nitnem, not kirtan. */
    private val baniPaths: Set<String> = emptySet()
) {
    val isEmpty: Boolean get() = shabadByPath.isEmpty()

    /** Paths already looked up. Folding six thousand paths to lower case takes this processor most of a second. */
    private val known = java.util.concurrent.ConcurrentHashMap<String, Int>()

    fun shabadOf(track: Track): Int? {
        if (track.volumeId != CARD) return null
        val shabad = known[track.relativePath]
            ?: (shabadByPath[track.relativePath.trimStart('/').lowercase(Locale.ROOT)] ?: NONE).also { known[track.relativePath] = it }
        return shabad.takeIf { it != NONE }
    }

    fun isBani(track: Track): Boolean =
        track.volumeId == CARD && track.relativePath.trimStart('/').lowercase(Locale.ROOT) in baniPaths

    private class Grouped(val tracks: List<Track>, val byShabad: Map<Int, List<Track>>)
    @Volatile private var grouped: Grouped? = null

    /** Recordings by shabad, worked out once for a library: menus ask for this every time they are drawn. */
    private fun recordings(library: LibraryState): Map<Int, List<Track>> {
        grouped?.let { if (it.tracks === library.musicTracks) return it.byShabad }
        val map = HashMap<Int, MutableList<Track>>()
        library.musicTracks.forEach { track ->
            if (track.available && !track.decodeFailed) shabadOf(track)?.let { map.getOrPut(it) { ArrayList(4) }.add(track) }
        }
        return map.also { grouped = Grouped(library.musicTracks, it) }
    }

    /** Does the slow part ahead of the first menu; called off the UI thread. */
    fun prepare(library: LibraryState) { recordings(library) }

    /** Every recording of the same shabad, this one left out. */
    fun others(library: LibraryState, track: Track): List<Track> {
        val shabad = shabadOf(track) ?: return emptyList()
        return recordings(library)[shabad].orEmpty().filter { it.id != track.id }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayArtist })
    }

    fun shabadsWithLetters(folded: String): Set<Int> =
        if (folded.length < MIN_LETTERS) emptySet()
        else lettersByShabad.entries.filter { folded in it.value }.mapTo(HashSet()) { it.key }

    companion object {
        const val CARD = "sdcard"
        private const val NONE = -1
        /** Three letters match half the Granth. */
        const val MIN_LETTERS = 4
        val EMPTY = ShabadIndex(emptyMap(), emptyMap())

        /** "ਮੇਰਾ ਮਨੁ ਲੋਚੈ" to "mml": one letter a word, near sounds folded together. */
        fun lineLetters(gurmukhi: String): String = buildString {
            gurmukhi.split(' ').forEach { word ->
                val first = word.firstOrNull { it in '\u0A05'..'\u0A39' || it in '\u0A59'..'\u0A5E' || it in '\u0A72'..'\u0A74' } ?: return@forEach
                append(FOLD[first] ?: return@forEach)
            }
        }

        /** What was typed on the Latin keyboard, folded the same way. */
        fun typedLetters(query: String): String = query.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
            .map { TYPED[it] ?: it }.joinToString("")

        private val TYPED = mapOf(
            'e' to 'a', 'i' to 'a', 'o' to 'a', 'u' to 'a', 'z' to 'j', 'q' to 'k', 'x' to 'k', 'w' to 'v', 'f' to 'p'
        )

        private val FOLD: Map<Char, Char> = buildMap {
            fun fold(letters: String, to: Char) = letters.forEach { put(it, to) }
            fold("ਅਆਇਈਉਊਏਐਓਔੲੳੴ", 'a'); fold("ਸਸ਼", 's'); fold("ਹ", 'h')
            fold("ਕਖਖ਼", 'k'); fold("ਗਘਗ਼", 'g'); fold("ਚਛ", 'c'); fold("ਜਝਜ਼", 'j')
            fold("ਟਠਤਥ", 't'); fold("ਡਢਦਧੜ", 'd'); fold("ਙਞਣਨ", 'n'); fold("ਪਫਫ਼", 'p')
            fold("ਬਭ", 'b'); fold("ਮ", 'm'); fold("ਯ", 'y'); fold("ਰ", 'r'); fold("ਲਲ਼", 'l'); fold("ਵ", 'v')
        }
    }
}

/**
 * Romanised Punjabi has no fixed spelling: "Lakh Khushiyan", "Lakh Khusian". Words are
 * compared by their consonants, with aspiration and doubled letters ignored.
 */
internal object SoundKey {
    fun of(word: String): String {
        val source = word.lowercase(Locale.ROOT)
        val out = StringBuilder(source.length)
        var index = 0
        while (index < source.length) {
            val letter = source[index]
            val mapped: Char? = when (letter) {
                'a', 'e', 'i', 'o', 'u' -> if (index == 0) 'a' else null
                'y' -> if (index == 0) 'y' else null
                'h' -> if (index == 0) 'h' else null
                'w' -> 'v'
                'z' -> 'j'
                'q', 'x' -> 'k'
                'f' -> 'p'
                in 'a'..'z', in '0'..'9' -> letter
                else -> null
            }
            // "satt" is "sat", but "lal" keeps both of its l's.
            if (mapped != null && !(index > 0 && source[index - 1] == letter)) out.append(mapped)
            index++
        }
        return out.toString()
    }

    fun ofField(field: String): List<String> = field.split(NON_WORD).map(::of).filter(String::isNotEmpty)

    /** One word of the query against a field's words; the start of a word is enough once it says something. */
    fun matches(key: String, words: List<String>): Boolean =
        key.isNotEmpty() && words.any { it == key || (key.length >= 3 && it.startsWith(key)) }

    private val NON_WORD = Regex("[^\\p{L}\\p{Nd}]+")
}
