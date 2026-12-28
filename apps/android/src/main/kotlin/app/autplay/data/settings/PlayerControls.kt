package app.autplay.data.settings

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import app.autplay.application.voice.PlayerVolume

data class PlayerControls(
    val volume: PlayerVolume = PlayerVolume(),
    val voiceEnabled: Boolean = false,
    val revision: Long = 0,
)

internal val volumePercent = intPreferencesKey("player_volume_percent")
internal val volumeMuted = booleanPreferencesKey("player_volume_muted")
internal val volumeStep = intPreferencesKey("player_volume_step")
internal val voiceEnabled = booleanPreferencesKey("player_voice_enabled")
internal val controlsRevision = longPreferencesKey("player_controls_revision")

internal fun readPlayerControls(prefs: Preferences) = PlayerControls(
    PlayerVolume(prefs[volumePercent] ?: 100, prefs[volumeMuted] ?: false, prefs[volumeStep] ?: 10),
    prefs[voiceEnabled] ?: false, prefs[controlsRevision] ?: 0,
)
