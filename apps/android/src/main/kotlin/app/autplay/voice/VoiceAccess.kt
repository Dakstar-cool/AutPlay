package app.autplay.voice

import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.data.settings.PlayerControls
import kotlinx.coroutines.flow.first

internal fun NonSecretSettings.allowsVoice(owner: ClientEventBinding?): Boolean =
    !accountSignedOut && activeUserId == owner?.userId && activeServerProfileId == owner?.serverProfileId &&
        (owner == null || deviceId == owner.deviceId)

/** Re-read persisted consent and identity after slow preparation, including for device-only volume. */
internal suspend fun NonSecretSettingsStore.checkedVoiceControls(
    owner: ClientEventBinding?,
    series: Boolean,
): PlayerControls {
    val controls = playerControls.first()
    check(controls.voiceEnabled && (!series || controls.seriesEnabled) && settings.first().allowsVoice(owner))
    return controls
}
