package com.schulzcode.y2player.ui

import android.app.Activity
import android.app.AlarmManager
import android.content.ComponentName
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import com.schulzcode.y2player.BuildConfig
import com.schulzcode.y2player.R
import com.schulzcode.y2player.Y2Application
import com.schulzcode.y2player.bluetooth.BluetoothController
import com.schulzcode.y2player.backup.UserDataBackupManager
import com.schulzcode.y2player.core.model.AudioQualityMode
import com.schulzcode.y2player.core.model.PlaybackStatus
import com.schulzcode.y2player.core.model.SleepTimerMode
import com.schulzcode.y2player.core.state.ClockState
import com.schulzcode.y2player.core.state.AppAction
import com.schulzcode.y2player.core.state.AppEffect
import com.schulzcode.y2player.core.state.AppStore
import com.schulzcode.y2player.core.state.AlphabetNavigation
import com.schulzcode.y2player.core.state.ListNavigationPolicy
import com.schulzcode.y2player.core.state.code
import com.schulzcode.y2player.core.state.Screen
import com.schulzcode.y2player.core.state.ScreenContent
import com.schulzcode.y2player.diagnostics.DiagnosticLogger
import com.schulzcode.y2player.diagnostics.DiagnosticsRepository
import com.schulzcode.y2player.fm.FmState
import com.schulzcode.y2player.diagnostics.Ev
import com.schulzcode.y2player.diagnostics.EventLog
import com.schulzcode.y2player.diagnostics.Sev
import com.schulzcode.y2player.diagnostics.Sub
import com.schulzcode.y2player.input.HapticController
import com.schulzcode.y2player.input.HapticLevel
import com.schulzcode.y2player.input.HapticPolicy
import com.schulzcode.y2player.input.HardwareKeyGate
import com.schulzcode.y2player.input.InputProbe
import com.schulzcode.y2player.input.Y2InputController
import com.schulzcode.y2player.library.LibraryRepository
import com.schulzcode.y2player.playback.LocalVolumeKeyPolicy
import com.schulzcode.y2player.playback.PlaybackService
import com.schulzcode.y2player.playback.VolumeCurve
import com.schulzcode.y2player.playback.VolumeMode
import com.schulzcode.y2player.playback.VolumeModeTransfer
import com.schulzcode.y2player.safe.SafeModeManager
import com.schulzcode.y2player.settings.AppPreferences
import com.schulzcode.y2player.settings.DisplayController
import com.schulzcode.y2player.settings.SystemHapticsController
import com.schulzcode.y2player.settings.UiSoundEffectsController
import com.schulzcode.y2player.storage.StorageMonitor
import com.schulzcode.y2player.storage.Y2StoragePaths
import com.schulzcode.y2player.core.state.KirtanShuffle
import com.schulzcode.y2player.core.state.ShabadIndex
import com.schulzcode.y2player.core.state.SleepPicker
import com.schulzcode.y2player.input.PocketLock
import com.schulzcode.y2player.video.VideoActivity
import com.schulzcode.y2player.video.VideoLibrary
import com.schulzcode.y2player.video.VideoResumeStore
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

@Suppress("DEPRECATION")
class MainActivity : Activity() {
    private lateinit var store: AppStore
    private lateinit var libraryRepository: LibraryRepository
    private lateinit var diagnosticsRepository: DiagnosticsRepository
    private lateinit var preferences: AppPreferences
    private lateinit var displayController: DisplayController
    private lateinit var systemHapticsController: SystemHapticsController
    private lateinit var uiSoundEffectsController: UiSoundEffectsController
    private lateinit var bluetoothController: BluetoothController
    private var bluetoothUiActive = false
    private var uiStarted = false
    private lateinit var safeModeManager: SafeModeManager
    private lateinit var playerView: Y2PlayerView
    private lateinit var inputController: Y2InputController
    private lateinit var hapticController: HapticController
    private lateinit var storageMonitor: StorageMonitor
    private lateinit var eventLog: EventLog
    private lateinit var logger: DiagnosticLogger
    private lateinit var backupManager: UserDataBackupManager
    @Volatile private var pendingBackupPreview: UserDataBackupManager.Preview? = null
    /** Restore was chosen mid-scan: it runs once the card is indexed, so its tracks can be found. */
    private var restoreAfterScan = false
    /** The card's automatic backup: kept up to date as the player is used, offered back once after an install. */
    private val cardMirror by lazy { getSharedPreferences("card_mirror", Context.MODE_PRIVATE) }
    private var restoreCheckRunning = false
    private var clockCheckDone = false
    private var clockCheckRunning = false
    private var clockCheckTries = 0
    private var lastAutoBackupAt = Long.MIN_VALUE / 2
    /** Unbinding happens before a backup started on the way out has read the history. */
    @Volatile private var lastPlaybackBinder: PlaybackService.LocalBinder? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val backgroundExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue(8),
        { runnable -> Thread(runnable, "y2-ui-work").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy()
    )

