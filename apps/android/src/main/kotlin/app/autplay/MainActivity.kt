package app.autplay

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.Json
import app.autplay.application.recommendation.WheelSeeds
import app.autplay.application.recommendation.PlaylistAnalysis
import app.autplay.ui.AutPlayDialog
import app.autplay.ui.LibrarySearchCategory

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.edit
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.DownloadService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.application.guestroom.GUEST_DOCUMENT_MIME_TYPE
import app.autplay.application.guestroom.GuestRoomDocumentCodec
import app.autplay.application.guestroom.GuestRoomStage
import app.autplay.application.library.CorePlaylistDetail
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.library.CoreReleaseSummary
import app.autplay.application.library.HomeReleaseWindow
import app.autplay.application.library.CoreReleaseDetail
import app.autplay.application.library.CoreTrackDetail
import app.autplay.application.library.MusicShareLink
import app.autplay.application.artist.RoomArtistCatalogPort
import app.autplay.application.search.refreshFilenameIndex
import app.autplay.application.search.LocalTrackSearchRepository
import app.autplay.application.search.LocalTrackSearchResult
import app.autplay.application.search.VaultSearchProjector
import app.autplay.application.search.VaultSearchResult
import app.autplay.application.settings.SettingsTransferCodec
import app.autplay.application.importing.ContentUriInspector
import app.autplay.application.importing.ContentTreeAudioScanner
import app.autplay.application.importing.ImportResolverState
import app.autplay.application.importing.ImportReviewAction
import app.autplay.application.importing.ImportJobControlAction
import app.autplay.application.importing.LEGACY_PROFILE_ID
import app.autplay.application.importing.LocalImportReviewRepository
import app.autplay.application.importing.RecordImportReviewCommand
import app.autplay.application.importing.RecordShadowEvaluationCommand
import app.autplay.application.importing.singleUriImportCommand
import app.autplay.application.importing.treeUriImportCommand
import app.autplay.application.history.HistoryRepository
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.SyncStatusRepository
import app.autplay.application.download.DownloadIntentRepository
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.playback.ActiveQueueContextRepository
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.playback.QueueEditFailure
import app.autplay.application.playback.QueueEditorRepository
import app.autplay.application.recommendation.HomeFeed
import app.autplay.application.recommendation.HomeRecommendationItem
import app.autplay.application.recommendation.OfflineRecommendationRepository
import app.autplay.application.recommendation.RecommendationPresentationResult
import app.autplay.application.recommendation.WaveAnswerQueue
import app.autplay.application.sync.WaveAnswerAuthority
import app.autplay.application.server.ServerFeatureRepository
import app.autplay.application.server.ServerFeatureStateRepository
import app.autplay.application.wave.WaveCoordinator
import app.autplay.application.profilepairing.PairingFlowSnapshot
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.profilepairing.OkHttpProfilePairingPort
import app.autplay.application.profilepairing.ProfilePairingRuntime
import app.autplay.application.profilebinding.M5BindingMaterializationCoordinator
import app.autplay.application.publicaccess.AccountRegistrationRuntime
import app.autplay.application.publicaccess.ActiveProfileGate
import app.autplay.application.publicaccess.ApprovedRegistrationContextGate
import app.autplay.application.publicaccess.M5AccountRegistrationDiscoveryProducer
import app.autplay.application.publicaccess.OkHttpAccountRegistrationPort
import app.autplay.application.publicaccess.OkHttpOwnerProvisioningPort
import app.autplay.application.publicaccess.OwnerProvisioningCoordinator
import app.autplay.application.publicaccess.OwnerProvisioningUiState
import app.autplay.application.publicaccess.ProfilePairingAccountRegistrationBindingCommitter
import app.autplay.application.publicaccess.PublicAccountRegistrationCoordinator
import app.autplay.application.publicaccess.PublicAccountRegistrationState
import app.autplay.application.statistics.ProfileStatisticsRepository
import app.autplay.application.statistics.ProfileStatisticsSnapshotOwner
import app.autplay.data.local.RoomM5LocalIntentMaterializer
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.security.AndroidM5DeviceKeyStore
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.RemoteImportJobProjectionEntity
import app.autplay.data.local.entity.VaultUploadIntentEntity
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.data.settings.CURRENT_ONBOARDING_REVISION
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.LocalId
import app.autplay.download.AutPlayDownloadService
import app.autplay.playback.PlaybackSessionOwner
import app.autplay.playback.PlaybackCommand
import app.autplay.playback.PlaybackRuntimeState
import app.autplay.playback.ServicePlaybackSessionOwner
import app.autplay.playback.presentation.PlaybackInteractionRouter
import app.autplay.playback.presentation.PlaybackPresentationActionPort
import app.autplay.playback.presentation.PlaybackPresentationAdapter
import app.autplay.playback.presentation.canNavigateQueue
import app.autplay.playback.presentation.WaveCoordinatorHostPlaybackCommandPort
import app.autplay.playback.presentation.WavePlaybackCommandOutcome
import app.autplay.work.DeferredWorkRequest
import app.autplay.work.DeferredWorkKind
import app.autplay.work.DeferredWorkSubject
import app.autplay.work.DeferredWorkScheduler
import app.autplay.work.RecommendationPackWorkScheduler
import app.autplay.work.RemoteImportWorkScheduler
import app.autplay.work.shouldScheduleRemoteImport
import app.autplay.ui.AutPlayAppearance
import app.autplay.ui.AutPlayTheme
import app.autplay.ui.AutPlayThemeMode
import app.autplay.ui.AppLanguage
import app.autplay.ui.UiDestination
import app.autplay.ui.WelcomeOnboardingScreen
import app.autplay.ui.player.PlaybackPreferenceUiState
import app.autplay.ui.player.playerServerConnection
import app.autplay.ui.history.HistoryUiActions
import app.autplay.ui.history.HistoryUiState
import app.autplay.ui.playlist.ManualPlaylistUi
import app.autplay.ui.playlist.PendingPlaylistRemovals
import app.autplay.ui.queue.QueueEditorUiActions
import app.autplay.ui.queue.QueueEditorUiEntry
import app.autplay.ui.queue.QueueEditorUiState
import app.autplay.ui.guestroom.GuestRoomFrontendScreen
import app.autplay.ui.settings.SettingsProductScreen
import app.autplay.ui.core.SearchGenerationGuard
import app.autplay.ui.core.SearchResultStore
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import app.autplay.ui.core.CoreProductSavedState
import app.autplay.ui.core.CoreTrackSummary
import app.autplay.ui.core.LibraryFilter
import app.autplay.ui.core.LibrarySection
import app.autplay.ui.core.TrackAvailability
import app.autplay.ui.core.buildLibraryTrackSummaries
import app.autplay.ui.core.buildHomeScreenUiState
import app.autplay.ui.core.SingleFlightActionGate
import app.autplay.ui.core.rememberCoreProductUiState
import app.autplay.ui.core.CoreProductUiState
import app.autplay.ui.ServerFeaturesUiState
import app.autplay.ui.ServerFeaturesUiStateSaver
import app.autplay.ui.CoreProductDetailUiState
import app.autplay.ui.CoreProductRouteActions
import app.autplay.ui.HomeRecommendationUiItem
import app.autplay.ui.LegacyImportRouteActions
import app.autplay.ui.LegacyImportRouteState
import app.autplay.ui.profilepairing.ProfilePairingUiState
import app.autplay.ui.rememberAutPlayNavigationState
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlin.math.ceil
import kotlinx.coroutines.CoroutineScope
import app.autplay.application.accountrecovery.hasAccountRecoveryPendingRecipient
import app.autplay.application.selfpairing.SelfPairingRecipientState
import app.autplay.application.selfpairing.hasSelfDevicePairingPendingRecipient
import app.autplay.application.portableaccount.PendingAccountConnection
import app.autplay.application.portableaccount.PortableAccountRuntime.Enrollment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import java.util.concurrent.ConcurrentHashMap

internal const val BOOTSTRAP_LABEL = "AutPlay"
internal const val ONBOARDING_REVISION = CURRENT_ONBOARDING_REVISION

internal fun hasCompletedOnboarding(settings: NonSecretSettings): Boolean =
    !settings.accountSignedOut && settings.onboardingRevision >= ONBOARDING_REVISION &&
        settings.pendingPublicId?.let { app.autplay.application.social.normalizeSocialPublicId(it) == it } == true

