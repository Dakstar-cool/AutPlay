package app.autplay

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.work.WorkManager
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.ListeningSyncRecovery
import app.autplay.application.guestroom.GuestRoomRuntime
import app.autplay.application.guestroom.GuestWaveProjectionStore
import app.autplay.application.sync.OkHttpSyncTransport
import app.autplay.application.sync.SyncCoordinator
import app.autplay.application.wave.OkHttpWaveTransport
import app.autplay.application.wave.WaveCoordinator
import app.autplay.playback.ServicePlaybackSessionOwner
import app.autplay.playback.AndroidWaveSourceProbe
import app.autplay.playback.Media3WavePrefetchExecutor
import app.autplay.application.recommendation.DecodedOfflinePack
import app.autplay.application.recommendation.OfflineRecommendationRepository
import app.autplay.application.recommendation.OkHttpRecommendationPackTransport
import app.autplay.application.library.CoreProductRepository
import app.autplay.application.server.InternetMetadataDiscoveryPort
import app.autplay.application.server.ServerFeatureRepository
import app.autplay.application.social.OkHttpSocialPort
import app.autplay.application.social.SocialRuntime
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.security.AndroidM5DeviceKeyStore
import app.autplay.data.security.SettingsM5RotationContextResolver
import app.autplay.data.security.M5SessionRotationClient
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.local.AutPlayDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import app.autplay.work.SyncWorker
import app.autplay.work.WorkManagerDeferredWorkScheduler

/** Process-scoped graph shared by the Activity and Media3 services. */
object AutPlayRuntime {
    @Volatile private var databaseInstance: AutPlayDatabase? = null
    private var artistPageCacheInstance: ArtistPageCache? = null
    @Volatile private var guestRoomRuntimeInstance: GuestRoomRuntime? = null
    private var waveCoordinatorIdentity: Pair<ClientEventBinding, String>? = null
    private var waveCoordinatorInstance: WaveCoordinator? = null

    fun database(context: Context): AutPlayDatabase = databaseInstance ?: synchronized(this) {
        databaseInstance ?: AutPlayDatabase.open(context.applicationContext).also { databaseInstance = it }
    }

    internal fun artistPages(context: Context): ArtistPageCache = synchronized(this) {
        artistPageCacheInstance ?: ArtistPageCache(CoreProductRepository(database(context)).artistChanges())
            .also { artistPageCacheInstance = it }
    }

    /** Metadata sync runs on every connected network, independently of offline downloads. */
    fun syncScheduler(context: Context): WorkManagerDeferredWorkScheduler {
        val applicationContext = context.applicationContext
        return WorkManagerDeferredWorkScheduler(
            WorkManager.getInstance(applicationContext),
            SyncWorker::class.java,
        )
    }

    /** Instrumentation-only lifecycle seam; production keeps one database for the process. */
    fun closeDatabaseForTests() = synchronized(this) {
        closeWaveCoordinator()
        guestRoomRuntimeInstance = null
        artistPageCacheInstance?.close()
        artistPageCacheInstance = null
        databaseInstance?.close()
        databaseInstance = null
    }

    /** S1D guest authority is intentionally process-scoped and independent of an account binding. */
    @OptIn(UnstableApi::class)
    fun guestRoomRuntime(context: Context): GuestRoomRuntime =
        guestRoomRuntimeInstance ?: synchronized(this) {
            guestRoomRuntimeInstance ?: run {
                val applicationContext = context.applicationContext
                val database = database(applicationContext)
                GuestRoomRuntime(
                    database = database,
                    coordinatorFactory = { transport, guestSessionId ->
                        WaveCoordinator(
                            database,
                            transport,
                            ServicePlaybackSessionOwner(applicationContext),
                            AndroidWaveSourceProbe(applicationContext, database),
                            Media3WavePrefetchExecutor(applicationContext, database),
                            prefetchMode = {
                                applicationContext.getSystemService(android.net.ConnectivityManager::class.java).waveConnection()
                                    .prefetch(applicationNonSecretSettingsStore(applicationContext).settings.first().downloadOnMeteredNetwork)
                            },
                            projectionStore = GuestWaveProjectionStore(
                                database,
                                guestSessionId,
                            ),
                            playbackSnapshotNamespace = "guest-wave:$guestSessionId",
                            playbackQueueType = "GUEST_WAVE",
                        )
                    },
                    localMediaProfileResolver = { document ->
                        val settings = applicationNonSecretSettingsStore(applicationContext)
                            .settings.first()
                        val binding = settings.m5Binding
                        settings.activeServerProfileId?.value?.takeIf {
                            binding?.serverInstanceId == document.serverInstanceId &&
                                binding.identityEpoch == document.identityEpoch
                        }
                    },
                ).also { guestRoomRuntimeInstance = it }
            }
        }

