package com.schulzcode.y2player.core.state

import com.schulzcode.y2player.core.model.AudiobookIdentity
import com.schulzcode.y2player.core.model.NaturalTextOrder
import java.util.Locale
import kotlin.random.Random

/**
 * "For Sleep": picks one thing at random to fall asleep to. A kind is drawn first
 * (films, shows, courses, talks) and then a title inside it, so a hundred films do
 * not drown out three shows. A show or talk series carries on where it was left, or
 * starts at its first episode. What was picked lately is left out while there is
 * anything else.
 */
object SleepPicker {
    /** Never drawn, wherever they sit on the card. */
    private val EXCLUDED = listOf("plum village", "suraj podcast", "basics of sikhi")
    /** Home videos are private, and Sehaj Paath is not for falling asleep at random to. */
    private val EXCLUDED_FOLDERS = setOf("family")

    data class VideoFile(
        /** Folders below the Videos folder, then the file name: "TV/Allegory/01 Trailer.mp4". */
        val relativePath: String,
        val path: String,
        val positionMs: Long = 0L,
        val updatedAt: Long = 0L,
        val watched: Boolean = false
    )

    sealed interface Pick {
        /** Stable name of the show, film or series, so it is not drawn again soon. */
        val id: String
        val title: String
        val detail: String?

        data class Video(
            override val id: String, override val title: String, override val detail: String?,
            val path: String, val playlist: List<String>
        ) : Pick

        data class Talk(
            override val id: String, override val title: String, override val detail: String?,
            val trackIds: List<Long>, val startIndex: Int
        ) : Pick
    }

    data class Pool(val kind: String, val picks: List<Pick>)

    fun isExcluded(path: String): Boolean {
        val value = path.lowercase(Locale.US)
        if (value.endsWith(".part")) return true
        if (EXCLUDED.any { it in value }) return true
        return value.substringAfter('|').split('/').dropLast(1).any { it.trim() in EXCLUDED_FOLDERS }
    }

    fun draw(pools: List<Pool>, recent: List<String>, random: Random = Random.Default): Pick? {
        val filled = pools.filter { it.picks.isNotEmpty() }
        if (filled.isEmpty()) return null
        val fresh = filled.map { pool -> pool.copy(picks = pool.picks.filterNot { it.id in recent }) }.filter { it.picks.isNotEmpty() }
        return fresh.ifEmpty { filled }.random(random).picks.random(random)
    }

    /** Films are single titles; every other folder (a show, a course) is one title. */
    fun videoPools(files: List<VideoFile>): List<Pool> = files
        .filterNot { isExcluded(it.relativePath) }
        .groupBy { it.relativePath.substringBefore('/', "") }
        .map { (category, inside) ->
            val films = category.lowercase(Locale.US).let { "film" in it || "movie" in it }
            val picks = if (films) inside.map(::single) else inside
                .groupBy { it.relativePath.removePrefix("$category/").substringBefore('/', "") }
                .flatMap { (show, episodes) -> if (show.isEmpty()) episodes.map(::single) else listOf(series(show, episodes)) }
            Pool("video:$category", picks)
        }

    private fun single(file: VideoFile): Pick.Video = Pick.Video(
        "video:${file.relativePath}", titleOf(file), null, file.path, listOf(file.path)
    )

    internal fun series(show: String, episodes: List<VideoFile>): Pick.Video {
        val ordered = episodes.sortedWith { a, b ->
            NaturalTextOrder.compare(a.relativePath.lowercase(Locale.US), b.relativePath.lowercase(Locale.US))
        }
        // A trailer is not where a show starts.
        val real = ordered.filterNot { "trailer" in titleOf(it).lowercase(Locale.US) }.ifEmpty { ordered }
        val started = real.filter { it.positionMs > 0L }.maxByOrNull { it.updatedAt }
        val afterWatched = real.indexOfLast { it.watched }.let { real.getOrNull(it + 1) }
        val chosen = started ?: afterWatched ?: real.first()
        val folder = chosen.relativePath.substringBeforeLast('/', "")
        return Pick.Video(
            "video:${chosen.relativePath.substringBefore('/')}/$show", show, titleOf(chosen), chosen.path,
            real.filter { it.relativePath.substringBeforeLast('/', "") == folder }.map { it.path }
        )
    }

    private fun titleOf(file: VideoFile): String =
        file.relativePath.substringAfterLast('/').substringBeforeLast('.').replace('_', ' ').trim()

    internal fun talkPool(state: AppState): Pool {
        val picks = ScreenContent.audiobookEntries(state).filterNot { entry ->
            entry.chapterIds.isEmpty() || isExcluded(entry.folderKey + "/") ||
                AudiobookIdentity.pathOf(entry.folderKey).split('/').any(AudiobookIdentity::isSehajPaath)
        }.map { entry ->
            val lastPlayed = entry.chapterIds.indexOfLast { id ->
                state.library.byId[id]?.let { ScreenContent.episodeKey(it) in state.library.playedEpisodes } == true
            }
            val start = when {
                entry.inProgress -> entry.startIndex
                lastPlayed in 0 until entry.chapterIds.lastIndex -> lastPlayed + 1
                else -> 0
            }
            Pick.Talk("talk:${entry.folderKey}", entry.name,
                state.library.byId[entry.chapterIds[start]]?.title?.takeUnless { it == entry.name },
                entry.chapterIds, start)
        }
        return Pool("talks", picks)
    }
}