internal suspend fun completeOnboarding(
    settingsStore: NonSecretSettingsStore,
    publicId: String,
): Boolean {
    val normalized = app.autplay.application.social.normalizeSocialPublicId(publicId) ?: return false
    return try {
        settingsStore.mutate {
            it.copy(onboardingRevision = ONBOARDING_REVISION, pendingPublicId = normalized, onboardingRegistrationOrigin = null)
        }
        true
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
}

@UnstableApi
class MainActivity : ComponentActivity() {
    private val pendingPublicAccountInvitation = MutableStateFlow<ByteArray?>(null)
    private val pendingExternalLink = MutableStateFlow<String?>(null)
    private val pendingSharedWave = MutableStateFlow<String?>(null)
    private val pendingMusicShare = MutableStateFlow<MusicShareLink?>(null)
    private val pendingPlaybackOpen = MutableStateFlow(false)
    private var downloadResumeRequested = false
    private var awaitingUpgradeChoice = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (intent?.action == app.autplay.ui.settings.REQUEST_UPGRADE_CHECK) {
            awaitingUpgradeChoice = true
            setContent {
                app.autplay.ui.settings.UpgradeCheckPrompt(
                    enable = { app.autplay.data.local.ProfileUpgradeCheck.enable() },
                    open = {
                        if (awaitingUpgradeChoice) {
                            awaitingUpgradeChoice = false
                            setIntent(Intent(Intent.ACTION_MAIN))
                            startAutPlay(null)
                        }
                    },
                    cancel = { finish() },
                )
            }
            return
        }
        startAutPlay(savedInstanceState)
    }

    private fun startAutPlay(savedInstanceState: Bundle?) {
        val database = AutPlayRuntime.database(applicationContext)
        app.autplay.work.ArtworkMaintenanceWorker.start(applicationContext)
        val settingsStore = applicationNonSecretSettingsStore(applicationContext)
        val syncScheduler = AutPlayRuntime.syncScheduler(applicationContext)
        val playbackRepository = PlaybackPersistenceRepository(
            database,
            LibraryVerticalSliceRepository(database, syncScheduler = syncScheduler),
        )
        val playbackOwner = ServicePlaybackSessionOwner(applicationContext)
        val downloadRepository = DownloadIntentRepository(applicationContext, database)
        val syncStatusRepository = SyncStatusRepository(database)
        val importRepository = LocalImportReviewRepository(database)
        val recommendationRepository = OfflineRecommendationRepository(database, syncScheduler = syncScheduler)
        consumePlaybackOpen(intent)
        consumeSharedWaveLink(intent)
        if (savedInstanceState == null) consumeMusicShareLink(intent)
        else pendingMusicShare.value = savedInstanceState.getString("music_share")?.let(MusicShareLink::parse)
        consumeSharedDocument(intent)
        setContent {
            AutPlayBootstrap(
                settingsStore,
                LocalTrackSearchRepository(database),
                LibraryVerticalSliceRepository(database, syncScheduler = syncScheduler),
                playbackRepository,
                playbackOwner,
                downloadRepository,
                syncStatusRepository,
                syncScheduler,
                importRepository,
                recommendationRepository,
                pendingPublicAccountInvitation,
                pendingPlaybackOpen,
                pendingExternalLink,
                pendingSharedWave,
                pendingMusicShare,
            )
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (awaitingUpgradeChoice || !hasFocus || downloadResumeRequested || isFinishing || isDestroyed) return
        // onCreate can run while Android still treats this process as background.
        // Recover durable download intent only after the app's window is visible.
        try {
            DownloadService.sendResumeDownloads(applicationContext, AutPlayDownloadService::class.java, false)
            downloadResumeRequested = true
        } catch (error: IllegalStateException) {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
                error !is android.app.BackgroundServiceStartNotAllowedException) throw error
            // A concurrent background transition must not crash startup. Retry on next focus.
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (awaitingUpgradeChoice || intent.action == app.autplay.ui.settings.REQUEST_UPGRADE_CHECK) return
        setIntent(intent)
        consumePlaybackOpen(intent)
        consumeSharedWaveLink(intent)
        consumeMusicShareLink(intent)
        consumeSharedDocument(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("music_share", pendingMusicShare.value?.web?.toString())
    }

    private fun consumeMusicShareLink(source: Intent?) {
        if (source?.action != Intent.ACTION_VIEW) return
        val link = source.dataString?.let(MusicShareLink::parse) ?: return
        source.data = null
        source.action = Intent.ACTION_MAIN
        pendingMusicShare.value = link
    }

    private fun consumePlaybackOpen(source: Intent?) {
        if (source?.action != app.autplay.playback.PlaybackNotification.ACTION_OPEN_PLAYER ||
            source.getBooleanExtra(app.autplay.playback.PlaybackNotification.EXTRA_OPEN_HANDLED, false)) return
        source.putExtra(app.autplay.playback.PlaybackNotification.EXTRA_OPEN_HANDLED, true)
        pendingPlaybackOpen.value = true
    }

    private fun consumeSharedWaveLink(source: Intent?) {
        if (source?.action != Intent.ACTION_VIEW) return
        val id = source.dataString?.let(app.autplay.application.recommendation.SharedWaveLink::parse) ?: return
        source.data = null
        source.action = Intent.ACTION_MAIN
        pendingSharedWave.value = id
    }

    private fun consumeSharedDocument(source: Intent?) {
        if (source?.action != Intent.ACTION_SEND) return
        val raw = source.getStringExtra(Intent.EXTRA_TEXT)
        source.removeExtra(Intent.EXTRA_TEXT)
        source.action = Intent.ACTION_MAIN
        val mime = source.type
        source.type = null
        if (raw == null) return
        if (mime == app.autplay.application.publicaccess.AccountInvitationParser.MIME_TYPE) {
            val bytes = raw.toByteArray(Charsets.UTF_8)
            if (bytes.size !in 2..16_384) {
                bytes.fill(0)
                return
            }
            pendingPublicAccountInvitation.value?.fill(0)
            pendingPublicAccountInvitation.value = bytes
            return
        }
        if (mime == "text/plain" && raw.length <= 4096) {
            val links = raw.split(Regex("""\s+"""))
            links.firstNotNullOfOrNull(MusicShareLink::parse)?.let {
                pendingMusicShare.value = it
                return
            }
            val sharedWave = links.firstNotNullOfOrNull(app.autplay.application.recommendation.SharedWaveLink::parse)
            if (sharedWave != null) {
                pendingSharedWave.value = sharedWave
            } else {
                links.firstOrNull(app.autplay.application.library.ExternalCollection::isProviderLink)
                    ?.let { pendingExternalLink.value = it }
            }
            return
        }
        if (mime != GUEST_DOCUMENT_MIME_TYPE) return
        val allowUnsafeDevelopmentHttp =
            (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        AutPlayRuntime.guestRoomRuntime(applicationContext).acceptDocument(
            raw,
            allowUnsafeDevelopmentHttp = allowUnsafeDevelopmentHttp,
        )
    }

}

@Composable
@UnstableApi
internal fun AutPlayBootstrap(
    settingsStore: NonSecretSettingsStore? = null,
    searchRepository: LocalTrackSearchRepository? = null,
    sliceRepository: LibraryVerticalSliceRepository? = null,
    playbackRepository: PlaybackPersistenceRepository? = null,
    playbackOwner: PlaybackSessionOwner? = null,
    downloadRepository: DownloadIntentRepository? = null,
    syncStatusRepository: SyncStatusRepository? = null,
    syncScheduler: DeferredWorkScheduler? = null,
    importRepository: LocalImportReviewRepository? = null,
    recommendationRepository: OfflineRecommendationRepository? = null,
    pendingPublicAccountInvitation: MutableStateFlow<ByteArray?>? = null,
    pendingPlaybackOpen: MutableStateFlow<Boolean>? = null,
    pendingExternalLink: MutableStateFlow<String?>? = null,
    pendingSharedWave: MutableStateFlow<String?>? = null,
    pendingMusicShare: MutableStateFlow<MusicShareLink?>? = null,
) {
    if (settingsStore == null || searchRepository == null || sliceRepository == null ||
        playbackRepository == null || playbackOwner == null || downloadRepository == null || syncStatusRepository == null || syncScheduler == null || importRepository == null || recommendationRepository == null
    ) {
        AutPlayTheme {
            Surface(modifier = Modifier.fillMaxSize()) {
                Box(contentAlignment = Alignment.Center) {
                    Text(text = BOOTSTRAP_LABEL)
                }
            }
        }
    } else {
        val loadedSettings by settingsStore.settings.collectAsState(initial = null as NonSecretSettings?)
        if (loadedSettings == null) {
            AutPlayTheme(appearanceFrom(NonSecretSettings())) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Box(contentAlignment = Alignment.Center) { Text(text = BOOTSTRAP_LABEL) }
                }
            }
            return
        }
        val settings = checkNotNull(loadedSettings)
        RetireLegacySocialDelivery(settings)
        AppLanguageProvider(settings.appLanguage) {
            val context = LocalContext.current
            val sharedMusic = pendingMusicShare?.collectAsState()?.value
            if (sharedMusic != null) {
                val recipient = if (settings.accountSignedOut) null else settings.activeUserId?.let { user ->
                    val profile = settings.activeServerProfileId ?: return@let null
                    val device = settings.deviceId ?: return@let null
                    ClientEventBinding(user, device, profile)
                }
                AutPlayTheme(appearanceFrom(settings), artworkSettings = settings) {
                    app.autplay.ui.MusicSharePage(sharedMusic, recipient) { pendingMusicShare.value = null }
                }
            }
            val guestRuntime = remember(context) { AutPlayRuntime.guestRoomRuntime(context) }
            val guestState by guestRuntime.state.collectAsState()
            if (guestState.stage != GuestRoomStage.IDLE) {
                AutPlayTheme(appearanceFrom(settings), interfaceAnimationsEnabled = settings.interfaceAnimationsEnabled) {
                    Surface(modifier = Modifier.fillMaxSize()) {
                        GuestRoomFrontendScreen(guestRuntime)
                    }
                }
                return@AppLanguageProvider
            }
            val binding = settings.activeUserId?.let { userId ->
                val deviceId = settings.deviceId ?: return@let null
                val profileId = settings.activeServerProfileId ?: return@let null
                ClientEventBinding(userId, deviceId, profileId)
            }
            if (pendingExternalLink != null && binding != null && !settings.accountSignedOut) {
                val shared by pendingExternalLink.collectAsState()
                shared?.let { link ->
                    app.autplay.ui.ExternalCollectionDialog(binding, link, false) { pendingExternalLink.value = null }
                }
            }
            val pairingScope = rememberCoroutineScope()
            var pairingSafeError by remember { mutableStateOf<String?>(null) }
            val pairingOrigins = remember { ConcurrentHashMap<String, String>() }
            val allowUnsafePairingHttp =
                (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
            val pairingCredentialStore = remember(context) {
                AndroidKeystoreCredentialStore(context.applicationContext)
            }
            val pairingDeviceKeys = remember { AndroidM5DeviceKeyStore() }
            val firstBindCeremonyGate = remember {
                app.autplay.application.profilepairing.FirstBindCeremonyGate()
            }
            val pairingPort = remember(
                pairingCredentialStore,
                pairingDeviceKeys,
                allowUnsafePairingHttp,
            ) {
                OkHttpProfilePairingPort(
                    originForProfile = { profile -> pairingOrigins[profile.value] },
                    credentials = pairingCredentialStore,
                    deviceKeys = pairingDeviceKeys,
                    appVersion = BuildConfig.VERSION_NAME,
                    allowUnsafeDevelopmentHttp = allowUnsafePairingHttp,
                    client = app.autplay.data.network.ServerHttpClients.capabilities,
                )
            }
            val pairingRuntime = remember(
                context,
                settingsStore,
                sliceRepository,
                syncScheduler,
                pairingCredentialStore,
                pairingDeviceKeys,
                pairingPort,
                firstBindCeremonyGate,
                recommendationRepository,
            ) {
                ProfilePairingRuntime(
                    scope = pairingScope,
                    settings = settingsStore,
                    credentials = pairingCredentialStore,
                    deviceKeys = pairingDeviceKeys,
                    port = pairingPort,
                    materialization = M5BindingMaterializationCoordinator(
                        settingsStore,
                        pairingCredentialStore,
                        pairingDeviceKeys,
                        RoomM5LocalIntentMaterializer(
                            AutPlayRuntime.database(context),
                            sliceRepository,
                            syncScheduler,
                        ),
                    ),
                    deviceName = android.os.Build.MODEL ?: "Android device",
                    reportSafeError = { pairingSafeError = it },
                    registerOrigin = { profile, origin -> pairingOrigins[profile.value] = origin },
                    purgeRecommendationContext = { profile ->
                        recommendationRepository.purgeLocalRecommendationContext(profile.value)
                    },
                    allowUnsafeDevelopmentHttp = allowUnsafePairingHttp,
                    firstBindGate = firstBindCeremonyGate,
                )
            }
            val pairingRuntimeState by pairingRuntime.state.collectAsState()
            val pairingLifecycle = LocalLifecycleOwner.current.lifecycle
            LaunchedEffect(pairingRuntime, pairingLifecycle, settings.m5Binding?.bindingCommitId, settings.accountSignedOut) {
                val commit = settings.m5Binding?.bindingCommitId ?: return@LaunchedEffect
                if (settings.accountSignedOut) return@LaunchedEffect
                pairingLifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    var previouslyOffline = false
                    networkAvailability(context.getSystemService(android.net.ConnectivityManager::class.java)).collect { online ->
                        val reconnected = previouslyOffline && online
                        previouslyOffline = !online
                        if (reconnected) pairingRuntime.recoverUnavailableBinding(commit)
                    }
                }
            }
            val portableAccountData = remember(context) {
                app.autplay.application.portableaccount.PortableAccountDataRepository(AutPlayRuntime.database(context))
            }
            val portableAccountRuntime = remember(settingsStore, pairingCredentialStore, pairingDeviceKeys, pairingRuntime, pairingPort) {
                app.autplay.application.portableaccount.PortableAccountRuntime(
                    app.autplay.application.portableaccount.PortableAccountStore(pairingCredentialStore, settingsStore, portableAccountData::removeEmptyLocalAccount),
                    settingsStore, pairingCredentialStore, pairingDeviceKeys, pairingRuntime, pairingPort, firstBindCeremonyGate,
                    { origin -> AutPlayRuntime.portableAccountPort(context, origin) }, android.os.Build.MODEL.ifBlank { "Android device" }, BuildConfig.VERSION_NAME,
                    deferredLogouts = app.autplay.work.WorkManagerDeferredLogoutQueue(context),
                    beforeDisconnect = { profile, owner ->
                        val captured = settingsStore.settings.first()
                        check(captured.activeServerProfileId == profile && captured.activeUserId?.value == owner.accountId) {
                            "ACCOUNT_CONTEXT_CHANGED"
                        }
                        portableAccountData.persistOwnership(owner.accountId, profile.value, 0)
                        portableAccountData.persistOwnership(owner.accountId, null, owner.standaloneSinceMs)
                    })
            }
            val portableAccountUi = rememberPortableAccountUi(portableAccountRuntime, settings, pairingRuntimeState) { pairingSafeError = it }
            val selfPairingTransport = remember(context, pairingCredentialStore, allowUnsafePairingHttp) {
                AutPlayRuntime.selfPairingTransport(context, pairingCredentialStore, allowUnsafePairingHttp)
            }
            val selfPairingSource = remember(settingsStore, pairingCredentialStore, selfPairingTransport) {
                app.autplay.application.selfpairing.SelfPairingSourceRuntime(
                    pairingCredentialStore,
                    app.autplay.application.selfpairing.SettingsSelfPairingSourceContext(settingsStore, pairingCredentialStore),
                    selfPairingTransport,
                )
            }
            val selfPairingRecipient = remember(settingsStore, pairingRuntime, pairingPort, selfPairingTransport, context) {
                app.autplay.application.selfpairing.SelfPairingRecipientRuntime(
                    credentials = pairingCredentialStore,
                    keys = pairingDeviceKeys,
                    transport = selfPairingTransport,
                    discovery = pairingPort,
                    binding = app.autplay.application.selfpairing.ProfilePairingSelfBindingCommitter(
                        pairingRuntime, pairingPort, settingsStore, pairingCredentialStore, pairingDeviceKeys,
                    ),
                    activeProfile = ActiveProfileGate {
                        settingsStore.settings.first().let { current ->
                            current.activeServerProfileId != null || current.activeUserId != null ||
                                current.deviceId != null || current.m5Binding != null ||
                                current.onboardingRegistrationOrigin != null ||
                                (!hasCompletedOnboarding(current) && current.portableAccountId != null) ||
                                current.m5PendingExchangeCheckpoint != null || current.m5AdmissionCheckpoint != null
                        }
                    },
                    firstBind = firstBindCeremonyGate,
                    deviceName = android.os.Build.MODEL.ifBlank { "Android device" },
                    appVersion = BuildConfig.VERSION_NAME,
                    allowDevelopmentHttp = allowUnsafePairingHttp,
                    hasPreviousSignIn = { identity ->
                        val current = settingsStore.settings.first()
                        val accountId = current.portableAccountId
                        accountId != null && app.autplay.data.settings.signedInDeviceKeyScope(
                            identity.serverInstanceId, identity.thumbprint, app.autplay.domain.UserId(accountId),
                        ) in current.signedInDeviceKeys
                    },
                    onDurableBinding = { intent ->
                        completePhoneOnboarding(settingsStore, intent) { profile ->
                            AutPlayRuntime.socialPort(context, intent.identity.apiOrigin).ownPublicId(profile)
                        }
                    },
                )
            }
            val publicApprovalGate = remember { ApprovedRegistrationContextGate() }
            val publicRegistrationCoordinator = remember(
                pairingScope,
                pairingPort,
                pairingRuntime,
                pairingCredentialStore,
                pairingDeviceKeys,
                publicApprovalGate,
                settingsStore,
            ) {
                val activeProfileGate = ActiveProfileGate {
                    settingsStore.settings.first().let { current ->
                        current.activeServerProfileId != null ||
                            current.activeUserId != null ||
                            current.deviceId != null ||
                            current.m5Binding != null ||
                            current.m5PendingExchangeCheckpoint != null ||
                            current.m5AdmissionCheckpoint != null
                    }
                }
                val registrationRuntime = AccountRegistrationRuntime(
                    credentials = pairingCredentialStore,
                    port = OkHttpAccountRegistrationPort(
                        allowUnsafeDevelopmentHttp = allowUnsafePairingHttp,
                    ),
                    binding = ProfilePairingAccountRegistrationBindingCommitter(
                        pairingRuntime,
                        pairingDeviceKeys,
                    ),
                    activeProfileGate = activeProfileGate,
                    discoveryGate = publicApprovalGate,
                    firstBindGate = firstBindCeremonyGate,
                )
                PublicAccountRegistrationCoordinator(
                    scope = pairingScope,
                    gate = publicApprovalGate,
                    discovery = M5AccountRegistrationDiscoveryProducer(pairingPort),
                    runtime = registrationRuntime,
                    activeProfileGate = activeProfileGate,
                    keys = pairingDeviceKeys,
                    deviceName = android.os.Build.MODEL ?: "Android device",
                    appVersion = BuildConfig.VERSION_NAME,
                    firstBindGate = firstBindCeremonyGate,
                )
            }
            val publicRegistrationState by publicRegistrationCoordinator.state.collectAsState()
            LaunchedEffect(publicRegistrationCoordinator, pendingPublicAccountInvitation) {
                pendingPublicAccountInvitation?.collect { bytes ->
                    if (bytes != null && pendingPublicAccountInvitation.compareAndSet(bytes, null)) {
                        try {
                            publicRegistrationCoordinator.importDocument(
                                app.autplay.application.publicaccess.AccountInvitationParser.MIME_TYPE,
                                bytes,
                            )
                        } finally {
                            bytes.fill(0)
                        }
                    }
                }
            }
            val admissionRuntime = remember(context, settingsStore, pairingOrigins) {
                app.autplay.application.profilepairing.AdmissionRuntime(
                    scope = pairingScope,
                    keys = AndroidM5DeviceKeyStore(),
                    port = app.autplay.application.profilepairing.OkHttpAdmissionPort(originForProfile = { profile: app.autplay.domain.ServerProfileId ->
                        pairingOrigins[profile.value] ?: settings.serverBaseUrl
                    }, allowUnsafeDevelopmentHttp = allowUnsafePairingHttp),
                    persistCheckpoint = { checkpoint -> settingsStore.mutate { current ->
                        current.copy(m5AdmissionCheckpoint = checkpoint?.let(app.autplay.application.profilepairing.AdmissionCheckpointCodec::encode))
                    } },
                    persistEnrollment = { checkpoint, account, bindingCommitId, session ->
                        pairingRuntime.completeAdmissionEnrollment(checkpoint, account, bindingCommitId, session)
                    },
                    persistTrustedReenrollment = { checkpoint, account, bindingCommitId, session ->
                        pairingRuntime.completeTrustedReenrollment(checkpoint, account, bindingCommitId, session)
                    },
                    appVersion = BuildConfig.VERSION_NAME,
                    deviceName = android.os.Build.MODEL.ifBlank { "Android device" },
                    authorizeAccount = pairingRuntime::authorizeAdmissionAccount,
                )
            }
            val admissionState by admissionRuntime.state.collectAsState()
            val admissionRecoveryBootstrap = remember(admissionRuntime) {
                app.autplay.application.profilepairing.AdmissionRecoveryBootstrap(
                    settings.m5AdmissionCheckpoint,
                    preferExistingBinding = settings.m5Binding != null,
                )
            }
            val onboardingComplete = hasCompletedOnboarding(settings)
            var journalChecked by remember(portableAccountRuntime) { mutableStateOf(false) }
            val rotationPending = portableAccountUi.state.status.pendingRotation != null
            val resumeHome = journalChecked && onboardingComplete && !rotationPending
            var onboardingChecked by remember(portableAccountRuntime, onboardingComplete) { mutableStateOf(false) }
            var startupIssue by remember(portableAccountRuntime, onboardingComplete) { mutableStateOf<Int?>(null) }
            var startupAttempt by remember { mutableIntStateOf(0) }
            val selfPairingUi = rememberSelfPairingUi(
                selfPairingSource, selfPairingRecipient, pairingRuntimeState.pairing,
                publicRegistrationState, binding != null, resumeHome,
                externallyBlocked = !journalChecked || startupIssue != null || portableAccountUi.state.status.pendingEnrollment ||
                    settings.onboardingRegistrationOrigin != null || !onboardingComplete && settings.portableAccountId != null,
            )
            LaunchedEffect(
                admissionRuntime,
                pairingRuntime,
                portableAccountRuntime,
                admissionRecoveryBootstrap,
                onboardingComplete,
                startupAttempt,
            ) {
                // A rotation can survive a process death on either side of sign-out. It has
                // no session receipt and can only be retried from the recovery screen.
                val journal = try {
                    portableAccountRuntime.inspectPending()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    startupIssue = R.string.portable_account_operation_failed
                    return@LaunchedEffect
                }
                journalChecked = true
                if (journal.pendingRotation != null) {
                    onboardingChecked = true
                    return@LaunchedEffect
                }
                if (!onboardingComplete) {
                    try {
                        val pending = journal.pendingEnrollment
                        if (pairingCredentialStore.hasAccountRecoveryPendingRecipient()) {
                            startupIssue = R.string.account_start_recovery_pending
                            return@LaunchedEffect
                        }
                        if (pending && pairingCredentialStore.hasSelfDevicePairingPendingRecipient()) {
                            startupIssue = R.string.self_pairing_busy
                            return@LaunchedEffect
                        }
                        if (!pending) {
                            // An encrypted claim/exchange owns startup, even without a local ID.
                            selfPairingRecipient.resume()
                            if (selfPairingRecipient.state.value != SelfPairingRecipientState.Idle) {
                                onboardingChecked = true
                                return@LaunchedEffect
                            }
                        }
                        if (pending && !settings.accountSignedOut) {
                            portableAccountRuntime.resume()
                        } else if (pending || settings.m5Binding == null) {
                            // Local creation writes the encrypted profile before publishing its settings.
                            portableAccountRuntime.refresh()
                        }
                        if (!settings.accountSignedOut && !portableAccountRuntime.state.value.pendingEnrollment) {
                            val current = settingsStore.settings.first()
                            if (current.m5Binding != null && current.portableAccountId != null &&
                                current.portableAccountId == current.activeUserId?.value) {
                                current.pendingPublicId?.let { completeOnboarding(settingsStore, it) }
                            }
                        }
                        onboardingChecked = true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        startupIssue = R.string.portable_account_operation_failed
                    }
                    return@LaunchedEffect
                }
                portableAccountRuntime.store.recoverIdentity()
                if (journal.pendingEnrollment) {
                    portableAccountRuntime.resume()
                    return@LaunchedEffect
                }
                val restoredBinding = admissionRecoveryBootstrap.restoreExistingBindingIfPresent(
                    pairingRuntime,
                ) {
                    settingsStore.mutate { current ->
                        if (current.m5Binding == null) current else {
                            current.copy(m5AdmissionCheckpoint = null)
                        }
                    }
                }
                if (!restoredBinding && admissionRecoveryBootstrap.checkpoint == null) {
                    pairingRuntime.recoverAndRefresh()
                } else if (!restoredBinding) {
                    admissionRecoveryBootstrap.checkpoint?.let { checkpoint ->
                        if (pairingRuntime.recoverAdmissionTrust(checkpoint)) {
                            admissionRuntime.recover(checkpoint).join()
                        }
                    }
                }
            }
            LaunchedEffect(portableAccountRuntime, pairingLifecycle, settings.m5Binding?.bindingCommitId,
                settings.activeServerProfileId, settings.activeUserId, settings.serverBaseUrl, resumeHome) {
                if (!resumeHome) return@LaunchedEffect
                portableAccountRuntime.refresh()
                if (settings.m5Binding != null) {
                    pairingLifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        portableAccountRuntime.retryIncompleteProfile(
                            networkAvailability(context.getSystemService(android.net.ConnectivityManager::class.java))
                        )
                    }
                }
            }
            LaunchedEffect(portableAccountRuntime, settings.portableAccountId, settings.activeServerProfileId,
                settings.activeUserId, settings.m5Binding?.bindingCommitId, resumeHome) {
                if (!resumeHome) return@LaunchedEffect
                val owner = portableAccountRuntime.store.ownership() ?: return@LaunchedEffect
                try {
                    portableAccountData.persistOwnership(owner.accountId, null, owner.standaloneSinceMs)
                    app.autplay.work.PortableAccountWork.enqueueLocal(context, owner.accountId)
                    if (settings.activeUserId?.value == owner.accountId && settings.m5Binding != null) {
                        val profile = requireNotNull(settings.activeServerProfileId)
                        portableAccountData.persistOwnership(owner.accountId, profile.value, 0)
                        app.autplay.work.PortableAccountWork.enqueue(context, owner.accountId, profile.value)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { pairingSafeError = "ACCOUNT_SCOPE_IDENTITY_CONFLICT" }
            }
            var waveCoordinator by remember { mutableStateOf<WaveCoordinator?>(null) }
            LaunchedEffect(binding, resumeHome, settings.serverBaseUrl, settings.accountSignedOut) {
                val eligible = binding != null && resumeHome && !settings.accountSignedOut
                if (!eligible) {
                    AutPlayRuntime.releaseWaveCoordinator()
                }
                waveCoordinator = if (binding == null || !eligible) null else runCatching {
                    AutPlayRuntime.waveCoordinator(context, binding)
                }.getOrNull()
            }
            var onboardingCompletionRoute by rememberSaveable { mutableStateOf<String?>(null) }
            var preparingArtistSetup by rememberSaveable { mutableStateOf(false) }
            AutPlayTheme(appearanceFrom(settings), artworkSettings = settings) {
                val checkForUpdate = rememberAndroidUpdatePrompt()
                Surface(modifier = Modifier.fillMaxSize()) {
                    var offlineSignIn by rememberSaveable(settings.accountSignedOut) { mutableStateOf(false) }
                    var returnServer by remember(onboardingComplete) { mutableStateOf<String?>(null) }
                    var returnId by remember(onboardingComplete) { mutableStateOf<String?>(null) }
                    var returnToSignIn by remember(onboardingComplete) { mutableStateOf(false) }
                    val accountStatus = portableAccountUi.state.status
                    val phoneActive = selfPairingUi.state.recipient != SelfPairingRecipientState.Idle &&
                        selfPairingUi.state.recipient != SelfPairingRecipientState.Connected
                    val issue = startupIssue
                    if (issue != null) {
                        Box(contentAlignment = Alignment.Center) {
                            Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp)) {
                                Text(stringResource(issue))
                                Button(onClick = { startupIssue = null; startupAttempt++ }) {
                                    Text(stringResource(R.string.onboarding_check_connection))
                                }
                            }
                        }
                    } else if (!journalChecked) {
                        Box(contentAlignment = Alignment.Center) { Text(BOOTSTRAP_LABEL) }
                    } else if (portableAccountUi.showRestore) {
                        val result = (portableAccountUi.restore.page as? RestorePage.Copy)?.result
                        AccountRestoreScreen(
                            account = portableAccountUi,
                            settings = settings,
                            allowUnsafeServerQr = allowUnsafePairingHttp,
                            onReturnToSignIn = { server, publicId ->
                                returnServer = server
                                returnId = publicId
                                if (result != null) offlineSignIn = result.server == null
                            },
                        )
                    } else if (!onboardingComplete && !onboardingChecked && !phoneActive && !accountStatus.pendingEnrollment) {
                        Box(contentAlignment = Alignment.Center) { Text(BOOTSTRAP_LABEL) }
                    } else if (!accountStatus.pendingEnrollment && !phoneActive && settings.accountSignedOut && offlineSignIn && settings.portableAccountId != null) {
                        app.autplay.ui.profilepairing.AccountSignInScreen(
                            publicId = settings.pendingPublicId.orEmpty(),
                            onBackToServer = { offlineSignIn = false },
                            onForgotPassword = {
                                portableAccountUi.restore.open(returnServer ?: settings.serverBaseUrl, settings.pendingPublicId)
                            },
                            signIn = portableAccountRuntime::signInLocal,
                        )
                    } else if (!onboardingComplete) {
                        var serverReview by remember {
                            mutableStateOf<Pair<PairingFlowSnapshot, CompletableDeferred<Boolean>>?>(null)
                        }
                        serverReview?.let { (server, reply) ->
                            AutPlayDialog(
                                onDismissRequest = { reply.complete(false) },
                                title = { Text(stringResource(R.string.profile_connection_trust)) },
                                text = {
                                    Column(Modifier.verticalScroll(rememberScrollState())) {
                                        Text(stringResource(R.string.account_start_account_server, server.apiOrigin))
                                        if (server.streamOrigin != server.apiOrigin) {
                                            Text(stringResource(R.string.account_start_music_server, server.streamOrigin))
                                        }
                                    }
                                },
                                confirmButton = { Button(onClick = { reply.complete(true) }) { Text(stringResource(R.string.profile_trust_server)) } },
                                dismissButton = { TextButton(onClick = { reply.complete(false) }) { Text(stringResource(R.string.profile_cancel)) } },
                            )
                        }
                        suspend fun finishConnection(publicId: String, expected: PendingAccountConnection? = null): Boolean {
                            val account = settingsStore.settings.first()
                            return account.m5Binding != null && account.portableAccountId != null &&
                                (expected == null || account.serverBaseUrl == expected.apiOrigin &&
                                    account.m5Binding.bindingCommitId == expected.bindingCommitId) &&
                                account.portableAccountId == account.activeUserId?.value && account.pendingPublicId == publicId &&
                                completeOnboarding(settingsStore, publicId)
                        }
                        suspend fun connectAccount(
                            origin: String, publicId: String, password: CharArray, mode: Enrollment,
                        ): Boolean {
                            val authenticated = portableAccountRuntime.connectOnboarding(origin, publicId, password, mode) { snapshot ->
                                val reply = CompletableDeferred<Boolean>()
                                serverReview = snapshot to reply
                                try { reply.await() } finally { serverReview = null }
                            }
                            if (!authenticated) return false
                            preparingArtistSetup = mode == Enrollment.REGISTER_NEW || mode == Enrollment.CONNECT_LOCAL
                            return finishConnection(publicId).also { if (!it) preparingArtistSetup = false }
                        }
                        // Local creation can be interrupted before the onboarding revision is written.
                        // Only the registration checkpoint permits connecting this profile during setup.
                        val savedPublicId = accountStatus.publicId?.takeIf {
                            !settings.accountSignedOut && settings.m5Binding == null &&
                                (settings.onboardingRegistrationOrigin != null || accountStatus.offlineRecoveryAllowed || accountStatus.recoveryUnsaved)
                        }
                        val registrationOrigin = settings.onboardingRegistrationOrigin?.takeIf { savedPublicId != null }
                        WelcomeOnboardingScreen(
                            initialPublicId = accountStatus.publicId ?: settings.pendingPublicId ?: returnId,
                            initialServer = registrationOrigin ?: returnServer ?: settings.serverBaseUrl,
                            preferSignIn = returnToSignIn,
                            onRecoverAccount = { server, publicId, fromSignIn ->
                                returnToSignIn = fromSignIn
                                portableAccountUi.restore.open(server, publicId)
                            },
                            startWithSignIn = settings.accountSignedOut || (accountStatus.publicId != null && savedPublicId == null),
                            pendingEnrollment = accountStatus.pendingEnrollment,
                            pendingConnection = accountStatus.pendingConnection,
                            checkingConnection = !onboardingChecked || accountStatus.busy,
                            resumeConnection = { target ->
                                portableAccountRuntime.resume(target) && finishConnection(target.publicId, target)
                            },
                            savedPublicId = savedPublicId,
                            continueServerAccount = if (registrationOrigin == null) null else { origin, publicId, password ->
                                connectAccount(origin, publicId, password, Enrollment.CONNECT_LOCAL)
                            },
                            openSavedAccount = portableAccountRuntime::signInLocal,
                            onOfflineSignIn = if (settings.accountSignedOut && settings.portableAccountId != null) {
                                { offlineSignIn = true }
                            } else null,
                            serverSignInError = { portableAccountRuntime.state.value.error },
                            serverConnectionIssue = { pairingRuntime.state.value.connectionIssue },
                            allowUnsafeServerQr = allowUnsafePairingHttp,
                            onConnectPhone = selfPairingUi.actions.scan.takeIf {
                                selfPairingUi.state.canScan && accountStatus.publicId == null && settings.portableAccountId == null
                            },
                            phoneContent = if (phoneActive) {
                                { usePassword -> FirstRunPhone(selfPairingUi, usePassword) }
                            } else null,
                            createAccount = portableAccountRuntime::create,
                            existingAccount = { origin, publicId, password ->
                                connectAccount(origin, publicId, password, Enrollment.SIGN_IN)
                            },
                            newServerAccount = if (settings.accountSignedOut) null else { origin, publicId, password ->
                                connectAccount(origin, publicId, password, Enrollment.REGISTER_NEW)
                            },
                            onExitSignIn = pairingRuntime::leaveSignInDiscovery,
                            onComplete = { destination, publicId ->
                                completeOnboarding(settingsStore, publicId).also { completed ->
                                    if (completed) onboardingCompletionRoute = destination.route
                                }
                            },
                        )
                    } else {
                        // Switching clears the old binding and recreates the navigation tree.
                        // Keep the new server's trust prompt in view across that one transition.
                        var switchingServer by remember { mutableStateOf(false) }
                        LaunchedEffect(binding) { if (binding == null) switchingServer = false }
                        suspend fun changeServer(action: suspend () -> Boolean): Boolean {
                            switchingServer = true
                            try {
                                return action()
                            } finally {
                                val pairing = pairingRuntime.state.value.pairing
                                if (pairing is PairingState.Connected || pairing is PairingState.Blocked) {
                                    switchingServer = false
                                }
                            }
                        }
                        val initialDestination = if (switchingServer && binding == null) UiDestination.SettingsAccount
                        else onboardingCompletionRoute
                            ?.let(UiDestination::fromRoute)
                            ?: UiDestination.Home
                        key(binding?.serverProfileId?.value ?: LEGACY_PROFILE_ID, binding?.userId?.value) {
                            var firstWaveGuide by rememberSaveable { mutableStateOf(false) }
                            var waveSetupSyncRequested by rememberSaveable { mutableStateOf(false) }
                            LaunchedEffect(binding, waveSetupSyncRequested) {
                                if (binding == null || !waveSetupSyncRequested) return@LaunchedEffect
                                val synced = try {
                                    app.autplay.application.sync.SyncBindingInitializer(AutPlayRuntime.database(context)).ensure(binding)
                                    AutPlayRuntime.syncCoordinator(context, binding).run(binding)
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { false }
                                if (!synced) {
                                    try {
                                        syncScheduler.enqueue(DeferredWorkRequest(
                                            DeferredWorkKind.SYNC, DeferredWorkSubject.Device(binding.deviceId), binding.serverProfileId,
                                        ))
                                    } catch (cancelled: CancellationException) { throw cancelled }
                                    catch (_: Exception) { /* The regular sync scheduler can recover on its next run. */ }
                                }
                                waveSetupSyncRequested = false
                            }
                            val welcome = if (binding != null && settings.m5Binding != null && settings.serverBaseUrl != null) {
                                val online by remember(context) {
                                    networkAvailability(context.getSystemService(android.net.ConnectivityManager::class.java))
                                }.collectAsState(initial = preparingArtistSetup)
                                app.autplay.ui.showArtistSetup(
                                    online = online,
                                    suspended = sharedMusic != null,
                                    justRegistered = preparingArtistSetup,
                                    onChecked = { preparingArtistSetup = false },
                                    status = { AutPlayRuntime.serverFeatures(context, binding).artistWelcomeStatus() },
                                    browse = { parent, query, seen ->
                                        AutPlayRuntime.serverFeatures(context, binding).welcomeArtists(parent, query, seen)
                                    },
                                    finish = { ids, enforceMinimum ->
                                        AutPlayRuntime.serverFeatures(context, binding).finishArtistWelcome(ids, enforceMinimum)
                                    },
                                    onFinished = {
                                        onboardingCompletionRoute = UiDestination.Home.route
                                        firstWaveGuide = true
                                        waveSetupSyncRequested = true
                                    },
                                    importFavorites = { saved, close ->
                                        app.autplay.ui.ExternalCollectionDialog(binding, "", true, onFavoritesSaved = saved, onClose = close)
                                    },
                                )
                            } else false
                            if (!welcome) CompositionLocalProvider(LocalCheckForAndroidUpdate provides checkForUpdate) {
                                OfflineLibraryScreen(
                                    binding,
                                    searchRepository,
                                    sliceRepository,
                                    playbackRepository,
                                    playbackOwner,
                                    downloadRepository,
                                    syncStatusRepository,
                                    syncScheduler,
                                    importRepository,
                                    recommendationRepository,
                                    settings,
                                    settingsStore,
                                    waveCoordinator,
                                    pairingRuntime,
                                    pairingRuntimeState,
                                    admissionRuntime,
                                    admissionState,
                                    publicRegistrationCoordinator,
                                    publicRegistrationState,
                                    selfPairingUi,
                                    portableAccountUi.copy(actions = portableAccountUi.actions.copy(
                                        prepareServerChange = pairingRuntime::prepareServerChange,
                                        switchServer = { candidate, login, password ->
                                            changeServer { portableAccountRuntime.switchServer(candidate, login, password) }
                                        },
                                        switchServerWithoutLogout = { candidate, login, password ->
                                            changeServer {
                                                portableAccountRuntime.switchServerWithoutLogout(candidate, login, password)
                                            }
                                        },
                                    )),
                                    pairingSafeError,
                                    initialDestination = initialDestination,
                                    firstWave = FirstWaveSetupUi(firstWaveGuide, waveSetupSyncRequested) {
                                        firstWaveGuide = false
                                    },
                                    pendingPlaybackOpen = pendingPlaybackOpen,
                                    pendingSharedWave = pendingSharedWave,
                                    clearPairingSafeError = { pairingSafeError = null },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AppLanguageProvider(
    storedLanguage: String,
    content: @Composable () -> Unit,
) {
    val baseContext = LocalContext.current
    val baseConfiguration = LocalConfiguration.current
    val language = AppLanguage.fromStoredValue(storedLanguage)
    LaunchedEffect(baseContext, language) {
        synchronizeFrameworkAppLanguage(baseContext, language)
    }
    val localizedContext = remember(baseContext, baseConfiguration, language) {
        localizedAppContext(baseContext, language)
    }
    if (localizedContext === baseContext) {
        content()
    } else {
        CompositionLocalProvider(
            LocalContext provides localizedContext,
            LocalConfiguration provides localizedContext.resources.configuration,
            LocalResources provides localizedContext.resources,
            content = content,
        )
    }
}

internal fun synchronizeFrameworkAppLanguage(context: Context, language: AppLanguage) {
    if (Build.VERSION.SDK_INT < 33) return
    val desiredLocales = LocaleList.forLanguageTags(language.languageTag)
    val localeManager = context.getSystemService(LocaleManager::class.java)
    if (localeManager.applicationLocales.toLanguageTags() != desiredLocales.toLanguageTags()) {
        localeManager.applicationLocales = desiredLocales
    }
}

internal fun localizedAppContext(baseContext: Context, language: AppLanguage): Context {
    val locale = Locale.forLanguageTag(language.languageTag)
    val configuration = Configuration(baseContext.resources.configuration).apply {
        setLocales(LocaleList(locale))
    }
    // Keep the Activity in the ContextWrapper chain for Activity Result and other owners.
    return android.view.ContextThemeWrapper(baseContext, 0).apply {
        applyOverrideConfiguration(configuration)
    }
}

@Composable
@UnstableApi
private fun OfflineLibraryScreen(
    binding: ClientEventBinding?,
    searchRepository: LocalTrackSearchRepository,
    sliceRepository: LibraryVerticalSliceRepository,
    playbackRepository: PlaybackPersistenceRepository,
    playbackOwner: PlaybackSessionOwner,
    downloadRepository: DownloadIntentRepository,
    syncStatusRepository: SyncStatusRepository,
    syncScheduler: DeferredWorkScheduler,
    importRepository: LocalImportReviewRepository,
    recommendationRepository: OfflineRecommendationRepository,
    settings: NonSecretSettings,
    settingsStore: NonSecretSettingsStore,
    waveCoordinator: WaveCoordinator?,
    pairingRuntime: ProfilePairingRuntime,
    pairingRuntimeState: app.autplay.application.profilepairing.ProfilePairingRuntimeState,
    admissionRuntime: app.autplay.application.profilepairing.AdmissionRuntime,
    admissionState: app.autplay.application.profilepairing.AdmissionState,
    publicRegistrationCoordinator: PublicAccountRegistrationCoordinator,
    publicRegistrationState: PublicAccountRegistrationState,
    selfPairingUi: MainSelfPairingUi,
    portableAccountUi: MainPortableAccountUi,
    pairingSafeError: String?,
    initialDestination: UiDestination = UiDestination.Home,
    firstWave: FirstWaveSetupUi = FirstWaveSetupUi(),
    pendingPlaybackOpen: MutableStateFlow<Boolean>? = null,
    pendingSharedWave: MutableStateFlow<String?>? = null,
    clearPairingSafeError: () -> Unit,
) {
    val activeProfileId = binding?.serverProfileId?.value
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    LaunchedEffect(activeProfileId, context) {
        val app = context.applicationContext
        AutPlayRuntime.database(app).refreshFilenameIndex(activeProfileId ?: "legacy-unscoped",
            app.getSharedPreferences("search-index-versions", android.content.Context.MODE_PRIVATE))
    }
    val shareContactTitle = stringResource(R.string.profile_share_contact_title)
    val shareAccountTitle = stringResource(R.string.profile_share_account_title)
    val trainingConsent = rememberTrainingConsentUi(settings, pairingRuntimeState.pairing)
    var verifiedDeveloperMode by remember(
        binding?.serverProfileId,
        binding?.userId,
        binding?.deviceId,
        settings.m5Binding?.bindingCommitId,
    ) { mutableStateOf(false) }
    suspend fun refreshDeveloperModeApproval() {
        val active = binding
        verifiedDeveloperMode = false
        val enabled = if (active == null) false else runCatching {
            AutPlayRuntime.serverFeatures(context, active).developerModeEnabled()
        }.getOrDefault(false)
        verifiedDeveloperMode = enabled
        settingsStore.mutate { current ->
            if (current.activeServerProfileId == active?.serverProfileId &&
                current.activeUserId == active?.userId && current.deviceId == active?.deviceId
            ) current.copy(developerMode = enabled) else current.copy(developerMode = false)
        }
    }
    LaunchedEffect(
        binding?.serverProfileId,
        binding?.userId,
        binding?.deviceId,
        settings.m5Binding?.bindingCommitId,
    ) {
        refreshDeveloperModeApproval()
    }
    val (ownerProvisioningCoordinator, ownerProvisioningState) = rememberOwnerProvisioning(
        binding?.takeIf { it.canQueryOwnerLists(settings, pairingRuntimeState.pairing) }, settings,
    )
    val publicInvitationPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use(::readBoundedPublicInvitationBytes)
                    ?: error("ACCOUNT_INVITATION_DOCUMENT_UNAVAILABLE")
            }.onSuccess { bytes ->
                try {
                    publicRegistrationCoordinator.importDocument(
                        app.autplay.application.publicaccess.AccountInvitationParser.MIME_TYPE,
                        bytes,
                    )
                } finally {
                    bytes.fill(0)
                }
            }
        }
    }
    val publicInvitationQrScanner = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val payload = result.data?.getStringExtra(EnrollmentQrScannerActivity.EXTRA_PAYLOAD)
            ?.takeIf { result.resultCode == Activity.RESULT_OK && it.length in 2..16_384 }
        if (payload != null) {
            val bytes = payload.toByteArray(Charsets.UTF_8)
            try {
                publicRegistrationCoordinator.importDocument(
                    app.autplay.application.publicaccess.AccountInvitationParser.MIME_TYPE,
                    bytes,
                )
            } finally {
                bytes.fill(0)
            }
        }
    }
    val serverQrScanner = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        result.data?.getStringExtra(EnrollmentQrScannerActivity.EXTRA_PAYLOAD)
            ?.takeIf { result.resultCode == Activity.RESULT_OK }
            ?.let { pairingRuntime.startDiscovery(it.trim()) }
    }
    val enrollmentInvitationQrScanner = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        result.data?.getStringExtra(EnrollmentQrScannerActivity.EXTRA_PAYLOAD)
            ?.takeIf { result.resultCode == Activity.RESULT_OK && it.length in 2..4096 }
            ?.let(pairingRuntime::exchangeInvitation)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    val navigation = rememberAutPlayNavigationState(initialDestination)
    val (socialRuntime, socialState) = rememberMainSocialUi(binding, settings, waveCoordinator, navigation)
    val coreProductRepository = remember(context) { CoreProductRepository(AutPlayRuntime.database(context)) }
    val artistCatalogPort = rememberRoomArtistCatalogPort(context, binding)
    val libraryOwnerUserId = binding?.takeIf { it.serverProfileId.value == activeProfileId }?.userId?.value
    val libraryEntries by key(coreProductRepository, activeProfileId, libraryOwnerUserId) {
        remember { coreProductRepository.libraryEntries(activeProfileId, ownerUserId = libraryOwnerUserId) }.collectAsState(initial = emptyList())
    }
    val activeQueueContextRepository = remember(context, scope) {
        ActiveQueueContextRepository.fromDatabase(AutPlayRuntime.database(context), scope)
    }
    var miniPlayerDismissed by rememberSaveable { mutableStateOf(false) }
    val playerAdapter = remember(context, lifecycleOwner, activeQueueContextRepository) {
        PlaybackPresentationAdapter(
            context, lifecycleOwner.lifecycle, activeQueueContextRepository,
            initialMiniPlayerDismissed = miniPlayerDismissed,
            onMiniPlayerDismissedChanged = { miniPlayerDismissed = it },
        )
    }
    val playbackActions = remember(playerAdapter, waveCoordinator) {
        PlaybackInteractionRouter(
            direct = PlaybackPresentationActionPort(playerAdapter),
            wave = waveCoordinator?.let(::WaveCoordinatorHostPlaybackCommandPort),
        )
    }
    DisposableEffect(playerAdapter) {
        onDispose { playerAdapter.close() }
    }
    val playerState by playerAdapter.state.collectAsState()
    ObserveFirstWavePlayback(firstWave, playerState)
    val queueEditorRepository = remember(context, playbackOwner) {
        QueueEditorRepository(AutPlayRuntime.database(context), playbackOwner)
    }
    val queueProjection by remember(queueEditorRepository, activeProfileId) {
        queueEditorRepository.observeActive(activeProfileId)
    }.collectAsState(initial = null)
    LaunchedEffect(navigation, pendingPlaybackOpen) {
        pendingPlaybackOpen?.collect { requested ->
            if (requested && pendingPlaybackOpen.compareAndSet(true, false)) navigation.navigate(UiDestination.NowPlaying)
        }
    }
    val destination = navigation.current
    val statisticsOwner = rememberStatisticsOwner(binding, settings, settingsStore, portableAccountUi, destination)
    val ownerStatisticsState by key(statisticsOwner) { statisticsOwner.state.collectAsState() }
    LaunchedEffect(destination, statisticsOwner) {
        if (destination == UiDestination.Statistics) statisticsOwner.refresh()
    }
    val historyRepository = remember(context) { HistoryRepository(AutPlayRuntime.database(context)) }
    val historyAccountId = binding?.userId?.value
    val historyBindingCommit = settings.m5Binding?.bindingCommitId
    var historyState by remember(activeProfileId, historyAccountId, historyBindingCommit) { mutableStateOf(HistoryUiState()) }
    var historyWindowSize by remember(activeProfileId, historyAccountId) { mutableIntStateOf(HistoryRepository.DEFAULT_PAGE_SIZE) }
    var historyReload by remember(activeProfileId, historyAccountId) { mutableIntStateOf(0) }
    LaunchedEffect(destination, activeProfileId, historyAccountId, historyBindingCommit, historyWindowSize, historyReload) {
        if (destination != UiDestination.History) return@LaunchedEffect
        historyRepository.observeWindow(activeProfileId, historyAccountId, historyWindowSize)
            .catch { historyState = historyState.copy(loading = false, loadingMore = false, error = true) }
            .collect { page ->
                historyState = HistoryUiState(items = page.items, loading = false,
                    nextCursor = page.nextCursor.takeIf { historyWindowSize < HistoryRepository.MAX_PAGE_SIZE })
            }
    }
    LaunchedEffect(destination, socialRuntime) {
        if (destination != UiDestination.Profile) socialRuntime?.clearFriendProfileStatistics()
        if (destination == UiDestination.Profile || destination == UiDestination.WaveRooms) {
            socialRuntime?.refreshSnapshot()
        }
    }
    val view = legacyView(destination)
    val coreProductState = rememberCoreProductUiState(activeProfileId)
    var localSearchCategory by rememberSaveable(activeProfileId) { mutableStateOf<LibrarySearchCategory?>(null) }
    val searchCategory = localSearchCategory ?: LibrarySearchCategory.entries.firstOrNull {
        it.field == coreProductState.searchKind && (it != LibrarySearchCategory.Auto || binding != null)
    } ?: LibrarySearchCategory.Track
    LaunchedEffect(destination, coreProductState) {
        if (destination == UiDestination.Library && coreProductState.consumeLegacyDownloadsRedirect()) {
            navigation.navigate(UiDestination.Downloads)
        }
    }
    val coreActionGate = remember { SingleFlightActionGate() }
    val selectionSourceResolver = remember(context) {
        app.autplay.playback.AndroidPlaybackSourceResolver.production(context, AutPlayRuntime.database(context))
    }
    val preparingDownloads = remember(settings.activeServerProfileId, settings.activeUserId) { mutableStateMapOf<String, Boolean>() }
    var searchCompleted by rememberSaveable { mutableStateOf(false) }
    var searchSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    var searchResults by remember { mutableStateOf<List<LocalTrackSearchResult>>(emptyList()) }
    var searchLoading by remember { mutableStateOf(false) }
    var vaultSearchLoading by remember { mutableStateOf(false) }
    var vaultSearchError by remember { mutableStateOf(false) }
    var vaultSearchResults by remember { mutableStateOf<List<VaultSearchResult>>(emptyList()) }
    var vaultSearchCompleted by rememberSaveable { mutableStateOf(false) }
    val searchGeneration = remember { SearchGenerationGuard() }
    val searchResultStore = remember { SearchResultStore<LocalTrackSearchResult>() }
    val vaultSearchResultStore = remember { SearchResultStore<VaultSearchResult>() }
    val vaultSearchProjector = remember(context) { VaultSearchProjector(AutPlayRuntime.database(context)) }
    val vaultPager = remember(context, vaultSearchProjector, searchGeneration, vaultSearchResultStore) {
        VaultSearchPager(context, vaultSearchProjector, searchGeneration, vaultSearchResultStore)
    }
    val commandErrorState = app.autplay.ui.rememberCommandErrorState(activeProfileId, destination, coreProductState.selectedDetail)
    var stableError by commandErrorState
    LaunchedEffect(pairingSafeError) {
        pairingSafeError?.let {
            stableError = it
            clearPairingSafeError()
        }
    }
    var homeError by remember(activeProfileId) { mutableStateOf(false) }
    var searchError by remember(activeProfileId) { mutableStateOf(false) }
    var libraryError by remember(activeProfileId) { mutableStateOf(false) }
    var libraryImportInProgress by remember(activeProfileId) { mutableStateOf(false) }
    var lastImportedTitle by remember(activeProfileId) { mutableStateOf<String?>(null) }
    var homeRetryNonce by remember { mutableStateOf(false) }
    val playbackState by PlaybackRuntimeState.state.collectAsState()
    var selectedImportEntryId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingImportControl by remember { mutableStateOf<ImportJobControlAction?>(null) }
    var importControlError by remember { mutableStateOf(false) }
    val repositorySnapshot = rememberOfflineRepositorySnapshot(
        coreProductRepository,
        artistCatalogPort,
        downloadRepository,
        syncStatusRepository,
        importRepository,
        binding,
        selectedImportEntryId,
    )
    val playlists = repositorySnapshot.playlists
    val libraryReleases = repositorySnapshot.releaseWindow.visible
    val historyCount = repositorySnapshot.historyCount
    val downloads = repositorySnapshot.downloads
    val localAudioStates = repositorySnapshot.localAudio
    val downloadedTrackIds = repositorySnapshot.downloadedTrackIds
    val homeRecentlyAdded = repositorySnapshot.recentlyAdded
    val homeRecentlyPlayed = repositorySnapshot.recentlyPlayed
    val homeActiveQueue = repositorySnapshot.activeQueue
    val playlistOrderConflicts by remember(activeProfileId, destination, sliceRepository) {
        if (activeProfileId != null && destination == UiDestination.SyncStatus) {
            sliceRepository.observePlaylistOrderConflicts(activeProfileId)
        } else kotlinx.coroutines.flow.flowOf(emptyList())
    }.collectAsState(initial = emptyList())
    val accountSync = rememberAccountSync(
        binding, settings, settingsStore, syncScheduler, portableAccountUi.runtime.store,
        pairingRuntime, repositorySnapshot.syncStatus,
    )
    val syncStatus = accountSync.status
    val waveLibrarySyncing = binding != null && syncStatus.lastErrorCode == null &&
        syncStatus.bootstrapState in setOf("NOT_STARTED", "BOOTSTRAPPING", "RESET_REQUIRED")
    LaunchedEffect(stableError, libraryEntries, binding) {
        if (stableError == "MY_WAVE_EMPTY" && binding != null && myWaveNetworkAvailable(context) &&
            libraryEntries.any { !it.removed && it.serverPlaybackCandidate }) stableError = null
    }
    val importProfileId = repositorySnapshot.importProfileId
    val importJob = repositorySnapshot.importJob
    val importItems = repositorySnapshot.importItems
    val selectedImportItem = repositorySnapshot.selectedImportItem
    val importCandidates = repositorySnapshot.importCandidates
    var homeFeed by remember(
        activeProfileId,
        binding?.userId?.value,
        binding?.deviceId?.value,
    ) { mutableStateOf<HomeFeed?>(null) }
    val presentationResults = remember(
        activeProfileId,
        binding?.userId?.value,
        binding?.deviceId?.value,
    ) { mutableStateMapOf<String, RecommendationPresentationResult>() }
    val coreBindingKey = activeProfileId ?: LEGACY_PROFILE_ID
    val detailOwnerKey = "$coreBindingKey:${binding?.userId?.value}:${binding?.deviceId?.value}"
    val detailContextKey = detailOwnerKey
    val currentPlaylistOwner = androidx.compose.runtime.rememberUpdatedState(binding)
    val pendingPlaylistRemovals = remember(scope, sliceRepository, detailOwnerKey, commandErrorState) {
        PendingPlaylistRemovals(scope, commit = { id ->
            if (currentPlaylistOwner.value != binding) throw kotlinx.coroutines.CancellationException()
            sliceRepository.removePlaylistEntry(binding, LocalId(id), LocalId.random(), System.currentTimeMillis())
        }, onError = { stableError = "PLAYLIST_ENTRY_UNAVAILABLE" })
    }
    val playlistMutationActions = remember(scope, sliceRepository, detailOwnerKey, commandErrorState) {
        buildManualPlaylistActions(
            scope = scope,
            binding = { binding },
            sliceRepository = sliceRepository,
            playlistProfileId = activeProfileId,
            trackTitle = { trackId -> coreProductRepository.trackDetail(trackId, activeProfileId)?.title },
            reportError = { stableError = it },
        )
    }
    var selectedTrackRefId by remember(coreBindingKey) {
        mutableStateOf(
            coreProductState.selectedDetail
                ?.takeIf { it.kind == DetailKind.Track }
                ?.stableId,
        )
    }
    val activeHomeFeed = homeFeed?.takeIf { feed ->
        binding != null &&
            feed.ownerProfileId == binding.serverProfileId.value &&
            feed.ownerUserId == binding.userId.value &&
            feed.ownerDeviceId == binding.deviceId.value
    }
    val weeklyRelease = coreProductState.selectedDetail?.takeIf { it.kind == DetailKind.Release }?.let { selected ->
        activeHomeFeed?.recentRelevantReleases?.firstOrNull { it.localReleaseId == selected.stableId }
    }
    val coreDetailState = rememberOfflineCoreDetailState(
        weeklyRelease = weeklyRelease,
        repository = coreProductRepository,
        artistCatalogPort = artistCatalogPort,
        cache = remember(context) { AutPlayRuntime.artistPages(context) },
        target = coreProductState.selectedDetail,
        profileId = activeProfileId,
        contextKey = detailContextKey,
        owner = binding,
        reportError = { stableError = it },
    )
    var detailHistory by rememberSaveable(activeProfileId) { mutableStateOf<List<String>>(emptyList()) }
    fun closeCoreDetail() {
        selectedTrackRefId = null
        coreProductState.clearDetail()
        detailHistory = emptyList()
    }
    fun backFromDetail() {
        val history = ArrayList(detailHistory)
        val toPlayer = history.lastOrNull() == UiDestination.NowPlaying.route
        if (toPlayer) history.removeAt(history.lastIndex)
        val previous = history.removeLastOrNull()
        if (previous == null) closeCoreDetail() else {
            CoreProductSavedState.decodeHistory(previous)?.let(coreProductState::selectDetail) ?: closeCoreDetail()
        }
        detailHistory = history
        if (toPlayer || previous == null) navigation.navigateBack()
    }
    val hasVisibleCoreDetail = destination == UiDestination.Library && coreProductState.selectedDetail != null
    val hasLibrarySection = destination == UiDestination.Library && coreProductState.librarySection != LibrarySection.Overview
    val hasLibraryQuery = destination == UiDestination.Library && coreProductState.query.isNotBlank()
    fun returnToLibraryOverview() {
        coreProductState.librarySection = LibrarySection.Overview
        coreProductState.libraryFilter = LibraryFilter.All
        coreProductState.libraryListAnchor = null
    }
    fun navigateBack() {
        when {
            hasVisibleCoreDetail -> backFromDetail()
            hasLibraryQuery -> coreProductState.query = ""
            destination == UiDestination.Library && localSearchCategory == LibrarySearchCategory.Wave ->
                localSearchCategory = null
            hasLibrarySection -> returnToLibraryOverview()
            !navigation.navigateBack() -> navigation.navigate(UiDestination.Home)
        }
    }
    BackHandler(enabled = destination != UiDestination.Home || navigation.canNavigateBack) {
        navigateBack()
    }
    var selectedUploadCandidate by remember { mutableStateOf<VaultUploadCandidate?>(null) }
    var remoteImportJobId by rememberSaveable(activeProfileId) { mutableStateOf<String?>(null) }
    var serverUiState by rememberSaveable(
        activeProfileId,
        stateSaver = ServerFeaturesUiStateSaver,
    ) { mutableStateOf(ServerFeaturesUiState()) }
    val serverStateRepository = remember { ServerFeatureStateRepository(AutPlayRuntime.database(context)) }
    val durableRemoteImports by (
        binding?.let { serverStateRepository.observeRemoteImports(it.serverProfileId) }
            ?: flowOf(emptyList<RemoteImportJobProjectionEntity>())
    ).collectAsState(initial = emptyList())
    val durableVaultUploads by (
        binding?.let { serverStateRepository.observeVaultUploads(it.serverProfileId) }
            ?: flowOf(emptyList<VaultUploadIntentEntity>())
    ).collectAsState(initial = emptyList())

    LaunchedEffect(durableRemoteImports) {
        if (remoteImportJobId == null) remoteImportJobId = durableRemoteImports.firstOrNull()?.importJobId
        durableRemoteImports
            .filter { shouldScheduleRemoteImport(it.state, it.lastErrorCode) }
            .take(10)
            .forEach { RemoteImportWorkScheduler.enqueue(context, it.importJobId) }
    }
    LaunchedEffect(durableVaultUploads) {
        serverUiState = serverUiState.copy(
            uploadStatus = durableVaultUploads.firstOrNull()?.let { upload ->
                "${upload.state} · ${upload.remoteOffset}/${upload.expectedSize} bytes" +
                    (upload.lastErrorCode?.let { " · $it" } ?: "")
            },
        )
    }

    LaunchedEffect(libraryEntries, selectedTrackRefId) {
        val activeIds = libraryEntries.filterNot { it.removed }.map { it.localUserTrackRefId }
        if (
            selectedTrackRefId != null &&
            coreProductState.selectedDetail?.kind in setOf(null, DetailKind.Track) &&
            selectedTrackRefId !in activeIds
        ) {
            selectedTrackRefId = null
        }
    }
    RefreshSearchOnBindingEffect(
        binding = binding,
        context = context,
        completed = searchCompleted,
        coreState = coreProductState,
        generation = searchGeneration,
        resultStore = searchResultStore,
        vaultResultStore = vaultSearchResultStore,
        repository = searchRepository,
        vaultPager = vaultPager,
        setResults = { searchResults = it },
        setLoading = { searchLoading = it },
        setError = { searchError = it },
        setVaultLoading = { vaultSearchLoading = it },
        setVaultError = { vaultSearchError = it },
        setVaultResults = { vaultSearchResults = it },
        setVaultSearched = { vaultSearchCompleted = it },
        reportError = { stableError = it },
    )
    LaunchedEffect(selectedTrackRefId, activeProfileId) {
        val trackRefId = selectedTrackRefId
        selectedUploadCandidate = if (trackRefId == null || binding == null) {
            null
        } else {
            val available = coreProductRepository.availableAudioForTrack(
                trackRefId,
                binding.serverProfileId.value,
            )
            if (available != null) {
                VaultUploadCandidate(
                    trackRefId,
                    available.serverRecordingId,
                    available.localAudioStateId,
                    available.localSha256,
                    available.byteSize,
                )
            } else {
                null
            }
        }
    }

    fun launchServerAction(
        action: String,
        operation: suspend (ServerFeatureRepository) -> Unit,
    ) {
        val activeBinding = binding
        if (activeBinding == null) {
            serverUiState = serverUiState.copy(stableMessage = "SERVER_PROFILE_NOT_ACTIVE")
            return
        }
        scope.launch {
            serverUiState = serverUiState.copy(busyAction = action, stableMessage = null)
            runCatching {
                operation(AutPlayRuntime.serverFeatures(context, activeBinding))
            }.onFailure {
                serverUiState = when {
                    action == "SERVER_SEARCH" -> serverUiState.copy(
                        stableMessage = "${action}_UNAVAILABLE",
                        searchAttempted = true,
                        searchError = true,
                    )
                    action in setOf("SERVER_RECOMMENDATIONS", "SERVER_REPLAY_EXACT", "SERVER_REPLAY_ALGORITHMIC") ->
                        serverUiState.copy(
                            stableMessage = "${action}_UNAVAILABLE",
                            recommendationAttempted = true,
                            recommendationError = true,
                        )
                    else -> serverUiState.copy(stableMessage = "${action}_UNAVAILABLE")
                }
            }
            serverUiState = serverUiState.copy(busyAction = null)
        }
    }
    val activityLaunchers = rememberOfflineActivityLaunchers(
        binding = binding,
        scope = scope,
        context = context,
        sliceRepository = sliceRepository,
        importProfileId = importProfileId,
        importRepository = importRepository,
        coreProductState = coreProductState,
        settings = settings,
        settingsStore = settingsStore,
        serverStateRepository = serverStateRepository,
        launchServerAction = ::launchServerAction,
        navigate = navigation::navigate,
        setRemoteImportJobId = { remoteImportJobId = it },
        setServerUiState = { serverUiState = it },
        serverUiState = { serverUiState },
        setLibraryImportInProgress = { libraryImportInProgress = it },
        setLibraryError = { libraryError = it },
        setLastImportedTitle = { lastImportedTitle = it },
        reportError = { stableError = it },
    )
    LaunchedEffect(view, binding, homeRetryNonce, settings.accountSignedOut) {
        if (view == "Home" && binding != null) {
            homeFeed = null
            homeError = false
            val cached = runCatching { recommendationRepository.loadHomeFeed(binding, System.currentTimeMillis()) }
                .onSuccess {
                    homeFeed = it
                    homeError = false
                }
                .onFailure {
                    if (it is CancellationException) throw it
                    homeFeed = null
                    homeError = true
                    stableError = "HOME_FEED_UNAVAILABLE"
                }
                .getOrNull()
            // A valid pack can have no downloaded tracks on this phone. Fetching it again won't fix that.
            if (!settings.accountSignedOut && (cached?.packId == null || cached.isStaleFallback)) {
                RecommendationPackWorkScheduler.enqueue(context, binding.serverProfileId.value)
            }
        }
    }
    LaunchedEffect(view, remoteImportJobId, activeProfileId) {
        val jobId = remoteImportJobId
        if (view == "Server" && jobId != null && serverUiState.importReport?.importJobId != jobId) {
            launchServerAction("SERVER_IMPORT_REFRESH") { server ->
                val report = server.importReport(jobId)
                serverStateRepository.recordImportReport(checkNotNull(binding).serverProfileId, report, System.currentTimeMillis())
                serverUiState = serverUiState.copy(importReport = report)
            }
        }
    }
    val collectionPreferences = rememberCollectionPreferences(context, binding?.userId?.value ?: settings.portableAccountId, activeProfileId)
    val homeContent = homeFeedContent(context, view, settings.m5Binding?.bindingCommitId, coreBindingKey,
        binding, activeHomeFeed, homeRetryNonce, presentationResults, repositorySnapshot.releaseWindow,
        releaseTaste = rememberReleaseTaste(binding?.takeIf { view == "Home" }, libraryEntries,
            collectionPreferences.favorites, activeHomeFeed?.releaseListeningMs.orEmpty()),
        searchingWaves = destination == UiDestination.Library && searchCategory == LibrarySearchCategory.Wave)
    val personalWaveRoomState by (waveCoordinator?.uiState ?: flowOf(app.autplay.application.wave.WaveUiState()))
        .collectAsState(initial = app.autplay.application.wave.WaveUiState())
    val roomPhotos = rememberWaveRoomPhotos(
        waveCoordinator, personalWaveRoomState, settings, visible = view == "Wave",
    )
    fun myWaveAllowed(): Boolean = canStartMyWave(
        playerState.context,
        personalWaveRoomState.roomId != null &&
            personalWaveRoomState.state != app.autplay.domain.wave.WaveRuntimeState.CLOSED,
    )
    val currentMyWaveBinding by rememberUpdatedState(binding)
    val currentMyWaveAllowed by rememberUpdatedState(::myWaveAllowed)
    val personalWaveQueue = rememberPreparedPersonalWaveQueue(
        context, binding, settings, personalWaveRoomState.roomId, lifecycleOwner,
        prepare = view == "Home" && myWaveAllowed() && !settings.accountSignedOut,
    )
    val myWaveScope = key(personalWaveQueue) { rememberCoroutineScope() }
    var pendingWave by remember(personalWaveQueue) { mutableStateOf<HomeWaveRequest?>(null) }
    suspend fun prepareVaultTargets(owner: ClientEventBinding, rows: List<VaultSearchResult>): List<Pair<String, String>> {
        val publications = rows.filter { it.localUserTrackRefId == null }.mapNotNull { it.catalogId }.distinct()
        val granted = if (publications.isEmpty()) emptySet() else
            AutPlayRuntime.serverFeatures(context, owner).prepareCatalogPlayback(publications)
        return vaultSearchProjector.playbackRows(owner.serverProfileId.value, rows, granted)
    }
    val libraryWave = rememberLibraryWaveCommand(context)
    val coreCommandActions = buildCoreCommandActions(
        context = context,
        scope = scope,
        binding = { currentMyWaveBinding },
        activeHomeFeed = { activeHomeFeed },
        presentationResults = presentationResults,
        actionGate = coreActionGate,
        preparingDownload = { id, pending -> if (pending) preparingDownloads[id] = true else preparingDownloads.remove(id) },
        recommendationRepository = recommendationRepository,
        sliceRepository = sliceRepository,
        setHomeFeed = { homeFeed = it },
        reportError = { code ->
            // A source can disappear after a tap. Refresh the list instead of leaving a stale warning.
            if (code == "WHEEL_MIX_EMPTY") homeRetryNonce = !homeRetryNonce else stableError = code
        },
        playbackRepository = playbackRepository,
        playbackOwner = playbackOwner,
        playbackSelection = PlaybackRuntimeState.selection,
        unavailablePlaybackSource = { trackId ->
            val result = selectionSourceResolver.resolve(trackId, System.currentTimeMillis())
            (result as? app.autplay.playback.AndroidSourceResolution.Unavailable)?.reason
        },
        searchResultStore = searchResultStore,
        vaultSearchResultStore = vaultSearchResultStore,
        prepareVaultQueue = ::prepareVaultTargets,
        searchSessionId = { searchSessionId },
        setSearchSessionId = { searchSessionId = it },
        playlistDetail = { coreDetailState.playlist },
        hiddenPlaylistEntries = pendingPlaylistRemovals::hiddenEntries,
        libraryEntries = { libraryEntries },
        setLibraryError = { libraryError = it },
        selectedDetail = { coreProductState.selectedDetail },
        closeCoreDetail = ::closeCoreDetail,
        coreProductRepository = coreProductRepository,
        setTrackDetail = { coreDetailState.track = it },
        bindingContextKey = { detailContextKey },
        setLoadedDetailContextKey = { coreDetailState.loadedContextKey = it },
        myWaveVaultAvailable = { currentMyWaveBinding != null && waveVaultAvailable(context) },
        myWaveAllowed = { currentMyWaveAllowed() },
        displayedQueue = playerState.context,
        setMyWaveStarting = { pendingWave = it },
        myWaveCurrentBinding = { currentMyWaveBinding },
        myWaveScope = myWaveScope,
        personalWaveQueue = personalWaveQueue,
        libraryCollectionWave = libraryWave,
        fetchWave = { owner, wave -> AutPlayRuntime.serverFeatures(context, owner).startWave(wave) },
    )
    val chooseTrackDownload = app.autplay.ui.rememberTrackDownloadPicker(
        detailOwnerKey,
        canPick = { trackId -> binding != null && trackId !in preparingDownloads },
        onSelect = coreCommandActions.downloadTrack,
    )
    val manualPlaylistActions = playlistMutationActions.copy(
        playEntry = coreCommandActions.startPlaylistEntry,
        playShuffled = coreCommandActions.startShuffledPlaylist,
    )
    val searchCommandActions = buildSearchCommandActions(
        scope = scope,
        context = context,
        binding = { binding },
        coreState = coreProductState,
        generation = searchGeneration,
        resultStore = searchResultStore,
        vaultResultStore = vaultSearchResultStore,
        searchRepository = searchRepository,
        vaultPager = vaultPager,
        state = SearchActionState(
            setCompleted = { searchCompleted = it },
            setSessionId = { searchSessionId = it },
            setResults = { searchResults = it },
            setLoading = { searchLoading = it },
            setError = { searchError = it },
            setVaultLoading = { vaultSearchLoading = it },
            setVaultError = { vaultSearchError = it },
            setVaultResults = { vaultSearchResults = it },
            setVaultSearched = { vaultSearchCompleted = it },
        ),
        reportError = { stableError = it },
    )
    fun resumeHomeQueue(trackRefId: String) {
        if (playbackState.localUserTrackRefId == trackRefId && playerState.mediaId != null) {
            playbackActions.toggleDirectPlayPause()
        } else {
            coreCommandActions.startTrack(trackRefId, "HOME", "USER", null)
        }
        navigation.navigate(UiDestination.NowPlaying)
    }
    val albumFocus = rememberAlbumRouteFocus(detailOwnerKey)
    fun openCoreDetail(target: DetailTarget) {
        if (target.kind == DetailKind.Track) {
            coreCommandActions.startTrack(target.stableId, "LIBRARY", "LIBRARY", null)
            return
        }
        albumFocus.clear()
        coreDetailState.rememberArtistPreview(target, repositorySnapshot.artists)
        selectedTrackRefId = null
        detailHistory = buildList {
            if (destination == UiDestination.Library ||
                (destination == UiDestination.NowPlaying && navigation.previousDestination == UiDestination.Library)) {
                addAll(detailHistory)
                coreProductState.selectedDetail?.let { previous ->
                    if (previous != target || destination == UiDestination.NowPlaying) add(CoreProductSavedState.encodeHistory(previous))
                }
            }
            if (destination == UiDestination.NowPlaying) add(UiDestination.NowPlaying.route)
        }
        coreProductState.selectDetail(target)
        navigation.openLibraryDetail()
    }
    fun openCoreCollection(section: LibrarySection, stableId: String) {
        collectionPreferences.detail(section, stableId)?.let(::openCoreDetail)
    }
    val untitledTrack = stringResource(R.string.player_nothing_playing)
    val untitledLibraryTrack = stringResource(R.string.library_untitled_track)
    val queueControls = buildOfflineQueueControls(
        scope, { queueProjection }, queueEditorRepository, playbackOwner,
        activeProfileId, untitledTrack,
        reportError = { stableError = it },
    )
    val allLibraryTrackSummaries = remember(libraryEntries, localAudioStates, downloadedTrackIds, binding != null, untitledLibraryTrack) {
        buildLibraryTrackSummaries(libraryEntries, localAudioStates, downloadedTrackIds, binding != null, untitledLibraryTrack)
    }
    // Playback progress and navigation must not rebuild the full library's like and availability sets.
    val unknownHomeArtist = stringResource(R.string.library_unknown_artist)
    val homeScreenState = remember(binding == null, activeHomeFeed == null, activeHomeFeed?.isStaleFallback,
        homeContent, homeActiveQueue, homeRecentlyPlayed, homeRecentlyAdded, allLibraryTrackSummaries,
        homeError, untitledTrack, unknownHomeArtist) {
        buildHomeScreenUiState(
            localMode = binding == null,
            recommendationLoading = binding != null && activeHomeFeed == null,
            offlineFallback = activeHomeFeed?.isStaleFallback == true,
            releases = homeContent.releases.cards,
            lastRelease = homeContent.releases.lastRelease,
            recommendations = homeContent.recommendations,
            continueListening = homeActiveQueue,
            recentlyPlayed = homeRecentlyPlayed,
            recentlyAdded = homeRecentlyAdded,
            libraryTracks = allLibraryTrackSummaries,
            problems = emptyList(),
            recommendationError = homeError,
            untitledTrack = untitledTrack,
            unknownArtist = unknownHomeArtist,
        ).copy(wheelOrder = homeContent.wheelOrder, wheelOwner = homeContent.visit,
            wheelMixes = homeContent.wheel.mixes, releaseStatus = homeContent.releases.status)
    }
    val libraryScreenState = rememberLibraryBrowseState(
        coreProductRepository, activeProfileId, untitledLibraryTrack, allLibraryTrackSummaries, coreProductState,
        selectedTrackRefId, playlists, libraryReleases, repositorySnapshot, importJob?.reviewRequiredCount ?: 0,
        libraryImportInProgress, lastImportedTitle, libraryError, collectionPreferences.favorites,
        overviewVisible = destination == UiDestination.Library,
        artistCatalog = artistCatalogPort,
        owner = binding,
        accountId = collectionPreferences.accountId,
    )
    val detailRequestIsCurrent = coreDetailState.matches(detailContextKey, coreProductState.selectedDetail)
    val presentedTrackDetail = coreDetailState.track.takeIf { detailRequestIsCurrent }
    val presentedReleaseDetail = coreDetailState.release.takeIf { detailRequestIsCurrent }
    val presentedPlaylistDetail = coreDetailState.playlist.takeIf { detailRequestIsCurrent }
    val presentedArtistDetail = coreDetailState.artist.takeIf { detailRequestIsCurrent }
    val presentedArtistAppearances = coreDetailState.artistAppearances.takeIf { detailRequestIsCurrent }.orEmpty()
    val presentedSubjectArtistCredits = coreDetailState.subjectArtistCredits
        .takeIf { detailRequestIsCurrent }
        .orEmpty()
    val presentedDetailError = coreDetailState.error && detailRequestIsCurrent
    val presentedDetailLoading = coreProductState.selectedDetail != null &&
        (coreDetailState.loading || !detailRequestIsCurrent) && !presentedDetailError
    val (searchScreenState, visibleVaultSearchResults, artistMatches) = rememberSearchPresentation(
        coreProductState, binding, searchResultStore, vaultSearchResultStore, searchRepository,
        artistCatalogPort, vaultPager, untitledTrack, searchCompleted, searchLoading, searchError,
        vaultSearchCompleted, vaultSearchLoading, vaultSearchError,
        vaultAuto = destination == UiDestination.Library && searchCategory == LibrarySearchCategory.Auto,
    )
    val artistId = coreProductState.selectedDetail?.takeIf {
        it.kind in setOf(DetailKind.Artist, DetailKind.ArtistTracks, DetailKind.ArtistCollaborations, DetailKind.ArtistAlbums)
    }?.stableId
    val catalogArtist = coreProductState.selectedDetail?.takeIf { it.kind == DetailKind.CatalogArtistTracks }?.stableId
    val artistRanking = rememberArtistRanking(context, binding,
        presentedArtistDetail?.summary?.key?.artistId?.value ?: artistId ?: catalogArtist, presentedArtistDetail?.summary,
        presentedArtistDetail?.summary?.name ?: coreProductState.selectedDetail?.label)
    // Curated catalogue alias for the band whose legacy imports use several spellings.
    val publicArtistId = catalogArtist ?: artistRanking.artistMbid ?: app.autplay.application.artist.ARTIST_25_17_MBID.takeIf {
        presentedArtistDetail?.summary?.let { artist -> artist.name == "25/17" &&
            artist.preferenceByName && artist.disambiguation.isNullOrBlank() &&
                artist.countryCode in setOf(null, "RU") && artist.artistType in setOf(null, "GROUP", "UNKNOWN") } == true
    }
    val artistSection = coreProductState.selectedDetail?.kind
    val overviewState = rememberArtistOverview(context, binding, publicArtistId)
    val overview = overviewState.page
    val onArtistOverview = artistSection == DetailKind.Artist
    val publicEditions = overview?.releases?.takeIf { onArtistOverview && !it.truncated }
    val publicRecordings = overview?.tracks?.takeIf { (onArtistOverview || catalogArtist != null) && !it.truncated }
    // Scrolling the artist preview should not fetch the entire discography. The full
    // lists resume at the next page when the corresponding heading is opened.
    val editionPages = rememberArtistCatalogPages(context, binding, publicArtistId.takeIf {
        artistSection == DetailKind.ArtistAlbums || (onArtistOverview && publicEditions == null && !overviewState.loading)
    }, editions = true, firstPageOnly = onArtistOverview)
    val recordingPages = rememberArtistCatalogPages(context, binding, catalogArtist?.takeIf { publicRecordings == null && !overviewState.loading } ?: publicArtistId.takeIf {
        artistSection == DetailKind.ArtistTracks || artistSection == DetailKind.ArtistCollaborations ||
            (onArtistOverview && publicRecordings == null && !overviewState.loading)
    }, editions = false, firstPageOnly = onArtistOverview)
    val albumCards = remember(publicEditions, editionPages.items, overview?.latest, artistSection) {
        val releases = publicEditions?.items ?: editionPages.items
        if (onArtistOverview || artistSection == DetailKind.ArtistAlbums)
            (overview?.latest?.items.orEmpty() + releases).distinctBy { it.id } else releases
    }
    val selectedCollection = coreProductState.selectedDetail
    val collectionPreference = collectionPreferences.target(selectedCollection, presentedArtistDetail?.summary,
        presentedReleaseDetail?.localReleaseId, presentedReleaseDetail?.releaseMbid, publicArtistId, overview?.libraryArtistId)
    val publicAlbum = selectedCollection?.takeIf { it.kind == DetailKind.CatalogRelease }
    val displayedQueueEntryId = playerState.mediaId
    val displayedTrackRefId = playerState.localTrackRefId

    val tracklist = app.autplay.ui.rememberAlbumTracklist(context, binding,
        publicAlbum?.stableId ?: presentedReleaseDetail?.localReleaseId,
        publicAlbum?.stableId ?: presentedReleaseDetail?.releaseMbid,
        publicAlbum?.label ?: presentedReleaseDetail?.title,
        publicAlbum?.albumArtist ?: presentedReleaseDetail?.artistName,
        app.autplay.ui.releaseYear(presentedReleaseDetail?.releaseDateText))
    val coreDetailUiState = CoreProductDetailUiState(
        albumTracklist = tracklist,
        albumFocusTrack = albumFocus.trackFor(selectedCollection?.stableId),
        playingAlbumTrack = rememberPlayingAlbumTrack(coreProductRepository, activeProfileId, playerState,
            presentedReleaseDetail != null || publicAlbum != null),
        albumPlayback = buildAlbumPlaybackActions(
            context, binding, publicAlbum?.label ?: presentedReleaseDetail?.title,
            publicAlbum?.albumArtist ?: presentedReleaseDetail?.artistName, presentedReleaseDetail?.tracks.orEmpty(),
            tracklist?.result, vaultSearchProjector, ::prepareVaultTargets, coreCommandActions,
        ),
        navigationDepth = detailHistory.size,
        collectionLiked = collectionPreferences.liked(collectionPreference),
        artistSubscription = rememberArtistSubscription(context, binding,
            publicArtistId.takeIf { onArtistOverview || catalogArtist != null }),
        playArtistTracks = { id, name, tracks ->
            coreCommandActions.startArtistTracks(app.autplay.application.playback.ArtistPlayback(id, name, catalogArtist != null), tracks)
        },
        setCollectionLiked = { liked -> collectionPreference?.let { preference -> scope.launch {
            try {
                collectionPreferences.record(preference, selectedCollection,
                    presentedArtistDetail?.summary?.name ?: presentedReleaseDetail?.title, liked, overview?.libraryArtistId)
            }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { stableError = "PREFERENCE_UNAVAILABLE" }
        } } },
        target = coreProductState.selectedDetail,
        loading = presentedDetailLoading,
        error = presentedDetailError,
        retry = coreDetailState::retry,
        track = presentedTrackDetail,
        release = presentedReleaseDetail,
        playlist = presentedPlaylistDetail,
        playlistTrackPreference = remember(coreProductRepository, activeProfileId) {
            { trackId -> coreProductRepository.trackPreference(activeProfileId, trackId) }
        },
        playlistOnDevice = if (presentedPlaylistDetail == null && presentedReleaseDetail == null && publicAlbum == null) emptySet() else remember(allLibraryTrackSummaries) {
            allLibraryTrackSummaries.filter { it.onDevice || it.downloaded }.mapTo(mutableSetOf()) { it.stableId }
        },
        playlistCanDownload = binding != null,
        updatePlaylistViewport = coreDetailState::updatePlaylistViewport,
        pendingPlaylistRemovals = pendingPlaylistRemovals,
        artist = presentedArtistDetail,
        artistAppearances = presentedArtistAppearances,
        ranking = artistRanking.counts,
        artistMbid = publicArtistId,
        localArtistAlbums = coreDetailState.artistAlbums.takeIf { detailRequestIsCurrent }.orEmpty(),
        publicEditions = albumCards,
        serverOverview = overview,
        overviewLoading = overviewState.loading,
        albumIssue = editionPages.issue,
        moreArtistAlbums = (publicEditions?.nextOffset != null || editionPages.hasMore),
        moreArtistRecordings = (publicRecordings?.nextOffset != null || recordingPages.hasMore),
        retryAlbums = editionPages.retry,
        publicRecordings = publicRecordings?.items ?: recordingPages.items,
        publicCounts = artistRanking.publicCounts.takeIf { catalogArtist == null || artistRanking.artistMbid == catalogArtist }.orEmpty(),
        libraryRecordings = artistRanking.libraryRecordings,
        recordingIssue = recordingPages.issue,
        recordingsLoading = coreDetailState.artistContentLoading || artistRanking.loading || recordingPages.loading || (onArtistOverview && overviewState.loading),
        albumsLoading = coreDetailState.artistContentLoading || artistRanking.loading || editionPages.loading || (onArtistOverview && overviewState.loading),
        retryRecordings = recordingPages.retry,
        albumArtwork = if (presentedArtistDetail == null) emptyMap() else remember(libraryReleases) {
            libraryReleases.associate { it.stableId to it.artworkTrackId }
        },
        subjectArtistCredits = presentedSubjectArtistCredits,
    ).let { detail ->
        if (selectedCollection?.kind == DetailKind.Artist || catalogArtist != null) {
            detail.copy(artistPlaybackTracks = app.autplay.ui.rememberArtistPlaybackTracks(context, binding, detail))
        } else detail
    }
    val playingTrackId = when {
        displayedQueueEntryId != null -> displayedTrackRefId
        playbackState.queueEntryId != null -> playbackState.localUserTrackRefId
        else -> homeScreenState.continueListening?.trackId ?: homeScreenState.recentlyPlayed.firstOrNull()?.id
    }
    val playingArtists = rememberPlayingArtists(artistCatalogPort, activeProfileId, playingTrackId)
    var artistPickerOpen by rememberSaveable(coreBindingKey, playingTrackId) { mutableStateOf(false) }
    val searchPersonal = remember(context, activeProfileId, libraryOwnerUserId, collectionPreferences.owner, coreProductRepository, artistCatalogPort) {
        PersonalLibrarySearch(AutPlayRuntime.database(context), coreProductRepository, artistCatalogPort,
            activeProfileId, collectionPreferences.owner, libraryOwnerUserId)::find
    }
    val queueArtist = app.autplay.application.playback.ArtistPlayback.from(playerState.context, playerState.mediaId)
    val openQueueArtist: (() -> Unit)? = queueArtist?.takeIf { artist ->
        playerState.artist?.let { app.autplay.application.artist.artistSearchKey(it) } ==
            app.autplay.application.artist.artistSearchKey(artist.name)
    }?.let { artist ->
        {
            openCoreDetail(DetailTarget(if (artist.fromCatalog) DetailKind.CatalogArtistTracks else DetailKind.Artist,
                artist.artistId, artist.name))
        }
    }
    val waveAnswerQueue = rememberWaveAnswerQueue(binding, settings, settingsStore)
    val waveQuestionTrack = if (view == "Home" && !settings.accountSignedOut && myWaveAllowed() && playerState.isPlaying) {
        app.autplay.application.recommendation.AudibleWaveTrack.from(coreBindingKey, playbackState)
            ?.takeIf { it.entry == displayedQueueEntryId && it.ref == displayedTrackRefId }
    } else null
    val currentQuestionTrack by rememberUpdatedState(waveQuestionTrack)
    fun startHomeWave(request: HomeWaveRequest) {
        when (stableError) {
            "MY_WAVE_EMPTY", "PLAYBACK_UNAVAILABLE", "UNFAMILIAR_WAVE_EMPTY", "UNFAMILIAR_WAVE_UNAVAILABLE" ->
                stableError = null
        }
        coreCommandActions.startMyWave(request)
    }
    val coreRouteActions = CoreProductRouteActions(
        waveQuestion = if (waveQuestionTrack == null) null else ({
            app.autplay.ui.WaveQuestionRow(AutPlayRuntime.database(context), waveQuestionTrack, waveAnswerQueue) {
                currentQuestionTrack == waveQuestionTrack && currentMyWaveBinding == binding
            }
        }),
        onlinePlaybackOwner = playbackOwner.takeIf { binding != null },
        seekHome = { displayed, target ->
            playerAdapter.beginSeek(displayed, target)
            playbackActions.commitDirectSeek()
        },
        observeHomeTimeline = remember(playerAdapter) {
            { observing -> playerAdapter.setSurfaceObserving("home-title", observing) }
        },
        searchPersonal = searchPersonal,
        playReleaseEntry = { id ->
            albumFocus.clear()
            presentedReleaseDetail?.let { release ->
                val visibleEdition = app.autplay.ui.localEditionRows(tracklist?.result, release.tracks).values
                val ordered = (visibleEdition + release.tracks).distinctBy { it.localReleaseTrackId }
                coreCommandActions.startReleaseEntry(release.copy(tracks = ordered), id)
            }
        },
        heroArtists = playingArtists,
        openHeroArtist = when (playingArtists.size) {
            0 -> openQueueArtist
            1 -> { { openCoreDetail(DetailTarget(DetailKind.Artist, playingArtists.single().key.artistId.value)) } }
            else -> { { artistPickerOpen = true } }
        },
        resumeHomeQueue = ::resumeHomeQueue,
        continueHomeQueue = {
            val saved = homeActiveQueue?.takeIf { it.localUserTrackRefId == homeScreenState.continueListening?.trackId }
            val active = playerState.context as? ActiveQueueContext.Loaded
            if (saved != null && saved.queueSnapshotId == active?.snapshotId && myWaveAllowed()) {
                if (playerState.mediaId != null && playbackState.queueSnapshotId == saved.queueSnapshotId) {
                    playerAdapter.resumeIfPaused(saved.queueSnapshotId)
                } else {
                    myWaveScope.launch {
                        runCatching { playbackOwner.dispatch(PlaybackCommand.StartQueue(LocalId(saved.queueSnapshotId))) }
                            .onFailure { if (it is CancellationException) throw it else stableError = "PLAYBACK_UNAVAILABLE" }
                    }
                }
            }
            if (saved == null && myWaveAllowed()) {
                homeScreenState.recentlyPlayed.firstOrNull()?.let { coreCommandActions.startTrack(it.id, "HOME", "USER", null) }
            }
        },
        playWheelMix = { startHomeWave(HomeWaveRequest.Wheel(it)) },
        startMyWave = { startHomeWave(HomeWaveRequest.Personal) },
        startUnfamiliarWave = if (binding != null && !settings.accountSignedOut) {
            { startHomeWave(HomeWaveRequest.Unfamiliar) }
        } else null,
        startLibraryWave = coreCommandActions.startLibraryWave,
        libraryWaveStarting = libraryWave.starting,
        myWaveAllowed = myWaveAllowed(),
        myWaveStarting = pendingWave != null,
        unfamiliarWaveStarting = pendingWave == HomeWaveRequest.Unfamiliar,
        firstWaveGuide = firstWave.showGuide,
        firstWaveSyncing = firstWave.showGuide && (firstWave.syncing || waveLibrarySyncing) &&
            myWaveNetworkAvailable(context),
        changeQuery = searchCommandActions.changeQuery,
        changeSearchKind = searchCommandActions.changeKind,
        searchCategory = searchCategory,
        changeSearchCategory = { category ->
            localSearchCategory = category.takeIf { it.field == null }
            if (category.field == null) searchCommandActions.reset() else searchCommandActions.changeKind(category.field)
        },
        submitSearch = searchCommandActions.submit,
        openSearchArtist = { id ->
            val target = DetailTarget(DetailKind.Artist, id)
            coreDetailState.rememberArtistPreview(target, artistMatches)
            openCoreDetail(target)
        },
        moreVaultResults = { scope.launch { vaultPager.more() } },
        playSearchResult = coreCommandActions.startSearchTrack,
        playlistVaultTarget = { id ->
            val row = visibleVaultSearchResults.firstOrNull { it.remoteLibraryEntryId == id }
            if (row == null || binding == null) null else try {
                prepareVaultTargets(binding, listOf(row)).singleOrNull()?.second?.takeIf { currentMyWaveBinding == binding }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled
            } catch (_: Exception) {
                if (currentMyWaveBinding == binding) stableError = "DETAIL_UNAVAILABLE"
                null
            }
        },
        playVaultSearchResult = { id -> coreCommandActions.startVaultSearchTrack(id, searchScreenState.offlineTrackIds) },
        changeVaultScope = searchCommandActions.changeVaultScope,
        changeSearchAnchor = { coreProductState.searchListAnchor = it },
        addLocal = { activityLaunchers.addLocalAudio.launch(arrayOf("audio/*")) },
        selectTrack = { selectedTrackRefId = it },
        removeOrRestore = { trackId ->
            coreCommandActions.updateLibraryMembership(trackId, coreProductState.libraryFilter == LibraryFilter.Removed)
        },
        likeTrack = { coreCommandActions.likeTrack(it, false) },
        likeLibraryTrack = { coreCommandActions.likeTrack(it, true) },
        changeLibrarySection = { section ->
            if (section == LibrarySection.Offline) navigation.navigate(UiDestination.Downloads)
            else if (section == LibrarySection.Overview) returnToLibraryOverview()
            else {
                if (coreProductState.librarySection == LibrarySection.Overview ||
                    (coreProductState.librarySection != section && coreProductState.libraryFilter == LibraryFilter.Removed)) {
                    coreProductState.libraryFilter = LibraryFilter.All
                }
                coreProductState.librarySection = section
            }
        },
        changeLibrarySort = { coreProductState.librarySort = it },
        changeLibraryFilter = { coreProductState.libraryFilter = it },
        openCollection = ::openCoreCollection,
        openDetail = ::openCoreDetail,
        openReview = { navigation.navigate(UiDestination.ImportReview) },
        changeLibraryAnchor = { coreProductState.libraryListAnchor = it },
        playTrack = { coreCommandActions.startTrack(it, "LIBRARY", "LIBRARY", null) },
        playFavorite = {
            coreCommandActions.startTrack(it, app.autplay.application.playback.FAVORITES_PLAYBACK_SOURCE, "LIBRARY", null)
        },
        playPlaylistEntry = coreCommandActions.startPlaylistEntry,
        downloadTrack = chooseTrackDownload,
        repairAccess = { activityLaunchers.chooseLibraryRoot.launch(null) },
        playNext = { queueControls.addTrack(it, true) },
        addToQueue = { queueControls.addTrack(it, false) },
        manualPlaylists = playlists.map { ManualPlaylistUi(it.stableId, it.title, it.description, it.artworkTrackId) },
        manualPlaylistActions = manualPlaylistActions,
    )
    val roomToggle = rememberRoomPlaybackToggle(waveCoordinator, personalWaveRoomState, playerState, playbackActions) {
        navigation.navigate(UiDestination.WaveRooms)
    }

    val nowPlayingRouteActions = buildNowPlayingRouteActions(
        playbackActions = playbackActions,
        playerAdapter = playerAdapter,
        playbackOwner = playbackOwner,
        currentTrackRefId = { displayedTrackRefId },
        currentQueueEntryId = { displayedQueueEntryId },
        scope = scope,
        sliceRepository = sliceRepository,
        binding = { binding },
        reportError = { stableError = it },
        queueActions = queueControls.actions,
        downloadTrack = chooseTrackDownload,
    ).copy(
        voiceControls = {
            if (playbackOwner is ServicePlaybackSessionOwner) {
                app.autplay.voice.VoiceControls(
                    playbackOwner, binding, playerState.context, personalWaveQueue,
                    activeHomeFeed, pendingPlaylistRemovals::hiddenEntries,
                    allowed = myWaveAllowed() && !settings.accountSignedOut,
                )
            }
        },
        artists = playingArtists,
        playlists = coreRouteActions.manualPlaylists,
        playlistActions = manualPlaylistActions,
        chooseArtists = { artistPickerOpen = true },
        openFallbackArtist = openQueueArtist,
        openArtist = { artistId -> openCoreDetail(DetailTarget(DetailKind.Artist, artistId)) },
        openAlbum = rememberOpenPlayingAlbum(navigation, playerState, detailOwnerKey, albumFocus,
            selectedDetail = { coreProductState.selectedDetail },
            findAlbum = { coreProductRepository.findPlayingAlbum(it, activeProfileId) },
            openDetail = ::openCoreDetail,
        ) { stableError = "PLAYER_ALBUM_UNAVAILABLE" },
    )
    val historyActions = HistoryUiActions(
        retry = {
            historyState = historyState.copy(loading = historyState.items.isEmpty(), error = false)
            historyReload++
        },
        loadMore = {
            if (!historyState.loadingMore && historyState.nextCursor != null) {
                historyState = historyState.copy(loadingMore = true, error = false)
                historyWindowSize = (historyWindowSize + HistoryRepository.DEFAULT_PAGE_SIZE)
                    .coerceAtMost(HistoryRepository.MAX_PAGE_SIZE)
            }
        },
        play = { event ->
            event.localUserTrackRefId?.let { trackId ->
                coreCommandActions.startTrack(trackId, "ORGANIC", "LIBRARY", event.listeningEventId)
            }
        },
        open = { event ->
            event.localUserTrackRefId?.let { openCoreDetail(DetailTarget(DetailKind.Track, it)) }
        },
        openLibrary = { navigation.navigate(UiDestination.Library) },
    )
    val activeArtistDownloads = app.autplay.ui.downloads.rememberActiveArtistDownloads(
        context, binding?.serverProfileId?.value, binding?.userId?.value, repositorySnapshot.artists,
    )
    val (pendingDownloadIntentId, downloadsActions) = rememberDownloadsRouteActions(
        context, binding, scope, settingsStore, downloadRepository,
        startTrack = coreCommandActions.startTrack,
        downloadSelected = { selectedTrackRefId?.let(chooseTrackDownload) },
        reportError = { stableError = it },
    )
    val currentTrackPreference = displayedTrackRefId?.let { trackRefId ->
        key(coreProductRepository, activeProfileId, trackRefId) {
            remember { coreProductRepository.trackPreference(activeProfileId, trackRefId) }
                .collectAsState(initial = null).value
        }
    }
    val sleepTimerRemainingMinutes = rememberSleepTimerRemainingMinutes(
        playbackState.sleepTimerDeadlineElapsedRealtimeMs,
    )
    val serverFeaturesActions = buildServerFeaturesActions(
        launchServerAction = ::launchServerAction,
        binding = { binding },
        state = { serverUiState },
        setState = { serverUiState = it },
        remoteImportJobId = { remoteImportJobId },
        setRemoteImportJobId = { remoteImportJobId = it },
        stateRepository = serverStateRepository,
        context = context,
        selectedUploadCandidate = { selectedUploadCandidate },
        durableVaultUploads = { durableVaultUploads },
        scope = scope,
        chooseServerImport = {
            activityLaunchers.startServerImport.launch(arrayOf("text/csv", "application/json", "text/html"))
        },
    )
    val legacyImportActions = LegacyImportRouteActions(
        chooseAudio = { activityLaunchers.addReviewAudio.launch(arrayOf("audio/*")) },
        selectEntry = { selectedImportEntryId = it },
        review = { action, candidateId ->
            selectedImportItem?.let { item ->
                scope.launch {
                    runCatching {
                        importRepository.recordReview(
                            RecordImportReviewCommand(
                                importEntryId = item.entry.importEntryId,
                                localChangeId = LocalId.random().value,
                                idempotencyKey = LocalId.random().value,
                                action = action,
                                candidateId = candidateId,
                                createdRecordingId = if (action == ImportReviewAction.CREATE_RECORDING) LocalId.random().value else null,
                                predecessorDecisionId = item.latestEvaluation?.decisionId,
                                nowMs = System.currentTimeMillis(),
                            ),
                        )
                    }.onFailure { stableError = "IMPORT_REVIEW_UNAVAILABLE" }
                }
            }
        },
        controlJob = { action ->
            val jobId = importJob?.importJobId
            if (jobId != null && pendingImportControl == null) {
                pendingImportControl = action
                importControlError = false
                scope.launch {
                    runCatching {
                        importRepository.controlJob(
                            importJobId = jobId,
                            localChangeId = LocalId.random().value,
                            action = action,
                            nowMs = System.currentTimeMillis(),
                        )
                    }.onFailure {
                        importControlError = true
                        stableError = "IMPORT_JOB_CONTROL_UNAVAILABLE"
                    }
                    pendingImportControl = null
                }
            }
        },
    )
    val sharedWaveControls = rememberMainSharedWave(
        binding, myWaveScope, destination, pendingSharedWave, personalWaveQueue,
        coreProductRepository, playbackOwner, { currentMyWaveBinding }, { currentMyWaveAllowed() },
    )
    val socialActions = mainSocialActions(
        scope, context, binding, settingsStore, socialRuntime, waveCoordinator, sharedWaveControls,
        shareContactTitle,
    ) { stableError = it }
    val legacySecondaryState = LegacySecondaryRouteState(
        roomPhotos = roomPhotos,
        destination = destination,
        view = view,
        playlists = playlists,
        libraryEntries = libraryEntries,
        artists = repositorySnapshot.artists,
        selectedTrackRefId = selectedTrackRefId,
        historyCount = historyCount,
        importState = LegacyImportRouteState(
            job = importJob,
            items = importItems,
            selectedItem = selectedImportItem,
            candidates = importCandidates,
            pendingControl = pendingImportControl,
            controlError = importControlError,
        ),
        downloads = downloads,
        isProfileBound = binding != null,
        syncStatus = syncStatus,
        playlistOrderConflicts = playlistOrderConflicts,
        waveCoordinator = waveCoordinator,
        serverUiState = serverUiState,
        selectedTrackLabel = libraryEntries.firstOrNull { it.localUserTrackRefId == selectedTrackRefId }?.let { entry ->
            stringResource(
                R.string.server_selected_track,
                entry.title ?: stringResource(R.string.track_untitled),
                entry.artistName ?: stringResource(R.string.library_unknown_artist),
            )
        },
        selectedTrackUploadEligible = selectedUploadCandidate != null,
        // Never expose a stale local developer-mode value while server approval is loading.
        settings = settings.copy(developerMode = verifiedDeveloperMode),
        trainingConsent = trainingConsent,
        profilePairing = ProfilePairingUiState(
            pairing = pairingRuntimeState.pairing,
            connectionIssue = pairingRuntimeState.connectionIssue,
            unreachableServerOrigin = pairingRuntimeState.unreachableServerOrigin,
            boundServerOrigin = settings.serverBaseUrl?.takeIf { binding != null && !settings.accountSignedOut },
            syncStatus = syncStatus.takeIf { binding != null && !settings.accountSignedOut },
            selfPairing = selfPairingUi.state,
            portableAccount = portableAccountUi.state,
            publicAccountRegistration = publicRegistrationState.takeIf { binding == null },
            ownerProvisioning = ownerProvisioningState.takeIf { ownerProvisioningCoordinator != null },
            canReenrollTrustedDevice = pairingRuntimeState.canReenrollTrustedDevice,
            serverLabel = pairingRuntimeState.serverLabel,
            trustConfirmed = pairingRuntimeState.trustConfirmed,
            accountLabel = pairingRuntimeState.accountLabel,
            deviceLabel = pairingRuntimeState.deviceLabel,
            pendingSyncCount = syncStatus.pending,
            syncAttentionCount = syncStatus.deadLetters + syncStatus.conflicts,
            devices = pairingRuntimeState.devices,
            localDataChoiceRequired = pairingRuntimeState.localDataChoiceRequired,
            localDataReview = pairingRuntimeState.localReview?.let { review ->
                app.autplay.ui.profilepairing.LocalDataReviewUiState(
                    review.map { app.autplay.ui.profilepairing.PendingLocalDataUiSummary(it.localChangeId, it.eventType, it.occurredAtMs) },
                    applying = pairingRuntimeState.applyingLocalReview,
                )
            },
            invitationManagement = (pairingRuntimeState.pairing as? PairingState.Connected)?.let {
                app.autplay.ui.profilepairing.InvitationManagementUiState(
                    canCreate = pairingRuntimeState.canCreateInvitation,
                    minExpiryMinutes = 1,
                    maxExpiryMinutes = 30,
                    creating = pairingRuntimeState.invitationPending,
                    createdSecret = pairingRuntimeState.createdInvitationEnvelope,
                    cancelling = pairingRuntimeState.invitationPending && pairingRuntimeState.createdInvitationId != null,
                )
            },
            pendingRemoteAction = pairingRuntimeState.pendingLifecycle?.let {
                when (it) {
                    app.autplay.application.profilepairing.RuntimeLifecycleAction.LOGOUT_CURRENT -> app.autplay.ui.profilepairing.ProfileRemoteAction.LOGOUT_CURRENT
                    app.autplay.application.profilepairing.RuntimeLifecycleAction.LOGOUT_ALL -> app.autplay.ui.profilepairing.ProfileRemoteAction.LOGOUT_ALL
                    app.autplay.application.profilepairing.RuntimeLifecycleAction.REVOKE_CURRENT_DEVICE -> app.autplay.ui.profilepairing.ProfileRemoteAction.REVOKE_CURRENT_DEVICE
                }
            },
            admission = if (pairingRuntimeState.pairing is PairingState.AwaitingTrust && pairingRuntimeState.trustConfirmed || admissionState !is app.autplay.application.profilepairing.AdmissionState.RequestReady) {
                app.autplay.ui.profilepairing.AdmissionUiState(admissionState)
            } else null,
        ),
        ownerStatisticsState = ownerStatisticsState,
        social = socialState,
        socialAvailable = socialRuntime != null,
        stableError = if (stableError == "MY_WAVE_EMPTY" && (firstWave.syncing || waveLibrarySyncing) && myWaveNetworkAvailable(context))
            "MY_WAVE_SYNCING" else stableError,
    )
    val editArtistChoices = rememberArtistChoicesEditorAction(context, binding, settings, destination, syncScheduler) {
        homeRetryNonce = !homeRetryNonce
    }
    val legacySecondaryActions = buildLegacySecondaryRouteActions(
        scope = scope,
        binding = { binding },
        playlists = { playlists },
        libraryEntries = { libraryEntries },
        selectedTrackRefId = { selectedTrackRefId },
        sliceRepository = sliceRepository,
        chooseTrackDownload = chooseTrackDownload,
        accountSync = accountSync,
        resolvePlaylistOrder = { expected, choice ->
            val owner = binding
            owner != null && sliceRepository.resolvePlaylistOrder(owner, expected, choice)
        },
        resolveServerRecordingId = { trackRefId ->
            coreProductRepository.serverRecordingId(trackRefId, activeProfileId)
        },
        playbackActions = playbackActions,
        reportError = { stableError = it },
        serverFeaturesActions = serverFeaturesActions,
        navigate = navigation::navigate,
        launchServerAction = ::launchServerAction,
        settings = settings,
        settingsStore = settingsStore,
        context = context,
        profilePairingRuntime = pairingRuntime,
        selfPairingActions = selfPairingUi.actions,
        portableAccountActions = portableAccountUi.actions.copy(
            signOutDeferred = portableAccountUi.runtime::signOutDeferred,
            signOut = {
                if (admissionState is app.autplay.application.profilepairing.AdmissionState.Exchanging ||
                    pairingRuntimeState.pairing is PairingState.ExchangingInvitation) false else {
                    admissionRuntime.cancel().join()
                    portableAccountUi.runtime.signOut()
                }
            },
            removeEmptyLocalAccount = { login, password ->
                if (admissionState is app.autplay.application.profilepairing.AdmissionState.Exchanging ||
                    pairingRuntimeState.pairing is PairingState.ExchangingInvitation ||
                    !portableAccountUi.runtime.store.verify(login, password)) false else {
                    admissionRuntime.cancel().join()
                    portableAccountUi.runtime.removeEmptyLocalAccount(login, password)
                }
            },
        ),
        confirmProfileAction = { action, login, password ->
            val lifecycleAction = app.autplay.application.profilepairing.RuntimeLifecycleAction.valueOf(action.name)
            portableAccountUi.runtime.confirmLifecycle(lifecycleAction, login, password)
        },
        publicRegistrationCoordinator = publicRegistrationCoordinator,
        ownerProvisioningCoordinator = ownerProvisioningCoordinator,
        pickPublicAccountInvitation = {
            publicInvitationPicker.launch(
                arrayOf(app.autplay.application.publicaccess.AccountInvitationParser.MIME_TYPE),
            )
        },
        scanPublicAccountInvitation = {
            publicInvitationQrScanner.launch(EnrollmentQrScannerActivity.intent(context, QrScanPurpose.AccountInvitation))
        },
        scanServerQr = {
            serverQrScanner.launch(EnrollmentQrScannerActivity.intent(context, QrScanPurpose.Server))
        },
        scanEnrollmentInvitation = {
            enrollmentInvitationQrScanner.launch(EnrollmentQrScannerActivity.intent(context, QrScanPurpose.DeviceInvitation))
        },
        shareOwnerAccountInvitation = { invitation ->
            val share = Intent(Intent.ACTION_SEND).apply {
                type = app.autplay.application.publicaccess.AccountInvitationParser.MIME_TYPE
                putExtra(Intent.EXTRA_TEXT, invitation.toDocumentJson())
            }
            context.startActivity(Intent.createChooser(share, shareAccountTitle))
        },
        admissionRuntime = admissionRuntime,
        admissionSnapshot = when (val pairing = pairingRuntimeState.pairing) {
            is PairingState.AwaitingTrust -> pairing.snapshot
            is PairingState.Connected -> pairing.snapshot
            else -> null
        },
        importProfileId = importProfileId,
        importRepository = importRepository,
        importActions = legacyImportActions,
        chooseLibraryRoot = { activityLaunchers.chooseLibraryRoot.launch(null) },
        exportSettings = { activityLaunchers.exportSettings.launch("autplay-settings.json") },
        importSettings = { activityLaunchers.importSettings.launch(arrayOf("application/json", "text/json")) },
        refreshDeveloperMode = { scope.launch { refreshDeveloperModeApproval() } },
        refreshOwnerStatistics = statisticsOwner::refresh,
        social = socialActions,
        manualPlaylists = manualPlaylistActions,
        openPlaylist = { openCoreDetail(DetailTarget(DetailKind.Playlist, it)) },
        editArtistChoices = editArtistChoices,
    )
    val homeSwipeTargets = app.autplay.ui.buildHomeSwipeTargets(
        playerState, playbackState.localUserTrackRefId, homeScreenState, queueProjection, allLibraryTrackSummaries,
    )
    MainAdaptiveShell(
        state = MainAdaptiveShellState(
            previousDestination = navigation.previousDestination,
            destination = destination,
            unreadSyncConflicts = syncStatus.deadLetters + syncStatus.conflicts,
            navigationCanGoBack = hasLibrarySection || hasLibraryQuery || navigation.canNavigateBack,
            hasVisibleCoreDetail = hasVisibleCoreDetail,
            playerState = playerState,
            currentTrackRefId = displayedTrackRefId,
            currentTrackLiked = currentTrackPreference == "LIKED",
            coreDetailState = coreDetailUiState,
            selectedDetail = coreProductState.selectedDetail,
            homeState = homeScreenState,
            homeSwipeTargets = homeSwipeTargets,
            searchState = searchScreenState,
            libraryState = libraryScreenState,
            searchListAnchor = coreProductState.searchListAnchor,
            libraryListAnchor = coreProductState.libraryListAnchor,
            coreRouteActions = coreRouteActions,
            queueState = queueControls.state,
            nowPlayingFeedbackEnabled = displayedTrackRefId != null,
            nowPlayingPreference = when (currentTrackPreference) {
                "LIKED" -> PlaybackPreferenceUiState.Liked
                "DISLIKED" -> PlaybackPreferenceUiState.Disliked
                else -> PlaybackPreferenceUiState.Neutral
            },
            sleepTimerRemainingMinutes = sleepTimerRemainingMinutes,
            stopAfterCurrentTrackActive = playbackState.stopAfterQueueEntryId == playbackState.queueEntryId,
            nowPlayingActions = nowPlayingRouteActions.copy(toggleRoomPlayback = roomToggle),
            playerConnection = playerServerConnection(
                signedInToServer = binding != null && !settings.accountSignedOut,
                hasPairingCheckpoint = settings.m5Binding != null,
                pairing = pairingRuntimeState.pairing,
                sync = syncStatus,
                issue = pairingRuntimeState.connectionIssue,
                profileFailure = portableAccountUi.state.status.profileFailure,
            ),
            preparingDownloads = preparingDownloads.keys.toSet(),
            historyState = historyState.copy(current = queueProjection?.takeIf {
                historyAccountId == null && destination == UiDestination.History &&
                    it.snapshotId.value == playbackState.queueSnapshotId
            }
                ?.entries?.firstOrNull { it.isCurrent && it.queueEntryId.value == playbackState.queueEntryId }
                ?.takeIf { playbackState.isPrepared || playbackState.listeningEventId != null }
                ?.let { row -> app.autplay.ui.history.CurrentHistoryListen(
                    playbackState.listeningEventId ?: "queue:${row.queueEntryId.value}", row.trackRefId.value, row.title, row.artist) }),
            historyActions = historyActions,
            downloadsPendingIntentId = pendingDownloadIntentId,
            canDownloadSelected = binding != null && libraryEntries.any {
                it.localUserTrackRefId == selectedTrackRefId
            },
            downloadsActions = downloadsActions,
            activeArtistDownloads = activeArtistDownloads,
            openArtistDownload = { download ->
                val target = download.target
                openCoreDetail(DetailTarget(if (target.fromCatalog == true) DetailKind.CatalogArtistTracks else DetailKind.Artist,
                    target.artistId, target.title))
            },
            legacyState = legacySecondaryState,
            legacyActions = legacySecondaryActions,
        ),
        actions = MainAdaptiveShellActions(
            dismissCommandError = { stableError = null },
            navigate = { target ->
                if (target == UiDestination.Library) {
                    closeCoreDetail()
                    returnToLibraryOverview()
                    localSearchCategory = null
                    searchCommandActions.changeQuery("")
                }
                navigation.navigate(target)
            },
            navigateBack = ::navigateBack,
            closeCoreDetail = ::backFromDetail,
            togglePlayPause = playbackActions::toggleDirectPlayPause,
            dismissMiniPlayer = playerAdapter::dismissMiniPlayer,
            skipHomeTrack = { forward ->
                if (playerState.mediaId == null || playerState.canNavigateQueue) {
                    val target = if (forward) homeSwipeTargets.next else homeSwipeTargets.previous
                    if (target?.queueEntryId != null || (forward && playerState.canContinueWave)) {
                        if (forward) nowPlayingRouteActions.next() else nowPlayingRouteActions.previous()
                    } else if (target != null) {
                        coreCommandActions.startTrack(target.trackRefId, "HOME", "USER", null)
                    }
                }
            },
            setMiniPlayerObserving = { playerAdapter.setSurfaceObserving("mini", it) },
            playTrack = { coreCommandActions.startTrack(it, "LIBRARY", "LIBRARY", null) },
            playPlaylistEntry = coreCommandActions.startPlaylistEntry,
            removeOrRestore = { coreCommandActions.updateLibraryMembership(it, false) },
            likeTrack = { coreCommandActions.likeTrack(it, false) },
            downloadTrack = chooseTrackDownload,
            repairAccess = { activityLaunchers.chooseLibraryRoot.launch(null) },
            openReview = { navigation.navigate(UiDestination.ImportReview) },
            openDetail = ::openCoreDetail,
        ),
    )
    if (artistPickerOpen && playingArtists.size > 1) {
        app.autplay.ui.player.PlayerArtistPicker(playingArtists, onDismiss = { artistPickerOpen = false }, trackId = playingTrackId) { id ->
            artistPickerOpen = false
            openCoreDetail(DetailTarget(DetailKind.Artist, id))
        }
    }
}

@Composable
private fun rememberWaveAnswerQueue(
    binding: ClientEventBinding?,
    settings: NonSecretSettings,
    store: NonSecretSettingsStore,
): WaveAnswerQueue? {
    val checkpoint = settings.m5Binding ?: return null
    if (!app.autplay.application.recommendation.WaveQuestions.pilot ||
        binding == null || settings.accountSignedOut || !isSameRecommendationBinding(settings, settings, binding)
    ) return null
    val context = LocalContext.current.applicationContext
    val db = AutPlayRuntime.database(context)
    // Keep the queue across token rotations, but replace it on unbind or a new session family.
    val authority = remember(
        db, store, binding, settings.serverBaseUrl, checkpoint.bindingCommitId, checkpoint.sessionFamilyId,
        checkpoint.serverInstanceId, checkpoint.identityEpoch, checkpoint.identityThumbprintSha256, checkpoint.deviceKeyAlias,
    ) {
        WaveAnswerAuthority(store, AndroidKeystoreCredentialStore(context), settings)
    }
    val queue = remember(db, authority) { WaveAnswerQueue(db, authority::currentLocked) }
    app.autplay.ui.WaveAnswerDelivery(db, authority, queue, settings)
    return queue
}

@Composable
private fun rememberRoomArtistCatalogPort(context: Context, binding: ClientEventBinding?): RoomArtistCatalogPort =
    remember(context, binding) { RoomArtistCatalogPort(AutPlayRuntime.database(context)) }

private data class OfflineActivityLaunchers(
    val addLocalAudio: ManagedActivityResultLauncher<Array<String>, Uri?>,
    val addReviewAudio: ManagedActivityResultLauncher<Array<String>, Uri?>,
    val chooseLibraryRoot: ManagedActivityResultLauncher<Uri?, Uri?>,
    val exportSettings: ManagedActivityResultLauncher<String, Uri?>,
    val importSettings: ManagedActivityResultLauncher<Array<String>, Uri?>,
    val startServerImport: ManagedActivityResultLauncher<Array<String>, Uri?>,
)

/** Sona advertises enrollment management only to owners/admins. The API still authorizes each request. */
internal fun ClientEventBinding.canQueryOwnerLists(settings: NonSecretSettings, pairing: PairingState): Boolean {
    if (settings.accountSignedOut) return false
    val checkpoint = settings.m5Binding ?: return true // Legacy sessions do not expose signed capabilities.
    val connected = pairing as? PairingState.Connected ?: return false
    return connected.snapshot.bindingCommitId == checkpoint.bindingCommitId &&
        connected.snapshot.serverProfileId == serverProfileId && connected.snapshot.apiOrigin == settings.serverBaseUrl &&
        connected.capabilities.userId == userId && connected.capabilities.deviceId == deviceId &&
        "createEnrollmentInvitation" in connected.capabilities.supportedOperations
}

@Composable
private fun rememberOwnerProvisioning(binding: ClientEventBinding?, settings: NonSecretSettings):
    Pair<OwnerProvisioningCoordinator?, OwnerProvisioningUiState> {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ownerProvisioningCoordinator = remember(
        binding,
        settings.m5Binding?.bindingCommitId,
        settings.serverBaseUrl,
        context,
    ) {
        val activeBinding = binding
        val origin = settings.serverBaseUrl
        if (activeBinding == null || origin == null) {
            null
        } else {
            OwnerProvisioningCoordinator(
                scope,
                OkHttpOwnerProvisioningPort(
                    origin,
                    activeBinding.serverProfileId,
                    AndroidKeystoreCredentialStore(context.applicationContext),
                    allowUnsafeDevelopmentHttp =
                        (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0,
                ),
            )
        }
    }
    val emptyOwnerProvisioningState = remember { flowOf(OwnerProvisioningUiState()) }
    val ownerProvisioningState by (
        ownerProvisioningCoordinator?.state ?: emptyOwnerProvisioningState
    ).collectAsState(initial = OwnerProvisioningUiState())
    LaunchedEffect(ownerProvisioningCoordinator) {
        ownerProvisioningCoordinator?.refresh()
    }
    DisposableEffect(ownerProvisioningCoordinator) {
        onDispose { ownerProvisioningCoordinator?.dismissShownInvitation() }
    }
    return ownerProvisioningCoordinator to ownerProvisioningState
}

@Composable
private fun rememberStatisticsOwner(binding: ClientEventBinding?, settings: NonSecretSettings,
                                    settingsStore: NonSecretSettingsStore, portableAccountUi: MainPortableAccountUi,
                                    destination: UiDestination): ProfileStatisticsSnapshotOwner {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val activeProfileId = binding?.serverProfileId?.value
    val profileStatisticsRepository = remember(context) {
        ProfileStatisticsRepository(AutPlayRuntime.database(context))
    }
    val accountStatisticsPort = remember(context, settings.serverBaseUrl) {
        settings.serverBaseUrl?.let { AutPlayRuntime.accountStatisticsPort(context, it) }
    }
    val portableStatisticsRepository = remember(context) {
        app.autplay.application.statistics.PortableAccountStatisticsRepository(AutPlayRuntime.database(context))
    }
    val statisticsAccountId = binding?.userId?.value ?: settings.portableAccountId
    val statisticsIdentity = app.autplay.application.statistics.StatisticsIdentity(activeProfileId,
        statisticsAccountId, binding?.deviceId?.value, settings.m5Binding?.bindingCommitId)
    val statisticsSelector = remember(profileStatisticsRepository, portableStatisticsRepository, statisticsIdentity,
        settings.serverBaseUrl, portableAccountUi.runtime) {
        app.autplay.application.statistics.StatisticsSourceSelector(portableStatisticsRepository, profileStatisticsRepository) { captured ->
            val current = settingsStore.settings.first()
            val boundAccount = captured.accountId.takeIf { captured.profileId != null }
            check(current.activeServerProfileId?.value == captured.profileId &&
                current.activeUserId?.value == boundAccount && current.deviceId?.value == captured.deviceId &&
                current.m5Binding?.bindingCommitId == captured.bindingCommitId && current.serverBaseUrl == settings.serverBaseUrl) {
                "ACCOUNT_CONTEXT_CHANGED"
            }
            if (captured.accountId != null && captured.profileId == null) {
                check(portableAccountUi.runtime.store.ownership()?.accountId == captured.accountId) { "ACCOUNT_CONTEXT_CHANGED" }
            }
        }
    }
    val statisticsOwner = remember(statisticsSelector, statisticsIdentity, accountStatisticsPort) {
        ProfileStatisticsSnapshotOwner(scope, activeProfileId, load = {
            statisticsSelector.verify(statisticsIdentity)
            val accountId = statisticsIdentity.accountId
            if (accountId != null) {
                val owner = portableAccountUi.runtime.store.ownership()
                if (owner?.accountId == accountId) {
                    app.autplay.application.portableaccount.PortableAccountDataRepository(AutPlayRuntime.database(context))
                        .captureLocal(accountId)
                    statisticsSelector.verify(statisticsIdentity)
                    app.autplay.work.PortableAccountWork.enqueueLocal(context, accountId)
                }
            }
            statisticsSelector.load(statisticsIdentity, accountStatisticsPort).snapshot
        })
    }
    LaunchedEffect(statisticsOwner, statisticsAccountId, activeProfileId, destination) {
        val account = statisticsAccountId ?: return@LaunchedEffect
        if (destination != UiDestination.Statistics || activeProfileId != null) return@LaunchedEffect
        AutPlayRuntime.database(context).portableAccountDao().observeListeningRevision(account)
            .distinctUntilChanged().drop(1).collectLatest {
                delay(750L)
                statisticsOwner.refreshFromCache { statisticsSelector.load(statisticsIdentity).snapshot }
            }
    }
    DisposableEffect(statisticsOwner) { onDispose { statisticsOwner.close() } }
    return statisticsOwner
}

@Composable
private fun rememberOfflineActivityLaunchers(
    binding: ClientEventBinding?,
    scope: CoroutineScope,
    context: android.content.Context,
    sliceRepository: LibraryVerticalSliceRepository,
    importProfileId: String,
    importRepository: LocalImportReviewRepository,
    coreProductState: CoreProductUiState,
    settings: NonSecretSettings,
    settingsStore: NonSecretSettingsStore,
    serverStateRepository: ServerFeatureStateRepository,
    launchServerAction: (String, suspend (ServerFeatureRepository) -> Unit) -> Unit,
    navigate: (UiDestination) -> Unit,
    setRemoteImportJobId: (String) -> Unit,
    setServerUiState: (ServerFeaturesUiState) -> Unit,
    serverUiState: () -> ServerFeaturesUiState,
    setLibraryImportInProgress: (Boolean) -> Unit,
    setLibraryError: (Boolean) -> Unit,
    setLastImportedTitle: (String?) -> Unit,
    reportError: (String) -> Unit,
): OfflineActivityLaunchers {
    val addLocalAudio = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            setLibraryImportInProgress(true)
            setLibraryError(false)
            setLastImportedTitle(null)
            val inspector = ContentUriInspector(context.contentResolver)
            val permission = inspector.acquirePersistableReadPermission(
                uri.toString(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
            )
            val trackRefId = LocalId.random()
            runCatching {
                val now = System.currentTimeMillis()
                val inspection = inspector.inspectWithDigest(uri.toString())
                val title = inspection.displayName?.takeIf(String::isNotBlank) ?: context.getString(R.string.track_untitled)
                sliceRepository.importUri(
                    binding = binding,
                    trackRefId = trackRefId,
                    libraryEntryId = LocalId.random(),
                    audioStateId = LocalId.random(),
                    changeId = LocalId.random(),
                    title = title,
                    artist = context.getString(R.string.library_unknown_artist),
                    inspection = inspection,
                    persistedPermission = permission,
                    now = now,
                )
                title
            }.onSuccess { title ->
                setLastImportedTitle(title)
                coreProductState.librarySection = LibrarySection.Tracks
                coreProductState.libraryFilter = LibraryFilter.All
            }.onFailure {
                setLibraryError(true)
                reportError("LOCAL_TRACK_IMPORT_UNAVAILABLE")
            }
            setLibraryImportInProgress(false)
        }
    }
    val addReviewAudio = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val inspector = ContentUriInspector(context.contentResolver)
            val permission = inspector.acquirePersistableReadPermission(
                uri.toString(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
            )
            runCatching {
                val now = System.currentTimeMillis()
                val inspection = inspector.inspectWithDigest(uri.toString())
                val job = importRepository.createOrResume(
                    singleUriImportCommand(importProfileId, inspection, permission, now),
                )
                val entry = importRepository.entriesOnce(job.importJobId).single()
                importRepository.recordShadowEvaluation(
                    RecordShadowEvaluationCommand(
                        importEntryId = entry.importEntryId,
                        idempotencyKey = "local-uri-evidence-v1",
                        resolverState = ImportResolverState.DEFERRED_EVIDENCE,
                        evidenceMode = "AUDIO_AVAILABLE",
                        matcherVersion = "android-local-shadow/1",
                        explanationJson = "{\"schema_version\":1,\"reason_code\":\"FINGERPRINT_EVIDENCE_DEFERRED\"}",
                        candidates = emptyList(),
                        nowMs = now,
                    ),
                )
            }.onFailure { reportError("IMPORT_UNAVAILABLE") }
        }
    }
    val chooseLibraryRoot = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                settingsStore.mutate { current -> current.copy(libraryRootTreeUri = uri.toString()) }
                val outcome = scanLibraryRoot(context, uri.toString(), importProfileId, importRepository)
                navigate(UiDestination.ImportReview)
                if (outcome.truncated) reportError("LIBRARY_ROOT_SCAN_LIMIT_REACHED")
            }.onFailure { reportError("LIBRARY_ROOT_PERMISSION_UNAVAILABLE") }
        }
    }
    val exportSettings = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                context.contentResolver.openOutputStream(uri, "wt")?.use { output ->
                    output.write(SettingsTransferCodec.encode(settings))
                } ?: error("SETTINGS_EXPORT_TARGET_UNAVAILABLE")
            }.onFailure { reportError("SETTINGS_EXPORT_UNAVAILABLE") }
        }
    }
    val importSettings = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                val bytes = context.contentResolver.openInputStream(uri)?.use(::readBoundedSettingsBytes)
                    ?: error("SETTINGS_IMPORT_SOURCE_UNAVAILABLE")
                var importedLanguage: AppLanguage? = null
                settingsStore.mutate { current ->
                    SettingsTransferCodec.decode(bytes, current).also { imported ->
                        importedLanguage = AppLanguage.knownFromStoredValue(imported.appLanguage)
                    }
                }
                importedLanguage?.let { synchronizeFrameworkAppLanguage(context, it) }
            }.onFailure { reportError("SETTINGS_IMPORT_UNAVAILABLE") }
        }
    }
    val startServerImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) launchServerAction("SERVER_IMPORT_START") { server ->
            val format = serverImportFormat(context, uri)
            val payload = context.contentResolver.openInputStream(uri)?.use(::readBoundedServerImportBytes)
                ?: error("SERVER_IMPORT_SOURCE_UNAVAILABLE")
            val started = server.startImport(payload, format, materialize = true)
            val activeBinding = checkNotNull(binding)
            serverStateRepository.recordImportStart(activeBinding.serverProfileId, started, System.currentTimeMillis())
            setRemoteImportJobId(started.importJobId)
            val report = server.importReport(started.importJobId)
            serverStateRepository.recordImportReport(activeBinding.serverProfileId, report, System.currentTimeMillis())
            RemoteImportWorkScheduler.enqueue(context, started.importJobId)
            setServerUiState(serverUiState().copy(importReport = report, stableMessage = "SERVER_IMPORT_STARTED"))
        }
    }
    return OfflineActivityLaunchers(
        addLocalAudio,
        addReviewAudio,
        chooseLibraryRoot,
        exportSettings,
        importSettings,
        startServerImport,
    )
}

