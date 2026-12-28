package app.autplay.voice

import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.edit
import app.autplay.application.voice.PlayerVolume
import app.autplay.data.settings.DataStoreNonSecretSettingsStore
import app.autplay.data.settings.PlayerControls
import app.autplay.data.settings.seriesEnabled
import app.autplay.data.settings.volumeMuted
import app.autplay.data.settings.volumePercent
import app.autplay.data.settings.volumeStep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceSettingsStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun defaultsAndExistingVolumeAreIndependentOfSeriesOptIn() = runBlocking {
        val job = SupervisorJob()
        val file = folder.root.resolve("voice.preferences_pb")
        val preferences = PreferenceDataStoreFactory.create(
            storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) { file.toOkioPath() },
            scope = CoroutineScope(job + Dispatchers.IO),
        )
        try {
            val store = DataStoreNonSecretSettingsStore(preferences)
            assertEquals(PlayerControls(PlayerVolume(60, false, 10)), store.playerControls.first())
            preferences.edit {
                it[volumePercent] = 100
                it[volumeMuted] = true
                it[volumeStep] = 7
            }
            assertEquals(PlayerVolume(100, true, 7), store.playerControls.first().volume)
            store.editPlayerControls { it.copy(voiceEnabled = true) }
            assertFalse(store.playerControls.first().seriesEnabled)
            store.editPlayerControls { it.copy(seriesEnabled = true) }
            val series = store.playerControls.first()
            assertTrue(series.seriesEnabled)
            store.editPlayerControls { it.copy(voiceEnabled = false) }
            assertFalse(preferences.data.first()[seriesEnabled] == true)
            assertEquals(series.revision + 1, store.playerControls.first().revision)
            store.editPlayerControls { it.copy(seriesEnabled = true) }
            store.editPlayerControls { it.copy(voiceEnabled = true, volume = it.volume.copy(percent = 0)) }
            val restored = store.playerControls.first()
            assertFalse(restored.seriesEnabled)
            assertEquals(PlayerVolume(0, true, 7), restored.volume)
        } finally {
            job.cancelAndJoin()
        }
    }
}