    /** Resolves profile-scoped non-secret endpoint and Keystore credential only at sync execution. */
    private suspend fun syncTransport(context: Context, binding: ClientEventBinding): OkHttpSyncTransport {
        val settings = applicationNonSecretSettingsStore(context.applicationContext).settings.first()
        check(!settings.accountSignedOut && settings.activeServerProfileId == binding.serverProfileId &&
            settings.activeUserId == binding.userId && settings.deviceId == binding.deviceId && settings.serverBaseUrl != null
        ) { "SYNC_PROFILE_NOT_ACTIVE" }
        return OkHttpSyncTransport(
            apiV1BaseUrl(settings.serverBaseUrl),
            AndroidKeystoreCredentialStore(context.applicationContext),
            client = app.autplay.data.network.ServerHttpClients.sync,
            m5Rotation = m5Rotation(context),
            beforeRequest = {
                checkActiveRequestBinding(context, binding, settings, "SYNC_PROFILE_NOT_ACTIVE")
            },
        )
    }

    @OptIn(UnstableApi::class)
    private fun musicAccountReset(context: Context, transport: OkHttpSyncTransport) =
        app.autplay.application.sync.MusicAccountReset(database(context), transport) {
            releaseWaveCoordinator()
            ServicePlaybackSessionOwner(context.applicationContext).dispatch(app.autplay.playback.PlaybackCommand.Stop)
            app.autplay.playback.PlaybackShutdownPersistence.awaitPending()
        }

    internal suspend fun musicResetStatus(context: Context, binding: ClientEventBinding) =
        syncTransport(context, binding).musicResetStatus(binding)

    internal suspend fun resetMusicAccount(context: Context, binding: ClientEventBinding, operation: String, expected: String?) {
        musicAccountReset(context, syncTransport(context, binding)).start(binding, operation, expected)
        syncScheduler(context).enqueue(app.autplay.work.DeferredWorkRequest(
            app.autplay.work.DeferredWorkKind.SYNC,
            app.autplay.work.DeferredWorkSubject.Device(binding.deviceId),
            binding.serverProfileId,
        ))
    }

    suspend fun syncCoordinator(context: Context, binding: ClientEventBinding): SyncCoordinator {
        val transport = syncTransport(context, binding)
        val reset = musicAccountReset(context, transport)
        return SyncCoordinator(database(context), transport, afterSync = { completed ->
            app.autplay.work.TrackMetadataWork.artwork(context.applicationContext, completed.serverProfileId.value)
        }, recoverMusicReset = reset::recover)
    }

    /** Wave is available only for the active authenticated profile; local playback remains independent. */
    @OptIn(UnstableApi::class)
    suspend fun waveCoordinator(context: Context, binding: ClientEventBinding): WaveCoordinator {
        val settingsStore = applicationNonSecretSettingsStore(context.applicationContext)
        val settings = settingsStore.settings.first()
        check(settings.activeServerProfileId == binding.serverProfileId && settings.activeUserId == binding.userId &&
            settings.deviceId == binding.deviceId && settings.serverBaseUrl != null) { "WAVE_PROFILE_NOT_ACTIVE" }
        val identity = binding to checkNotNull(settings.serverBaseUrl)
        synchronized(this) { waveCoordinatorInstance.takeIf { waveCoordinatorIdentity != identity } }?.disconnectLocally()
        val coordinator = synchronized(this) {
            if (waveCoordinatorIdentity == identity) waveCoordinatorInstance?.let { return@synchronized it }
            waveCoordinatorInstance?.close()
            val database = database(context)
            WaveCoordinator(
                database,
                OkHttpWaveTransport(
                    apiRootBaseUrl(settings.serverBaseUrl),
                    binding.serverProfileId,
                    AndroidKeystoreCredentialStore(context.applicationContext),
                    authBaseUrl = apiV1BaseUrl(settings.serverBaseUrl),
                    m5Rotation = m5Rotation(context),
                ),
                ServicePlaybackSessionOwner(context.applicationContext),
                AndroidWaveSourceProbe(context.applicationContext, database),
                Media3WavePrefetchExecutor(context.applicationContext, database),
                prefetchMode = {
                    context.getSystemService(android.net.ConnectivityManager::class.java).waveConnection()
                        .prefetch(settingsStore.settings.first().downloadOnMeteredNetwork)
                },
                projectCatalogTrack = { track ->
                    checkActiveRequestBinding(context, binding, settings, "WAVE_PROFILE_NOT_ACTIVE")
                    val row = app.autplay.application.search.VaultSearchResult(
                        track.recordingId, track.userTrackRefId, track.title, track.artist, "SERVER_CATALOG",
                        "VAULT", null, recordingId = track.recordingId, durationMs = track.durationMs,
                    )
                    app.autplay.application.search.VaultSearchProjector(database)
                        .playbackRows(binding.serverProfileId.value, listOf(row), emptySet()).singleOrNull()?.second
                },
            ).also { waveCoordinatorInstance = it; waveCoordinatorIdentity = identity }
        }
        coordinator.resumeActiveRoom(binding.serverProfileId.value)
        return coordinator
    }