@Composable
internal fun WaveHostTransferControls(
    state: app.autplay.application.wave.WaveUiState,
    onTransfer: suspend (app.autplay.application.wave.WaveHostTransferTarget) -> Unit,
    onError: (String) -> Unit,
    enabled: Boolean = true,
) {
    if (!state.isHost || state.hostTransferTargets.isEmpty()) return
    val scope = rememberCoroutineScope()
    var selected by remember(state.roomId) {
        mutableStateOf<app.autplay.application.wave.WaveHostTransferTarget?>(null)
    }
    var pending by remember(state.roomId) { mutableStateOf(false) }
    selected?.let { target ->
        AutPlayDialog(
            onDismissRequest = { if (!pending) selected = null },
            title = { Text(stringResource(R.string.wave_transfer_title)) },
            text = { Text(stringResource(R.string.wave_transfer_confirm, target.deviceName)) },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("wave-transfer-confirm"),
                    enabled = !pending,
                    onClick = {
                        pending = true
                        scope.launch {
                            runCatching { onTransfer(target) }
                                .onFailure { onError("WAVE_TRANSFER_UNAVAILABLE") }
                            pending = false
                            selected = null
                        }
                    },
                ) { Text(stringResource(R.string.wave_transfer_action)) }
            },
            dismissButton = {
                TextButton(enabled = !pending, onClick = { selected = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
    Text(stringResource(R.string.wave_transfer_targets), style = MaterialTheme.typography.titleMedium)
    state.hostTransferTargets.forEachIndexed { index, target ->
        OutlinedButton(
            modifier = Modifier.testTag("wave-transfer-target-$index"),
            enabled = !pending && enabled,
            onClick = { selected = target },
        ) { Text(stringResource(R.string.wave_transfer_to, target.deviceName)) }
    }
}

@Composable
internal fun ProfileFrontendScreen(
    state: app.autplay.ui.profilepairing.ProfilePairingUiState,
    actions: app.autplay.ui.profilepairing.ProfilePairingActions,
    showHero: Boolean = true,
) = app.autplay.ui.profilepairing.ProfilePairingScreen(state, actions, showHero = showHero)

@Composable
internal fun SettingsFrontendScreen(
    profileName: String?,
    accountSummary: String,
    settings: NonSecretSettings,
    onUpdate: ((NonSecretSettings) -> NonSecretSettings) -> Unit,
    onAppLanguageChange: (AppLanguage) -> Unit,
    onChooseLibraryRoot: () -> Unit,
    onRescanLibraryRoot: () -> Unit,
    onExportSettings: () -> Unit,
    onImportSettings: () -> Unit,
    statisticsSettings: app.autplay.application.social.ProfileStatisticsSettingsState,
    statisticsSettingsErrorCode: String?,
    onStatisticsVisibilityChange: (Boolean) -> Unit,
    onRefreshDeveloperMode: () -> Unit,
    onNavigate: (UiDestination) -> Unit,
    trainingConsent: TrainingConsentUi = TrainingConsentUi(),
    page: UiDestination = UiDestination.Settings,
    onChooseAudio: () -> Unit = {},
    checkConnection: (suspend () -> Unit)? = null,
    lastSyncAtMs: Long? = null,
    editArtistChoices: (() -> Unit)? = null,
) {
    SettingsProductScreen(
        editArtistChoices = editArtistChoices,
        checkConnection = checkConnection,
        lastSyncAtMs = lastSyncAtMs,
        page = page,
        profileName = profileName,
        accountSummary = accountSummary,
        onChooseAudio = onChooseAudio,
        settings = settings,
        onUpdate = onUpdate,
        onAppLanguageChange = onAppLanguageChange,
        onChooseLibraryRoot = onChooseLibraryRoot,
        onRescanLibraryRoot = onRescanLibraryRoot,
        onExportSettings = onExportSettings,
        onImportSettings = onImportSettings,
        statisticsSettings = statisticsSettings,
        statisticsSettingsErrorCode = statisticsSettingsErrorCode,
        onStatisticsVisibilityChange = onStatisticsVisibilityChange,
        onRefreshDeveloperMode = onRefreshDeveloperMode,
        onNavigate = onNavigate,
        trainingConsent = trainingConsent,
    )
}

@Composable
private fun waveStateLabel(state: app.autplay.domain.wave.WaveRuntimeState): String = stringResource(
    when (state) {
        app.autplay.domain.wave.WaveRuntimeState.IDLE -> R.string.wave_state_ready
        app.autplay.domain.wave.WaveRuntimeState.PREFLIGHT -> R.string.wave_state_preparing
        app.autplay.domain.wave.WaveRuntimeState.SCHEDULED -> R.string.wave_state_scheduled
        app.autplay.domain.wave.WaveRuntimeState.PLAYING -> R.string.wave_state_playing
        app.autplay.domain.wave.WaveRuntimeState.DEGRADED -> R.string.wave_state_connection_problem
        app.autplay.domain.wave.WaveRuntimeState.REJOINING -> R.string.wave_state_reconnecting
        app.autplay.domain.wave.WaveRuntimeState.CLOSED -> R.string.wave_state_closed
    },
)

@Composable
private fun rememberSleepTimerRemainingMinutes(deadlineElapsedRealtimeMs: Long?): Int? {
    val remaining by produceState<Int?>(initialValue = null, key1 = deadlineElapsedRealtimeMs) {
        while (deadlineElapsedRealtimeMs != null) {
            val remainingMs = deadlineElapsedRealtimeMs - SystemClock.elapsedRealtime()
            if (remainingMs <= 0L) {
                value = null
                break
            }
            value = ceil(remainingMs / 60_000.0).toInt().coerceAtLeast(1)
            delay(30_000L.coerceAtMost(remainingMs))
        }
    }
    return remaining
}

internal fun recommendationKey(presentationId: String, item: HomeRecommendationItem): String =
    "$presentationId:${item.recommendationRequestId}:${item.sourceRank}"

private fun legacyView(destination: UiDestination): String = when (destination) {
    UiDestination.Home -> "Home"
    UiDestination.Library -> "Library"
    UiDestination.Search -> "Search"
    UiDestination.Playlists -> "Playlists"
    UiDestination.History -> "History"
    UiDestination.Downloads -> "Downloads"
    UiDestination.ImportReview -> "Import"
        UiDestination.NowPlaying -> "Player"
    UiDestination.WaveRooms -> "Wave"
    UiDestination.SyncStatus -> "Sync"
    UiDestination.ServerFeatures -> "Server"
    UiDestination.Profile -> "Profile"
    UiDestination.Statistics -> "Statistics"
    UiDestination.SettingsAccount -> "SettingsAccount"
    UiDestination.Settings, UiDestination.PrivacyAndData, UiDestination.SettingsPlayback,
    UiDestination.SettingsRecommendations, UiDestination.SettingsExclusions, UiDestination.SettingsAvatar,
    UiDestination.SettingsMusic, UiDestination.SettingsDownloads, UiDestination.SettingsStorage, UiDestination.SettingsAppearance,
    UiDestination.SettingsAbout, UiDestination.SettingsDiagnostics -> "Settings"
}

internal fun appearanceFrom(settings: NonSecretSettings): AutPlayAppearance = AutPlayAppearance(
    mode = if (settings.appearanceMode == "LIGHT") AutPlayThemeMode.Light else AutPlayThemeMode.Dark,
)

internal suspend fun updateFrontendSettings(
    settingsStore: NonSecretSettingsStore,
    transform: (NonSecretSettings) -> NonSecretSettings,
): String? = runCatching { settingsStore.mutate(transform) }
    .exceptionOrNull()
    ?.let { "SETTINGS_UPDATE_UNAVAILABLE" }

private fun readBoundedSettingsBytes(input: InputStream): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        require(output.size() + read <= 64 * 1024) { "SETTINGS_IMPORT_TOO_LARGE" }
        output.write(buffer, 0, read)
    }
    return output.toByteArray()
}

private fun readBoundedPublicInvitationBytes(input: InputStream): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(4 * 1_024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        require(output.size() + count <= 16 * 1_024) { "ACCOUNT_INVITATION_TOO_LARGE" }
        output.write(buffer, 0, count)
    }
    return output.toByteArray().also {
        require(it.isNotEmpty()) { "ACCOUNT_INVITATION_EMPTY" }
    }
}

