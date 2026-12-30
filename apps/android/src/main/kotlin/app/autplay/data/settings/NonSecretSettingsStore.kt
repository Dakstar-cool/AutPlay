package app.autplay.data.settings

import app.autplay.application.profilepairing.OriginNormalizer

import androidx.datastore.core.DataStore
import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import app.autplay.domain.ServerProfileId
import app.autplay.domain.DeviceId
import app.autplay.domain.UserId
import java.io.IOException
import java.net.URI
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first

internal const val CURRENT_ONBOARDING_REVISION: Int = 1
private const val DEFAULT_APP_LANGUAGE = "RU"
internal val ONBOARDING_REVISION_KEY = intPreferencesKey("onboarding_revision")

/**
 * Initializes the first-run checkpoint once, before settings are exposed.
 *
 * Existing installations predate onboarding and must retain immediate access to pairing and Wave.
 * Fresh installations persist revision zero so a later app update cannot skip unfinished education.
 */
internal class OnboardingRevisionMigration(
    private val existingInstallation: Boolean,
) : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        currentData[ONBOARDING_REVISION_KEY] == null

    override suspend fun migrate(currentData: Preferences): Preferences =
        currentData.toMutablePreferences().apply {
            this[ONBOARDING_REVISION_KEY] = if (existingInstallation) CURRENT_ONBOARDING_REVISION else 0
        }

    override suspend fun cleanUp(): Unit = Unit
}

enum class StreamQuality { ORIGINAL, ECONOMY }

/** Non-secret, device-local connection preferences. Credentials belong in [CredentialStore]. */
data class NonSecretSettings(
    val activeServerProfileId: ServerProfileId? = null,
    val activeUserId: UserId? = null,
    val deviceId: DeviceId? = null,
    /** API service origin. Fixed `/api/v1` paths are appended by transports. */
    val serverBaseUrl: String? = null,
    /** Stream service origin. It may differ from the API origin in local deployments. */
    val streamBaseUrl: String? = null,
    val downloadOnMeteredNetwork: Boolean = false,
    val appLanguage: String = DEFAULT_APP_LANGUAGE,
    val appearanceMode: String = "DARK",
    val interfaceAnimationsEnabled: Boolean = true,
    val accentPalette: String = "CORAL",
    /** Device-local presentation preference; never exported or synced. */
    val developerMode: Boolean = false,
    val libraryRootTreeUri: String? = null,
    val wavePrefetchMode: String = "NEXT",
    val smoothTrackTransitions: Boolean = false,
    val streamQuality: StreamQuality = StreamQuality.ORIGINAL,
    /** Device-local DSP preferences; audio files and server metadata remain unchanged. */
    val playbackAudio: PlaybackAudioSettings = PlaybackAudioSettings(),
    /** Device-local playback dismissal checkpoint; never exported or synced. */
    val miniPlayerDismissed: Boolean = false,
    /** Versioned first-run education checkpoint. It is device-local and is never transferred. */
    val onboardingRevision: Int = 0,
    /** Device-local requested public ID. Only the active server can confirm its uniqueness. */
    val pendingPublicId: String? = null,
    /** Stable local account identity, independent of the active server binding. No secrets. */
    val portableAccountId: String? = null,
    val portableAccountKeyThumbprint: String? = null,
    val accountSignedOut: Boolean = false,
    /** M5 non-secret checkpoint. A matching secret marker is required before remote use. */
    val m5Binding: M5BindingCheckpoint? = null,
    /** Signed public identity/capability evidence needed to fail closed across process restart. */
    val m5TrustEvidence: M5TrustEvidence? = null,
    /** Explicit M5 first-binding data decision; standalone local data itself is never rewritten. */
    val m5LocalDataDecision: String? = null,
    /** Versioned non-secret exchange replay checkpoint; encrypted companion holds bearers. */
    val m5PendingExchangeCheckpoint: String? = null,
    /** Durable cancellation tombstone that prevents a racing exchange from publishing a checkpoint. */
    val m5CancelledPairingGenerationId: String? = null,
    /** Redacted S1B recovery facts only; poll and review bearers are forbidden here. */
    val m5AdmissionCheckpoint: String? = null,
    /** PA2 setup requires a verified explicit document save; existing accounts have no marker. */
    val accountRecoverySetup: AccountRecoverySetupCheckpoint? = null,
    /** Keystore aliases from verified bindings, scoped to a server identity and account. */
    val signedInDeviceKeys: Map<String, String> = emptyMap(),
    /** First-run registration retained without a binding. Only prefill the form, never grant trust. */
    val onboardingRegistrationOrigin: String? = null,
    val verifiedProfileLogin: VerifiedProfileLogin? = null,
)

