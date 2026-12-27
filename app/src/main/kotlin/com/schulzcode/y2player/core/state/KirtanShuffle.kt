package com.schulzcode.y2player.core.state

import com.schulzcode.y2player.core.model.Track
import java.util.Locale

/**
 * Kirtan on Home: whatever comes, comes, but not what was heard this month. Banis
 * are left to Nitnem. When little is left unheard, the longest unheard come back.
 */
internal object KirtanShuffle {
    const val REST_DAYS = 30
    private const val MIN_POOL = 100

    /** [heardAt]: track id to when it last played. */
    fun pool(state: AppState, heardAt: Map<Long, Long>, nowMs: Long): List<Long> {
        val nitnem = state.library.playlists.filter { it.title.contains("nitnem", ignoreCase = true) }
            .flatMap { state.library.playlistTrackIds[it.id].orEmpty() }.toSet()
        val kirtan = state.library.musicTracks.filter {
            it.available && !it.decodeFailed && it.id !in nitnem && !state.shabads.isBani(it) && !isNitnem(it)
        }
        val since = nowMs - REST_DAYS * 24L * 60L * 60L * 1000L
        val rested = kirtan.filter { (heardAt[it.id] ?: 0L) < since }
        if (rested.size >= MIN_POOL || rested.size == kirtan.size) return rested.map(Track::id)
        return kirtan.sortedBy { heardAt[it.id] ?: 0L }.take(MIN_POOL).map(Track::id)
    }

    private fun isNitnem(track: Track): Boolean =
        "nitnem" in track.genre.orEmpty().lowercase(Locale.US) || "nitnem" in track.relativePath.lowercase(Locale.US)
}
