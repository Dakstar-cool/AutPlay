package app.autplay.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.RadioButton
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import kotlinx.coroutines.launch
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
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
        UiDestination.Settings -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                SettingsProfileAvatar(settings)
                ProfileNavigationCard(profileName) { onNavigate(UiDestination.Profile) }
            }
            if (editArtistChoices != null || !settings.accountSignedOut) {
                Text(
                    stringResource(R.string.settings_recommendations),
                    modifier = Modifier.padding(top = 12.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                )
                if (editArtistChoices != null) {
                    OutlinedButton(onClick = editArtistChoices, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.settings_edit_artist_choices))
                    }
                }
                if (!settings.accountSignedOut) app.autplay.voice.RecommendationExclusions(settings)
            }
            val pages = listOf(UiDestination.SettingsPlayback, UiDestination.SettingsMusic, UiDestination.Downloads,
                UiDestination.SettingsAppearance, UiDestination.SettingsAccount, UiDestination.PrivacyAndData,
                UiDestination.SettingsAbout)
            pages.forEach { destination ->
                SettingsNavigationRow(destination, settingsSummary(destination, settings, accountSummary)) {
                    onNavigate(destination)
                }
            }
        }
        UiDestination.SettingsAppearance -> SettingsPageSurface {
            val dark = settings.appearanceMode != "LIGHT"
            val currentTheme = stringResource(if (dark) R.string.settings_theme_dark else R.string.settings_theme_light)
            val switchTheme = stringResource(if (dark) R.string.settings_switch_to_light else R.string.settings_switch_to_dark)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.settings_theme), style = MaterialTheme.typography.labelLarge)
                    Text(currentTheme, style = MaterialTheme.typography.bodyMedium, color = AutPlayTokens.colors.mutedText)
                }
                FilledTonalIconButton(
                    onClick = { onUpdate { it.copy(appearanceMode = if (it.appearanceMode == "LIGHT") "DARK" else "LIGHT") } },
                    modifier = Modifier.size(56.dp).testTag("settings-theme-toggle").semantics {
                        contentDescription = switchTheme
                        stateDescription = currentTheme
                    },
                ) {
                    AutPlayPlatformIcon(if (dark) AutPlayIcon.Sun else AutPlayIcon.Moon, null, Modifier.size(26.dp))
                }
            }
            HorizontalDivider(color = AutPlayTokens.colors.border)
            Text(stringResource(R.string.settings_language), style = MaterialTheme.typography.labelLarge)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppLanguage.entries.forEach { language ->
                    FilterChip(
                        selected = AppLanguage.fromStoredValue(settings.appLanguage) == language,
                        onClick = { onAppLanguageChange(language) },
                        label = { Text(stringResource(language.labelRes)) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("settings-language-${language.storedValue}"),
                    )
                }
            }
            SettingsSwitchRow(
                label = stringResource(R.string.settings_interface_animations),
                checked = settings.interfaceAnimationsEnabled,
                onCheckedChange = { enabled -> onUpdate { it.copy(interfaceAnimationsEnabled = enabled) } },
            )
        }
        UiDestination.SettingsPlayback -> SettingsPageSurface {
            app.autplay.voice.VoiceSettings()
            HorizontalDivider(color = AutPlayTokens.colors.border)
            Text(stringResource(R.string.settings_stream_quality), style = MaterialTheme.typography.titleMedium)
            Column(Modifier.fillMaxWidth().selectableGroup()) {
                StreamQuality.entries.forEach { quality ->
                    val selected = settings.streamQuality == quality
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 52.dp)
                            .testTag("settings-stream-${quality.name}")
                            .selectable(selected, role = Role.RadioButton) {
                                onUpdate { it.copy(streamQuality = quality) }
                            }.padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = selected, onClick = null)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(streamQualityLabel(quality), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                stringResource(if (quality == StreamQuality.ORIGINAL)
                                    R.string.settings_stream_original_hint else R.string.settings_stream_economy_hint),
                                style = MaterialTheme.typography.bodyMedium, color = AutPlayTokens.colors.mutedText,
                            )
                        }
                    }
                }
            }
            HorizontalDivider(color = AutPlayTokens.colors.border)
            SettingsSwitchRow(
                label = stringResource(R.string.settings_smooth_track_transitions),
                checked = settings.smoothTrackTransitions,
                onCheckedChange = { enabled ->
                    onUpdate { current -> current.copy(smoothTrackTransitions = enabled) }
                },
            )
            Text(stringResource(R.string.settings_complete_tracks), color = AutPlayTokens.colors.mutedText)
            PlaybackAudioSettingsPanel(settings.playbackAudio) { transform ->
                onUpdate { current -> current.copy(playbackAudio = transform(current.playbackAudio)) }
            }
        }
        UiDestination.SettingsMusic, UiDestination.SettingsDownloads -> Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            SettingsPageSurface {
                Text(stringResource(R.string.settings_downloads_network), style = MaterialTheme.typography.titleMedium)
                SettingsSwitchRow(
                    label = stringResource(R.string.settings_metered_downloads),
                    checked = settings.downloadOnMeteredNetwork,
                    onCheckedChange = { enabled ->
                        onUpdate { current -> current.copy(downloadOnMeteredNetwork = enabled) }
                    },
                )
            }
            SettingsPageSurface {
                Text(stringResource(R.string.settings_phone_music), style = MaterialTheme.typography.titleMedium)
                Button(onClick = onChooseAudio, modifier = Modifier.fillMaxWidth().testTag("settings-add-audio")) {
                    Text(stringResource(R.string.library_add_local))
                }
                PhoneMusicTools(settings)
                Text(
                    stringResource(
                        if (settings.libraryRootTreeUri == null) R.string.settings_folder_not_selected
                        else R.string.settings_folder_selected,
                    ),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(stringResource(R.string.settings_folder_privacy), color = AutPlayTokens.colors.mutedText)
                Button(onClick = onChooseLibraryRoot, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.settings_choose_folder))
                }
                OutlinedButton(
                    onClick = onRescanLibraryRoot,
                    enabled = settings.libraryRootTreeUri != null,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.settings_scan_folder)) }
            }
        }
        UiDestination.PrivacyAndData -> Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            SettingsPageSurface {
                Text(stringResource(R.string.settings_statistics_privacy), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.settings_statistics_share_explanation),
                    color = AutPlayTokens.colors.mutedText,
                )
                val confirmed = statisticsSettings as? ProfileStatisticsSettingsState.Confirmed
                val checked = when (statisticsSettings) {
                    is ProfileStatisticsSettingsState.Confirmed -> statisticsSettings.enabled
                    is ProfileStatisticsSettingsState.Updating -> statisticsSettings.confirmed.enabled
                    ProfileStatisticsSettingsState.Loading,
                    ProfileStatisticsSettingsState.Unavailable,
                    -> false
                }
                val switchStateDescription = stringResource(
                    when (statisticsSettings) {
                        ProfileStatisticsSettingsState.Loading -> R.string.settings_statistics_state_loading
                        is ProfileStatisticsSettingsState.Updating -> R.string.settings_statistics_state_updating
                        ProfileStatisticsSettingsState.Unavailable -> R.string.settings_statistics_state_unavailable
                        is ProfileStatisticsSettingsState.Confirmed -> if (statisticsSettings.enabled) {
                            R.string.settings_statistics_state_shared
                        } else {
                            R.string.settings_statistics_state_private
                        }
                    },
                )
                SettingsSwitchRow(
                    label = stringResource(R.string.settings_statistics_share),
                    checked = checked,
                    enabled = confirmed != null,
                    stateDescriptionText = switchStateDescription,
                    onCheckedChange = onStatisticsVisibilityChange,
                )
                Text(
                    stringResource(
                        when (statisticsSettings) {
                            ProfileStatisticsSettingsState.Loading -> R.string.settings_statistics_loading
                            is ProfileStatisticsSettingsState.Updating -> R.string.settings_statistics_updating
                            ProfileStatisticsSettingsState.Unavailable -> if (settings.activeServerProfileId == null) {
                                R.string.settings_statistics_unavailable_local
                            } else {
                                R.string.settings_statistics_unavailable_server
                            }
                            is ProfileStatisticsSettingsState.Confirmed -> if (statisticsSettings.enabled) {
                                R.string.settings_statistics_state_shared
                            } else {
                                R.string.settings_statistics_state_private
                            }
                        },
                    ),
                    color = AutPlayTokens.colors.mutedText,
                )
                if (statisticsSettingsErrorCode != null && confirmed != null) {
                    Text(
                        stringResource(R.string.settings_statistics_update_failed),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            SettingsPageSurface {
                Text(stringResource(R.string.training_consent_summary), style = MaterialTheme.typography.titleMedium)
                TrainingConsentCard(trainingConsent, expanded = true)
            }
        }
        UiDestination.SettingsAbout -> SettingsPageSurface {
            AboutVersion()
            LocalCheckForAndroidUpdate.current?.let { AndroidUpdateCheckButton(it) }
            HorizontalDivider()
            Text(stringResource(R.string.settings_transfer), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.settings_transfer_scope), color = AutPlayTokens.colors.mutedText)
            Text(stringResource(R.string.settings_export_privacy), color = AutPlayTokens.colors.mutedText)
            Button(onClick = onExportSettings, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.settings_export))
            }
            OutlinedButton(onClick = onImportSettings, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.settings_import))
            }
            HorizontalDivider()
            SettingsNavigationRow(UiDestination.SettingsDiagnostics, stringResource(R.string.settings_diagnostics_summary)) {
                onNavigate(UiDestination.SettingsDiagnostics)
            }
        }
        UiDestination.SettingsDiagnostics -> Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            val check = app.autplay.data.local.ProfileUpgradeCheck
            val status by check.state.collectAsState()
            if (status.enabled) SettingsPageSurface { UpgradeCheckResults(status, check::stop) }
            SettingsPageSurface {
                key(settings.activeServerProfileId, settings.activeUserId, checkConnection != null) {
                    AccountConnectionCheck(checkConnection, lastSyncAtMs) { onNavigate(UiDestination.SettingsAccount) }
                }
            }
            if (checkConnection != null || settings.developerMode) SettingsPageSurface {
                Text(stringResource(R.string.settings_developer_mode), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.settings_developer_description), color = AutPlayTokens.colors.mutedText)
                OutlinedButton(onClick = onRefreshDeveloperMode, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.settings_developer_refresh))
                }
                if (settings.developerMode) {
                    Text(stringResource(R.string.settings_developer_enabled), color = MaterialTheme.colorScheme.primary)
                    Text("${app.autplay.BuildConfig.APPLICATION_ID} · ${app.autplay.BuildConfig.VERSION_CODE}")
                    OutlinedButton(onClick = { onNavigate(UiDestination.ServerFeatures) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.nav_server_features))
                    }
                } else {
                    Text(stringResource(R.string.settings_developer_disabled), color = AutPlayTokens.colors.mutedText)
                }
            }
        }
        else -> Unit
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
    ) { Text(stringResource(R.string.settings_app_version, app.autplay.BuildConfig.VERSION_NAME)) }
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
    Text(stringResource(R.string.settings_account_connection), style = MaterialTheme.typography.titleMedium)
    if (check == null) {
        Text(stringResource(R.string.settings_account_local_summary), color = AutPlayTokens.colors.mutedText)
        OutlinedButton(onClick = openAccount) { Text(stringResource(R.string.settings_account_devices)) }
    } else {
        Text(stringResource(if (checking) R.string.profile_connection_checking else status),
            color = AutPlayTokens.colors.mutedText, modifier = Modifier.testTag("diagnostics-account-result"))
        Text(lastSyncAtMs?.let { stringResource(R.string.sync_last_success,
            java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it))) }
            ?: stringResource(R.string.sync_not_run_yet), color = AutPlayTokens.colors.mutedText)
        OutlinedButton(enabled = !checking, onClick = {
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
                        status = if (error.status == 503) R.string.settings_account_service_unavailable
                            else R.string.settings_account_check_failed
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

@Composable
private fun ProfileNavigationCard(profileName: String?, onClick: () -> Unit) {
    Surface(
            onClick = onClick,
            modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp).testTag("settings-row-profile"),
            color = androidx.compose.ui.graphics.Color.Transparent,
        ) {
            Column(
                Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(profileName ?: stringResource(R.string.nav_profile), style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.semantics { heading() })
                Text(stringResource(R.string.settings_profile_summary), style = MaterialTheme.typography.bodyMedium,
                    color = AutPlayTokens.colors.mutedText)
            }
        }
}

@Composable
private fun SettingsPageSurface(content: @Composable () -> Unit) {
    PreferenceSurface {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            content()
        }
    }
}