internal fun signedInDeviceKeyScope(serverInstanceId: String, serverThumbprint: String, accountId: UserId): String =
    "$serverInstanceId:$serverThumbprint:${accountId.value}"

/** Sensitive non-secret local evidence for a single M5 binding; it is never an authority token. */
data class M5BindingCheckpoint(
    val bindingCommitId: String,
    val serverInstanceId: String,
    val identityEpoch: Long,
    val identityThumbprintSha256: String,
    val deviceKeyAlias: String,
    val sessionId: String,
    val sessionFamilyId: String,
    val sessionGeneration: Long,
) {
    init {
        require(UUID_PATTERN.matches(bindingCommitId) && UUID_PATTERN.matches(serverInstanceId))
        require(UUID_PATTERN.matches(sessionId) && UUID_PATTERN.matches(sessionFamilyId))
        require(identityEpoch >= 1 && sessionGeneration >= 0)
        require(SHA256_PATTERN.matches(identityThumbprintSha256))
        require(deviceKeyAlias.isNotBlank() && deviceKeyAlias.length <= 160)
    }
    companion object {
        private val UUID_PATTERN = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        private val SHA256_PATTERN = Regex("^[0-9a-f]{64}$")
    }
}

data class M5TrustEvidence(
    val identityPublicKeySpkiB64: String,
    val serverLabelHint: String? = null,
    val capabilitySignedPayloadB64: String? = null,
    val capabilityPayloadSha256: String? = null,
    val capabilityRevisionHighWater: Long? = null,
) {
    init {
        require(identityPublicKeySpkiB64.length in 16..8_192)
        require(serverLabelHint == null || serverLabelHint.length in 1..80)
        val capability = listOf(capabilitySignedPayloadB64, capabilityPayloadSha256, capabilityRevisionHighWater)
        require(capability.all { it == null } || capability.all { it != null })
        require(capabilityPayloadSha256 == null || SHA256_PATTERN.matches(capabilityPayloadSha256))
        require(capabilityRevisionHighWater == null || capabilityRevisionHighWater >= 1)
    }
    companion object { private val SHA256_PATTERN = Regex("^[0-9a-f]{64}$") }
}

/**
 * Port for non-secret preferences. Implementations must never use it for bearer or refresh material.
 */
interface NonSecretSettingsStore {
    val settings: Flow<NonSecretSettings>
    val playerControls: Flow<PlayerControls> get() = kotlinx.coroutines.flow.emptyFlow()
    suspend fun editPlayerControls(transform: (PlayerControls) -> PlayerControls) {
        error("PLAYER_SETTINGS_UNAVAILABLE")
    }

    suspend fun update(settings: NonSecretSettings)

    /** Applies a field-level change against the latest stored value. */
    suspend fun mutate(transform: (NonSecretSettings) -> NonSecretSettings) {
        update(transform(settings.first()))
    }
}