    /** A room outlives an Activity; changing the authenticated authority releases that owner. */
    fun closeWaveCoordinator() = synchronized(this) {
        waveCoordinatorInstance?.close()
        waveCoordinatorInstance = null
        waveCoordinatorIdentity = null
    }

    suspend fun releaseWaveCoordinator() {
        val current = synchronized(this) { waveCoordinatorInstance }
        current?.disconnectLocally()
        closeWaveCoordinator()
    }

    /** Fetches one owner/device-bound pack; callers keep serving the cached local feed on failure. */
    suspend fun refreshRecommendationPack(
        context: Context,
        binding: ClientEventBinding,
        repository: OfflineRecommendationRepository,
        nowMs: Long,
    ): DecodedOfflinePack {
        val settingsStore = applicationNonSecretSettingsStore(context.applicationContext)
        val settings = settingsStore.settings.first()
        check(isSameRecommendationBinding(settings, settings, binding)) {
            "RECOMMENDATION_PROFILE_NOT_ACTIVE"
        }
        val transport = OkHttpRecommendationPackTransport(
            apiV1BaseUrl(requireNotNull(settings.serverBaseUrl)),
            AndroidKeystoreCredentialStore(context.applicationContext),
            m5Rotation = m5Rotation(context),
        )
        return app.autplay.application.sync.musicDataResetBarrier.withLock {
            repository.refreshPack(binding, transport, nowMs) {
                isSameRecommendationBinding(settings, settingsStore.settings.first(), binding)
            }
        }
    }

    /** Creates the bounded server-surface adapter for the active profile only. */
    suspend fun serverFeatures(context: Context, binding: ClientEventBinding): ServerFeatureRepository =
        serverFeatures(context, binding, applicationNonSecretSettingsStore(context.applicationContext).settings.first())

    /** Construct only the local adapter. The transport still checks the binding before every request. */
    internal suspend fun prepareSearchClient(
        context: Context, binding: ClientEventBinding, settings: NonSecretSettings,
    ): InternetMetadataDiscoveryPort {
        checkActiveRequestBinding(context, binding, settings, "SERVER_PROFILE_NOT_ACTIVE")
        return serverFeatures(context, binding, settings)
    }

    suspend fun reconcileListeningSync(context: Context, binding: ClientEventBinding) {
        val settings = applicationNonSecretSettingsStore(context.applicationContext).settings.first()
        val server = serverFeatures(context, binding, settings)
        ListeningSyncRecovery(database(context), server::historyPage, checkBinding = {
            checkActiveRequestBinding(context, binding, settings, "SYNC_PROFILE_NOT_ACTIVE")
        }).reconcile(binding)
    }

    private fun serverFeatures(context: Context, binding: ClientEventBinding, settings: NonSecretSettings): ServerFeatureRepository {
        check(settings.activeServerProfileId == binding.serverProfileId && settings.activeUserId == binding.userId &&
            settings.deviceId == binding.deviceId && settings.serverBaseUrl != null
        ) {
            "SERVER_PROFILE_NOT_ACTIVE"
        }
        return ServerFeatureRepository(
            settings.serverBaseUrl,
            settings.streamBaseUrl ?: settings.serverBaseUrl,
            binding.serverProfileId,
            AndroidKeystoreCredentialStore(context.applicationContext),
            m5Rotation = m5Rotation(context),
            beforeRequest = { checkActiveRequestBinding(context, binding, settings, "SERVER_PROFILE_NOT_ACTIVE") },
        )
    }

