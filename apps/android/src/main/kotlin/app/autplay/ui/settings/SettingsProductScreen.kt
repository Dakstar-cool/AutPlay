package app.autplay.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import app.autplay.CheckForAndroidUpdate
import app.autplay.LocalCheckForAndroidUpdate
import app.autplay.R
import app.autplay.application.social.ProfileStatisticsSettingsState
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.StreamQuality
import app.autplay.ui.AppLanguage
import app.autplay.ui.AutPlayDialog
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayPlatformIcon
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.PreferenceSurface
import app.autplay.ui.UiDestination

@Composable
internal fun SettingsProductScreen(
    settings: NonSecretSettings,
    onUpdate: ((NonSecretSettings) -> NonSecretSettings) -> Unit,
    onAppLanguageChange: (AppLanguage) -> Unit,
    onChooseLibraryRoot: () -> Unit,
    onRescanLibraryRoot: () -> Unit,
    onExportSettings: () -> Unit,
    onImportSettings: () -> Unit,
    statisticsSettings: ProfileStatisticsSettingsState = ProfileStatisticsSettingsState.Unavailable,
    statisticsSettingsErrorCode: String? = null,
    onStatisticsVisibilityChange: (Boolean) -> Unit = {},
    onRefreshDeveloperMode: () -> Unit = {},
    onNavigate: (UiDestination) -> Unit,
    trainingConsent: app.autplay.TrainingConsentUi = app.autplay.TrainingConsentUi(),
    page: UiDestination = UiDestination.Settings,
    profileName: String? = null,
    accountSummary: String = stringResource(R.string.settings_account_local_summary),
    onChooseAudio: () -> Unit = {},
    checkConnection: (suspend () -> Unit)? = null,
    lastSyncAtMs: Long? = null,
    editArtistChoices: (() -> Unit)? = null,
) {
    when (page) {
        UiDestination.Settings -> SettingsHome(settings, profileName, accountSummary, editArtistChoices, onNavigate)
        UiDestination.SettingsAppearance -> AppearanceSettings(settings, onUpdate, onAppLanguageChange)
        UiDestination.SettingsPlayback -> PlaybackSettings(settings, onUpdate)
        UiDestination.SettingsAvatar -> ProfileAvatarPage(settings)
        UiDestination.SettingsRecommendations -> RecommendationSettings(settings, editArtistChoices, onNavigate)
        UiDestination.SettingsExclusions -> if (!settings.accountSignedOut) {
            app.autplay.voice.RecommendationExclusions(settings)
        }
        UiDestination.SettingsMusic -> PhoneMusicTools(settings, onChooseAudio, onChooseLibraryRoot, onRescanLibraryRoot)
        UiDestination.SettingsStorage -> StorageSettings()
        UiDestination.SettingsDownloads -> SettingsPageSurface {
            MeteredDownloadsSwitch(settings.downloadOnMeteredNetwork) { enabled ->
                onUpdate { it.copy(downloadOnMeteredNetwork = enabled) }
            }
        }
        UiDestination.PrivacyAndData -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            StatisticsPrivacy(
                statisticsSettings, settings.activeServerProfileId == null,
                statisticsSettingsErrorCode, onStatisticsVisibilityChange,
            )
            TrainingConsentCard(trainingConsent)
            SettingsPageSurface(stringResource(R.string.settings_transfer)) {
                SettingsHint(stringResource(R.string.settings_transfer_scope))
                SettingsHint(stringResource(R.string.settings_export_privacy))
                Button(onClick = onExportSettings, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.settings_export))
                }
                OutlinedButton(onClick = onImportSettings, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.settings_import))
                }
            }
        }
        UiDestination.SettingsAbout -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PreferenceSurface {
                Column {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                        AboutVersion()
                        LocalCheckForAndroidUpdate.current?.let { AndroidUpdateCheckButton(it) }
                    }
                    SettingsNavigationRow(UiDestination.SettingsDiagnostics, onNavigate)
                }
            }
        }
        UiDestination.SettingsDiagnostics -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val check = app.autplay.data.local.ProfileUpgradeCheck
            val status by check.state.collectAsState()
            if (status.enabled) SettingsPageSurface { UpgradeCheckResults(status, check::stop) }
            SettingsPageSurface(stringResource(R.string.settings_account_connection)) {
                if (checkConnection != null) {
                    val stream = settings.streamBaseUrl?.takeIf { it.isNotBlank() && it != settings.serverBaseUrl }
                    settings.m5TrustEvidence?.serverLabelHint
                        ?.takeIf { it.isNotBlank() && it != settings.serverBaseUrl && it != stream }
                        ?.let { Text(stringResource(R.string.profile_server_named, it)) }
                    stream?.let { Text(stringResource(R.string.server_change_stream, it)) }
                }
                key(settings.activeServerProfileId, settings.activeUserId, settings.m5Binding?.bindingCommitId, checkConnection != null) {
                    AccountConnectionCheck(checkConnection, lastSyncAtMs) { onNavigate(UiDestination.SettingsAccount) }
                }
                if (checkConnection != null) {
                    OutlinedButton(onClick = { onNavigate(UiDestination.SyncStatus) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.account_sync_details))
                    }
                }
            }
            if (checkConnection != null || settings.developerMode) {
                SettingsPageSurface(stringResource(R.string.settings_developer_mode)) {
                    SettingsHint(stringResource(R.string.settings_developer_description))
                    if (settings.developerMode) {
                        Text(stringResource(R.string.settings_developer_enabled), color = MaterialTheme.colorScheme.primary)
                        Text("${app.autplay.BuildConfig.APPLICATION_ID} · ${app.autplay.BuildConfig.VERSION_CODE}")
                        OutlinedButton(onClick = { onNavigate(UiDestination.ServerFeatures) }, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.nav_server_features))
                        }
                    } else {
                        SettingsHint(stringResource(R.string.settings_developer_disabled))
                    }
                    OutlinedButton(onClick = onRefreshDeveloperMode, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.settings_developer_refresh))
                    }
                }
            }
        }
        else -> Unit
    }
}