/** DataStore Preferences adapter for [NonSecretSettingsStore]. */
class DataStoreNonSecretSettingsStore(
    private val dataStore: DataStore<Preferences>,
) : NonSecretSettingsStore {
    // Keep these keys out of whole-settings writes. A stale connection form cannot unmute playback.
    override val playerControls = dataStore.data.map(::readPlayerControls)
    override suspend fun editPlayerControls(transform: (PlayerControls) -> PlayerControls) {
        dataStore.edit { prefs ->
            val before = readPlayerControls(prefs)
            val requested = transform(before)
            val after = if (requested.voiceEnabled) requested else requested.copy(seriesEnabled = false)
            prefs[volumePercent] = after.volume.percent
            prefs[volumeMuted] = after.volume.muted
            prefs[volumeStep] = after.volume.step
            prefs[voiceEnabled] = after.voiceEnabled
            prefs[seriesEnabled] = after.seriesEnabled
            if (before != after) prefs[controlsRevision] = before.revision + 1
        }
    }

    override val settings: Flow<NonSecretSettings> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map(::toSettings)

    override suspend fun update(settings: NonSecretSettings) {
        validate(settings)
        dataStore.edit { preferences ->
            write(preferences, settings)
        }
    }

    override suspend fun mutate(transform: (NonSecretSettings) -> NonSecretSettings) {
        dataStore.edit { preferences ->
            val updated = transform(toSettings(preferences))
            validate(updated)
            write(preferences, updated)
        }
    }

    private fun write(preferences: androidx.datastore.preferences.core.MutablePreferences, settings: NonSecretSettings) {
        settings.activeServerProfileId?.let { preferences[ACTIVE_SERVER_PROFILE_ID] = it.value }
                ?: preferences.remove(ACTIVE_SERVER_PROFILE_ID)
        settings.activeUserId?.let { preferences[ACTIVE_USER_ID] = it.value }
                ?: preferences.remove(ACTIVE_USER_ID)
        settings.deviceId?.let { preferences[DEVICE_ID] = it.value }
                ?: preferences.remove(DEVICE_ID)
        settings.serverBaseUrl?.let { preferences[API_SERVICE_BASE_URL] = it }
                ?: preferences.remove(API_SERVICE_BASE_URL)
        settings.streamBaseUrl?.let { preferences[STREAM_SERVICE_BASE_URL] = it }
                ?: preferences.remove(STREAM_SERVICE_BASE_URL)
        preferences.remove(LEGACY_SERVER_BASE_URL)
        preferences[DOWNLOAD_ON_METERED_NETWORK] = settings.downloadOnMeteredNetwork
        preferences.remove(LEGACY_SYNC_ON_METERED_NETWORK)
        preferences[APP_LANGUAGE] = settings.appLanguage
        preferences[DEVELOPER_MODE] = settings.developerMode
        preferences[APPEARANCE_MODE] = settings.appearanceMode
        preferences[INTERFACE_ANIMATIONS] = settings.interfaceAnimationsEnabled
        preferences[ACCENT_PALETTE] = settings.accentPalette
        preferences[SMOOTH_TRACK_TRANSITIONS] = settings.smoothTrackTransitions
        preferences[STREAM_QUALITY] = settings.streamQuality.name
        preferences[REPLAY_GAIN_MODE] = settings.playbackAudio.replayGainMode
        preferences[REPLAY_GAIN_PREAMP] = settings.playbackAudio.preampDb
        preferences[REPLAY_GAIN_PREVENT_CLIPPING] = settings.playbackAudio.preventClipping
        preferences[EQUALIZER_ENABLED] = settings.playbackAudio.equalizerEnabled
        preferences[EQUALIZER_BANDS] = settings.playbackAudio.equalizerBandsDb.joinToString(",")
        preferences[MINI_PLAYER_DISMISSED] = settings.miniPlayerDismissed
        settings.libraryRootTreeUri?.let { preferences[LIBRARY_ROOT_TREE_URI] = it }
                ?: preferences.remove(LIBRARY_ROOT_TREE_URI)
        preferences[WAVE_PREFETCH_MODE] = settings.wavePrefetchMode
        preferences[ONBOARDING_REVISION_KEY] = settings.onboardingRevision
        settings.onboardingRegistrationOrigin?.let { preferences[ONBOARDING_REGISTRATION_ORIGIN] = it }
            ?: preferences.remove(ONBOARDING_REGISTRATION_ORIGIN)
        settings.pendingPublicId?.let { preferences[PENDING_PUBLIC_ID] = it }
            ?: preferences.remove(PENDING_PUBLIC_ID)
        settings.currentProfileLogin()?.let {
            preferences[VERIFIED_PROFILE_LOGIN] = "${it.bindingKey}:${it.publicId}"
        } ?: preferences.remove(VERIFIED_PROFILE_LOGIN)
        preferences[ACCOUNT_SIGNED_OUT] = settings.accountSignedOut
        preferences[SIGNED_IN_DEVICE_KEYS] = settings.signedInDeviceKeys.entries.map { (scope, alias) -> "$scope|$alias" }.toSet()
        settings.portableAccountId?.let { preferences[PORTABLE_ACCOUNT_ID] = it }
            ?: preferences.remove(PORTABLE_ACCOUNT_ID)
        settings.portableAccountKeyThumbprint?.let { preferences[PORTABLE_ACCOUNT_KEY_THUMBPRINT] = it }
            ?: preferences.remove(PORTABLE_ACCOUNT_KEY_THUMBPRINT)
        settings.m5Binding?.let { binding ->
            preferences[M5_BINDING_COMMIT_ID] = binding.bindingCommitId
            preferences[M5_SERVER_INSTANCE_ID] = binding.serverInstanceId
            preferences[M5_IDENTITY_EPOCH] = binding.identityEpoch.toString()
            preferences[M5_IDENTITY_THUMBPRINT] = binding.identityThumbprintSha256
            preferences[M5_DEVICE_KEY_ALIAS] = binding.deviceKeyAlias
            preferences[M5_SESSION_ID] = binding.sessionId
            preferences[M5_SESSION_FAMILY_ID] = binding.sessionFamilyId
            preferences[M5_SESSION_GENERATION] = binding.sessionGeneration.toString()
        } ?: M5_KEYS.forEach(preferences::remove)
        settings.m5TrustEvidence?.let { evidence ->
            preferences[M5_IDENTITY_SPKI] = evidence.identityPublicKeySpkiB64
            evidence.serverLabelHint?.let { preferences[M5_SERVER_LABEL_HINT] = it }
                ?: preferences.remove(M5_SERVER_LABEL_HINT)
            evidence.capabilitySignedPayloadB64?.let { preferences[M5_CAPABILITY_PAYLOAD] = it }
                ?: preferences.remove(M5_CAPABILITY_PAYLOAD)
            evidence.capabilityPayloadSha256?.let { preferences[M5_CAPABILITY_HASH] = it }
                ?: preferences.remove(M5_CAPABILITY_HASH)
            evidence.capabilityRevisionHighWater?.let { preferences[M5_CAPABILITY_REVISION] = it.toString() }
                ?: preferences.remove(M5_CAPABILITY_REVISION)
            // Keep this block non-null even when the optional capability tuple is absent; otherwise
            // the outer Elvis would erase the identity evidence that was just persisted.
            Unit
        } ?: M5_TRUST_KEYS.forEach(preferences::remove)
        settings.m5LocalDataDecision?.let { preferences[M5_LOCAL_DATA_DECISION] = it }
            ?: preferences.remove(M5_LOCAL_DATA_DECISION)
        settings.m5PendingExchangeCheckpoint?.let { preferences[M5_PENDING_EXCHANGE] = it }
            ?: preferences.remove(M5_PENDING_EXCHANGE)
        settings.m5CancelledPairingGenerationId?.let { preferences[M5_CANCELLED_GENERATION] = it }
            ?: preferences.remove(M5_CANCELLED_GENERATION)
        settings.m5AdmissionCheckpoint?.let { preferences[M5_ADMISSION_CHECKPOINT] = it }
            ?: preferences.remove(M5_ADMISSION_CHECKPOINT)
        settings.accountRecoverySetup?.let { recovery ->
            preferences[RECOVERY_SETUP_SERVER_ID] = recovery.serverInstanceId
            preferences[RECOVERY_SETUP_ACCOUNT_ID] = recovery.accountId
            preferences[RECOVERY_SETUP_BINDING_COMMIT_ID] = recovery.bindingCommitId
            recovery.savedCodeGeneration?.let { preferences[RECOVERY_SETUP_SAVED_GENERATION] = it.toString() }
                ?: preferences.remove(RECOVERY_SETUP_SAVED_GENERATION)
            recovery.savedDocumentSha256?.let { preferences[RECOVERY_SETUP_SAVED_DOCUMENT_SHA256] = it }
                ?: preferences.remove(RECOVERY_SETUP_SAVED_DOCUMENT_SHA256)
            Unit
        } ?: RECOVERY_SETUP_KEYS.forEach(preferences::remove)
    }

    private fun toSettings(preferences: Preferences): NonSecretSettings {
        val legacyOrigin = preferences[LEGACY_SERVER_BASE_URL]
        val apiOrigin = preferences[API_SERVICE_BASE_URL] ?: legacyOrigin
        return NonSecretSettings(
        activeServerProfileId = preferences[ACTIVE_SERVER_PROFILE_ID]?.let(::ServerProfileId),
        activeUserId = preferences[ACTIVE_USER_ID]?.let(::UserId),
        deviceId = preferences[DEVICE_ID]?.let(::DeviceId),
        serverBaseUrl = apiOrigin,
        streamBaseUrl = preferences[STREAM_SERVICE_BASE_URL] ?: legacyOrigin ?: apiOrigin,
        downloadOnMeteredNetwork = preferences[DOWNLOAD_ON_METERED_NETWORK]
            ?: preferences[LEGACY_SYNC_ON_METERED_NETWORK] ?: false,
        appLanguage = preferences[APP_LANGUAGE] ?: DEFAULT_APP_LANGUAGE,
        developerMode = preferences[DEVELOPER_MODE] ?: false,
        appearanceMode = preferences[APPEARANCE_MODE] ?: "DARK",
        interfaceAnimationsEnabled = preferences[INTERFACE_ANIMATIONS] ?: true,
        accentPalette = preferences[ACCENT_PALETTE] ?: "CORAL",
        smoothTrackTransitions = preferences[SMOOTH_TRACK_TRANSITIONS] ?: false,
        streamQuality = StreamQuality.entries.firstOrNull { it.name == preferences[STREAM_QUALITY] }
            ?: StreamQuality.ORIGINAL,
        playbackAudio = PlaybackAudioSettings(
            replayGainMode = preferences[REPLAY_GAIN_MODE] ?: "OFF",
            preampDb = (preferences[REPLAY_GAIN_PREAMP] ?: 0).coerceIn(-12, 12),
            preventClipping = preferences[REPLAY_GAIN_PREVENT_CLIPPING] ?: true,
            equalizerEnabled = preferences[EQUALIZER_ENABLED] ?: false,
            equalizerBandsDb = preferences[EQUALIZER_BANDS]?.split(',')?.map { it.toIntOrNull() }
                ?.takeIf { it.size == 5 && it.all { band -> band != null && band in -12..12 } }
                ?.map { requireNotNull(it) } ?: List(5) { 0 },
        ),
        miniPlayerDismissed = preferences[MINI_PLAYER_DISMISSED] ?: false,
        libraryRootTreeUri = preferences[LIBRARY_ROOT_TREE_URI],
        wavePrefetchMode = preferences[WAVE_PREFETCH_MODE] ?: "NEXT",
        onboardingRevision = preferences[ONBOARDING_REVISION_KEY] ?: 0,
        onboardingRegistrationOrigin = preferences[ONBOARDING_REGISTRATION_ORIGIN],
        pendingPublicId = preferences[PENDING_PUBLIC_ID],
        verifiedProfileLogin = preferences[VERIFIED_PROFILE_LOGIN]?.let {
            VerifiedProfileLogin(it.substringAfter(':'), it.substringBefore(':'))
        },
        portableAccountId = preferences[PORTABLE_ACCOUNT_ID],
        accountSignedOut = preferences[ACCOUNT_SIGNED_OUT] ?: false,
        portableAccountKeyThumbprint = preferences[PORTABLE_ACCOUNT_KEY_THUMBPRINT],
        m5Binding = m5Binding(preferences),
        m5TrustEvidence = m5TrustEvidence(preferences),
        m5LocalDataDecision = preferences[M5_LOCAL_DATA_DECISION],
        m5PendingExchangeCheckpoint = preferences[M5_PENDING_EXCHANGE],
        m5CancelledPairingGenerationId = preferences[M5_CANCELLED_GENERATION],
        m5AdmissionCheckpoint = preferences[M5_ADMISSION_CHECKPOINT],
        accountRecoverySetup = accountRecoverySetup(preferences),
        signedInDeviceKeys = preferences[SIGNED_IN_DEVICE_KEYS].orEmpty().associate { it.substringBefore('|') to it.substringAfter('|') },
        )
    }

    private fun m5Binding(preferences: Preferences): M5BindingCheckpoint? {
        val values = listOf(M5_BINDING_COMMIT_ID, M5_SERVER_INSTANCE_ID, M5_IDENTITY_EPOCH, M5_IDENTITY_THUMBPRINT, M5_DEVICE_KEY_ALIAS, M5_SESSION_ID, M5_SESSION_FAMILY_ID, M5_SESSION_GENERATION)
        if (values.all { preferences[it] == null }) return null
        require(values.all { preferences[it] != null }) { "M5 binding checkpoint is incomplete." }
        return M5BindingCheckpoint(
            preferences[M5_BINDING_COMMIT_ID]!!, preferences[M5_SERVER_INSTANCE_ID]!!,
            preferences[M5_IDENTITY_EPOCH]!!.toLong(), preferences[M5_IDENTITY_THUMBPRINT]!!,
            preferences[M5_DEVICE_KEY_ALIAS]!!, preferences[M5_SESSION_ID]!!,
            preferences[M5_SESSION_FAMILY_ID]!!, preferences[M5_SESSION_GENERATION]!!.toLong(),
        )
    }

    private fun accountRecoverySetup(preferences: Preferences): AccountRecoverySetupCheckpoint? {
        if (RECOVERY_SETUP_KEYS.all { preferences[it] == null }) return null
        val required = listOf(RECOVERY_SETUP_SERVER_ID, RECOVERY_SETUP_ACCOUNT_ID, RECOVERY_SETUP_BINDING_COMMIT_ID)
        require(required.all { preferences[it] != null }) { "Account recovery setup checkpoint is incomplete." }
        return AccountRecoverySetupCheckpoint(
            preferences[RECOVERY_SETUP_SERVER_ID]!!,
            preferences[RECOVERY_SETUP_ACCOUNT_ID]!!,
            preferences[RECOVERY_SETUP_BINDING_COMMIT_ID]!!,
            preferences[RECOVERY_SETUP_SAVED_GENERATION]?.toLong(),
            preferences[RECOVERY_SETUP_SAVED_DOCUMENT_SHA256],
        )
    }

    private fun m5TrustEvidence(preferences: Preferences): M5TrustEvidence? {
        val spki = preferences[M5_IDENTITY_SPKI] ?: return null
        val capability = listOf(M5_CAPABILITY_PAYLOAD, M5_CAPABILITY_HASH, M5_CAPABILITY_REVISION)
        require(capability.all { preferences[it] == null } || capability.all { preferences[it] != null }) {
            "M5 capability evidence is incomplete."
        }
        return M5TrustEvidence(
            spki,
            preferences[M5_SERVER_LABEL_HINT],
            preferences[M5_CAPABILITY_PAYLOAD],
            preferences[M5_CAPABILITY_HASH],
            preferences[M5_CAPABILITY_REVISION]?.toLong(),
        )
    }

    private fun validate(settings: NonSecretSettings) {
        require((settings.portableAccountId == null) == (settings.portableAccountKeyThumbprint == null))
        settings.portableAccountId?.let { app.autplay.application.profilepairing.requireCanonicalUuid(it) }
        settings.portableAccountKeyThumbprint?.let { require(Regex("^[0-9a-f]{64}$").matches(it)) }
        require(settings.pendingPublicId == null || Regex("^[a-z0-9_]{3,24}$").matches(settings.pendingPublicId)) {
            "PUBLIC_ID_INVALID"
        }
        val bindingParts = listOf(
            settings.activeServerProfileId,
            settings.activeUserId,
            settings.deviceId,
        )
        require(bindingParts.all { it == null } || bindingParts.all { it != null }) {
            "Server profile, authenticated user, and device binding must be stored together."
        }
        settings.m5Binding?.let {
            require(bindingParts.all { part -> part != null }) { "M5 binding requires an active profile, account, and device." }
        }
        if (settings.m5TrustEvidence != null) {
            require(settings.m5Binding != null || settings.m5PendingExchangeCheckpoint != null) {
                "M5 trust evidence requires an active binding or pending exchange."
            }
        }
        require(settings.m5LocalDataDecision == null || settings.m5LocalDataDecision in setOf("KEEP_LOCAL", "REVIEW_SELECTED"))
        if (settings.m5LocalDataDecision != null) require(settings.m5Binding != null)
        require(settings.m5PendingExchangeCheckpoint == null || settings.m5PendingExchangeCheckpoint.length <= 4096)
        require(settings.m5AdmissionCheckpoint == null || settings.m5AdmissionCheckpoint.length <= 1024)
        require(
            settings.m5CancelledPairingGenerationId == null ||
                runCatching {
                    java.util.UUID.fromString(settings.m5CancelledPairingGenerationId).toString() ==
                        settings.m5CancelledPairingGenerationId
                }.getOrDefault(false),
        )
        settings.libraryRootTreeUri?.let { treeUri ->
            val parsed = runCatching { URI(treeUri) }.getOrNull()
            require(parsed != null && parsed.scheme == "content" && parsed.authority != null) {
                "Library root must be a scoped Android content tree URI."
            }
        }
        require(settings.streamBaseUrl == null || settings.serverBaseUrl != null) {
            "A stream service origin requires an API service origin."
        }
        settings.serverBaseUrl?.let { validateServiceOrigin(it, "API") }
        settings.streamBaseUrl?.let { validateServiceOrigin(it, "stream") }
        settings.onboardingRegistrationOrigin?.let {
            require(settings.portableAccountId != null && settings.pendingPublicId != null)
            validateServiceOrigin(it, "registration")
        }
    }

    private fun validateServiceOrigin(value: String, label: String) {
        require(runCatching { OriginNormalizer.normalize(value, allowUnsafeDevelopmentHttp = true) }.isSuccess) {
            "$label service origin must be HTTPS or private-development HTTP without credentials, path, query, or fragment."
        }
    }

    private companion object {
        val ONBOARDING_REGISTRATION_ORIGIN = stringPreferencesKey("onboarding_registration_origin")
        val PENDING_PUBLIC_ID = stringPreferencesKey("pending_public_id")
        val VERIFIED_PROFILE_LOGIN = stringPreferencesKey("verified_profile_login")
        val ACCOUNT_SIGNED_OUT = booleanPreferencesKey("account_signed_out")
        val SIGNED_IN_DEVICE_KEYS = stringSetPreferencesKey("signed_in_device_keys")
        val PORTABLE_ACCOUNT_ID = stringPreferencesKey("portable_account_id")
        val PORTABLE_ACCOUNT_KEY_THUMBPRINT = stringPreferencesKey("portable_account_key_thumbprint")
        val ACTIVE_SERVER_PROFILE_ID = stringPreferencesKey("active_server_profile_id")
        val ACTIVE_USER_ID = stringPreferencesKey("active_user_id")
        val DEVICE_ID = stringPreferencesKey("device_id")
        val LEGACY_SERVER_BASE_URL = stringPreferencesKey("server_base_url")
        val API_SERVICE_BASE_URL = stringPreferencesKey("api_service_base_url")
        val STREAM_SERVICE_BASE_URL = stringPreferencesKey("stream_service_base_url")
        val DOWNLOAD_ON_METERED_NETWORK = booleanPreferencesKey("download_on_metered_network")
        val LEGACY_SYNC_ON_METERED_NETWORK = booleanPreferencesKey("sync_on_metered_network")
        val APP_LANGUAGE = stringPreferencesKey("app_language")
        val DEVELOPER_MODE = booleanPreferencesKey("developer_mode")
        val APPEARANCE_MODE = stringPreferencesKey("appearance_mode")
        val INTERFACE_ANIMATIONS = booleanPreferencesKey("interface_animations_enabled")
        val ACCENT_PALETTE = stringPreferencesKey("accent_palette")
        val SMOOTH_TRACK_TRANSITIONS = booleanPreferencesKey("smooth_track_transitions")
        val STREAM_QUALITY = stringPreferencesKey("stream_quality")
        val REPLAY_GAIN_MODE = stringPreferencesKey("replay_gain_mode")
        val REPLAY_GAIN_PREAMP = intPreferencesKey("replay_gain_preamp_db")
        val REPLAY_GAIN_PREVENT_CLIPPING = booleanPreferencesKey("replay_gain_prevent_clipping")
        val EQUALIZER_ENABLED = booleanPreferencesKey("equalizer_enabled")
        val EQUALIZER_BANDS = stringPreferencesKey("equalizer_bands_db")
        val MINI_PLAYER_DISMISSED = booleanPreferencesKey("mini_player_dismissed")
        val LIBRARY_ROOT_TREE_URI = stringPreferencesKey("library_root_tree_uri")
        val WAVE_PREFETCH_MODE = stringPreferencesKey("wave_prefetch_mode")
        val M5_BINDING_COMMIT_ID = stringPreferencesKey("m5_binding_commit_id")
        val M5_SERVER_INSTANCE_ID = stringPreferencesKey("m5_server_instance_id")
        val M5_IDENTITY_EPOCH = stringPreferencesKey("m5_identity_epoch")
        val M5_IDENTITY_THUMBPRINT = stringPreferencesKey("m5_identity_thumbprint_sha256")
        val M5_DEVICE_KEY_ALIAS = stringPreferencesKey("m5_device_key_alias")
        val M5_SESSION_ID = stringPreferencesKey("m5_session_id")
        val M5_SESSION_FAMILY_ID = stringPreferencesKey("m5_session_family_id")
        val M5_SESSION_GENERATION = stringPreferencesKey("m5_session_generation")
        val M5_IDENTITY_SPKI = stringPreferencesKey("m5_identity_spki_b64")
        val M5_SERVER_LABEL_HINT = stringPreferencesKey("m5_server_label_hint")
        val M5_CAPABILITY_PAYLOAD = stringPreferencesKey("m5_capability_payload_b64")
        val M5_CAPABILITY_HASH = stringPreferencesKey("m5_capability_payload_sha256")
        val M5_CAPABILITY_REVISION = stringPreferencesKey("m5_capability_revision_high_water")
        val M5_LOCAL_DATA_DECISION = stringPreferencesKey("m5_local_data_decision")
        val M5_PENDING_EXCHANGE = stringPreferencesKey("m5_pending_exchange_checkpoint")
        val M5_CANCELLED_GENERATION = stringPreferencesKey("m5_cancelled_pairing_generation_id")
        val M5_ADMISSION_CHECKPOINT = stringPreferencesKey("m5_admission_checkpoint_redacted")
        val RECOVERY_SETUP_SERVER_ID = stringPreferencesKey("account_recovery_setup_server_id")
        val RECOVERY_SETUP_ACCOUNT_ID = stringPreferencesKey("account_recovery_setup_account_id")
        val RECOVERY_SETUP_BINDING_COMMIT_ID = stringPreferencesKey("account_recovery_setup_binding_commit_id")
        val RECOVERY_SETUP_SAVED_GENERATION = stringPreferencesKey("account_recovery_setup_saved_generation")
        val RECOVERY_SETUP_SAVED_DOCUMENT_SHA256 = stringPreferencesKey("account_recovery_setup_saved_document_sha256")
        val RECOVERY_SETUP_KEYS = listOf(RECOVERY_SETUP_SERVER_ID, RECOVERY_SETUP_ACCOUNT_ID, RECOVERY_SETUP_BINDING_COMMIT_ID, RECOVERY_SETUP_SAVED_GENERATION, RECOVERY_SETUP_SAVED_DOCUMENT_SHA256)
        val M5_KEYS = listOf(M5_BINDING_COMMIT_ID, M5_SERVER_INSTANCE_ID, M5_IDENTITY_EPOCH, M5_IDENTITY_THUMBPRINT, M5_DEVICE_KEY_ALIAS, M5_SESSION_ID, M5_SESSION_FAMILY_ID, M5_SESSION_GENERATION)
        val M5_TRUST_KEYS = listOf(M5_IDENTITY_SPKI, M5_SERVER_LABEL_HINT, M5_CAPABILITY_PAYLOAD, M5_CAPABILITY_HASH, M5_CAPABILITY_REVISION)
    }
}