private fun readBoundedServerImportBytes(input: InputStream): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8_192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (output.size() + count > 2 * 1_024 * 1_024) error("SERVER_IMPORT_TOO_LARGE")
        output.write(buffer, 0, count)
    }
    return output.toByteArray().also { require(it.isNotEmpty()) { "SERVER_IMPORT_EMPTY" } }
}

private fun serverImportFormat(context: android.content.Context, uri: Uri): String {
    val mime = context.contentResolver.getType(uri)?.lowercase()
    val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.lowercase() else null
        }
    return when {
        mime == "text/csv" || name?.endsWith(".csv") == true -> "CSV"
        mime == "text/html" || name?.endsWith(".html") == true || name?.endsWith(".htm") == true -> "HTML"
        mime == "application/json" || mime == "text/json" || name?.endsWith(".json") == true -> "JSON"
        else -> error("SERVER_IMPORT_FORMAT_UNSUPPORTED")
    }
}

internal fun deactivateServerBinding(settings: NonSecretSettings): NonSecretSettings = settings.copy(
    activeServerProfileId = null,
    activeUserId = null,
    deviceId = null,
    m5Binding = null,
    m5TrustEvidence = null,
)

internal data class VaultUploadCandidate(
    val localTrackRefId: String,
    val serverRecordingId: String,
    val localAudioStateId: String,
    val knownSha256: ByteArray?,
    val knownSize: Long?,
)