@Composable
private fun SettingsNavigationRow(destination: UiDestination, summary: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp).testTag("settings-row-${destination.route}"),
        color = AutPlayTokens.colors.raisedSurface,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AutPlayPlatformIcon(destination.icon, null, Modifier.size(22.dp), MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(destination.labelRes), style = MaterialTheme.typography.titleSmall)
                Text(summary, style = MaterialTheme.typography.bodyMedium, color = AutPlayTokens.colors.mutedText)
            }
            AutPlayPlatformIcon(AutPlayIcon.ChevronDown, null, Modifier.size(18.dp).rotate(-90f), AutPlayTokens.colors.mutedText)
        }
    }
}

@Composable
private fun streamQualityLabel(quality: StreamQuality) = stringResource(
    if (quality == StreamQuality.ORIGINAL) R.string.settings_stream_original else R.string.settings_stream_economy,
)

@Composable
private fun settingsSummary(destination: UiDestination, settings: NonSecretSettings, accountSummary: String): String = when (destination) {
    UiDestination.SettingsAccount -> accountSummary
    UiDestination.SettingsPlayback -> streamQualityLabel(settings.streamQuality) + " · " + stringResource(R.string.settings_sound_summary)
    UiDestination.SettingsMusic -> stringResource(R.string.settings_music_summary)
    UiDestination.Downloads -> stringResource(R.string.settings_downloads_network)
    UiDestination.SettingsAppearance -> stringResource(R.string.settings_appearance_summary,
        stringResource(if (settings.appearanceMode == "LIGHT") R.string.settings_theme_light else R.string.settings_theme_dark),
        stringResource(AppLanguage.fromStoredValue(settings.appLanguage).labelRes))
    UiDestination.PrivacyAndData -> stringResource(R.string.settings_data_summary)
    UiDestination.SettingsAbout -> stringResource(R.string.settings_app_version, app.autplay.BuildConfig.VERSION_NAME)
    else -> ""
}

@Composable
private fun SettingsSwitchRow(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    stateDescriptionText: String? = null,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.heightIn(min = 48.dp).semantics {
                contentDescription = label
                stateDescriptionText?.let { stateDescription = it }
            },
        )
    }
}
