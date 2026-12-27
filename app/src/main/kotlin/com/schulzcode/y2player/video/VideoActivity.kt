package com.schulzcode.y2player.video

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import com.schulzcode.y2player.Y2Application
import com.schulzcode.y2player.core.state.NightRules
import com.schulzcode.y2player.core.state.PlayerPreferencesState
import com.schulzcode.y2player.input.HardwareKeyGate
import com.schulzcode.y2player.playback.LocalVolumeKeyPolicy
import com.schulzcode.y2player.playback.VolumeCurve
import com.schulzcode.y2player.playback.VolumeMode
import com.schulzcode.y2player.settings.DisplayController
import com.schulzcode.y2player.ui.PocketLockView
import com.schulzcode.y2player.ui.Y2Palette
import com.schulzcode.y2player.util.TimeFormat
import java.io.File

/**
 * Full-screen video playback. Browsing happens in Y2Player's own lists; this
 * screen only plays, and Back returns to the list it was opened from.
 *
 * Android's MediaPlayer hands H.264 to the MT6582's hardware decoder, so video
 * never goes through the FFmpeg music engine. MainActivity pauses music first.
 *
 *   Centre / Play    play or pause
 *   Wheel            volume
 *   Left / Right     back 10 s / forward 30 s; hold to keep seeking
 *   Hold Centre      options: subtitles, sleep timer, start over, next episode
 *   Next / Previous  next or previous video in the folder
 *   Back             stop; the position is remembered
 *
 * In the options panel the wheel moves, Centre chooses and Back closes it.
 *
 * With the screen off the sound goes on. At night there is always a timer: it stops
 * half an hour after the last press, goes back to where that press was, and never
 * rolls on into the next episode.
 */
class VideoActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var audioManager: AudioManager
    private lateinit var resumeStore: VideoResumeStore

    private lateinit var videoView: VideoView
    private lateinit var subtitleView: TextView
    private lateinit var osd: VideoOsdView

    private var playlist: List<File> = emptyList()
    private var current: File? = null
    private var player: MediaPlayer? = null
    private var prepared = false
    private var subtitlesAvailable = false
    private var subtitlesOn = true
    private var focusHeld = false

    /**
     * The screen turning off releases VideoView's surface; when it comes back the
     * video prepares again and must wait at the same spot rather than play.
     */
    private var stayPausedOnPrepare = false

    private var volumeMode = VolumeMode.SYSTEM
    private var appVolumeLevel = VolumeCurve.STEPS

    // VideoView reports the old position until a seek lands, so repeated presses
    // accumulate onto a pending target.
    private var seekTarget = -1L
    private val clearSeekTarget = Runnable { seekTarget = -1L }
    private var seekRepeats = 0

    // Sleep timer. A running music timer is handed over on launch and the time
    // left is handed back on exit, so one timer spans music and video.
    private var sleepEndOfVideo = false
    private var sleepDeadline = 0L
    private var sleepChoice = 0
    private var sleepGain = 1f
    private val sleepTick = object : Runnable {
        override fun run() = onSleepTick()
    }

    // Night: the timer runs by itself and every press renews it.
    private var preferences: PlayerPreferencesState? = null
    private var nightTimerRunning = false
    private var nightTimerDeclined = false
    /** For Sleep asks for the night timer whatever the time of day. */
    private var forSleep = false
    private var lastPressAt = 0L
    /** Where the last press was: what played after it while asleep was not watched. */
    private var awakeFile: File? = null
    private var awakePosition = 0L
    private val watchedSinceAwake = LinkedHashSet<String>()

    /** Carries the sound on while the screen is off, when the video has no surface to play to. */
    private var audioOnly: MediaPlayer? = null
    private var audioOnlyReady = false
    private var pausedWhilePlayingAt = Long.MIN_VALUE / 2
    private lateinit var lock: PocketLockView
    private val palette: Y2Palette get() = Y2Palette.of(preferences?.skinId != "classic", isNight())
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (SystemClock.elapsedRealtime() - pausedWhilePlayingAt < 3_000L) startAudioOnly()
        }
    }
    private val nightTick = object : Runnable {
        override fun run() {
            ensureNightTimer()
            // Nobody has pressed anything for a while: the screen may go dark, the sound goes on.
            if (isNight() && SystemClock.elapsedRealtime() - lastPressAt > NightRules.SCREEN_OFF_MS) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            handler.postDelayed(this, 30_000L)
        }
    }

    private var menuSelection = 0
    private val closeMenu = Runnable { hideMenu() }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (videoView.isPlaying) pauseVideo()
        }
    }

    private val progressTick = object : Runnable {
        override fun run() {
            if (osd.visibility == View.VISIBLE) {
                updateOsd()
                handler.postDelayed(this, 500)
            }
        }
    }
    private val hideOsd = Runnable { if (videoView.isPlaying && !osd.menuOpen) osd.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preferences = runCatching { (application as Y2Application).container.preferences.snapshot() }.getOrNull()
        volumeMode = preferences?.volumeMode ?: VolumeMode.SYSTEM
        appVolumeLevel = preferences?.volumeLevel ?: VolumeCurve.STEPS
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        resumeStore = VideoResumeStore(this)
        volumeControlStream = AudioManager.STREAM_MUSIC

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        videoView = VideoView(this)
        root.addView(videoView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
        ))
        val density = resources.displayMetrics.density
        subtitleView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 21f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setShadowLayer(4f * density, 0f, 0f, Color.BLACK)
            val side = (16 * density).toInt()
            setPadding(side, 0, side, (10 * density).toInt())
        }
        root.addView(subtitleView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
        ))
        osd = VideoOsdView(this, palette)
        root.addView(osd, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        setContentView(root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lock = PocketLockView.attach(this)
        DisplayController(this).capForBedtime(isNight())
        registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        lastPressAt = SystemClock.elapsedRealtime()
        forSleep = intent.getBooleanExtra(EXTRA_FOR_SLEEP, false)
        handler.post(nightTick)

        videoView.setOnPreparedListener(::onPrepared)
        videoView.setOnCompletionListener { onCompleted() }
        videoView.setOnErrorListener { _, what, extra ->
            onPlaybackError(what, extra)
            true
        }

        intent.getLongExtra(EXTRA_SLEEP_REMAINING, 0L).takeIf { it > 0L }?.let { remaining ->
            sleepDeadline = SystemClock.elapsedRealtime() + remaining
            sleepChoice = -1
            handler.post(sleepTick)
        }

        val path = intent.getStringExtra(EXTRA_PATH)
        playlist = intent.getStringArrayListExtra(EXTRA_PLAYLIST).orEmpty().map(::File)
        if (path == null) {
            finish()
            return
        }
        play(File(path))
    }

    // ---- playback ------------------------------------------------------------

    /** What the picture is set to; the sound may have gone on to a later episode. */
    private var shownFile: File? = null

    private fun play(file: File) {
        current = file
        shownFile = file
        prepared = false
        player = null
        subtitlesAvailable = false
        subtitleView.text = ""
        seekTarget = -1L
        releaseAudioOnly()
        stayPausedOnPrepare = false
        requestFocus()
        osd.setTitle(VideoLibrary.displayTitle(file.name))
        osd.setMessage("Loading…")
        showOsd(sticky = true)
        videoView.setVideoPath(file.absolutePath)
    }

    private fun onPrepared(mediaPlayer: MediaPlayer) {
        player = mediaPlayer
        prepared = true
        applyAppVolume()
        attachSubtitles(mediaPlayer)
        val file = current ?: return
        val start = VideoResumePolicy.startPosition(resumeStore.get(file.absolutePath), mediaPlayer.duration.toLong())
        if (start > 0) {
            videoView.seekTo(start.toInt())
            osd.setMessage("Resumed at ${TimeFormat.duration(start)} · Previous starts over")
        } else {
            osd.setMessage("Hold Centre for options")
        }
        if (stayPausedOnPrepare) {
            stayPausedOnPrepare = false
            showOsd(sticky = true)
            return
        }
        videoView.start()
        if (awakeFile == null) { awakeFile = file; awakePosition = start }
        showOsd()
    }

    private fun attachSubtitles(mediaPlayer: MediaPlayer) {
        val srt = current?.let(VideoLibrary::subtitleFor) ?: return
        runCatching {
            mediaPlayer.addTimedTextSource(srt.absolutePath, MediaPlayer.MEDIA_MIMETYPE_TEXT_SUBRIP)
            val index = mediaPlayer.trackInfo.indexOfLast {
                it.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT
            }
            if (index >= 0) {
                mediaPlayer.selectTrack(index)
                mediaPlayer.setOnTimedTextListener { _, text ->
                    subtitleView.text = if (subtitlesOn) text?.text.orEmpty() else ""
                }
                subtitlesAvailable = true
            }
        }
    }

    private fun togglePlayPause() {
        stayPausedOnPrepare = false
        audioOnly?.let { sound ->
            if (!audioOnlyReady) return
            if (sound.isPlaying) { sound.pause(); saveResume() } else { requestFocus(); sound.start() }
            return
        }
        if (!prepared) return
        if (videoView.isPlaying) {
            pauseVideo()
        } else {
            requestFocus()
            videoView.start()
            showOsd()
        }
    }

    private fun pauseVideo() {
        audioOnly?.let { sound ->
            if (audioOnlyReady && sound.isPlaying) sound.pause()
            saveResume()
            return
        }
        videoView.pause()
        saveResume()
        showOsd(sticky = true)
    }

    private fun seekBy(deltaMs: Long) {
        if (!prepared) return
        val duration = lengthMs().coerceAtLeast(0)
        val base = if (seekTarget >= 0) seekTarget else positionMs()
        seekTo((base + deltaMs).coerceIn(0L, (duration - 1_000).coerceAtLeast(0)))
    }

    private fun seekTo(target: Long) {
        seekTarget = target
        handler.removeCallbacks(clearSeekTarget)
        handler.postDelayed(clearSeekTarget, 1_500)
        audioOnly?.let { if (audioOnlyReady) it.seekTo(target.toInt()); return }
        videoView.seekTo(target.toInt())
        osd.setMessage(null)
        showOsd()
    }

    private fun neighbour(step: Int): File? {
        val index = playlist.indexOfFirst { it.absolutePath == current?.absolutePath }
        return if (index < 0) null else playlist.getOrNull(index + step)
    }

    private fun skip(step: Int) {
        val next = neighbour(step)
        if (next == null) {
            if (step < 0 && prepared) seekTo(0)
            return
        }
        saveResume()
        videoView.stopPlayback()
        play(next)
    }

    private fun onCompleted() {
        current?.let { file ->
            val asleep = isNight() && SystemClock.elapsedRealtime() - lastPressAt > ASLEEP_AFTER_MS
            if (asleep && awakeFile == file) {
                resumeStore.save(file.absolutePath, awakePosition, lengthMs())
            } else {
                resumeStore.markWatched(file.absolutePath)
                watchedSinceAwake += file.absolutePath
            }
        }
        if (isNight() && !sleepEndOfVideo) {
            // At night one episode is enough; the next waits to be chosen.
            releaseAudioOnly()
            prepared = false
            finish()
            return
        }
        if (sleepEndOfVideo) {
            // "End of video" stops here instead of rolling into the next episode.
            clearSleepTimer()
            prepared = false
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            finish()
            return
        }
        val next = neighbour(1)
        if (next != null && audioOnly != null) {
            // The screen is off: the next episode goes on as sound too.
            releaseAudioOnly()
            current = next
            startAudioOnly(0)
        } else if (next != null) {
            videoView.stopPlayback()
            play(next)
            osd.setMessage("Up next")
        } else {
            prepared = false
            finish()
        }
    }

    private fun onPlaybackError(what: Int, extra: Int) {
        val file = current
        prepared = false
        runCatching {
            (application as Y2Application).container.logger.warn(
                "Video", "playback error what=$what extra=$extra file=${file?.name}"
            )
        }
        Toast.makeText(this, "Can't play this file. Re-encode it as H.264 MP4.", Toast.LENGTH_LONG).show()
        finish()
    }

    private fun saveResume() {
        val file = current ?: return
        if (!prepared) return
        if (audioOnly != null && !audioOnlyReady) return
        resumeStore.save(file.absolutePath, positionMs(), lengthMs())
    }

    // ---- volume ----------------------------------------------------------------

    /**
     * Follows Y2Player's volume mode. In Perceptual mode the system stream sits
     * at maximum and loudness is an app-side gain, so video must apply the same
     * gain or it would play at full volume.
     */
    private fun adjustVolume(direction: Int) {
        if (volumeMode == VolumeMode.PERCEPTUAL) {
            appVolumeLevel = VolumeCurve.adjustLevel(appVolumeLevel, direction)
            applyAppVolume()
            osd.setVolume(VolumeCurve.percentForLevel(appVolumeLevel))
        } else {
            audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (direction > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                0
            )
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            osd.setVolume(audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max)
        }
        showOsd()
    }

    private fun applyAppVolume() {
        val base = if (volumeMode == VolumeMode.PERCEPTUAL) VolumeCurve.gainForLevel(appVolumeLevel) else 1f
        val gain = base * sleepGain
        runCatching { player?.setVolume(gain, gain) }
        runCatching { audioOnly?.setVolume(gain, gain) }
    }

    @Suppress("DEPRECATION")
    private fun requestFocus() {
        if (focusHeld) return
        focusHeld = audioManager.requestAudioFocus(
            focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN
        ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    @Suppress("DEPRECATION")
    private fun abandonFocus() {
        if (!focusHeld) return
        audioManager.abandonAudioFocus(focusListener)
        focusHeld = false
    }

    // ---- on-screen display -----------------------------------------------------

    private fun showOsd(sticky: Boolean = false) {
        updateOsd()
        osd.visibility = View.VISIBLE
        handler.removeCallbacks(progressTick)
        handler.post(progressTick)
        handler.removeCallbacks(hideOsd)
        if (!sticky) handler.postDelayed(hideOsd, OSD_TIMEOUT_MS)
    }

    private fun updateOsd() {
        if (!prepared) {
            osd.setProgress(0, 0, playing = false)
            return
        }
        val position = if (seekTarget >= 0) seekTarget else videoView.currentPosition.toLong()
        osd.setProgress(position, videoView.duration.toLong(), videoView.isPlaying)
    }

    // ---- input -----------------------------------------------------------------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val remappedVolume = LocalVolumeKeyPolicy.direction(
            code, event.scanCode, HardwareKeyGate.isLocalKeypad(event.deviceId)
        )
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN || remappedVolume != null) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                noteAwake()
                adjustVolume(remappedVolume ?: if (code == KeyEvent.KEYCODE_VOLUME_UP) 1 else -1)
            }
            return true
        }
        if (code == KeyEvent.KEYCODE_POWER) return super.dispatchKeyEvent(event)
        if (lock.handle(event, palette)) return true
        if (!HardwareKeyGate.accept(event, HardwareKeyGate.Source.ACTIVITY)) return true

        if (event.action == KeyEvent.ACTION_DOWN) noteAwake()
        val down = event.action == KeyEvent.ACTION_DOWN
        val up = event.action == KeyEvent.ACTION_UP
        val menu = osd.menuOpen
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> if (down) { if (menu) moveMenu(-1) else adjustVolume(-1) }
            KeyEvent.KEYCODE_DPAD_DOWN -> if (down) { if (menu) moveMenu(1) else adjustVolume(1) }

            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                // Holding opens or closes the options; a short press acts on release.
                if (down && event.repeatCount == LONG_PRESS_REPEATS) { if (menu) hideMenu() else showMenu() }
                if (up && !event.isCanceled && event.eventTime - event.downTime < LONG_PRESS_MS) {
                    if (menu) chooseMenuItem() else togglePlayPause()
                }
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE ->
                if (down && event.repeatCount == 0) togglePlayPause()

            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND ->
                seekKey(event, SHORT_SEEK_BACK_MS, HELD_SEEK_BACK_MS)
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ->
                seekKey(event, SHORT_SEEK_FORWARD_MS, HELD_SEEK_FORWARD_MS)

            KeyEvent.KEYCODE_MEDIA_NEXT -> if (down && event.repeatCount == 0) skip(1)
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> if (down && event.repeatCount == 0) {
                if (osd.hasResumeMessage() && prepared) seekTo(0) else skip(-1)
            }

            KeyEvent.KEYCODE_BACK -> if (down && event.repeatCount == 0) { if (menu) hideMenu() else finish() }
            KeyEvent.KEYCODE_MENU -> if (down) showOsd()
        }
        return true
    }

    private fun seekKey(event: KeyEvent, shortStep: Long, heldStep: Long) {
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                seekRepeats = 0
            } else {
                seekRepeats++
                if (seekRepeats % HELD_SEEK_EVERY_REPEATS == 1) seekBy(heldStep)
            }
            KeyEvent.ACTION_UP -> {
                if (seekRepeats == 0 && !event.isCanceled) seekBy(shortStep)
                seekRepeats = 0
            }
        }
    }

    private fun toggleSubtitles() {
        if (!subtitlesAvailable) {
            osd.setMessage("No subtitles for this video")
        } else {
            subtitlesOn = !subtitlesOn
            if (!subtitlesOn) subtitleView.text = ""
            osd.setMessage(if (subtitlesOn) "Subtitles on" else "Subtitles off")
        }
        showOsd()
    }

    // ---- options panel ---------------------------------------------------------

    private fun menuItems(): List<VideoOsdView.MenuItem> = buildList {
        add(VideoOsdView.MenuItem(
            "Subtitles",
            when {
                !subtitlesAvailable -> "None"
                subtitlesOn -> "On"
                else -> "Off"
            }
        ))
        add(VideoOsdView.MenuItem("Sleep Timer", sleepValueLabel()))
        add(VideoOsdView.MenuItem("Start Over", ""))
        neighbour(1)?.let { add(VideoOsdView.MenuItem("Next Episode", VideoLibrary.displayTitle(it.name))) }
    }

    private fun showMenu() {
        menuSelection = 0
        refreshMenu()
    }

    private fun refreshMenu() {
        osd.setMenu(menuItems(), menuSelection)
        showOsd(sticky = true)
        handler.removeCallbacks(closeMenu)
        handler.postDelayed(closeMenu, MENU_TIMEOUT_MS)
    }

    private fun hideMenu() {
        handler.removeCallbacks(closeMenu)
        if (!osd.menuOpen) return
        osd.setMenu(null)
        showOsd(sticky = !videoView.isPlaying)
    }

    private fun moveMenu(delta: Int) {
        val count = menuItems().size
        menuSelection = (menuSelection + delta).coerceIn(0, count - 1)
        refreshMenu()
    }

    private fun chooseMenuItem() {
        when (menuItems().getOrNull(menuSelection)?.title) {
            "Subtitles" -> { toggleSubtitles(); refreshMenu() }
            "Sleep Timer" -> { cycleSleepTimer(); refreshMenu() }
            "Start Over" -> { hideMenu(); if (prepared) seekTo(0) }
            "Next Episode" -> { hideMenu(); skip(1) }
        }
    }

    // ---- sleep timer -------------------------------------------------------------

    /** Centre steps through the choices, as the Repeat row does in music. */
    private fun cycleSleepTimer() {
        sleepChoice = if (sleepChoice < 0) 1 else (sleepChoice + 1) % SLEEP_CHOICES.size
        val choice = SLEEP_CHOICES[sleepChoice]
        nightTimerRunning = false
        nightTimerDeclined = choice == 0
        restoreSleepGain()
        handler.removeCallbacks(sleepTick)
        sleepEndOfVideo = choice == END_OF_VIDEO
        sleepDeadline = if (choice > 0) SystemClock.elapsedRealtime() + choice * 60_000L else 0L
        if (sleepDeadline > 0L) handler.post(sleepTick)
        updateSleepLabel()
    }

    private fun clearSleepTimer() {
        handler.removeCallbacks(sleepTick)
        sleepEndOfVideo = false
        sleepDeadline = 0L
        sleepChoice = 0
        restoreSleepGain()
        updateSleepLabel()
    }

    private fun sleepRemainingMs(): Long =
        if (sleepDeadline <= 0L) 0L else (sleepDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)

    private fun sleepValueLabel(): String = when {
        sleepEndOfVideo -> "End of video"
        sleepDeadline > 0L -> "${(sleepRemainingMs() + 59_999L) / 60_000L} min left"
        else -> "Off"
    }

    private fun updateSleepLabel() {
        osd.setSleepLabel(
            when {
                sleepEndOfVideo -> "Sleep · end of video"
                sleepDeadline > 0L -> "Sleep · ${TimeFormat.duration(sleepRemainingMs())}"
                else -> null
            }
        )
    }

    private fun onSleepTick() {
        if (sleepDeadline <= 0L) return
        val remaining = sleepRemainingMs()
        updateSleepLabel()
        if (remaining <= 0L) {
            // Asleep: stop at this spot and let the screen time out.
            clearSleepTimer()
            nightTimerRunning = false
            if (prepared && isSounding()) pauseVideo()
            returnToAwakePlace()
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            osd.setMessage("Sleep timer ended")
            return
        }
        if (remaining <= SLEEP_FADE_MS) {
            sleepGain = remaining.toFloat() / SLEEP_FADE_MS
            applyAppVolume()
            handler.postDelayed(sleepTick, SLEEP_FADE_STEP_MS)
        } else {
            handler.postDelayed(sleepTick, (remaining - SLEEP_FADE_MS).coerceAtMost(1_000L))
        }
    }

    private fun isNight(): Boolean = forSleep || preferences?.let { NightRules.isNight(it) } == true

    private fun ensureNightTimer() {
        if (!isNight()) { nightTimerDeclined = false; return }
        if (nightTimerDeclined || (preferences?.nightTimer != true && !forSleep)) return
        if (sleepEndOfVideo || sleepDeadline > 0L || !isSounding()) return
        renewNightTimer()
    }

    private fun renewNightTimer() {
        nightTimerRunning = true
        restoreSleepGain()
        handler.removeCallbacks(sleepTick)
        sleepDeadline = SystemClock.elapsedRealtime() + NightRules.TIMER_MINUTES * 60_000L
        sleepChoice = -1
        handler.post(sleepTick)
    }

    /** A press: somebody is watching, so the place counts and the night timer starts again. */
    private fun noteAwake() {
        lastPressAt = SystemClock.elapsedRealtime()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (prepared) { awakeFile = current; awakePosition = positionMs() }
        watchedSinceAwake.clear()
        if (nightTimerRunning && sleepDeadline > 0L) renewNightTimer() else ensureNightTimer()
    }

    /** The timer ran out at night: back to the last press, and nothing after it counts as watched. */
    private fun returnToAwakePlace() {
        if (!isNight()) return
        val file = awakeFile ?: return
        watchedSinceAwake.forEach { resumeStore.setWatched(it, false) }
        watchedSinceAwake.clear()
        if (file == current) {
            val length = lengthMs()
            if (awakePosition < positionMs()) {
                resumeStore.save(file.absolutePath, awakePosition, length)
                if (audioOnly != null) runCatching { audioOnly?.seekTo(awakePosition.toInt()) }
                else videoView.seekTo(awakePosition.toInt())
            }
        } else {
            current?.let { resumeStore.setWatched(it.absolutePath, false) }
            resumeStore.save(file.absolutePath, awakePosition, 0L)
        }
    }

    private fun restoreSleepGain() {
        if (sleepGain == 1f) return
        sleepGain = 1f
        applyAppVolume()
    }

    // ---- sound with the screen off -----------------------------------------------

    private fun positionMs(): Long = runCatching {
        audioOnly?.let { if (audioOnlyReady) it.currentPosition.toLong() else resumeAt } ?: videoView.currentPosition.toLong()
    }.getOrDefault(0L)

    private fun lengthMs(): Long = runCatching {
        audioOnly?.let { if (audioOnlyReady) it.duration.toLong() else 0L } ?: videoView.duration.toLong()
    }.getOrDefault(0L)

    private fun isSounding(): Boolean =
        runCatching { audioOnly?.let { audioOnlyReady && it.isPlaying } ?: videoView.isPlaying }.getOrDefault(false)

    private var resumeAt = 0L

    /** The film's own sound, from where the picture stopped. A file it cannot open simply stays paused. */
    private fun startAudioOnly(from: Long = positionMs()) {
        pausedWhilePlayingAt = Long.MIN_VALUE / 2
        val file = current ?: return
        if (audioOnly != null || isFinishing) return
        resumeAt = from
        audioOnlyReady = false
        foreground = this
        requestFocus()
        val sound = MediaPlayer()
        audioOnly = sound
        runCatching {
            sound.setAudioStreamType(AudioManager.STREAM_MUSIC)
            sound.setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
            sound.setDataSource(file.absolutePath)
            sound.setOnPreparedListener {
                if (audioOnly !== it) return@setOnPreparedListener
                audioOnlyReady = true
                prepared = true
                applyAppVolume()
                if (resumeAt > 0L) it.seekTo(resumeAt.toInt())
                it.start()
            }
            sound.setOnCompletionListener { if (audioOnly === it) onCompleted() }
            sound.setOnErrorListener { _, what, extra ->
                logVideo("sound without picture failed what=$what extra=$extra")
                releaseAudioOnly()
                true
            }
            sound.prepareAsync()
        }.onFailure {
            logVideo("sound without picture failed: ${it.javaClass.simpleName}")
            releaseAudioOnly()
        }
    }

    private fun releaseAudioOnly() {
        val sound = audioOnly ?: return
        audioOnly = null
        audioOnlyReady = false
        runCatching { sound.release() }
    }

    private fun logVideo(message: String) {
        runCatching { (application as Y2Application).container.logger.warn("Video", message) }
    }

    // ---- lifecycle -------------------------------------------------------------

    override fun onResume() {
        super.onResume()
        foreground = this
        lock.refresh(palette)
        handler.postDelayed({ lock.refresh(palette) }, 300)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (audioOnly != null) {
            // The picture takes over again from the sound.
            val sounding = isSounding()
            val at = positionMs()
            current?.let { resumeStore.save(it.absolutePath, at, lengthMs()) }
            releaseAudioOnly()
            stayPausedOnPrepare = !sounding
            if (current != shownFile) {
                current?.let(::play)
                stayPausedOnPrepare = !sounding
            } else if (videoView.duration > 0) {
                videoView.seekTo(at.toInt())
                if (sounding) videoView.start()
            }
        }
    }

    /** A transport key from a headset or Bluetooth remote. */
    private fun onRemoteMediaKey(keyCode: Int) {
        noteAwake()
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> togglePlayPause()
            KeyEvent.KEYCODE_MEDIA_PLAY -> if (!isSounding()) togglePlayPause()
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> if (isSounding()) pauseVideo()
            KeyEvent.KEYCODE_MEDIA_NEXT -> skip(1)
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> skip(-1)
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seekBy(SHORT_SEEK_FORWARD_MS)
            KeyEvent.KEYCODE_MEDIA_REWIND -> seekBy(SHORT_SEEK_BACK_MS)
        }
    }

    override fun onPause() {
        if (foreground === this) foreground = null
        // Screen off, or another app in front: stop where we are.
        stayPausedOnPrepare = true
        hideMenu()
        val sounding = prepared && videoView.isPlaying
        if (sounding) videoView.pause()
        saveResume()
        showOsd(sticky = true)
        if (sounding && !isFinishing) {
            // Either the screen is already off here, or the news of it comes in a moment.
            pausedWhilePlayingAt = SystemClock.elapsedRealtime()
            @Suppress("DEPRECATION")
            val screenOn = (getSystemService(Context.POWER_SERVICE) as PowerManager).isScreenOn
            if (!screenOn) startAudioOnly()
        }
        super.onPause()
    }

    override fun finish() {
        saveResume()
        // The night timer starts itself again wherever playback goes next.
        val remaining = if (nightTimerRunning) 0L else sleepRemainingMs()
        setResult(RESULT_OK, Intent().putExtra(EXTRA_SLEEP_REMAINING, remaining))
        super.finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (foreground === this) foreground = null
        runCatching { unregisterReceiver(screenOffReceiver) }
        releaseAudioOnly()
        runCatching { videoView.stopPlayback() }
        abandonFocus()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_PATH = "path"
        private const val EXTRA_PLAYLIST = "playlist"
        private const val EXTRA_SLEEP_REMAINING = "sleep_remaining_ms"
        private const val EXTRA_FOR_SLEEP = "for_sleep"
        /** An episode that ends this long after the last press was slept through. */
        private const val ASLEEP_AFTER_MS = 10L * 60_000L
        private const val MENU_TIMEOUT_MS = 8_000L
        private const val SLEEP_FADE_MS = 45_000L
        private const val SLEEP_FADE_STEP_MS = 100L
        private const val END_OF_VIDEO = -1
        /** Off, end of video, then minutes. */
        private val SLEEP_CHOICES = listOf(0, END_OF_VIDEO, 15, 30, 45, 60, 90, 120)
        private const val OSD_TIMEOUT_MS = 3_000L
        private const val SHORT_SEEK_BACK_MS = -10_000L
        private const val SHORT_SEEK_FORWARD_MS = 30_000L
        private const val HELD_SEEK_BACK_MS = -30_000L
        private const val HELD_SEEK_FORWARD_MS = 60_000L
        private const val HELD_SEEK_EVERY_REPEATS = 4
        private const val LONG_PRESS_MS = 600L
        private const val LONG_PRESS_REPEATS = 12

        @Volatile private var foreground: VideoActivity? = null

        /**
         * Called by Y2Player's media-button receiver. Returns true when a video is
         * in front, in which case music must not react. Keypad events are already
         * delivered to the activity directly and are only swallowed here.
         */
        fun consumeMediaKey(event: KeyEvent, fromLocalKeypad: Boolean, volumeDirection: Int? = null): Boolean {
            val activity = foreground ?: return false
            if (volumeDirection != null) {
                // With the screen off only this path hears the volume buttons.
                if (event.action == KeyEvent.ACTION_DOWN) activity.runOnUiThread {
                    if (activity.audioOnly != null) { activity.noteAwake(); activity.adjustVolume(volumeDirection) }
                }
                return true
            }
            if (!fromLocalKeypad && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val code = event.keyCode
                activity.runOnUiThread { if (!activity.isFinishing) activity.onRemoteMediaKey(code) }
            }
            return true
        }

        fun intent(context: Context, path: String, folderVideos: List<String>, sleepRemainingMs: Long = 0L,
            forSleep: Boolean = false): Intent =
            Intent(context, VideoActivity::class.java)
                .putExtra(EXTRA_PATH, path)
                .putStringArrayListExtra(EXTRA_PLAYLIST, ArrayList(folderVideos))
                .putExtra(EXTRA_SLEEP_REMAINING, sleepRemainingMs)
                .putExtra(EXTRA_FOR_SLEEP, forSleep)

        /** Time left on a minutes sleep timer when the video closed; 0 when none is running. */
        fun sleepRemainingMs(result: Intent?): Long = result?.getLongExtra(EXTRA_SLEEP_REMAINING, 0L) ?: 0L
    }
}