internal data class LibraryRootImportOutcome(val importedCount: Int, val truncated: Boolean)

internal suspend fun scanLibraryRoot(
    context: android.content.Context,
    treeUri: String,
    importProfileId: String,
    importRepository: LocalImportReviewRepository,
): LibraryRootImportOutcome = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    val scan = ContentTreeAudioScanner(context.contentResolver).scan(treeUri, maxAudioFiles = 200)
    require(scan.documentUris.isNotEmpty()) { "LIBRARY_ROOT_EMPTY" }
    val inspector = ContentUriInspector(context.contentResolver)
    val inspections = scan.documentUris.map(inspector::inspect)
        .filter { it.status == app.autplay.application.importing.ContentUriStatus.AVAILABLE }
    require(inspections.isNotEmpty()) { "LIBRARY_ROOT_UNREADABLE" }
    val now = System.currentTimeMillis()
    val job = importRepository.createOrResume(
        treeUriImportCommand(importProfileId, treeUri, inspections, persistedPermission = true, nowMs = now),
    )
    importRepository.entriesOnce(job.importJobId).forEach { entry ->
        importRepository.recordShadowEvaluation(
            RecordShadowEvaluationCommand(
                importEntryId = entry.importEntryId,
                idempotencyKey = "document-tree-evidence-v1",
                resolverState = ImportResolverState.DEFERRED_EVIDENCE,
                evidenceMode = "AUDIO_AVAILABLE",
                matcherVersion = "android-local-shadow/1",
                explanationJson = "{\"schema_version\":1,\"reason_code\":\"FINGERPRINT_EVIDENCE_DEFERRED\"}",
                candidates = emptyList(),
                nowMs = now,
            ),
        )
    }
    LibraryRootImportOutcome(inspections.size, scan.truncated)
}