@Composable
private fun themeLabel(settings: NonSecretSettings) = stringResource(
    if (settings.appearanceMode == "LIGHT") R.string.settings_theme_light else R.string.settings_theme_dark,
)

@Composable
private fun AppearanceSettings(
    settings: NonSecretSettings,
    onUpdate: ((NonSecretSettings) -> NonSecretSettings) -> Unit,
    onAppLanguageChange: (AppLanguage) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsPageSurface {
            val dark = settings.appearanceMode != "LIGHT"
            val currentTheme = themeLabel(settings)
            val switchTheme = stringResource(if (dark) R.string.settings_switch_to_light else R.string.settings_switch_to_dark)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(currentTheme, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                FilledTonalIconButton(
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.primary.copy(alpha = .13f),
                        contentColor = MaterialTheme.colorScheme.primary,
                    ),
                    onClick = { onUpdate { it.copy(appearanceMode = if (it.appearanceMode == "LIGHT") "DARK" else "LIGHT") } },
                    modifier = Modifier.size(52.dp).testTag("settings-theme-toggle").semantics {
                        contentDescription = switchTheme
                        stateDescription = currentTheme
                    },
                ) {
                    AutPlayPlatformIcon(if (dark) AutPlayIcon.Sun else AutPlayIcon.Moon, null, Modifier.size(24.dp))
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .1f))
            SettingsSwitchRow(
                label = stringResource(R.string.settings_interface_animations),
                checked = settings.interfaceAnimationsEnabled,
                onCheckedChange = { enabled -> onUpdate { it.copy(interfaceAnimationsEnabled = enabled) } },
            )
        }
        SettingsPageSurface(stringResource(R.string.settings_language)) {
            SettingsOptions(
                options = AppLanguage.entries,
                selected = AppLanguage.fromStoredValue(settings.appLanguage),
                label = { stringResource(it.labelRes) },
                tag = { "settings-language-${it.storedValue}" },
                onSelect = onAppLanguageChange,
            )
        }
    }
}

@Composable
private fun streamQualityLabel(quality: StreamQuality) = stringResource(
    if (quality == StreamQuality.ORIGINAL) R.string.settings_stream_original else R.string.settings_stream_economy,
)