    private suspend fun checkActiveRequestBinding(
        context: Context,
        binding: ClientEventBinding,
        admitted: NonSecretSettings,
        errorCode: String,
    ) {
        val latest = applicationNonSecretSettingsStore(context.applicationContext).settings.first()
        val sameAuthority = if (admitted.m5Binding != null) {
            // Same session family and a non-regressing rotation, including a refresh after a 401.
            isSameRecommendationBinding(admitted, latest, binding)
        } else {
            latest.m5Binding == null && latest.activeServerProfileId == binding.serverProfileId &&
                latest.activeUserId == binding.userId && latest.deviceId == binding.deviceId &&
                latest.serverBaseUrl == admitted.serverBaseUrl
        }
        check(sameAuthority && !admitted.accountSignedOut && !latest.accountSignedOut &&
            latest.streamBaseUrl == admitted.streamBaseUrl) { errorCode }
    }

    private data class VariantKey(
        val binding: ClientEventBinding, val commit: String, val api: String?,
        val stream: String?, val track: String,
    )
    private class VariantEntry {
        val mutex = Mutex()
        var id: String? = null
        var resolvedAt = 0L
    }
    private val recentVariants = android.util.LruCache<VariantKey, VariantEntry>(32)

    /** Only stable IDs are reusable within the same established binding and origins. */
    suspend fun serverPlaybackVariantId(
        context: Context,
        profileId: app.autplay.domain.ServerProfileId,
        serverUserTrackRefId: String,
    ): String? {
        val settings = applicationNonSecretSettingsStore(context.applicationContext).settings.first()
        check(
            settings.activeServerProfileId == profileId &&
                settings.activeUserId != null &&
                settings.deviceId != null,
        ) { "SERVER_PROFILE_NOT_ACTIVE" }
        val owner = ClientEventBinding(settings.activeUserId, settings.deviceId, profileId)
        val key = settings.m5Binding?.bindingCommitId?.let {
            VariantKey(owner, it, settings.serverBaseUrl, settings.streamBaseUrl, serverUserTrackRefId)
        }
        suspend fun fetch(): String? {
            val id = serverFeatures(context, owner).playbackVariantId(serverUserTrackRefId)
            checkActiveRequestBinding(context, owner, settings, "SERVER_PROFILE_NOT_ACTIVE")
            return id
        }
        if (key == null) return fetch()
        val entry = synchronized(recentVariants) {
            recentVariants.get(key) ?: VariantEntry().also { recentVariants.put(key, it) }
        }
        return entry.mutex.withLock {
            val id = entry.id
            if (id != null && android.os.SystemClock.elapsedRealtime() - entry.resolvedAt < 120_000) {
                checkActiveRequestBinding(context, owner, settings, "SERVER_PROFILE_NOT_ACTIVE")
                id
            } else fetch().also {
                entry.id = it
                entry.resolvedAt = android.os.SystemClock.elapsedRealtime()
            }
        }
    }

    /** Creates volatile S1C social state for the active profile; PostgreSQL remains authoritative. */
    suspend fun socialRuntime(
        context: Context,
        binding: ClientEventBinding,
        scope: CoroutineScope,
        onAcceptedRoom: (String) -> Unit,
    ): SocialRuntime {
        val settings = applicationNonSecretSettingsStore(context.applicationContext).settings.first()
        check(settings.activeServerProfileId == binding.serverProfileId && settings.serverBaseUrl != null) {
            "SOCIAL_PROFILE_NOT_ACTIVE"
        }
        return SocialRuntime(
            binding.serverProfileId,
            socialPort(context, settings.serverBaseUrl),
            scope,
            onAcceptedRoom = onAcceptedRoom,
            initialPublicIdCandidate = settings.pendingPublicId,
        )
    }

    internal fun socialPort(context: Context, origin: String): OkHttpSocialPort = OkHttpSocialPort(
        apiV1BaseUrl(origin),
        AndroidKeystoreCredentialStore(context.applicationContext),
        m5Rotation = m5Rotation(context),
    )

    private fun apiV1BaseUrl(serverBaseUrl: String): String = serverBaseUrl.trimEnd('/') + "/api/v1"

    internal fun accountStatisticsPort(context: Context, origin: String): app.autplay.application.statistics.OkHttpAccountStatisticsPort =
        app.autplay.application.statistics.OkHttpAccountStatisticsPort(apiV1BaseUrl(origin),
            AndroidKeystoreCredentialStore(context.applicationContext), rotation = m5Rotation(context))

