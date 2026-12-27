package com.schulzcode.y2player.core.state

import com.schulzcode.y2player.core.model.AudioQualityMode
import com.schulzcode.y2player.core.model.LibraryState
import com.schulzcode.y2player.core.model.PlaybackSnapshot
import com.schulzcode.y2player.core.model.TrackSortOrder
import com.schulzcode.y2player.core.model.AlbumSortOrder
import com.schulzcode.y2player.core.model.YearSortOrder
import com.schulzcode.y2player.diagnostics.DiagnosticsState
import com.schulzcode.y2player.fm.FmState
import com.schulzcode.y2player.input.HapticLevel
import com.schulzcode.y2player.playback.AudioBalance
import com.schulzcode.y2player.playback.CrossfadeMode
import com.schulzcode.y2player.playback.ReplayGainMode
import com.schulzcode.y2player.playback.VolumeCurve
import com.schulzcode.y2player.playback.VolumeMode

enum class BluetoothAdapterMode { UNSUPPORTED, OFF, TURNING_ON, ON, TURNING_OFF }
enum class BluetoothLinkState { DISCONNECTED, CONNECTING, CONNECTED, DISCONNECTING }

data class BluetoothDeviceEntry(
    val address: String,
    val name: String,
    val bonded: Boolean,
    val bonding: Boolean,
    val linkState: BluetoothLinkState = BluetoothLinkState.DISCONNECTED,
    val audioStreaming: Boolean = false
)

data class BluetoothUiState(
    val adapterMode: BluetoothAdapterMode = BluetoothAdapterMode.UNSUPPORTED,
    val isDiscovering: Boolean = false,
    val devices: List<BluetoothDeviceEntry> = emptyList(),
    val pendingOperation: String? = null,
    val lastError: String? = null,
    val profileAudioConnected: Boolean = false,
    val connectedDeviceName: String? = null
) {
    val audioConnected: Boolean
        get() = profileAudioConnected || devices.any { it.linkState == BluetoothLinkState.CONNECTED }
    val audioStreaming: Boolean get() = devices.any { it.audioStreaming }
}

data class StorageVolumeState(
    val id: String,
    val label: String,
    val path: String,
    val available: Boolean,
    val totalBytes: Long = 0,
    val freeBytes: Long = 0
)

data class DeviceState(
    val internalStorageAvailable: Boolean = false,
    val removableStorageAvailable: Boolean = false,
    val storageVolumes: List<StorageVolumeState> = emptyList(),
    val batteryPercent: Int? = null,
    val charging: Boolean = false,
    val deviceModel: String = "Innioasis Y2",
    val androidVersion: String = "Android 4.4",
    val firmwareBuild: String = "Unknown",
    val uptimeMs: Long = 0,
    val hapticsAvailable: Boolean = false
)

data class DisplayState(
    val brightnessPercent: Int = 50,
    val screenTimeoutMs: Int = 60_000
)

/**
 * Wall-clock time as last reported by the activity's minute tick. The reducer
 * and row builders stay pure by reading the time from here, never the system.
 */
data class ClockState(
    val nowMs: Long = 0L,
    val timeZoneId: String = "UTC"
)

data class BackupUiState(
    val exportedPath: String? = null,
    val importPreview: String? = null
)