@Composable
private fun PlaybackSettings(
    settings: NonSecretSettings,
    onUpdate: ((NonSecretSettings) -> NonSecretSettings) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsPageSurface(stringResource(R.string.settings_stream_quality)) {
            SettingsOptions(
                options = StreamQuality.entries,
                selected = settings.streamQuality,
                label = { streamQualityLabel(it) },
                tag = { "settings-stream-${it.name}" },
            ) { quality -> onUpdate { it.copy(streamQuality = quality) } }
            SettingsHint(stringResource(if (settings.streamQuality == StreamQuality.ORIGINAL)
                R.string.settings_stream_original_hint else R.string.settings_stream_economy_hint))
            SettingsSwitchRow(
                label = stringResource(R.string.settings_smooth_track_transitions),
                checked = settings.smoothTrackTransitions,
            ) { enabled -> onUpdate { it.copy(smoothTrackTransitions = enabled) } }
        }
        app.autplay.voice.VoiceSettings()
        PlaybackAudioSettingsPanel(settings.playbackAudio) { transform ->
            onUpdate { current -> current.copy(playbackAudio = transform(current.playbackAudio)) }
        }
    }
}

@Composable
private fun StatisticsPrivacy(
    state: ProfileStatisticsSettingsState,
    local: Boolean,
    errorCode: String?,
    onChange: (Boolean) -> Unit,
) {
    val confirmed = state as? ProfileStatisticsSettingsState.Confirmed
    val checked = confirmed?.enabled ?: (state as? ProfileStatisticsSettingsState.Updating)?.confirmed?.enabled ?: false
    val description = stringResource(
        when (state) {
            ProfileStatisticsSettingsState.Loading -> R.string.settings_statistics_state_loading
            is ProfileStatisticsSettingsState.Updating -> R.string.settings_statistics_state_updating
            ProfileStatisticsSettingsState.Unavailable -> R.string.settings_statistics_state_unavailable
            is ProfileStatisticsSettingsState.Confirmed -> if (state.enabled) R.string.settings_statistics_state_shared
                else R.string.settings_statistics_state_private
        },
    )
    SettingsPageSurface {
        SettingsSwitchRow(
            label = stringResource(R.string.settings_statistics_share),
            checked = checked,
            enabled = confirmed != null,
            stateDescriptionText = description,
            onCheckedChange = onChange,
        )
        if (state != ProfileStatisticsSettingsState.Unavailable) {
            SettingsHint(stringResource(R.string.settings_statistics_share_explanation))
        }
        val status = when (state) {
            ProfileStatisticsSettingsState.Loading -> stringResource(R.string.settings_statistics_loading)
            is ProfileStatisticsSettingsState.Updating -> stringResource(R.string.settings_statistics_updating)
            ProfileStatisticsSettingsState.Unavailable -> stringResource(
                if (local) R.string.settings_statistics_unavailable_local else R.string.settings_statistics_unavailable_server,
            )
            is ProfileStatisticsSettingsState.Confirmed -> description
        }
        val failed = errorCode != null && confirmed != null
        Text(
            if (failed) stringResource(R.string.settings_statistics_update_failed) else status,
            style = MaterialTheme.typography.bodyMedium,
            color = if (failed) MaterialTheme.colorScheme.error else AutPlayTokens.colors.mutedText,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
private fun AboutVersion() {
    val github = LocalUriHandler.current
    val context = LocalContext.current
    val store = remember(context) { context.getSharedPreferences("about_riddles", android.content.Context.MODE_PRIVATE) }
    val riddles = stringArrayResource(R.array.about_riddles)
    val solutions = stringArrayResource(R.array.about_riddle_answers)
    var taps by remember { mutableIntStateOf(0) }
    var riddle by remember { mutableIntStateOf(-1) }
    var answer by remember(riddle) { mutableStateOf("") }
    var incorrect by remember(riddle) { mutableStateOf(false) }
    androidx.compose.material3.TextButton(
        onClick = {
            taps++
            if (taps == 11) {
                taps = 0
                riddle = store.getInt("next", 0).coerceIn(riddles.indices)
                store.edit { putInt("next", (riddle + 1) % riddles.size) }
            }
        },
        modifier = Modifier.testTag("settings-about-version"),
    ) {
        AutPlayPlatformIcon(AutPlayIcon.CollectionWave, null, Modifier.size(26.dp))
        Text(stringResource(R.string.settings_app_version, app.autplay.BuildConfig.VERSION_NAME),
            modifier = Modifier.padding(start = 10.dp), style = MaterialTheme.typography.titleLarge)
    }
    if (riddle in riddles.indices) {
        AutPlayDialog(
            onDismissRequest = { riddle = -1 },
            title = {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    AutPlayPlatformIcon(AutPlayIcon.Wave, null, Modifier.size(32.dp))
                    Text(stringResource(R.string.about_secret_frequency))
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(riddles[riddle])
                    androidx.compose.material3.OutlinedTextField(
                        value = answer, onValueChange = { answer = it; incorrect = false },
                        singleLine = true, isError = incorrect,
                        label = { Text(stringResource(R.string.about_riddle_answer)) },
                        supportingText = if (incorrect) {
                            { Text(stringResource(R.string.about_riddle_retry)) }
                        } else null,
                        modifier = Modifier.fillMaxWidth().testTag("settings-about-riddle-answer"),
                    )
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(enabled = answer.isNotBlank(), onClick = {
                    val normalized = answer.trim().lowercase(java.util.Locale.ROOT).replace('ё', 'е')
                    if (normalized in solutions[riddle].split('|')) riddle = -1 else incorrect = true
                }) {
                    Text(stringResource(R.string.about_riddle_check))
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = {
                    riddle = -1
                    github.openUri("https://github.com/Dakstar-cool/AutPlay")
                }) {
                    Text(stringResource(R.string.about_open_github))
                }
            },
        )
    }
}

@Composable
private fun AndroidUpdateCheckButton(check: CheckForAndroidUpdate) {
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<Int?>(null) }
    OutlinedButton(
        enabled = !checking,
        onClick = {
            if (!checking) {
                checking = true
                scope.launch {
                    try {
                        status = check().fold(
                            onSuccess = { available -> if (available) null else R.string.android_update_current },
                            onFailure = { R.string.android_update_check_failed },
                        )
                    } finally {
                        checking = false
                    }
                }
            }
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.android_update_check))
    }
    (if (checking) R.string.android_update_checking else status)?.let { message ->
        Text(
            stringResource(message),
            color = AutPlayTokens.colors.mutedText,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
private fun AccountConnectionCheck(check: (suspend () -> Unit)?, lastSyncAtMs: Long?, openAccount: () -> Unit) {
    var checking by remember { mutableStateOf(false) }
    var status by remember { mutableIntStateOf(R.string.server_connection_not_checked) }
    val scope = rememberCoroutineScope()
    if (check == null) {
        Text(stringResource(R.string.settings_account_local_summary), color = AutPlayTokens.colors.mutedText)
        OutlinedButton(onClick = openAccount, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_account_devices)) }
    } else {
        Text(stringResource(if (checking) R.string.profile_connection_checking else status),
            color = AutPlayTokens.colors.mutedText, modifier = Modifier.testTag("diagnostics-account-result").semantics { liveRegion = LiveRegionMode.Polite })
        Text(lastSyncAtMs?.let { stringResource(R.string.sync_last_success,
            java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it))) }
            ?: stringResource(R.string.sync_not_run_yet), color = AutPlayTokens.colors.mutedText)
        OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !checking, onClick = {
            if (!checking) {
                checking = true
                scope.launch {
                    try {
                        check()
                        status = R.string.settings_account_reachable
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: app.autplay.data.security.SessionRequiredException) {
                        status = R.string.settings_account_sign_in_again
                    } catch (error: app.autplay.application.server.ServerFeatureHttpException) {
                        status = when (error.status) {
                            401 -> R.string.settings_account_sign_in_again
                            403 -> R.string.account_sync_denied
                            503 -> R.string.settings_account_service_unavailable
                            else -> R.string.settings_account_check_failed
                        }
                    } catch (_: javax.net.ssl.SSLPeerUnverifiedException) {
                        status = R.string.account_sync_trust_error
                    } catch (_: javax.net.ssl.SSLHandshakeException) {
                        status = R.string.account_sync_trust_error
                    } catch (_: java.io.IOException) {
                        status = R.string.settings_account_check_network
                    } catch (_: Exception) {
                        status = R.string.settings_account_check_failed
                    } finally {
                        checking = false
                    }
                }
            }
        }) { Text(stringResource(R.string.server_check_connection)) }
    }
}
