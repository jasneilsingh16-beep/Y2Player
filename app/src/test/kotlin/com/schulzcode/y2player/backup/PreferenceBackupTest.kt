package com.schulzcode.y2player.backup

import com.schulzcode.y2player.core.model.AudioQualityMode
import com.schulzcode.y2player.core.model.AlbumSortOrder
import com.schulzcode.y2player.core.model.TrackSortOrder
import com.schulzcode.y2player.core.model.YearSortOrder
import com.schulzcode.y2player.core.state.PlayerPreferencesState
import com.schulzcode.y2player.input.HapticLevel
import com.schulzcode.y2player.playback.CrossfadeMode
import com.schulzcode.y2player.playback.ReplayGainMode
import com.schulzcode.y2player.playback.VolumeCurve
import com.schulzcode.y2player.playback.VolumeMode
import org.junit.Assert.assertEquals
import org.junit.Test

class PreferenceBackupTest {
    @Test fun everyApplicationSettingSurvivesSerializationAndAColdRead() {
        val expected = PlayerPreferencesState(
            uiSoundEffectsEnabled = true,
            verboseDiagnostics = true,
            volumeMode = VolumeMode.PERCEPTUAL,
            volumeLevel = 13,
            replayGainMode = ReplayGainMode.TRACK_WHEN_SHUFFLING,
            hapticLevel = HapticLevel.STRONG,
            wrapLists = false,
            keepScreenOnWhilePlaying = true,
            extraTrackInfo = true,
            showFmRadio = true,
            lightTheme = true,
            localKeysWhileScreenOff = true,
            seekWhenLocked = true,
            pauseOnDisconnect = false,
            resumePosition = false,
            sortOrder = TrackSortOrder.RECENT,
            albumSortOrder = AlbumSortOrder.YEAR_DESCENDING,
            yearSortOrder = YearSortOrder.OLDEST_FIRST,
            gaplessEnabled = false,
            crossfadeMs = 6_000,
            crossfadeMode = CrossfadeMode.WHILE_SHUFFLING,
            pauseResumeFadeMs = 300,
            seekStepMs = 60_000,
            longSeekStepMs = 60_000,
            previousRestartThresholdMs = 6_000,
            duckOnFocusLoss = false,
            audioQualityMode = AudioQualityMode.DIRECT_DAC,
            audioEffectsEnabled = true,
            equalizerPreset = -1,
            equalizerBandLevelsMb = listOf(-3_000, -300, 0, 300, 3_000),
            bassStrength = 1_000,
            loudnessGainMb = 300,
            balance = -100
        )
        val persistedBackupFields = PreferenceBackup.encode(expected).toMap()
        assertEquals(expected, PreferenceBackup.decode(persistedBackupFields))
    }

    @Test fun oldBackupLevelsMoveOntoThePhoneShapedCurve() {
        val old = PreferenceBackup.encode(
            PlayerPreferencesState(volumeMode = VolumeMode.PERCEPTUAL, volumeLevel = 20)
        ).toMutableMap().apply { remove("volume_curve") }

        // Level 20 was 24 dB down on the old even curve; level 11 is 24.6 dB down on the new one.
        assertEquals(11, PreferenceBackup.decode(old).volumeLevel)
        assertEquals(VolumeCurve.STEPS, PreferenceBackup.decode(old + ("volume_level" to "40")).volumeLevel)
        assertEquals(0, PreferenceBackup.decode(old + ("volume_level" to "0")).volumeLevel)
        // A backup made on the new curve is left alone.
        assertEquals(20, PreferenceBackup.decode(old + ("volume_curve" to "2")).volumeLevel)
    }

    @Test fun oldBackupsReceiveStableDefaultsForNewSortingPolicies() {
        val oldFields = PreferenceBackup.encode(PlayerPreferencesState()).toMutableMap().apply {
            remove("album_sort_order")
            remove("year_sort_order")
            remove("show_fm_radio")
            remove("seek_when_locked")
        }

        val decoded = PreferenceBackup.decode(oldFields)
        assertEquals(AlbumSortOrder.TITLE, decoded.albumSortOrder)
        assertEquals(YearSortOrder.NEWEST_FIRST, decoded.yearSortOrder)
        assertEquals(false, decoded.showFmRadio)
        assertEquals(false, decoded.seekWhenLocked)
    }
}