data class PlayerPreferencesState(
    val uiSoundEffectsEnabled: Boolean = false,
    val verboseDiagnostics: Boolean = false,
    val volumeMode: VolumeMode = VolumeMode.SYSTEM,
    val volumeLevel: Int = VolumeCurve.STEPS,
    val replayGainMode: ReplayGainMode = ReplayGainMode.OFF,
    val hapticLevel: HapticLevel = HapticLevel.OFF,
    val wrapLists: Boolean = true,
    val keepScreenOnWhilePlaying: Boolean = false,
    val extraTrackInfo: Boolean = false,
    val showFmRadio: Boolean = false,
    /** Enhance: the one switch for clean-up, space and fullness on every track. */
    val enhanceSound: Boolean = true,
    val use24HourClock: Boolean = false,
    val showStatusClock: Boolean = true,
    val skinId: String = "classic",
    val lightTheme: Boolean = false,
    val localKeysWhileScreenOff: Boolean = false,
    val seekWhenLocked: Boolean = false,
    val pauseOnDisconnect: Boolean = true,
    val resumePosition: Boolean = true,
    val sortOrder: TrackSortOrder = TrackSortOrder.TITLE,
    val albumSortOrder: AlbumSortOrder = AlbumSortOrder.TITLE,
    val yearSortOrder: YearSortOrder = YearSortOrder.NEWEST_FIRST,
    val gaplessEnabled: Boolean = true,
    val crossfadeMs: Int = 0,
    val crossfadeMode: CrossfadeMode = CrossfadeMode.ALWAYS,
    val pauseResumeFadeMs: Int = 200,
    val seekStepMs: Int = 10_000,
    val longSeekStepMs: Int = 30_000,
    val previousRestartThresholdMs: Int = 4_000,
    val duckOnFocusLoss: Boolean = true,
    val audioQualityMode: AudioQualityMode = AudioQualityMode.BALANCED,
    val audioEffectsEnabled: Boolean = false,
    val equalizerPreset: Int = 0,
    val equalizerBandLevelsMb: List<Int> = emptyList(),
    val bassStrength: Int = 0,
    val loudnessGainMb: Int = 0,
    val balance: Int = AudioBalance.CENTRE,
    /** Hour Bedtime starts, through to 6 am; -1 when it is off. */
    val bedtimeStartHour: Int = -1,
    /** Hour Bedtime ends in the morning: the wake time. */
    val bedtimeEndHour: Int = 6,
    /** At night playback stops half an hour after the last press. */
    val nightTimer: Boolean = true,
    /** After the screen has been off, hold Centre to use the buttons. */
    val pocketLock: Boolean = true
)

fun isProgressOnlyUpdate(previous: PlaybackSnapshot, current: PlaybackSnapshot): Boolean =
    previous.copy(
        positionMs = current.positionMs,
        durationMs = current.durationMs,
        sleepTimerRemainingMs = current.sleepTimerRemainingMs
    ) == current

data class AppState(
    val screenStack: List<ScreenEntry> = listOf(ScreenEntry(Screen.MainMenu)),
    val library: LibraryState = LibraryState(),
    val playback: PlaybackSnapshot = PlaybackSnapshot(),
    val device: DeviceState = DeviceState(),
    val bluetooth: BluetoothUiState = BluetoothUiState(),
    val display: DisplayState = DisplayState(),
    val clock: ClockState = ClockState(),
    val preferences: PlayerPreferencesState = PlayerPreferencesState(),
    val diagnostics: DiagnosticsState = DiagnosticsState(),
    val backup: BackupUiState = BackupUiState(),
    val fm: FmState = FmState(),
    val videos: VideoBrowseState = VideoBrowseState(),
    val skins: com.schulzcode.y2player.skin.SkinCatalogState = com.schulzcode.y2player.skin.SkinCatalogState(),
    /** Which shabad each recording is; empty until the card's Gurbani file is read. */
    val shabads: ShabadIndex = ShabadIndex.EMPTY,
    val safeMode: Boolean = false,
    val transientMessage: String? = null,
    val alphabetScrub: AlphabetScrubState? = null,
    /** Where the playing music was chosen from, such as "Favourites"; null when unknown. */
    val playSource: String? = null
) {
    val currentEntry: ScreenEntry get() = screenStack.last()
    val currentScreen: Screen get() = currentEntry.screen
    val selectedIndex: Int get() = currentEntry.selectedIndex
}

data class AlphabetScrubState(val bucket: Int) {
    val label: String get() = AlphabetNavigation.label(bucket)
}