    private var playbackBinder: PlaybackService.LocalBinder? = null
    private var playbackBound = false
    private var stateListenerRegistered = false
    private var startupSafeModeDeadline = 0L
    private var lastTransientMessage: String? = null
    private var lastKeepScreenOn = false
    private var lastAvailabilityRevision = Long.MIN_VALUE
    private var screenReceiverRegistered = false
    private var clockReceiverRegistered = false
    /** Minutes of a sleep timer handed back by a video, applied once playback is bound again. */
    private var pendingSleepMinutes: Int? = null
    @Volatile private var destroyed = false

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            playbackBinder?.cancelVolumeKeyRepeat()
            HardwareKeyGate.invalidateScreenState()
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> playerView.setTextAnimationsVisible(false)
                Intent.ACTION_SCREEN_ON -> playerView.setTextAnimationsVisible(true)
            }
        }
    }

    // The status bar clock and Date & Time read the time from state, refreshed on
    // the system's minute tick and whenever the time or zone is changed.
    private val clockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_TIMEZONE_CHANGED) java.util.TimeZone.setDefault(null)
            publishClock()
        }
    }

    private fun publishClock() {
        store.dispatch(AppAction.ClockChanged(ClockState(System.currentTimeMillis(), java.util.TimeZone.getDefault().id)))
    }

    private var lastBedtime = false
    private lateinit var lock: PocketLockView
    private fun lockPalette() = Y2Palette.of(store.state.preferences.skinId == "classic-light", ScreenContent.isBedtime(store.state))
    private val refreshLockRunnable = Runnable { lock.refresh(lockPalette()) }

    private val stateListener = AppStore.StateListener { state ->
        playerView.render(state)
        val bedtime = ScreenContent.isBedtime(state)
        if (bedtime != lastBedtime) {
            lastBedtime = bedtime
            displayController.capForBedtime(bedtime)
        }
        val keepScreenOn = state.preferences.keepScreenOnWhilePlaying && state.playback.status == PlaybackStatus.PLAYING
        if (keepScreenOn != lastKeepScreenOn) {
            lastKeepScreenOn = keepScreenOn
            if (keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        if (state.transientMessage != lastTransientMessage) {
            lastTransientMessage = state.transientMessage
            mainHandler.removeCallbacks(clearMessageRunnable)
            val timeoutMs = Y2UiLogic.statusMessageTimeoutMs(state.transientMessage)
            if (timeoutMs > 0L) mainHandler.postDelayed(clearMessageRunnable, timeoutMs)
        }
        evaluateBluetoothUi()
    }

    private val clearMessageRunnable = Runnable { store.dispatch(AppAction.ShowMessage(null)) }
    private val endAlphabetScrubRunnable = Runnable { store.dispatch(AppAction.EndAlphabetScrub) }
    private val markStableRunnable = Runnable { safeModeManager.markStartupStable() }
    private val effectListener = AppStore.EffectListener(::handleEffect)

    private val actionLogger = AppStore.ActionListener { action, state ->
        val wheel = action is AppAction.WheelMoved || action is AppAction.AlphabetMoved
        if (wheel) {
            eventLog.logRateLimited(
                "wheel_action", WHEEL_LOG_WINDOW_MS,
                Sev.DEBUG, Sub.REDUCER, Ev.ACTION,
                "action" to action.code,
                "screen" to state.currentScreen.code,
                "index" to state.selectedIndex
            )
        } else {
            eventLog.debug(
                Sub.REDUCER, Ev.ACTION,
                "action" to action.code,
                "screen" to state.currentScreen.code,
                "index" to state.selectedIndex
            )
        }
    }

    private val libraryListener = LibraryRepository.Listener { state ->
        store.dispatch(AppAction.LibraryChanged(state))
        if (!state.isScanning && state.lastScanAt != null) {
            offerCardRestore()
            val shabads = store.state.shabads
            if (!shabads.isEmpty) backgroundExecutor.execute { shabads.prepare(state) }
        }
        if (restoreAfterScan && !state.isScanning) {
            restoreAfterScan = false
            handleEffect(AppEffect.ImportBackup)
        }
        if (state.availabilityRevision != lastAvailabilityRevision) {
            lastAvailabilityRevision = state.availabilityRevision
            playbackBinder?.reconcileAvailability(state.availableTrackIds)
        }
        if (!state.isScanning && !safeModeManager.isSafeMode()) {
            libraryRepository.requestInitialScan()
        }
    }

    private val diagnosticsListener = DiagnosticsRepository.Listener { state ->
        store.dispatch(AppAction.DiagnosticsChanged(state))
    }

    private val playbackListener = PlaybackService.Listener { snapshot ->
        store.dispatch(AppAction.PlaybackChanged(snapshot))
    }

    private val fmListener: (FmState) -> Unit = { state ->
        store.dispatch(AppAction.FmChanged(state))
    }

    private val bluetoothListener = BluetoothController.Listener { state ->
        store.dispatch(AppAction.BluetoothChanged(state))
    }

    private val storageListener = StorageMonitor.Listener { device ->
        store.dispatch(AppAction.DeviceChanged(device.copy(hapticsAvailable = hapticController.available)))
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (!playbackBound || !uiStarted) return
            playbackBinder = service as? PlaybackService.LocalBinder
            playbackBinder?.let { lastPlaybackBinder = it }
            playbackBinder?.addListener(playbackListener)
            playbackBinder?.setFmListener(fmListener)
            playbackBinder?.applyPreferences(preferences.snapshot())
            val library = libraryRepository.snapshot()
            lastAvailabilityRevision = library.availabilityRevision
            playbackBinder?.reconcileAvailability(library.availableTrackIds)
            applyPendingSleepTimer()
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            playbackBinder?.removeListener(playbackListener)
            playbackBinder?.setFmListener(null)
            playbackBinder = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyThemeResource()
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LOW_PROFILE
        volumeControlStream = AudioManager.STREAM_MUSIC

        val container = (application as Y2Application).container
        eventLog = container.eventLog
        logger = container.logger
        store = container.appStore
        libraryRepository = container.libraryRepository
        diagnosticsRepository = container.diagnosticsRepository
        preferences = container.preferences
        mainHandler.post { if (!destroyed) reloadSkins() }
        backupManager = UserDataBackupManager(
            database = container.database,
            preferences = preferences,
            history = object : UserDataBackupManager.HistoryStore {
                override fun records(): List<String> = (playbackBinder ?: lastPlaybackBinder)?.historyRecords()
                    ?: error("Playback is starting")
                override fun replace(records: List<String>): Boolean = playbackBinder?.replaceHistoryRecords(records)
                    ?: false
            },
            appVersion = BuildConfig.VERSION_NAME,
            rootsProvider = Y2StoragePaths::availableRoots,
            playedEpisodes = { com.schulzcode.y2player.library.PlayedEpisodeStore(applicationContext).all() },
            restorePlayedEpisodes = { keys ->
                com.schulzcode.y2player.library.PlayedEpisodeStore(applicationContext).set(keys, true)
                libraryRepository.refreshAudiobookProgress()
            },
            videoProgress = { VideoResumeStore(applicationContext).export() },
            restoreVideoProgress = { VideoResumeStore(applicationContext).restore(it) }
        )
        safeModeManager = container.safeModeManager
        val startupSafeMode = safeModeManager.beginUiStartup()
        displayController = DisplayController(this)
        systemHapticsController = SystemHapticsController(this)
        uiSoundEffectsController = UiSoundEffectsController(this)
        bluetoothController = container.bluetoothController
        if (startupSafeMode) bluetoothController.stop()
        hapticController = container.hapticController
        hapticController.setLevel(preferences.snapshot().hapticLevel)
        inputController = Y2InputController(
            dispatch = ::dispatchInput,
            wheelAccelerationAllowed = {
                val current = store.state
                ListNavigationPolicy.allowsAcceleration(current.currentScreen, ScreenContent.rows(current).size)
            },
            alphabetScrubAllowed = { AlphabetNavigation.allowsScrubbing(store.state) }
        )
        playerView = Y2PlayerView(this, { action -> store.dispatch(action) }, container.artworkLoader)
        playerView.isSoundEffectsEnabled = preferences.snapshot().uiSoundEffectsEnabled
        setContentView(playerView)
        lock = PocketLockView.attach(this)
        loadShabads()
        screenReceiverRegistered = runCatching {
            registerReceiver(
                screenStateReceiver,
                IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }
            )
            true
        }.getOrDefault(false)
        clockReceiverRegistered = runCatching {
            registerReceiver(
                clockReceiver,
                IntentFilter(Intent.ACTION_TIME_TICK).apply {
                    addAction(Intent.ACTION_TIME_CHANGED)
                    addAction(Intent.ACTION_TIMEZONE_CHANGED)
                }
            )
            true
        }.getOrDefault(false)
        startupSafeModeDeadline = SystemClock.uptimeMillis() + SAFE_MODE_KEY_WINDOW_MS

        storageMonitor = container.storageMonitor

        val snapshotStore = container.appStore
        eventLog.setStateProvider {
            val current = snapshotStore.state
            linkedMapOf<String, Any?>(
                "status" to current.playback.status.name,
                "route" to current.playback.outputRoute.name,
                "shuffle" to current.playback.shuffleEnabled,
                "repeat" to current.playback.repeatMode.name,
                "queueLen" to current.playback.queue.size,
                "charging" to current.device.charging,
                "battery" to current.device.batteryPercent,
                "scanning" to current.library.isScanning,
                "safeMode" to current.safeMode
            )
        }
        eventLog.info(Sub.ACTIVITY, Ev.ACTIVITY_CREATE, "safeMode" to startupSafeMode)

        store.addEffectListener(effectListener)
        store.addActionListener(actionLogger)
        libraryRepository.addListener(libraryListener, emitImmediately = false)
        diagnosticsRepository.addListener(diagnosticsListener, emitImmediately = false)
        bluetoothController.addListener(bluetoothListener)
        storageMonitor.addListener(storageListener)
        store.dispatch(AppAction.SafeModeChanged(safeModeManager.isSafeMode()))
        store.dispatch(AppAction.PreferencesChanged(preferences.snapshot()))
        store.dispatch(AppAction.DisplayChanged(displayController.snapshot()))
        if (!startupSafeMode) libraryRepository.loadCached()

        mainHandler.postDelayed(markStableRunnable, STARTUP_STABLE_DELAY_MS)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (inputAllowed(KeyEvent.KEYCODE_HOME)) {
            store.dispatch(AppAction.NavigateHome)
        }
    }

    override fun onStart() {
        super.onStart()
        eventLog.debug(Sub.ACTIVITY, Ev.ACTIVITY_START)
        uiStarted = true
        registerVisibleStateListeners()
        bindPlaybackServiceIfNeeded()
        evaluateBluetoothUi()
    }

    override fun onResume() {
        super.onResume()
        HardwareKeyGate.invalidateScreenState()
        eventLog.debug(Sub.ACTIVITY, Ev.ACTIVITY_RESUME)
        val currentPreferences = preferences.snapshot()
        val systemHaptics = systemHapticsController.suppress()
        if (!systemHaptics.success) logger.warn("Settings", systemHaptics.message)
        storageMonitor.publish()
        store.dispatch(AppAction.DisplayChanged(displayController.snapshot()))
        store.dispatch(AppAction.PreferencesChanged(currentPreferences))
        publishClock()
        if (!safeModeManager.isSafeMode()) store.dispatch(AppAction.BluetoothChanged(bluetoothController.snapshot()))
        playerView.isSoundEffectsEnabled = currentPreferences.uiSoundEffectsEnabled
        val uiSounds = currentPreferences.uiSoundEffectsEnabled
        val controller = uiSoundEffectsController
        backgroundExecutor.execute { controller.apply(uiSounds) }
        hapticController.setLevel(currentPreferences.hapticLevel)
        playerView.setTextAnimationsVisible(true)
        lock.refresh(lockPalette())
        // The news of the screen coming on can land just after this.
        mainHandler.postDelayed(refreshLockRunnable, 300)
        if (store.state.shabads.isEmpty) loadShabads()
        restoreClockFromCard()
        (store.state.currentScreen as? Screen.Videos)?.let { loadVideos(it.path) }
        // Coming back from a video changes what Continue offers.
        refreshVideoProgress()
    }

    private fun refreshVideoProgress() {
        val resume = VideoResumeStore(applicationContext)
        backgroundExecutor.execute {
            val items = resume.inProgress()
            mainHandler.post { if (!destroyed) store.dispatch(AppAction.VideoProgressLoaded(items)) }
        }
    }

    override fun onPause() {
        eventLog.debug(Sub.ACTIVITY, Ev.ACTIVITY_PAUSE)
        playerView.setTextAnimationsVisible(false)
        super.onPause()
    }

    override fun onStop() {
        eventLog.debug(Sub.ACTIVITY, Ev.ACTIVITY_STOP)
        // The screen going off stops the activity too, so this runs many times a day.
        autoBackup("stop")
        uiStarted = false
        evaluateBluetoothUi()
        unbindPlaybackServiceIfNeeded()
        unregisterVisibleStateListeners()
        inputController.resetHeldKeys()
        mainHandler.removeCallbacks(endAlphabetScrubRunnable)
        store.dispatch(AppAction.EndAlphabetScrub)
        HardwareKeyGate.invalidateScreenState()
        super.onStop()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        playerView.trimMemory()
        ScreenContent.clearCachedRows()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            playerView.trimMemory()
            ScreenContent.clearCachedRows()
        }
    }

    private var skinsLoading = false

    private fun loadVideos(path: String?) {
        val resume = VideoResumeStore(applicationContext)
        backgroundExecutor.execute {
            val items = runCatching {
                VideoLibrary.load(path, Y2StoragePaths.availableRoots(), resume::get, resume::isWatched, resume::lastWatched)
            }.getOrElse {
                logger.warn("Video", "listing failed: ${it.javaClass.simpleName}")
                emptyList()
            }
            mainHandler.post { if (!destroyed) store.dispatch(AppAction.VideosLoaded(path, items)) }
        }
    }

    private fun reloadSkins() {
        if (skinsLoading) return
        skinsLoading = true
        val context = applicationContext
        backgroundExecutor.execute {
            val result = runCatching { com.schulzcode.y2player.skin.SkinRepository.load(context) }.getOrElse {
                com.schulzcode.y2player.skin.SkinLoadResult(emptyMap(), listOf("Skin loading failed: ${it.message}"))
            }
            mainHandler.post {
                if (!destroyed) {
                    skinsLoading = false
                    val catalog = com.schulzcode.y2player.skin.SkinRepository.publish(result)
                    store.dispatch(AppAction.SkinsChanged(catalog))
                    if (catalog.errors.isNotEmpty()) showMessage("Some skins could not load. See Settings → Interface → Display → Skin.")
                }
            }
        }
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacks(clearMessageRunnable)
        mainHandler.removeCallbacks(endAlphabetScrubRunnable)
        mainHandler.removeCallbacks(markStableRunnable)
        unbindPlaybackServiceIfNeeded()
        libraryRepository.removeListener(libraryListener)
        diagnosticsRepository.removeListener(diagnosticsListener)
        bluetoothController.removeListener(bluetoothListener)
        storageMonitor.removeListener(storageListener)
        eventLog.info(Sub.ACTIVITY, Ev.ACTIVITY_DESTROY, "finishing" to isFinishing)
        unregisterVisibleStateListeners()
        store.removeEffectListener(effectListener)
        store.removeActionListener(actionLogger)
        if (screenReceiverRegistered) runCatching { unregisterReceiver(screenStateReceiver) }
        if (clockReceiverRegistered) runCatching { unregisterReceiver(clockReceiver) }
        playerView.release()
        backgroundExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val remappedVolumeDirection = LocalVolumeKeyPolicy.direction(
            event.keyCode,
            event.scanCode,
            HardwareKeyGate.isLocalKeypad(event.deviceId)
        )
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
            remappedVolumeDirection != null
        ) {
            // A hold can cross the display boundary. Foreground framework
            // repeats take over immediately so the screen-off fallback cannot
            // add a second stream of adjustments.
            playbackBinder?.cancelVolumeKeyRepeat()
            if (remappedVolumeDirection != null &&
                !HardwareKeyGate.accept(event, HardwareKeyGate.Source.ACTIVITY)
            ) return true
            if (event.action == KeyEvent.ACTION_DOWN) {
                val direction = remappedVolumeDirection
                    ?: if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) 1 else -1
                playbackBinder?.userActive()
                handleEffect(AppEffect.AdjustVolume(direction))
            }
            return true
        }
        if (!inputAllowed(event.keyCode)) return true
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount >= 3 && SystemClock.uptimeMillis() <= startupSafeModeDeadline
        ) {
            handleEffect(AppEffect.EnterSafeMode)
            return true
        }
        if (lock.handle(event, lockPalette())) return true
        if (!HardwareKeyGate.accept(event, HardwareKeyGate.Source.ACTIVITY)) return true
        if (BuildConfig.DEBUG) InputProbe.log("ACTIVITY", event)
        return if (inputController.handle(event)) true else super.dispatchKeyEvent(event)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (inputAllowed(KeyEvent.KEYCODE_BACK) && !PocketLock.locked) dispatchInput(AppAction.Back)
    }

    private fun handleEffect(effect: AppEffect) {
        when (effect) {
            AppEffect.FmOpen -> requirePlayback { it.fmOpen() }
            AppEffect.FmClose -> requirePlayback { it.fmClose() }
            is AppEffect.FmTune -> requirePlayback { it.fmTuneBy(effect.steps) }
            is AppEffect.FmSeek -> requirePlayback { it.fmSeek(effect.up) }
            AppEffect.FmTogglePower -> requirePlayback {
                val fm = store.state.fm
                if (fm.powered) it.fmStop() else it.fmStart(fm.frequencyKhz)
            }
            is AppEffect.PlayCollection ->
                requirePlayback { it.playCollection(effect.trackIds, effect.startIndex, effect.shuffled, effect.fromStart) }
            is AppEffect.PlayQueueEntry -> requirePlayback { it.playQueueEntry(effect.entryId) }
            is AppEffect.RemoveQueueEntry -> requirePlayback { it.removeQueueEntry(effect.entryId) }
            is AppEffect.MoveQueueEntry -> requirePlayback { it.moveQueueEntry(effect.entryId, effect.delta) }
            is AppEffect.PromoteQueueEntry -> requirePlayback { it.promoteQueueEntry(effect.entryId) }
            is AppEffect.PlayNext -> { requirePlayback { it.playNext(effect.trackIds) }; showMessage("Added to Play Next") }
            is AppEffect.AddToUpNext -> {
                requirePlayback { it.addToUpNext(effect.trackIds, effect.shuffled) }
                showMessage(if (effect.shuffled) "Added shuffled to Up Next" else "Added to Up Next")
            }
            AppEffect.ClearUpNext -> requirePlayback { it.clearUpNext() }
            AppEffect.ClearRemaining -> requirePlayback { it.clearRemaining() }
            AppEffect.ClearQueue -> requirePlayback { it.clearQueue() }
            AppEffect.TogglePlayback -> requirePlayback { it.togglePlayback() }
            AppEffect.NextTrack -> requirePlayback { it.next() }
            AppEffect.PreviousTrack -> requirePlayback { it.previous() }
            AppEffect.ToggleShuffle -> requirePlayback { it.toggleShuffle() }
            AppEffect.CycleRepeat -> requirePlayback { it.cycleRepeat() }
            is AppEffect.SeekBy -> requirePlayback { it.seekBy(effect.deltaMs) }
            is AppEffect.AdjustVolume -> adjustVolume(effect.direction)
            AppEffect.RequestLibraryScan -> when {
                safeModeManager.isSafeMode() -> showMessage("Scanning is disabled in Safe Mode")
                else -> { libraryRepository.scan(); showMessage("Library scan started") }
            }
            AppEffect.ShuffleAll -> {
                val tracks = store.state.library.musicTracks.filterNot { it.decodeFailed }
                if (tracks.isEmpty()) showMessage("No music found") else requirePlayback { binder ->
                    binder.playCollectionShuffled(tracks.map { track -> track.id })
                }
            }
            AppEffect.ShuffleKirtan -> {
                val database = (application as Y2Application).container.database
                val state = store.state
                backgroundExecutor.execute {
                    val heard = runCatching { database.loadLastPlayed() }.getOrDefault(emptyMap())
                    val ids = KirtanShuffle.pool(state, heard, System.currentTimeMillis())
                    mainHandler.post {
                        if (destroyed) return@post
                        if (ids.isEmpty()) showMessage("No kirtan found") else requirePlayback { it.playCollectionShuffled(ids) }
                    }
                }
            }
            AppEffect.PickForSleep -> pickForSleep()
            is AppEffect.ToggleFavorite -> { libraryRepository.toggleFavorite(effect.trackId); showMessage("Favourite updated") }
            AppEffect.CreatePlaylist -> { libraryRepository.createPlaylist(); showMessage("Playlist created") }
            is AppEffect.CreatePlaylistWithTrack -> { libraryRepository.createPlaylistWithTrack(effect.trackId); showMessage("Playlist created") }
            is AppEffect.AddTrackToPlaylist -> { libraryRepository.addTrackToPlaylist(effect.playlistId, effect.trackId); showMessage("Added to playlist") }
            is AppEffect.RemoveTrackFromPlaylist -> libraryRepository.removeTrackFromPlaylist(effect.playlistId, effect.trackId)
            is AppEffect.DeletePlaylist -> { libraryRepository.deletePlaylist(effect.playlistId); showMessage("Playlist deleted") }
            AppEffect.ImportM3uPlaylists -> libraryRepository.importM3uPlaylists { result ->
                showMessage("Imported ${result.imported} playlists · ${result.matchedTracks} tracks")
            }
            AppEffect.ExportM3uPlaylists -> libraryRepository.exportM3uPlaylists { result ->
                showMessage(if (result.directory == null) "No writable music storage" else "Exported ${result.exported} playlists")
            }

            is AppEffect.SetBluetoothEnabled -> showOperation(bluetoothController.setEnabled(effect.enabled))
            AppEffect.StartBluetoothScan -> showOperation(bluetoothController.startScan())
            AppEffect.StopBluetoothScan -> showOperation(bluetoothController.stopScan())
            AppEffect.RefreshBluetoothService -> showOperation(bluetoothController.refreshA2dpProxy())
            is AppEffect.ActivateBluetoothDevice -> showOperation(bluetoothController.activateDevice(effect.address))
            is AppEffect.ForgetBluetoothDevice -> showOperation(bluetoothController.forgetDevice(effect.address))

            is AppEffect.SetBrightness -> {
                val message = displayController.setBrightness(effect.percent)
                store.dispatch(AppAction.DisplayChanged(displayController.snapshot()))
                showMessage(message)
            }
            is AppEffect.SetScreenTimeout -> {
                val message = displayController.setTimeout(effect.timeoutMs)
                store.dispatch(AppAction.DisplayChanged(displayController.snapshot()))
                showMessage(message)
            }
            AppEffect.ToggleUiSoundEffects -> {
                val value = preferences.toggleUiSoundEffects()
                applyPlaybackPreferences(value)
                showMessage(uiSoundEffectsController.apply(value.uiSoundEffectsEnabled).message)
            }
            AppEffect.ToggleVerboseDiagnostics -> {
                val value = preferences.toggleVerboseDiagnostics()
                applyPlaybackPreferences(value)
                eventLog.setEnabled(value.verboseDiagnostics)
                logger.setVerbose(value.verboseDiagnostics)
                eventLog.warn(Sub.DIAG, Ev.ACTION, "verbose" to value.verboseDiagnostics)
                showMessage(if (value.verboseDiagnostics) "Verbose diagnostics on" else "Verbose diagnostics off")
            }
            AppEffect.ToggleKeepScreenOn -> applyPlaybackPreferences(preferences.toggleKeepScreenOn())
            AppEffect.ToggleExtraTrackInfo -> applyPlaybackPreferences(preferences.toggleExtraTrackInfo())
            AppEffect.ToggleShowFmRadio -> applyPlaybackPreferences(preferences.toggleShowFmRadio())
            AppEffect.ToggleEnhanceSound -> applyPlaybackPreferences(preferences.toggleEnhanceSound())
            is AppEffect.SetSkin -> applyPlaybackPreferences(preferences.setSkin(effect.id))
            AppEffect.ReloadSkins -> reloadSkins()
            is AppEffect.SetBalance -> applyPlaybackPreferences(preferences.setBalance(effect.balance))
            AppEffect.ToggleLocalKeysWhileScreenOff ->
                applyPlaybackPreferences(preferences.toggleLocalKeysWhileScreenOff())
            AppEffect.ToggleSeekWhenLocked -> applyPlaybackPreferences(preferences.toggleSeekWhenLocked())
            AppEffect.TogglePauseOnDisconnect -> applyPlaybackPreferences(preferences.togglePauseOnDisconnect())
            AppEffect.ToggleResumePosition -> applyPlaybackPreferences(preferences.toggleResumePosition())
            AppEffect.ToggleGapless -> applyPlaybackPreferences(preferences.toggleGapless())
            AppEffect.CycleCrossfade -> applyPlaybackPreferences(preferences.cycleCrossfade())
            AppEffect.CycleCrossfadeMode -> applyPlaybackPreferences(preferences.cycleCrossfadeMode())
            AppEffect.CyclePauseFade -> applyPlaybackPreferences(preferences.cyclePauseFade())
            AppEffect.CycleSeekStep -> applyPlaybackPreferences(preferences.cycleSeekStep())
            AppEffect.CycleLongSeekStep -> applyPlaybackPreferences(preferences.cycleLongSeekStep())
            AppEffect.CyclePreviousThreshold -> applyPlaybackPreferences(preferences.cyclePreviousThreshold())
            AppEffect.ToggleDuckOnFocusLoss -> applyPlaybackPreferences(preferences.toggleDuckOnFocusLoss())
            AppEffect.CycleHapticLevel -> {
                val value = preferences.cycleHapticLevel()
                applyPlaybackPreferences(value)
                hapticController.setLevel(value.hapticLevel)
                showMessage(
                    if (value.hapticLevel == HapticLevel.OFF) "Haptics off"
                    else "Haptics ${value.hapticLevel.label.lowercase()}"
                )
            }
            AppEffect.ToggleWrapLists -> applyPlaybackPreferences(preferences.toggleWrapLists())
            AppEffect.CycleVolumeMode -> cycleVolumeMode()
            AppEffect.CycleReplayGain -> applyPlaybackPreferences(preferences.cycleReplayGain())
            is AppEffect.SetSleepTimer -> requirePlayback { it.setSleepTimer(effect.mode, effect.minutes) }
            AppEffect.CycleAudioQuality -> {
                val value = preferences.cycleAudioQuality()
                applyPlaybackPreferences(value)
                showMessage(
                    if (value.audioQualityMode == AudioQualityMode.DIRECT_DAC) {
                        "Direct DAC unavailable; using standard AudioTrack output"
                    } else {
                        "Balanced AudioTrack output enabled"
                    }
                )
            }
            AppEffect.ToggleAudioEffects -> applyPlaybackPreferences(preferences.toggleAudioEffects())
            is AppEffect.SetEqualizerPreset -> {
                val presetCount = store.state.playback.audioEffects.presetNames.size
                applyPlaybackPreferences(preferences.setEqualizerPreset(effect.index, presetCount))
            }
            is AppEffect.SetEqualizerBand -> {
                val effects = store.state.playback.audioEffects
                applyPlaybackPreferences(
                    preferences.setEqualizerBand(
                        effect.index,
                        effect.levelMb,
                        effects.bandMinMb,
                        effects.bandMaxMb,
                        effects.bandFrequenciesHz.size
                    )
                )
            }
            AppEffect.CycleBassStrength -> applyPlaybackPreferences(preferences.cycleBassStrength())
            AppEffect.CycleLoudnessGain -> applyPlaybackPreferences(preferences.cycleLoudnessGain())
            is AppEffect.SetSortOrder -> applyPlaybackPreferences(preferences.setSortOrder(effect.order))
            is AppEffect.SetAlbumSortOrder -> applyPlaybackPreferences(preferences.setAlbumSortOrder(effect.order))
            is AppEffect.SetYearSortOrder -> applyPlaybackPreferences(preferences.setYearSortOrder(effect.order))

            AppEffect.RefreshPlaybackHistory -> refreshPlaybackHistory()
            AppEffect.RefreshAudiobooks -> libraryRepository.refreshAudiobookProgress()
            is AppEffect.ClearAudiobookProgress -> {
                val binder = playbackBinder
                if (binder == null) showMessage("Playback is starting") else binder.clearAudiobookProgress(effect.folderKey) { success ->
                    if (success) {
                        libraryRepository.refreshAudiobookProgress()
                        showMessage("Progress cleared")
                    } else showMessage("Could not clear progress")
                }
            }
            is AppEffect.SetEpisodesPlayed -> backgroundExecutor.execute {
                com.schulzcode.y2player.library.PlayedEpisodeStore(applicationContext).set(effect.keys, effect.played)
                libraryRepository.refreshAudiobookProgress()
                showMessage(effect.message)
            }
            is AppEffect.SetAudiobookEpisode -> {
                val binder = playbackBinder
                if (binder == null) showMessage("Playback is starting") else binder.setAudiobookEpisode(effect.folderKey, effect.trackId) { success ->
                    if (success) {
                        libraryRepository.refreshAudiobookProgress()
                        showMessage(effect.message)
                    } else showMessage("Could not change progress")
                }
            }
            AppEffect.ClearPlaybackHistory -> {
                val binder = playbackBinder
                if (binder == null) showMessage("Playback is starting") else binder.clearHistory { cleared ->
                    showMessage(if (cleared) "Playback history cleared" else "No history to clear")
                    diagnosticsRepository.setPlaybackHistory(0, 0)
                }
            }
            AppEffect.ExportDiagnostics -> backgroundExecutor.execute {
                diagnosticsRepository.export().onSuccess { file -> showMessage("Saved ${file.name}") }
                    .onFailure { showMessage(it.message ?: "Export failed") }
            }
            AppEffect.ClearDiagnostics -> backgroundExecutor.execute {
                diagnosticsRepository.clear()
                    .onSuccess { showMessage("Diagnostic log cleared") }
                    .onFailure { showMessage(it.message ?: "Could not clear diagnostic log") }
            }
            AppEffect.ExportBackup -> {
                val binder = playbackBinder
                if (binder == null) showMessage("Playback is starting") else binder.prepareBackupExport {
                    backgroundExecutor.execute {
                        backupManager.export().onSuccess { result ->
                            mainHandler.post {
                                store.dispatch(AppAction.BackupChanged(
                                    store.state.backup.copy(exportedPath = result.file.absolutePath)
                                ))
                            }
                            showMessage("Backup saved · ${result.references} references")
                        }.onFailure { showMessage(it.message ?: "Backup export failed") }
                    }
                }
            }
            AppEffect.InspectBackup -> backgroundExecutor.execute {
                backupManager.preview().onSuccess { preview ->
                    pendingBackupPreview = preview
                    mainHandler.post { store.dispatch(AppAction.BackupImportReady(preview.summary)) }
                }.onFailure { showMessage(it.message ?: "Backup is invalid") }
            }
            AppEffect.ImportBackup -> {
                val binder = playbackBinder
                val preview = pendingBackupPreview
                when {
                    binder == null -> showMessage("Playback is starting")
                    preview == null -> showMessage("Select Import Backup again to validate the file")
                    libraryRepository.snapshot().isScanning -> {
                        restoreAfterScan = true
                        showMessage("Restoring when the card scan finishes")
                    }
                    else -> binder.prepareBackupImport {
                        backgroundExecutor.execute {
                            backupManager.import(preview).onSuccess { result ->
                                pendingBackupPreview = null
                                libraryRepository.reloadUserData {
                                    val restored = preferences.snapshot()
                                    applyPlaybackPreferences(restored)
                                    eventLog.setEnabled(restored.verboseDiagnostics)
                                    logger.setVerbose(restored.verboseDiagnostics)
                                    hapticController.setLevel(restored.hapticLevel)
                                    playerView.isSoundEffectsEnabled = restored.uiSoundEffectsEnabled
                                    binder.finishBackupImport(restored) {
                                        val unresolved = if (result.unresolvedReferences == 0) "all tracks resolved"
                                        else "${result.unresolvedReferences} tracks missing"
                                        showMessage("Backup restored · ${result.restoredReferences} references · $unresolved")
                                    }
                                }
                            }.onFailure { error ->
                                pendingBackupPreview = null
                                binder.finishBackupImport(preferences.snapshot()) {
                                    showMessage(error.message ?: "Backup import failed; previous data kept")
                                }
                            }
                        }
                    }
                }
            }
            AppEffect.ResetLibrary -> {
                val binder = playbackBinder
                if (binder == null) showMessage("Playback is starting") else binder.prepareLibraryReset {
                    libraryRepository.resetLibrary(rescan = !safeModeManager.isSafeMode()) {
                        diagnosticsRepository.setPlaybackHistory(0, 0)
                        showMessage(if (safeModeManager.isSafeMode()) "Library reset" else "Library reset · scanning")
                    }
                }
            }
            AppEffect.EnterSafeMode -> {
                safeModeManager.forceSafeMode()
                libraryRepository.cancelScan("safe mode")
                bluetoothUiActive = false
                bluetoothController.stop()
                requirePlayback { it.setSafeMode(true) }
                store.dispatch(AppAction.SafeModeChanged(true))
                showMessage("Safe Mode enabled")
            }
            AppEffect.ExitSafeMode -> {
                safeModeManager.exitSafeMode()
                store.dispatch(AppAction.SafeModeChanged(false))
                requirePlayback { it.setSafeMode(false) }
                libraryRepository.scan()
                showMessage("Safe Mode disabled")
            }

            is AppEffect.LoadVideos -> loadVideos(effect.path)
            AppEffect.RefreshVideoProgress -> refreshVideoProgress()
            is AppEffect.SetVideoWatched -> {
                val resume = VideoResumeStore(applicationContext)
                if (effect.folder) VideoLibrary.videosIn(java.io.File(effect.path)).forEach { resume.setWatched(it, effect.watched) }
                else resume.setWatched(effect.path, effect.watched)
            }
            AppEffect.OpenShabad -> startActivity(Intent(this, com.schulzcode.y2player.gurbani.ShabadActivity::class.java))
            is AppEffect.SetVideosUnwatchedFrom -> {
                val resume = VideoResumeStore(applicationContext)
                val file = java.io.File(effect.path)
                VideoLibrary.siblings(file).dropWhile { it != file.absolutePath }.forEach { resume.setWatched(it, false) }
            }
            is AppEffect.PlayVideo -> openVideo(effect.path, effect.folderVideos, forSleep = false)
            AppEffect.ToggleNightTimer -> applyPlaybackPreferences(preferences.toggleNightTimer())
            AppEffect.TogglePocketLock -> {
                PocketLock.release()
                applyPlaybackPreferences(preferences.togglePocketLock())
            }
            AppEffect.Toggle24HourClock -> applyPlaybackPreferences(preferences.toggle24HourClock())
            AppEffect.ToggleStatusClock -> applyPlaybackPreferences(preferences.toggleStatusClock())
            is AppEffect.SetBedtime -> applyPlaybackPreferences(preferences.setBedtime(effect.startHour))
            is AppEffect.SetWakeTime -> applyPlaybackPreferences(preferences.setWakeTime(effect.hour))
            is AppEffect.SetDateTime -> setDateTime(effect)
            is AppEffect.SetTimeZone -> setTimeZone(effect.id)
            AppEffect.OpenAndroidSettings -> {
                val settings = Intent(android.provider.Settings.ACTION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { startActivity(settings) }
                    .onFailure { showMessage("Android Settings is not available on this firmware") }
            }
        }
    }

    private fun openVideo(path: String, folderVideos: List<String>, forSleep: Boolean) {
        // One output at a time: music pauses and stays exactly where it was.
        // A running sleep timer moves to the video and comes back afterwards.
        var sleepRemainingMs = 0L
        playbackBinder?.let { binder ->
            val snapshot = binder.snapshot()
            if (snapshot.status == PlaybackStatus.PLAYING || snapshot.status == PlaybackStatus.PREPARING) binder.togglePlayback()
            val deadline = snapshot.sleepTimerDeadlineElapsedMs
            if (snapshot.sleepTimerMode == SleepTimerMode.MINUTES && deadline != null) {
                // The night timer starts itself in the video; only a chosen one moves over.
                if (!binder.isNightTimer && !forSleep) sleepRemainingMs = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                binder.handOverSleepTimer()
            }
        }
        runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(
                VideoActivity.intent(this, path, folderVideos, sleepRemainingMs, forSleep),
                VIDEO_REQUEST
            )
        }.onFailure { showMessage("Videos could not open") }
    }

    /** One thing at random to fall asleep to; pressing For Sleep again draws another. */
    private fun pickForSleep() {
        val state = store.state
        val resume = VideoResumeStore(applicationContext)
        val memory = getSharedPreferences("sleep_picker", Context.MODE_PRIVATE)
        backgroundExecutor.execute {
            val files = runCatching { sleepVideos(resume) }.getOrDefault(emptyList())
            val pools = SleepPicker.videoPools(files) + SleepPicker.talkPool(state)
            val recent = memory.getString("recent", "").orEmpty().split('\n').filter(String::isNotEmpty)
            val pick = SleepPicker.draw(pools, recent)
            if (pick != null) memory.edit().putString("recent", (listOf(pick.id) + recent).take(SLEEP_MEMORY).joinToString("\n")).apply()
            mainHandler.post {
                if (destroyed) return@post
                when (pick) {
                    null -> showMessage("Nothing to pick from yet")
                    is SleepPicker.Pick.Video -> openVideo(pick.path, pick.playlist, forSleep = true)
                    is SleepPicker.Pick.Talk -> requirePlayback {
                        it.playCollection(pick.trackIds, pick.startIndex)
                        it.startNightTimer()
                        showMessage(listOfNotNull("For sleep: ${pick.title}", pick.detail).joinToString(" · "))
                    }
                }
            }
        }
    }

    private fun sleepVideos(resume: VideoResumeStore): List<SleepPicker.VideoFile> {
        val started = resume.inProgress(limit = Int.MAX_VALUE).associateBy { it.path }
        return Y2StoragePaths.availableRoots().mapNotNull { VideoLibrary.videoRoot(it.directory) }.flatMap { root ->
            VideoLibrary.videosIn(root).map { path ->
                SleepPicker.VideoFile(
                    path.removePrefix(root.absolutePath).trimStart('/'), path,
                    started[path]?.positionMs ?: 0L, started[path]?.updatedAt ?: 0L, resume.isWatched(path)
                )
            }
        }
    }

    private var shabadsLoading = false

    /** Read off the UI thread and away from its worker: a couple of seconds on this processor. */
    private fun loadShabads() {
        if (shabadsLoading) return
        shabadsLoading = true
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val root = Y2StoragePaths.roots.firstOrNull { it.id == ShabadIndex.CARD && Y2StoragePaths.isAvailable(it) }
            val index = root?.let { com.schulzcode.y2player.gurbani.ShabadIndexLoader.load(java.io.File(it.directory, com.schulzcode.y2player.gurbani.GurbaniText.RELATIVE_PATH)) }
            // Grouping six thousand recordings is done here, not under the first held Centre.
            index?.prepare(libraryRepository.snapshot())
            mainHandler.post {
                shabadsLoading = false
                if (!destroyed && index != null) store.dispatch(AppAction.ShabadsLoaded(index))
            }
        }, "y2-shabads").apply { isDaemon = true }.start()
    }

    private fun dispatchInput(action: AppAction) {
        val wheel = action is AppAction.WheelMoved || action is AppAction.AlphabetMoved
        val adjustsNowPlayingVolume = action is AppAction.WheelMoved &&
            store.state.currentScreen == Screen.NowPlaying && store.state.selectedIndex == 0
        if (wheel) playerView.onNavigationInput()
        val accepted = playerView.handleSkinInput(action) || store.dispatch(action)
        playbackBinder?.userActive()
        if (action is AppAction.AlphabetMoved) {
            mainHandler.removeCallbacks(endAlphabetScrubRunnable)
            if (store.state.alphabetScrub != null) {
                mainHandler.postDelayed(endAlphabetScrubRunnable, ALPHABET_SCRUB_TIMEOUT_MS)
            }
        } else if (action is AppAction.WheelMoved) {
            mainHandler.removeCallbacks(endAlphabetScrubRunnable)
        }
        if (accepted && !adjustsNowPlayingVolume) pulseAcceptedAction()
    }

    private fun adjustVolume(direction: Int) {
        if (store.state.preferences.volumeMode != VolumeMode.PERCEPTUAL) {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val before = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            // No FLAG_SHOW_UI: Android's own pop-up covered the screen; the slim bar replaces it.
            audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (direction > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                0
            )
            val after = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (after != before) pulseAcceptedAction()
            val maximum = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            playerView.showVolume(after * 100 / maximum)
            return
        }
        val before = store.state.preferences.volumeLevel
        val value = preferences.adjustVolumeLevel(direction)
        // At either end the bar still shows, so a press is never met with nothing.
        playerView.showVolume(VolumeCurve.percentForLevel(value.volumeLevel))
        if (value.volumeLevel == before) return
        applyPlaybackPreferences(value)
        pulseAcceptedAction()
        eventLog.logRateLimited(
            "volume_level",
            VOLUME_LOG_WINDOW_MS,
            Sev.DEBUG,
            Sub.PLAYBACK,
            Ev.VOLUME_LEVEL,
            "level" to value.volumeLevel,
            "pct" to VolumeCurve.percentForLevel(value.volumeLevel)
        )
    }

    private fun pulseAcceptedAction() {
        if (HapticPolicy.shouldPulse(
                store.state.preferences.hapticLevel,
                hapticController.available,
                accepted = true
            )
        ) hapticController.acceptedAction()
    }

    private fun refreshPlaybackHistory() {
        val binder = playbackBinder ?: return
        backgroundExecutor.execute {
            val summary = binder.historySummary()
            diagnosticsRepository.setPlaybackHistory(summary.sessions, summary.bytes)
        }
    }

    private fun cycleVolumeMode() {
        val binder = playbackBinder
        if (binder == null) {
            showMessage("Playback is starting")
            return
        }
        val current = preferences.snapshot()
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val systemMaximum = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(0)
        val nextMode = current.volumeMode.next()
        val transferredAppLevel: Int
        val targetSystemIndex: Int
        if (nextMode == VolumeMode.PERCEPTUAL) {
            transferredAppLevel = VolumeModeTransfer.appLevelFromSystemIndex(
                audioManager.getStreamVolume(AudioManager.STREAM_MUSIC),
                systemMaximum
            )
            targetSystemIndex = systemMaximum
        } else {
            transferredAppLevel = VolumeCurve.STEPS
            targetSystemIndex = VolumeModeTransfer.systemIndexFromAppLevel(
                current.volumeLevel,
                systemMaximum
            )
        }

        val value = preferences.setVolumeMode(nextMode, transferredAppLevel)
        playerView.isSoundEffectsEnabled = value.uiSoundEffectsEnabled
        store.dispatch(AppAction.PreferencesChanged(value))
        binder.applyVolumeModeTransition(value, targetSystemIndex)
        eventLog.info(
            Sub.PLAYBACK,
            Ev.VOLUME_MODE,
            "mode" to value.volumeMode.storageId,
            "app_level" to value.volumeLevel,
            "system_target" to targetSystemIndex,
            "system_max" to systemMaximum
        )
        showMessage(
            if (value.volumeMode == VolumeMode.PERCEPTUAL) {
                "In-app volume · transferred to ${VolumeCurve.percentForLevel(value.volumeLevel)}%"
            } else {
                "System volume · transferred to Android music stream"
            }
        )
    }

    private fun inputAllowed(keyCode: Int): Boolean = HardwareKeyGate.isInputAllowed(
        context = this,
        keyCode = keyCode,
        localKeysWhileScreenOff = this::preferences.isInitialized &&
            preferences.snapshot().localKeysWhileScreenOff
    )

    private fun applyThemeResource() {
        val lightTheme = runCatching {
            (application as Y2Application).container.preferences.snapshot().lightTheme
        }.getOrDefault(false)
        if (lightTheme) setTheme(R.style.AppTheme_Light)
    }

    private fun applyPlaybackPreferences(value: com.schulzcode.y2player.core.state.PlayerPreferencesState) {
        playerView.isSoundEffectsEnabled = value.uiSoundEffectsEnabled
        store.dispatch(AppAction.PreferencesChanged(value))
        playbackBinder?.applyPreferences(value)
    }

    @Deprecated("Platform callback")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != VIDEO_REQUEST) return
        val remaining = VideoActivity.sleepRemainingMs(data)
        if (remaining > 0L) {
            pendingSleepMinutes = ((remaining + 59_999L) / 60_000L).toInt()
            applyPendingSleepTimer()
        }
    }

    // The video ran while this activity was stopped and unbound, so the binder may
    // still be connecting; onServiceConnected calls this again.
    private fun applyPendingSleepTimer() {
        val minutes = pendingSleepMinutes ?: return
        val binder = playbackBinder ?: return
        pendingSleepMinutes = null
        binder.setSleepTimer(SleepTimerMode.MINUTES, minutes)
    }

    /**
     * Y2Player ships in priv-app, so KitKat grants it SET_TIME and SET_TIME_ZONE.
     * The Y2 has no network time, which leaves this the only way to set the clock.
     *
     * AlarmManager sets the time from system_server. SystemClock.setCurrentTimeMillis
     * writes /dev/alarm from this process, which only system and radio may open, so
     * on KitKat it fails even with the permission. It is kept only as a fallback.
     */
    private fun setDateTime(effect: AppEffect.SetDateTime) {
        val calendar = java.util.GregorianCalendar(java.util.TimeZone.getDefault())
        calendar.set(effect.year, effect.month - 1, effect.day, effect.hour, effect.minute, 0)
        calendar.set(java.util.Calendar.MILLISECOND, 0)
        val target = calendar.timeInMillis
        runCatching { (getSystemService(Context.ALARM_SERVICE) as AlarmManager).setTime(target) }
            .onFailure { logger.warn("Clock", "alarm set time failed: ${it.javaClass.simpleName}") }
        if (!clockNear(target)) {
            runCatching { SystemClock.setCurrentTimeMillis(target) }
                .onFailure { logger.warn("Clock", "set time failed: ${it.javaClass.simpleName}") }
        }
        val applied = clockNear(target)
        publishClock()
        showMessage(if (applied) "Time set" else "The time could not be set")
    }

    /**
     * Once, after the first full scan of a fresh install: put back what the card's
     * newest backup holds (settings, playlists, progress, history, the time zone),
     * since the install wiped them. Until this has run, nothing is backed up
     * automatically, so the card's copy is never overwritten by an empty player.
     */
    private fun offerCardRestore() {
        if (restoreCheckRunning || cardMirror.getBoolean(KEY_RESTORE_CHECKED, false)) return
        if (playbackBinder == null) return
        restoreCheckRunning = true
        backgroundExecutor.execute {
            val preview = backupManager.newestPreview().getOrNull()
            mainHandler.post {
                restoreCheckRunning = false
                cardMirror.edit().putBoolean(KEY_RESTORE_CHECKED, true).apply()
                logger.info("Backup", "install restore offered=${preview != null} file=${preview?.file?.name}")
                if (destroyed || preview == null) return@post
                restoreTimeZone(preview.document.settings[UserDataBackupManager.TIME_ZONE_KEY])
                pendingBackupPreview = preview
                handleEffect(AppEffect.ImportBackup)
            }
        }
    }

    /**
     * The Y2 keeps no time through a reflash: it comes back years behind. The card's
     * automatic backup is refreshed every few minutes of use and carries the moment it
     * was written, so a clock earlier than that is wrong, and that moment is far closer
     * to now. Looked for as soon as the player opens, and again every few seconds until
     * the card can be read: waiting for the whole library first left the clock wrong
     * after every install. It is still only roughly right, so Date & Time opens with it.
     */
    private fun restoreClockFromCard() {
        if (clockCheckDone || clockCheckRunning) return
        clockCheckRunning = true
        clockCheckTries += 1
        Thread({
            val cardReady = Y2StoragePaths.roots.any { it.id == ShabadIndex.CARD && Y2StoragePaths.isAvailable(it) }
            val saved = if (cardReady) backupManager.lastSavedMoment() else null
            mainHandler.post {
                clockCheckRunning = false
                if (destroyed || clockCheckDone) return@post
                if (saved == null) {
                    if (clockCheckTries < CLOCK_CHECK_TRIES) {
                        mainHandler.postDelayed({ if (!destroyed) restoreClockFromCard() }, CLOCK_CHECK_AGAIN_MS)
                    } else {
                        clockCheckDone = true
                        logger.warn("Clock", "nothing on the card to check against cardReady=$cardReady")
                    }
                    return@post
                }
                clockCheckDone = true
                if (System.currentTimeMillis() >= saved.atUtcMs) return@post
                restoreTimeZone(saved.timeZone)
                runCatching { (getSystemService(Context.ALARM_SERVICE) as AlarmManager).setTime(saved.atUtcMs) }
                    .onFailure { logger.warn("Clock", "restore time failed: ${it.javaClass.simpleName}") }
                if (!clockNear(saved.atUtcMs)) runCatching { SystemClock.setCurrentTimeMillis(saved.atUtcMs) }
                    .onFailure { logger.warn("Clock", "restore time failed: ${it.javaClass.simpleName}") }
                val applied = clockNear(saved.atUtcMs)
                logger.info("Clock", "restored from card applied=$applied tries=$clockCheckTries")
                publishClock()
                store.dispatch(AppAction.ShowDateTime)
                showMessage(if (applied) "The clock was put back to when the player was last used. Set the right time here."
                    else "The clock is wrong and could not be put back. Set the time here.")
            }
        }, "y2-clock").apply { isDaemon = true }.start()
    }

    private fun restoreTimeZone(id: String?) {
        if (id.isNullOrBlank() || id == java.util.TimeZone.getDefault().id) return
        runCatching {
            (getSystemService(Context.ALARM_SERVICE) as AlarmManager).setTimeZone(id)
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(id))
        }.onFailure { logger.warn("Clock", "restore zone failed: ${it.javaClass.simpleName}") }
        publishClock()
    }

    /** Refreshes the card's automatic backup, at most every few minutes. */
    private fun autoBackup(reason: String) {
        if (!cardMirror.getBoolean(KEY_RESTORE_CHECKED, false) || pendingBackupPreview != null) return
        // A backup written with the clock years behind would lose the moment it is put back from.
        if (!clockCheckDone) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastAutoBackupAt < AUTO_BACKUP_INTERVAL_MS) return
        val binder = playbackBinder ?: return
        lastAutoBackupAt = now
        binder.prepareBackupExport {
            backgroundExecutor.execute {
                backupManager.export(automatic = true)
                    .onSuccess { logger.info("Backup", "automatic reason=$reason references=${it.references}") }
                    .onFailure { logger.warn("Backup", "automatic failed reason=$reason: ${it.message}") }
            }
        }
    }

    private fun clockNear(target: Long): Boolean = kotlin.math.abs(System.currentTimeMillis() - target) < 60_000L

    private fun setTimeZone(id: String) {
        val applied = runCatching {
            (getSystemService(Context.ALARM_SERVICE) as AlarmManager).setTimeZone(id)
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(id))
        }.onFailure { logger.warn("Clock", "set zone failed: ${it.javaClass.simpleName}") }.isSuccess
        publishClock()
        showMessage(if (applied) "Time zone set" else "The time zone could not be set")
    }

    private fun requirePlayback(block: (PlaybackService.LocalBinder) -> Unit) {
        val binder = playbackBinder
        if (binder == null) showMessage("Playback is starting") else block(binder)
    }

    private fun showOperation(message: String) {
        showMessage(message)
        store.dispatch(AppAction.BluetoothChanged(bluetoothController.snapshot()))
    }

    private fun bindPlaybackServiceIfNeeded() {
        if (playbackBound) return
        val serviceIntent = Intent(this, PlaybackService::class.java)
        startService(serviceIntent)
        playbackBound = true
        val accepted = runCatching {
            bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!accepted) playbackBound = false
    }

    private fun unbindPlaybackServiceIfNeeded() {
        if (!playbackBound) return
        playbackBinder?.removeListener(playbackListener)
        playbackBinder = null
        runCatching { unbindService(serviceConnection) }
        playbackBound = false
    }

    private fun registerVisibleStateListeners() {
        if (stateListenerRegistered) return
        store.addStateListener(stateListener)
        stateListenerRegistered = true
    }

    private fun unregisterVisibleStateListeners() {
        if (!stateListenerRegistered) return
        store.removeStateListener(stateListener)
        stateListenerRegistered = false
    }

    private fun evaluateBluetoothUi() {
        val wantActive = uiStarted &&
            !safeModeManager.isSafeMode() &&
            store.state.currentScreen == Screen.Bluetooth
        if (wantActive == bluetoothUiActive) return
        bluetoothUiActive = wantActive
        bluetoothController.setUiActive(wantActive)
    }

    private fun showMessage(message: String) {
        if (!destroyed) mainHandler.post { if (!destroyed) store.dispatch(AppAction.ShowMessage(message)) }
    }

    companion object {
        private const val CLOCK_CHECK_TRIES = 30
        private const val CLOCK_CHECK_AGAIN_MS = 10_000L
        private const val KEY_RESTORE_CHECKED = "install_restore_checked"
        private const val AUTO_BACKUP_INTERVAL_MS = 3 * 60_000L
        private const val SAFE_MODE_KEY_WINDOW_MS = 5_000L
        private const val VOLUME_LOG_WINDOW_MS = 5_000L
        private const val WHEEL_LOG_WINDOW_MS = 1_000L
        private const val ALPHABET_SCRUB_TIMEOUT_MS = 420L
        private const val STARTUP_STABLE_DELAY_MS = 10_000L
        /** Picks for sleep not drawn again until this many others have been. */
        private const val SLEEP_MEMORY = 12
        private const val VIDEO_REQUEST = 41
    }
}
