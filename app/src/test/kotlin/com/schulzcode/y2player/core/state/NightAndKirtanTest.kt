package com.schulzcode.y2player.core.state

import android.view.KeyEvent
import com.schulzcode.y2player.backup.PreferenceBackup
import com.schulzcode.y2player.core.model.LibraryState
import com.schulzcode.y2player.core.model.PlaylistSummary
import com.schulzcode.y2player.core.model.Track
import com.schulzcode.y2player.gurbani.ReadingLayout
import com.schulzcode.y2player.input.PocketLock
import java.util.TimeZone
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class NightAndKirtanTest {
    @Before fun clear() { ScreenContent.clearCachedRows(); PocketLock.release() }
    @After fun release() = PocketLock.release()

    private fun track(id: Long, path: String, title: String = path.substringAfterLast('/').substringBeforeLast('.'), artist: String = "Ragi $id") = Track(
        id = id, volumeId = "sdcard", absolutePath = "/s/$path", relativePath = path, title = title, artist = artist,
        album = null, albumArtist = null, trackNumber = null, discNumber = null, durationMs = 600_000, fileSize = 1, modifiedAt = 1
    )

    // ---- For Sleep ---------------------------------------------------------------

    private fun video(path: String, position: Long = 0, at: Long = 0, watched: Boolean = false) =
        SleepPicker.VideoFile(path, "/v/$path", position, at, watched)

    @Test fun `what was asked to be left out is never drawn`() {
        val library = LibraryState(tracks = listOf(
            track(1, "Plum Village/Talk 1.mp3"), track(2, "Sikhi Talks/Jvala Singh/Suraj Podcast/Ep 1.mp3"),
            track(3, "Sikhi Talks/Basics of Sikhi/Ep 1.mp3"), track(4, "Sehaj Paath/Reader/Part 1.mp3"),
            track(5, "Sikhi Talks/Jvala Singh/Lectures/One.mp3"), track(6, "NDEs/Story.mp3")
        ))
        val names = SleepPicker.talkPool(AppState(library = library)).picks.map { it.id }
        assertEquals(2, names.size)
        assertTrue(names.any { "Lectures" in it } && names.any { "NDEs" in it })
        assertTrue(SleepPicker.isExcluded("Sehaj Paath/x.mp3.part"))
        assertTrue(SleepPicker.videoPools(listOf(video("Family/Home.mp4"))).isEmpty())
    }

    @Test fun `a show starts at its first episode and not at its trailer`() {
        val pick = SleepPicker.videoPools(listOf(
            video("TV/Allegory/02 Episode 1.mp4"), video("TV/Allegory/01 Trailer.mp4"), video("TV/Allegory/03 Episode 2.mp4")
        )).single().picks.single() as SleepPicker.Pick.Video
        assertEquals("Allegory", pick.title)
        assertEquals("/v/TV/Allegory/02 Episode 1.mp4", pick.path)
        assertEquals(2, pick.playlist.size)
    }

    @Test fun `a show carries on with what was played last, else after the last watched`() {
        fun path(vararg files: SleepPicker.VideoFile) =
            (SleepPicker.videoPools(files.toList()).single().picks.single() as SleepPicker.Pick.Video).path
        assertEquals("/v/TV/G/Season 2/E1.mp4", path(
            video("TV/G/Season 1/E1.mp4", 9_000, 10), video("TV/G/Season 1/E2.mp4", watched = true), video("TV/G/Season 2/E1.mp4", 50_000, 99)
        ))
        assertEquals("/v/TV/G/Season 1/E10.mp4", path(
            video("TV/G/Season 1/E10.mp4"), video("TV/G/Season 1/E2.mp4", watched = true), video("TV/G/Season 1/E1.mp4", watched = true)
        ))
        assertEquals("/v/TV/G/E1.mp4", path(video("TV/G/E1.mp4", watched = true), video("TV/G/E2.mp4", watched = true)))
    }

    @Test fun `every film is its own title and films do not drown out shows`() {
        val films = (1..100).map { video("Films/Film $it.mp4") }
        val pools = SleepPicker.videoPools(films + video("TV/Show/E1.mp4"))
        val shows = (1..1_000).count { SleepPicker.draw(pools, emptyList(), Random(it))!!.title == "Show" }
        assertTrue("shows drawn $shows of 1000", shows in 400..600)
    }

    @Test fun `a recent pick waits until nothing else is left`() {
        val pools = SleepPicker.videoPools(listOf(video("Films/A.mp4"), video("Films/B.mp4")))
        repeat(50) { assertEquals("B", SleepPicker.draw(pools, listOf("video:Films/A.mp4"), Random(it))!!.title) }
        assertTrue(SleepPicker.draw(pools, listOf("video:Films/A.mp4", "video:Films/B.mp4")) != null)
        assertNull(SleepPicker.draw(emptyList(), emptyList()))
    }

    @Test fun `for sleep rises to the top at night`() {
        val library = LibraryState(tracks = listOf(track(1, "Kirtan/A.mp3")))
        fun keys(state: AppState) = ScreenContent.rows(state).map { (it as ScreenRow.Action).key }
        val day = AppState(library = library, clock = ClockState(1_793_016_000_000L, "UTC"),
            preferences = PlayerPreferencesState(bedtimeStartHour = 20))
        val night = day.copy(clock = ClockState(1_793_050_200_000L, "UTC"))
        assertEquals(listOf("kirtan", "favorites"), keys(day).take(2))
        assertEquals(listOf("kirtan", "for_sleep"), keys(night).take(2))
        assertTrue("for_sleep" in keys(day))
        val picked = AppReducer.reduce(night.copy(screenStack = listOf(ScreenEntry(Screen.MainMenu, 1))), AppAction.Confirm)
        assertEquals(listOf<AppEffect>(AppEffect.PickForSleep), picked.effects)
    }

    // ---- night -------------------------------------------------------------------

    @Test fun `night runs from bedtime to the wake time and never on an unset clock`() {
        val utc = TimeZone.getTimeZone("UTC")
        val nine30pm = 1_793_050_200_000L
        assertTrue(NightRules.isNight(20, 6, nine30pm, utc))
        assertTrue(NightRules.isNight(20, 6, nine30pm + 8 * 3_600_000L, utc))
        assertFalse(NightRules.isNight(20, 6, nine30pm + 9 * 3_600_000L, utc))
        assertFalse(NightRules.isNight(-1, 6, nine30pm, utc))
        assertFalse(NightRules.isNight(20, 6, 0L, utc))
    }

    // ---- look --------------------------------------------------------------------

    @Test fun `an old backup's dark default comes back white, a later choice of dark stays`() {
        val dark = PreferenceBackup.encode(PlayerPreferencesState(skinId = "classic"))
        assertEquals("classic", PreferenceBackup.decode(dark).skinId)
        val old = PreferenceBackup.decode(dark - "look_version" - "night_timer" - "pocket_lock")
        assertEquals("classic-light", old.skinId)
        assertTrue(old.lightTheme && old.nightTimer && old.pocketLock)
        assertEquals("neon-grid", PreferenceBackup.decode(dark - "look_version" + ("skin_id" to "neon-grid")).skinId)
    }

    // ---- pocket lock ---------------------------------------------------------------

    @Test fun `after the screen was off only a held Centre unlocks`() {
        PocketLock.onScreenOff(true, 0)
        PocketLock.onScreenOn(true, 60_000)
        val centre = KeyEvent.KEYCODE_DPAD_CENTER
        assertEquals(PocketLock.Result.SWALLOW, PocketLock.handle(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_DOWN, 5_000))
        assertEquals(PocketLock.Result.SWALLOW, PocketLock.handle(centre, KeyEvent.ACTION_UP, 200))
        assertEquals(PocketLock.Result.PASS, PocketLock.handle(KeyEvent.KEYCODE_POWER, KeyEvent.ACTION_DOWN, 0))
        assertEquals(PocketLock.Result.UNLOCKED, PocketLock.handle(centre, KeyEvent.ACTION_DOWN, 1_050))
        // The rest of that hold presses nothing.
        assertEquals(PocketLock.Result.SWALLOW, PocketLock.handle(centre, KeyEvent.ACTION_DOWN, 1_400))
        assertEquals(PocketLock.Result.SWALLOW, PocketLock.handle(centre, KeyEvent.ACTION_UP, 1_500))
        assertEquals(PocketLock.Result.PASS, PocketLock.handle(centre, KeyEvent.ACTION_DOWN, 0))
    }

    @Test fun `a screen that only just timed out opens straight away`() {
        PocketLock.onScreenOff(true, 10_000)
        assertTrue(PocketLock.locked)
        PocketLock.onScreenOn(true, 13_000)
        assertFalse(PocketLock.locked)
        PocketLock.onScreenOff(false, 20_000)
        PocketLock.onScreenOn(false, 90_000)
        assertFalse(PocketLock.locked)
    }

    @Test fun `waking the screen without unlocking does not start a new grace`() {
        PocketLock.onScreenOff(true, 0)
        PocketLock.onScreenOn(true, 60_000)
        PocketLock.onScreenOff(true, 65_000)
        PocketLock.onScreenOn(true, 66_000)
        assertTrue(PocketLock.locked)
    }

    // ---- kirtan ------------------------------------------------------------------

    @Test fun `kirtan leaves out nitnem and what was heard this month`() {
        val day = 86_400_000L
        val now = 1_000 * day
        val tracks = (1L..300L).map { track(it, "Ragis/$it.mp3") } + track(301, "Nitnem/Japji.mp3") + track(302, "Ragis/Rehras.mp3")
        val state = AppState(library = LibraryState(tracks = tracks, playlists = listOf(PlaylistSummary(9, "Nitnem", 1)),
            playlistTrackIds = mapOf(9L to listOf(302L))))
        val pool = KirtanShuffle.pool(state, mapOf(1L to now - 2 * day, 2L to now - 40 * day), now)
        assertEquals((2L..300L).toList(), pool.sorted())
        // Everything heard lately: the longest unheard come back.
        val all = KirtanShuffle.pool(state, (1L..300L).associateWith { now - it * 1_000 }, now)
        assertEquals((201L..300L).toSet(), all.toSet())
    }

    // ---- finding a shabad -----------------------------------------------------------

    private val index = ShabadIndex(
        mapOf("a/mera man loche.mp3" to 7, "b/02 track.mp3" to 7, "c/lakh khushiyan.mp3" to 8),
        mapOf(7 to "|mmlgdt|bkcnh|", 8 to "|lkp|")
    )
    private val finding = LibraryState(tracks = listOf(
        track(1, "A/Mera Man Loche.mp3"), track(2, "B/02 Track.mp3"), track(3, "C/Lakh Khushiyan.mp3")
    ))
    private fun found(query: String) = DeviceSearch.find(finding, query, index)
        .filterIsInstance<DeviceSearchResult.TrackResult>().map { it.track.id }

    @Test fun `spelling is forgiven`() {
        assertEquals(listOf(3L), found("lakh khusian"))
        assertEquals(1L, found("meraa mann lochai").first())
        assertEquals(1L, found("mera").first())
        assertEquals(emptyList<Long>(), found("bilaval"))
    }

    @Test fun `first letters of a tuk find every recording of its shabad`() {
        assertEquals(setOf(1L, 2L), found("mmlgdt").toSet())
        assertEquals(setOf(1L, 2L), found("bkcn").toSet())
        assertEquals("mml", ShabadIndex.lineLetters("ਮੇਰਾ ਮਨੁ ਲੋਚੈ ॥"))
        assertEquals("asnk", ShabadIndex.lineLetters("ੴ ਸਤਿ ਨਾਮੁ ਕਰਤਾ"))
        assertEquals("asnk", ShabadIndex.typedLetters("OSNK"))
    }

    @Test fun `the same shabad by others is offered and opens`() {
        assertEquals(listOf(2L), index.others(finding, finding.byId.getValue(1L)).map { it.id })
        assertTrue(index.others(finding, finding.byId.getValue(3L)).isEmpty())
        val state = AppState(library = finding, shabads = index,
            screenStack = listOf(ScreenEntry(Screen.MainMenu), ScreenEntry(Screen.Songs), ScreenEntry(Screen.TrackOptions(1))))
        val row = ScreenContent.rows(state).indexOfFirst { it.title == "Same Shabad" }
        val opened = AppReducer.reduce(state.copy(screenStack = state.screenStack.dropLast(1) + ScreenEntry(Screen.TrackOptions(1), row)), AppAction.Confirm).state
        assertEquals(Screen.SameShabad(1), opened.currentScreen)
        assertEquals(listOf(AppEffect.PlayCollection(listOf(2L), 0)), AppReducer.reduce(opened, AppAction.Confirm).effects)
    }

    // ---- reading -------------------------------------------------------------------

    @Test fun `a tuk breaks at its main pause and shows no pause marks`() {
        assertEquals("ਮਿਲੁ ਮੇਰੇ ਗੋਬਿੰਦ\nਅਪਨਾ ਨਾਮੁ ਦੇਹੁ\u00A0॥", ReadingLayout.tuk("ਮਿਲੁ ਮੇਰੇ ਗੋਬਿੰਦ; ਅਪਨਾ ਨਾਮੁ ਦੇਹੁ ॥"))
        assertEquals("ਦੁਖੁ ਪਰਹਰਿ   ਸੁਖੁ ਘਰਿ ਲੈ ਜਾਇ\u00A0॥", ReadingLayout.oneLine("ਦੁਖੁ ਪਰਹਰਿ; ਸੁਖੁ ਘਰਿ, ਲੈ ਜਾਇ ॥"))
        assertEquals("every other love is accursed.", ReadingLayout.english("every other love is accursed. ॥1॥ Rahao"))
    }
}