    internal fun portableAccountPort(context: Context, origin: String): app.autplay.application.portableaccount.PortableAccountPort =
        app.autplay.application.portableaccount.PortableAccountPort(apiV1BaseUrl(origin),
            AndroidKeystoreCredentialStore(context.applicationContext), rotation = m5Rotation(context),
            client = app.autplay.data.network.ServerHttpClients.profile)

    internal fun trainingConsentPort(context: Context, origin: String,
        profile: app.autplay.domain.ServerProfileId, credentials: app.autplay.data.security.CredentialStore)
        = app.autplay.application.trainingconsent.OkHttpTrainingConsentPort(
            apiV1BaseUrl(origin), profile, credentials, m5Rotation = m5Rotation(context))

    internal fun selfPairingTransport(
        context: Context,
        credentials: app.autplay.data.security.CredentialStore,
        allowDevelopmentHttp: Boolean,
    ): app.autplay.application.selfpairing.SelfPairingTransport =
        app.autplay.application.selfpairing.OkHttpSelfPairingTransport(
            sourceCredentials = { identity, _ ->
                app.autplay.data.security.RefreshingSessionCredentials(
                    apiV1BaseUrl(identity.apiOrigin), credentials, m5Rotation = m5Rotation(context),
                )
            },
            allowDevelopmentHttp = allowDevelopmentHttp,
        )

    internal fun accountRecoveryTransport(
        context: Context, credentials: app.autplay.data.security.CredentialStore, allowDevelopmentHttp: Boolean,
    ): app.autplay.application.accountrecovery.AccountRecoveryTransport =
        app.autplay.application.accountrecovery.OkHttpAccountRecoveryTransport(
            credentials = { identity, _ ->
                app.autplay.data.security.RefreshingSessionCredentials(
                    apiV1BaseUrl(identity.apiOrigin), credentials, m5Rotation = m5Rotation(context))
            }, allowDevelopmentHttp = allowDevelopmentHttp,
        )

    private fun m5Rotation(context: Context): M5SessionRotationClient = M5SessionRotationClient(
        SettingsM5RotationContextResolver(applicationNonSecretSettingsStore(context.applicationContext)),
        AndroidM5DeviceKeyStore(),
    )

    internal fun accountDeletionTransport(context: Context, credentials: app.autplay.data.security.CredentialStore,
        allowDevelopmentHttp: Boolean): app.autplay.application.accountrecovery.AccountDeletionTransport =
        app.autplay.application.accountrecovery.OkHttpAccountDeletionTransport(
            credentials = { identity, _ -> app.autplay.data.security.RefreshingSessionCredentials(
                apiV1BaseUrl(identity.apiOrigin), credentials, m5Rotation = m5Rotation(context)) },
            allowDevelopmentHttp = allowDevelopmentHttp)

    // Wave's P13 transport owns the `/v1/wave` suffix and therefore receives the `/api` root.
    private fun apiRootBaseUrl(serverBaseUrl: String): String = serverBaseUrl.trimEnd('/') + "/api"

}

/** Exact binding lease used to reject responses that cross unbind/reconnect of the same IDs. */
internal fun isSameRecommendationBinding(
    expected: NonSecretSettings,
    current: NonSecretSettings,
    binding: ClientEventBinding,
): Boolean =
    expected.activeServerProfileId == binding.serverProfileId &&
        expected.activeUserId == binding.userId &&
        expected.deviceId == binding.deviceId &&
        expected.serverBaseUrl != null &&
        expected.m5Binding != null &&
        current.activeServerProfileId == binding.serverProfileId &&
        current.activeUserId == binding.userId &&
        current.deviceId == binding.deviceId &&
        current.serverBaseUrl == expected.serverBaseUrl &&
        current.m5Binding?.let { active ->
            val captured = requireNotNull(expected.m5Binding)
            active.bindingCommitId == captured.bindingCommitId &&
                active.serverInstanceId == captured.serverInstanceId &&
                active.identityEpoch == captured.identityEpoch &&
                active.identityThumbprintSha256 == captured.identityThumbprintSha256 &&
                active.deviceKeyAlias == captured.deviceKeyAlias &&
                active.sessionFamilyId == captured.sessionFamilyId &&
                active.sessionGeneration >= captured.sessionGeneration &&
                (active.sessionGeneration != captured.sessionGeneration || active.sessionId == captured.sessionId)
        } == true