@Composable
private fun VisibleRecommendation(
    item: HomeRecommendationItem,
    onPresented: (complete: (Boolean) -> Unit) -> Unit,
) {
    val attempt = remember(item.recommendationRequestId, item.sourceRank, item.displayPosition) {
        PresentationAttemptState()
    }
    Column(
        modifier = Modifier.onVisibilityChanged(minFractionVisible = 0.01f) { visible ->
            if (visible && attempt.begin()) {
                onPresented(attempt::complete)
            }
        },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("${item.displayPosition}. ${item.title} вЂ” ${item.artist}")
        Text(stringResource(R.string.recommendation_for_you))
    }
}

internal class PresentationAttemptState {
    private var inFlight = false
    private var presented = false

    fun begin(): Boolean {
        if (inFlight || presented) return false
        inFlight = true
        return true
    }

    fun complete(success: Boolean) {
        inFlight = false
        presented = success
    }
}

@Preview(showBackground = true)
@Composable
@UnstableApi
private fun AutPlayBootstrapPreview() {
    AutPlayBootstrap()
}


private fun homeWheelOwner(profile: String, binding: ClientEventBinding?, commit: String?) =
    listOf(profile, binding?.userId?.value, binding?.deviceId?.value, commit).joinToString("|")

private data class HomeFeedContent(
    val visit: String,
    val releases: HomeReleaseFeed,
    val recommendations: List<HomeRecommendationUiItem>,
    val wheelOrder: List<String>,
    val wheel: app.autplay.application.recommendation.HomeWheelSuggestions,
)

