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
    val seriesEnabled: Boolean = false,
)

internal val volumePercent = intPreferencesKey("player_volume_percent")
internal val volumeMuted = booleanPreferencesKey("player_volume_muted")
internal val volumeStep = intPreferencesKey("player_volume_step")
internal val voiceEnabled = booleanPreferencesKey("player_voice_enabled")
internal val seriesEnabled = booleanPreferencesKey("player_voice_series_enabled")
internal val controlsRevision = longPreferencesKey("player_controls_revision")

internal fun readPlayerControls(prefs: Preferences): PlayerControls {
    val defaults = PlayerVolume()
    val enabled = prefs[voiceEnabled] ?: false
    return PlayerControls(
        volume = PlayerVolume(
            percent = prefs[volumePercent] ?: defaults.percent,
            muted = prefs[volumeMuted] ?: defaults.muted,
            step = prefs[volumeStep] ?: defaults.step,
        ),
        voiceEnabled = enabled,
        revision = prefs[controlsRevision] ?: 0,
        seriesEnabled = enabled && prefs[seriesEnabled] == true,
    )
}