@Composable
private fun homeFeedContent(
    context: android.content.Context, view: String, commit: String?, coreBindingKey: String,
    binding: ClientEventBinding?, activeHomeFeed: HomeFeed?, homeRetryNonce: Boolean, presentationResults: Map<String, RecommendationPresentationResult>,
    releaseWindow: HomeReleaseWindow,
    releaseTaste: ReleaseTaste,
    searchingWaves: Boolean,
): HomeFeedContent {
    val wheelOwner = homeWheelOwner(coreBindingKey, binding, commit)
    val personalReleases = rememberPersonalReleases(context, binding, view == "Home", homeRetryNonce)
    // Keep a listener's chosen position until the next visit to Home.
    val visit = rememberSaveable(wheelOwner, view) { java.util.UUID.randomUUID().toString() }
    val wheelHour = rememberWheelHour(context, view == "Home", wheelOwner)
    var wheelSuggestions by remember(wheelOwner) {
        mutableStateOf(app.autplay.application.recommendation.HomeWheelSuggestions())
    }
    val seedCache = remember(context) { context.getSharedPreferences("wheel-onboarding-genres", Context.MODE_PRIVATE) }
    var seeds by remember(wheelOwner) {
        mutableStateOf(seedCache.getString(wheelOwner, null)?.let { raw ->
            runCatching { WheelSeeds.decode(Json.parseToJsonElement(raw).jsonObject) }.getOrNull()
        } ?: WheelSeeds())
    }
    LaunchedEffect(view, wheelOwner, homeRetryNonce) {
        if (view == "Home" && binding != null) {
            networkAvailability(context.getSystemService(android.net.ConnectivityManager::class.java))
                .collectLatest { online ->
                    if (online) try {
                        val document = AutPlayRuntime.serverFeatures(context, binding).wheelProfile()
                        seeds = WheelSeeds.decode(document)
                        seedCache.edit { putString(wheelOwner, document.toString()) }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Offline and older servers can still use the local taste profile. */ }
                }
        }
    }
    LaunchedEffect(view, wheelOwner, coreBindingKey, searchingWaves, homeRetryNonce) {
        // M04 requires a server with playlist analysis. Keep the rollout pilot separate from local M03.
        if (!PlaylistAnalysis.enabled) return@LaunchedEffect
        if ((view == "Home" || searchingWaves) && binding != null && binding.serverProfileId.value == coreBindingKey) {
            val database = AutPlayRuntime.database(context)
            launch {
                try {
                    PlaylistAnalysis.expire(database, coreBindingKey)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* The playback transaction still checks the expiration. */ }
            }
            val network = networkAvailability(context.getSystemService(android.net.ConnectivityManager::class.java))
            combine(network, PlaylistAnalysis.titles(database, coreBindingKey)) { online, titles ->
                if (online) titles else emptyList()
            }.distinctUntilChanged().collectLatest { titles ->
                if (titles.isEmpty()) return@collectLatest
                while (true) {
                    try {
                        PlaylistAnalysis.refresh(database, binding, titles) { proof, readOnly ->
                            AutPlayRuntime.serverFeatures(context, binding).playlistThemes(proof, readOnly)
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Offline or older Sona. M03 remains available. */ }
                    delay(60 * 60_000L)
                }
            }
        }
    }
    LaunchedEffect(view, wheelOwner, coreBindingKey) {
        if (view == "Home") app.autplay.application.library.TrackMetadataRepository(context).refreshLegacyTags(coreBindingKey)
    }
    LaunchedEffect(view, wheelOwner, activeHomeFeed, homeRetryNonce, seeds, searchingWaves) {
        if (view == "Home" || searchingWaves) {
            val database = AutPlayRuntime.database(context)
            val changes = database.invalidationTracker.createFlow(
                "library_entry", "user_track_ref", "track_metadata_projection", "playlist", "playlist_entry",
                "moment_playlist", "moment_entry",
                "user_track_preference", "local_audio_state", "download_intent", "listening_event", "wave_suitability",
                "portable_account_record", "portable_account_scope", "portable_listening_alias",
                "recording_projection", "catalog_edition_track", "recommendation_pack", "recommendation_listen",
                "tombstone", "aggregate_redirect",
            )
            val exclusions = app.autplay.application.artist.ArtistExclusions(database).changes(coreBindingKey)
            // Same active listen as recentlyPlayedWaveRecordings, without rebuilding on every checkpoint.
            val listening = database.queueDao().activeSnapshot().map { row ->
                row?.takeIf {
                    (it.serverProfileId ?: LEGACY_PROFILE_ID) == coreBindingKey && !it.sessionExcludedFromTaste &&
                        !it.activeListenExcludedFromTaste && (it.activeSessionObservedPlayedMs ?: 0L) > 0
                }?.activeListeningEventId
            }.distinctUntilChanged()
            val connection = if (coreBindingKey == LEGACY_PROFILE_ID || binding?.serverProfileId?.value != coreBindingKey) flowOf(false)
                else waveConnections(context.getSystemService(android.net.ConnectivityManager::class.java))
                    .waveVaultAvailability()
            val colors = app.autplay.application.recommendation.PulsePalette.snapshots(context, wheelOwner)
            val updates = combine(changes, exclusions, listening, colors) { _, _, _, palette -> palette }
            collectHomeWheelSuggestions(connection, updates, load = { online, palette ->
                app.autplay.application.recommendation.HomeWheelRanking.suggestions(
                    database, coreBindingKey, activeHomeFeed, vaultAvailable = online, seeds = seeds, palette = palette,
                    binding = binding,
                )
            }) { wheelSuggestions = it }
        }
    }
    val wheelOrder = remember(wheelHour, wheelSuggestions) {
        app.autplay.application.recommendation.MueWheel.roots(wheelHour, wheelSuggestions)
    }
    val homeRecommendationSectionLabel = stringResource(R.string.home_recommendations)
    val homeRecommendations = activeHomeFeed?.recommendationSections.orEmpty().flatMap { (section, items) ->
        items.map { item ->
            val presentationId = activeHomeFeed?.presentationId.orEmpty()
            val key = recommendationKey(presentationId, item)
            HomeRecommendationUiItem(
                id = key,
                title = item.title,
                artist = item.artist,
                section = if (section.equals("FOR_YOU", ignoreCase = true)) {
                    homeRecommendationSectionLabel
                } else {
                    section.replace('_', ' ')
                },
                feedbackEnabled = presentationResults.containsKey(key),
                artworkTrackId = item.localUserTrackRefId,
            )
        }
    }
    val libraryReleases = releaseWindow.visible
    val relevantReleases = activeHomeFeed?.recentRelevantReleases.orEmpty()
    val releaseDay = java.time.LocalDate.now()
    val homeReleases = remember(activeHomeFeed, libraryReleases, releaseDay, personalReleases.verifiedAudience) {
        // A name alone cannot identify a namesake. The server matches by confirmed artist ID.
        if (personalReleases.verifiedAudience) return@remember HomeReleaseFeed()
        val artists = activeHomeFeed?.releaseArtists.orEmpty()
        val owned = libraryReleases.associateBy(CoreReleaseSummary::stableId)
        val candidates = relevantReleases.map { release ->
            val album = owned[release.localReleaseId]
            CoreReleaseSummary(release.localReleaseId, release.title, release.artist, release.releaseDateText,
                ownedTrackCount = album?.ownedTrackCount, artworkTrackId = album?.artworkTrackId, mbid = album?.mbid,
                releaseGroup = album?.releaseGroup ?: release.releaseGroup)
        } + libraryReleases
        releaseFeedOn(candidates, releaseDay, 6, artists)
    }
    val releases = rememberHomeReleaseFeed(context, binding, releaseWindow, relevantReleases,
        homeReleases, personalReleases, releaseTaste)
    return HomeFeedContent(visit, releases, homeRecommendations, wheelOrder, wheelSuggestions)
}
