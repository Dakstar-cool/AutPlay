package app.autplay.application.sync

import app.autplay.data.local.withDatabaseTimeoutOrNull
import androidx.room3.withWriteTransaction
import app.autplay.application.search.refreshTrackSearch
import app.autplay.application.library.projectMetadata
import app.autplay.application.recommendation.WaveActivitySignal
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.AppliedServerEventEntity
import app.autplay.data.local.entity.ArtistCreditProjectionEntity
import app.autplay.data.local.entity.ArtistCreditNameProjectionEntity
import app.autplay.data.local.entity.ArtistProjectionEntity
import app.autplay.data.local.entity.CatalogArtistCreditLinkEntity
import app.autplay.data.local.entity.CatalogArtistCreditLinkOwnerEntity
import app.autplay.data.local.entity.DeferredServerEventEntity
import app.autplay.data.local.entity.OfflineJournalEventEntity
import app.autplay.data.local.entity.RecommendationInteractionFactEntity
import app.autplay.data.local.entity.SyncConflictEntity
import app.autplay.data.local.entity.SyncCursorEntity
import app.autplay.data.local.entity.SyncRuntimeStatusEntity
import app.autplay.data.security.BindingAuthorityWriteGate
import app.autplay.data.security.SessionRequiredException
import app.autplay.data.security.SessionRotationUnavailable
import app.autplay.data.local.entity.SyncBootstrapStateEntity
import app.autplay.data.local.entity.TombstoneEntity
import app.autplay.data.local.entity.AggregateRedirectEntity
import app.autplay.domain.LocalId
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.math.min
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.JsonPrimitive

enum class SyncWorkState { IDLE, QUEUED, RUNNING, RETRY, FAILED }

/** Bounded, payload-free state rendered by the Sync Status surface. */
data class SyncStatus(
    val pending: Int,
    val deadLetters: Int,
    val conflicts: Int,
    val lastSuccessAtMs: Long?,
    val bootstrapState: String,
    val lastErrorCode: String? = null,
    val lastAttemptAtMs: Long? = null,
    val work: SyncWorkState = SyncWorkState.IDLE,
    val accountWork: SyncWorkState = SyncWorkState.IDLE,
    val networkAvailable: Boolean = true,
    val enqueueFailed: Boolean = false,
) {
    val sessionRequired: Boolean get() = lastErrorCode == "SESSION_REQUIRED" ||
        lastErrorCode == "DEVICE_REVOKED" || lastErrorCode == "SYNC_HTTP_401"
    val accessDenied: Boolean get() = lastErrorCode == "SYNC_HTTP_403"
    val trustError: Boolean get() = lastErrorCode == "SYNC_TRUST_ERROR"
    val journalMismatch: Boolean get() = lastErrorCode.requiresJournalReview()
    val timedOut: Boolean get() = lastErrorCode == "NETWORK_TIMEOUT" || lastErrorCode == "SYNC_HTTP_408"
    val serverUnavailable: Boolean get() = lastErrorCode.indicatesOutage()
}

internal fun String?.requiresJournalReview() = this == "DEVICE_RESET_REQUIRED" || this == "JOURNAL_RESET_REQUIRED"

private fun String?.indicatesOutage() = this == "NETWORK_UNAVAILABLE" || this == "SERVER_NOT_RESPONDING" ||
    this == "SYNC_HTTP_502" || this == "SYNC_HTTP_503" || this == "SYNC_HTTP_504"

// A single long request may be a slow first sync. Repeated interruptions are evidence
// of an outage even if Android still reports Wi-Fi and the saved session is valid.
private fun String?.interruptedExchange() =
    this == "NETWORK_TIMEOUT" || this == "NETWORK_INTERRUPTED" || this == "SYNC_HTTP_408"

internal fun syncAttemptError(previous: String?, current: String?): String? =
    if (current.interruptedExchange() && (previous.interruptedExchange() || previous.indicatesOutage()))
        "SERVER_NOT_RESPONDING" else current

/** A dropped socket or a deadline says nothing about the validity of the session. */
internal fun syncNetworkErrorCode(error: IOException): String = when {
    error is SessionRotationUnavailable -> "SYNC_HTTP_${error.status}"
    error is InterruptedIOException || error.cause is InterruptedIOException -> "NETWORK_TIMEOUT"
    error is SSLPeerUnverifiedException || error is SSLHandshakeException -> "SYNC_TRUST_ERROR"
    error is UnknownHostException || error is ConnectException || error is NoRouteToHostException ->
        "NETWORK_UNAVAILABLE"
    else -> "NETWORK_INTERRUPTED"
}

/** Transport values deliberately retain unknown event strings for safe deferred persistence. */
data class SyncAck(val eventId: String, val outcome: String, val errorCode: String? = null, val retryAfterMs: Long? = null, val retryable: Boolean = false, val originalOutcome: String? = null, val aggregateType: String? = null, val aggregateLocalId: String? = null, val aggregateServerId: String? = null, val serverRowVersion: Long? = null, val redirectAliasServerId: String? = null, val redirectCanonicalServerId: String? = null, val conflictServerSnapshot: String? = null)
data class RemoteEvent(val eventId: String, val sequence: Long, val eventType: String, val schemaVersion: Int, val payloadJson: String, val aggregateType: String = "UNKNOWN", val aggregateServerId: String? = null, val serverRowVersion: Long? = null, val operation: String = "UPSERT", val tombstoneId: String? = null, val retainUntilMs: Long? = null, val redirectServerId: String? = null, val publishedAtMs: Long? = null)
data class PullPage(val nextCursor: String, val hasMore: Boolean, val events: List<RemoteEvent>, val personalLibraryVersion: Int = 0)
data class BootstrapPage(val snapshotId: String, val nextPageToken: String?, val snapshotCursor: String?, val hasMore: Boolean, val events: List<RemoteEvent>, val personalLibraryVersion: Int = 0)

enum class SyncRunOutcome { COMPLETE, CONTINUE, RETRY, SUPERSEDED }

/** The port makes process-death and timeout behavior testable without a real network. */
interface SyncTransport {
    /** Local settings only. Also called under BindingAuthorityWriteGate before publishing an outcome. */
    suspend fun checkCurrentBinding() = Unit
    suspend fun bind(binding: ClientEventBinding)
    suspend fun push(binding: ClientEventBinding, events: List<OfflineJournalEventEntity>): List<SyncAck>
    suspend fun pull(binding: ClientEventBinding, cursor: String?): PullPage
    suspend fun bootstrap(binding: ClientEventBinding, snapshotId: String?, pageToken: String?, pendingCount: Int): BootstrapPage
}
/** A 410/invalid opaque cursor asks for a snapshot; journal rows are intentionally untouched. */
class InvalidCursorException : IllegalStateException("CURSOR_INVALID")
class InvalidBootstrapSnapshotException : IllegalStateException("BOOTSTRAP_SNAPSHOT_INVALID")

internal const val PULL_BATCH_LIMIT = 500

/**
 * P09 local coordinator. Leasing and every cursor advance are Room transactions; network calls are
 * deliberately outside them so a process death can only replay immutable event IDs.
 */
class SyncCoordinator(
    private val database: AutPlayDatabase,
    private val transport: SyncTransport,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val token: () -> String = { UUID.randomUUID().toString() },
    private val recoverMusicReset: (suspend (ClientEventBinding) -> ClientEventBinding)? = null,
    private val afterSync: (ClientEventBinding) -> Unit = {},
    private val monotonicNanos: () -> Long = System::nanoTime,
) {
    suspend fun run(binding: ClientEventBinding): Boolean = runForWorker(binding) == SyncRunOutcome.COMPLETE

    suspend fun runForWorker(initialBinding: ClientEventBinding): SyncRunOutcome {
        val startedNanos = monotonicNanos()
        val initialCursor = requireCursor(initialBinding)
        check(database.journalDao().lineageById(initialCursor.journalLineageId)?.userId == initialBinding.userId.value) {
            "SYNC_PROFILE_NOT_ACTIVE"
        }
        val profile = initialBinding.serverProfileId.value
        val key = database to profile
        val attempt = Any()
        val attemptStartedAt = BindingAuthorityWriteGate.serialized {
            transport.checkCurrentBinding()
            val started = nowMs()
            latestAttempts[key] = attempt
            started
        }
        var lineage = initialCursor.journalLineageId
        fun checkLatest() = check(latestAttempts[key] === attempt) { "SYNC_ATTEMPT_SUPERSEDED" }

        suspend fun recordAttempt(error: String? = null, completed: Boolean = false): Boolean =
            BindingAuthorityWriteGate.serialized {
                if (latestAttempts[key] !== attempt) return@serialized false
                transport.checkCurrentBinding()
                database.withWriteTransaction {
                    val dao = database.syncDao()
                    val cursor = dao.cursor(profile)
                    if (cursor == null || cursor.journalLineageId != lineage) return@withWriteTransaction false
                    val previous = dao.runtimeStatus(profile)
                    val successAt = if (completed) nowMs() else previous?.lastSuccessAtMs
                    if (completed) dao.upsertCursor(cursor.copy(lastSyncAtMs = successAt))
                    dao.upsertRuntimeStatus(SyncRuntimeStatusEntity(
                        profile, syncAttemptError(previous?.lastErrorCode, error), attemptStartedAt, successAt,
                    ))
                    true
                }
            }

        var unresolvedJournal: String? = null
        try {
            unresolvedJournal = database.syncDao().runtimeStatus(profile)?.lastErrorCode?.takeIf { it.requiresJournalReview() }
            val binding = try {
                transport.bind(initialBinding)
                initialBinding
            } catch (reset: MusicResetRequiredException) {
                checkLatest()
                // Checking a rejected journal is not permission to replace it.
                if (unresolvedJournal != null) throw reset
                val recovery = recoverMusicReset ?: throw reset
                recovery(initialBinding).also { transport.bind(it) }
            }
            checkLatest()
            val cursor = requireCursor(binding)
            lineage = cursor.journalLineageId
            // The server has now accepted the existing epoch for this exact device.
            // Bootstrap the read projection without reassigning or deleting local intents.
            if (unresolvedJournal != null) {
                checkLatest()
                resetSnapshot(cursor)
                unresolvedJournal = null
            }
            database.withWriteTransaction {
                requireCurrentJournal(cursor)
                database.journalDao().recoverUnboundJournal(cursor.journalLineageId)
            }
            var pushed: Int
            var pushBatches = 0
            do {
                checkLatest()
                pushed = push(binding, cursor)
                pushBatches++
            } while (pushed == PUSH_BATCH_LIMIT && pushBatches < MAX_PUSH_DRAIN_BATCHES)
            var hasMore: Boolean
            var pages = 0
            do {
                checkLatest()
                val refreshed = requireCursor(binding)
                val outcome = if (refreshed.bootstrapState != "READY") bootstrap(binding, refreshed, ::checkLatest)
                    else pull(binding, refreshed, ::checkLatest)
                if (outcome.retryReason != null) {
                    if (!recordAttempt(outcome.retryReason)) return SyncRunOutcome.SUPERSEDED
                    return SyncRunOutcome.RETRY
                }
                hasMore = outcome.hasMore
                pages++
                // A large snapshot can take minutes per page. Yield at a committed
                // page boundary so a slow pass cannot keep occupying one worker.
            } while (hasMore && pages < MAX_DRAIN_PAGES && monotonicNanos() - startedNanos < PAGE_BUDGET_NANOS)
            if (hasMore) {
                // A healthy bounded page drain must not enter WorkManager's exponential retry.
                if (!recordAttempt()) return SyncRunOutcome.SUPERSEDED
                return SyncRunOutcome.CONTINUE
            }
            compact(binding)
            // A replaced worker may still be releasing its lease. Keep a durable retry
            // until both pending intents and in-flight leases have drained.
            val pending = database.journalDao().observePendingCount(cursor.journalLineageId).first() > 0
            if (pending) {
                if (!recordAttempt("PUSH_DRAIN_PENDING")) return SyncRunOutcome.SUPERSEDED
                return SyncRunOutcome.RETRY
            }
            if (!recordAttempt(completed = true)) return SyncRunOutcome.SUPERSEDED
            afterSync(binding)
            return SyncRunOutcome.COMPLETE
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (latestAttempts[key] !== attempt) return SyncRunOutcome.SUPERSEDED
            if (error.message == "SYNC_PROFILE_NOT_ACTIVE") throw error
            // Until this device's original epoch has been accepted, the durable
            // review requirement takes precedence over a failed probe (e.g. 503).
            // Losing it would admit an automatic bind on the next local edit.
            if (unresolvedJournal != null) {
                if (!recordAttempt(unresolvedJournal)) return SyncRunOutcome.SUPERSEDED
                throw IllegalStateException(unresolvedJournal, error)
            }
            val code = when (error) {
                is IOException -> syncNetworkErrorCode(error)
                is IllegalStateException -> error.message?.takeIf(STABLE_ERROR::matches)
                else -> null
            }
            if (!recordAttempt(code ?: "SYNC_ERROR")) return SyncRunOutcome.SUPERSEDED
            throw error
        } finally {
            latestAttempts.remove(key, attempt)
        }
    }

    private suspend fun push(binding: ClientEventBinding, cursor: SyncCursorEntity): Int {
        val journal = database.journalDao()
        val now = nowMs()
        database.withWriteTransaction { journal.recoverExpiredLeases(cursor.journalLineageId, now) }
        val candidates = database.withWriteTransaction { journal.nextPending(cursor.journalLineageId, now, PUSH_BATCH_LIMIT) }
        if (candidates.isEmpty()) return 0
        val lease = token()
        return try {
            pushLeased(binding, cursor, candidates, lease, now)
        } catch (error: CancellationException) {
            // Covers cancellation after the lease commit and during ACK application too.
            // ACKED rows are excluded by the lease predicate; a lost ACK is safe to replay.
            withContext(NonCancellable) {
                withDatabaseTimeoutOrNull(5_000) {
                    database.withWriteTransaction { journal.releaseCancelledLease(cursor.journalLineageId, lease) }
                }
            }
            throw error
        }
    }

    private suspend fun pushLeased(
        binding: ClientEventBinding,
        cursor: SyncCursorEntity,
        candidates: List<OfflineJournalEventEntity>,
        lease: String,
        now: Long,
    ): Int {
        val journal = database.journalDao()
        val leased = database.withWriteTransaction {
            candidates.takeWhile { journal.lease(cursor.journalLineageId, it.eventId, lease, now + LEASE_MS) == 1 }
        }
        if (leased.isEmpty()) return 0
        val response = try { transport.push(binding, leased) } catch (error: CancellationException) {
            throw error
        } catch (error: SessionRequiredException) {
            database.withWriteTransaction {
                leased.forEach { journal.releaseForSession(cursor.journalLineageId, it.eventId, lease) }
            }
            throw error
        } catch (error: Exception) {
            database.withWriteTransaction {
                val http = (error as? IllegalStateException)?.message?.substringAfter("SYNC_HTTP_", "")?.toIntOrNull()
                // A failed request is not a rejection of individual events. WorkManager
                // owns the delay. Preserve the journal retry budget and original identities.
                if (error is IOException || http == 408 || http == 429 || http in 500..599 ||
                    error is IllegalStateException && error.message.requiresJournalReview() ||
                    error is IllegalStateException &&
                    error.message in setOf("SYNC_PROFILE_NOT_ACTIVE", "SYNC_NETWORK_POLICY_BLOCKED", "SYNC_HTTP_403")) {
                    journal.releaseCancelledLease(cursor.journalLineageId, lease)
                } else {
                    leased.forEach { retry(cursor, it, lease, "NETWORK_UNAVAILABLE", null) }
                }
            }
            throw error
        }
        val acknowledgements = response.associateBy { it.eventId }
        if (response.any { it.errorCode == "JOURNAL_RESET_REQUIRED" }) {
            database.withWriteTransaction {
                journal.releaseCancelledLease(cursor.journalLineageId, lease)
            }
            throw IllegalStateException("JOURNAL_RESET_REQUIRED")
        }
        database.withWriteTransaction {
            requireCurrentJournal(cursor)
            leased.forEach { event ->
                val ack = acknowledgements[event.eventId]
                val outcome = ack?.let { if (it.outcome == "DUPLICATE") it.originalOutcome ?: "REJECTED" else it.outcome }
                if (ack == null) retry(cursor, event, lease, "PARTIAL_ACK", null)
                else if (!ackPreflight(binding, event, ack, outcome)) retry(cursor, event, lease, "ACK_PROTOCOL_INVALID", null)
                else when (outcome) {
                    "APPLIED", "DUPLICATE" -> {
                        applyAckProjection(binding, event, ack)
                        journal.acknowledge(cursor.journalLineageId, event.eventId, lease, nowMs())
                        database.syncDao().advanceAck(binding.serverProfileId.value, cursor.journalLineageId, event.deviceSequence, nowMs())
                    }
                    "CONFLICT" -> {
                        // A conflict is recoverable user intent, not a dead letter and never retried blindly.
                        journal.finishAttempt(cursor.journalLineageId, event.eventId, lease, "CONFLICT", null, ack.errorCode ?: "POLICY_REVIEW")
                        val profile = binding.serverProfileId.value
                        val recordedOrder = event.eventType == "PLAYLIST_ENTRY_MOVED" && ack.aggregateServerId != null &&
                            storePlaylistOrderConflict(profile, event.aggregateLocalId, ack.aggregateServerId,
                                RemotePlaylistPosition.decode(ack.conflictServerSnapshot), event.eventId, null)
                        if (!recordedOrder) {
                            database.syncDao().upsertConflict(SyncConflictEntity(conflictId(profile, event.eventId),
                                profile, event.aggregateType, event.aggregateLocalId, event.eventId, null,
                                ack.errorCode ?: "POLICY_REVIEW", null, null, "OPEN", null, nowMs(), null))
                        }
                    }
                    "REJECTED" -> if (!ack.retryable) {
                        journal.finishAttempt(cursor.journalLineageId, event.eventId, lease, "DEAD_LETTER", null, ack.errorCode)
                    } else retry(cursor, event, lease, ack.errorCode ?: "REJECTED", ack.retryAfterMs)
                    else -> retry(cursor, event, lease, "UNKNOWN_ACK_OUTCOME", null)
                }
            }
        }
        return leased.size
    }

    private suspend fun pull(binding: ClientEventBinding, cursor: SyncCursorEntity, checkLatest: () -> Unit): DrainOutcome {
        val page = try {
            transport.pull(binding, cursor.opaqueCursor)
        } catch (_: InvalidCursorException) {
            checkLatest()
            resetSnapshot(cursor)
            return DrainOutcome(false, "SNAPSHOT_RESTART_PENDING")
        }
        checkLatest()
        if (minOf(2, page.personalLibraryVersion) > cursor.personalLibraryVersion) {
            resetSnapshot(cursor)
            return DrainOutcome(true)
        }
        check(!page.hasMore || page.nextCursor.isNotBlank() && page.nextCursor != cursor.opaqueCursor) {
            "SYNC_PAGE_STALLED"
        }
        return DrainOutcome(page.hasMore, applyPage(binding, cursor, page))
    }

    private suspend fun resetSnapshot(cursor: SyncCursorEntity) {
        database.withWriteTransaction {
            requireCurrentJournal(cursor)
            database.syncDao().upsertCursor(cursor.copy(bootstrapState = "RESET_REQUIRED", updatedAtMs = nowMs()))
            database.syncDao().upsertBootstrapState(SyncBootstrapStateEntity(
                cursor.serverProfileId, null, null, null, "RESET_REQUIRED", nowMs(),
            ))
        }
    }

    private suspend fun bootstrap(binding: ClientEventBinding, cursor: SyncCursorEntity, checkLatest: () -> Unit): DrainOutcome {
        val pending = database.journalDao().nextPending(cursor.journalLineageId, Long.MAX_VALUE, PUSH_BATCH_LIMIT).size
        val bootstrap = database.syncDao().bootstrapState(binding.serverProfileId.value)
        val page = try {
            transport.bootstrap(binding, bootstrap?.snapshotId, bootstrap?.pageToken, pending)
        } catch (error: InvalidBootstrapSnapshotException) {
            checkLatest()
            // The server expires materialized snapshots. Keep already applied projections and
            // local Journal facts, but restart this incomplete snapshot from a fresh first page.
            if (bootstrap?.snapshotId == null) throw error
            database.withWriteTransaction {
                requireCurrentJournal(cursor)
                database.syncDao().upsertBootstrapState(SyncBootstrapStateEntity(
                    binding.serverProfileId.value, null, null, null, "RESET_REQUIRED", nowMs(),
                ))
                database.syncDao().upsertCursor(cursor.copy(
                    bootstrapSnapshotId = null, bootstrapState = "RESET_REQUIRED", updatedAtMs = nowMs(),
                ))
            }
            return DrainOutcome(false, "SNAPSHOT_RESTART_PENDING")
        }
        checkLatest()
        check(!page.hasMore || !page.nextPageToken.isNullOrBlank() && page.nextPageToken != bootstrap?.pageToken) {
            "SYNC_PAGE_STALLED"
        }
        if (page.events.any { !isProjectionSupported(it) }) {
            database.withWriteTransaction {
                requireCurrentJournal(cursor)
                page.events.filterNot(::isProjectionSupported).forEach { event -> database.syncDao().defer(DeferredServerEventEntity(binding.serverProfileId.value, event.eventId, event.sequence, event.eventType, event.schemaVersion, event.payloadJson, nowMs(), "UPGRADE_REQUIRED")) }
            }
            return DrainOutcome(false, "UPGRADE_REQUIRED")
        }
        val applied = database.withWriteTransaction {
            requireCurrentJournal(cursor)
            if (awaitsCreateAck(cursor, page.events)) return@withWriteTransaction false
            applyEvents(binding, page.events)
            database.syncDao().upsertBootstrapState(SyncBootstrapStateEntity(
                binding.serverProfileId.value, page.snapshotId, page.nextPageToken, page.snapshotCursor,
                if (page.hasMore) "BOOTSTRAPPING" else "READY", nowMs(),
            ))
            database.syncDao().upsertCursor(cursor.copy(
                personalLibraryVersion = if (page.hasMore) cursor.personalLibraryVersion else minOf(2, page.personalLibraryVersion),
                // Incremental cursor is untouched until the final snapshot cutover.
                opaqueCursor = if (page.hasMore) cursor.opaqueCursor else page.snapshotCursor,
                bootstrapSnapshotId = page.snapshotId,
                bootstrapState = if (page.hasMore) "BOOTSTRAPPING" else "READY",
                updatedAtMs = nowMs(),
            ))
            true
        }
        // Drain events committed after the snapshot high-water before declaring sync complete.
        return DrainOutcome(
            hasMore = applied && (page.hasMore || page.personalLibraryVersion >= 2),
            retryReason = if (applied) null else "PUSH_DRAIN_PENDING",
        )
    }

    private suspend fun applyPage(binding: ClientEventBinding, cursor: SyncCursorEntity, page: PullPage): String? {
        val unsupported = page.events.filterNot(::isProjectionSupported)
        if (unsupported.isNotEmpty()) {
            // Preserve evidence but fail closed: cursor must not skip a page this client cannot apply.
            database.withWriteTransaction {
                requireCurrentJournal(cursor)
                unsupported.forEach { event ->
                    database.syncDao().defer(DeferredServerEventEntity(binding.serverProfileId.value, event.eventId, event.sequence, event.eventType, event.schemaVersion, event.payloadJson, nowMs(), "UNKNOWN_EVENT_VERSION"))
                }
            }
            return "UPGRADE_REQUIRED"
        }
        return database.withWriteTransaction {
            requireCurrentJournal(cursor)
            if (awaitsCreateAck(cursor, page.events)) return@withWriteTransaction "PUSH_DRAIN_PENDING"
            applyEvents(binding, page.events)
            database.syncDao().upsertCursor(cursor.copy(
                opaqueCursor = page.nextCursor,
                lastPulledServerSequence = maxOf(cursor.lastPulledServerSequence, page.events.maxOfOrNull { it.sequence } ?: cursor.lastPulledServerSequence),
                updatedAtMs = nowMs(),
            ))
            null
        }
    }

    // A push may have committed while its ACK is still in flight. Only defer a page that
    // would adopt that same aggregate (or its parent) under a second local identity.
    private suspend fun awaitsCreateAck(cursor: SyncCursorEntity, events: List<RemoteEvent>): Boolean {
        val ids = buildSet {
            events.forEach { event ->
                event.aggregateServerId?.let(::add)
                if (event.aggregateType == "PLAYLIST_ENTRY" || event.aggregateType == "LIBRARY_ENTRY") {
                    payloadId(event, "server_user_track_ref_id")?.let(::add)
                    payloadId(event, "server_playlist_id")?.let(::add)
                }
            }
        }
        return ids.chunked(500).any { database.journalDao().hasUnacknowledgedCreate(cursor.journalLineageId, it) }
    }

    /** Unknown schema/type survives as deferred evidence; known event application is idempotent. */
    private suspend fun applyEvents(binding: ClientEventBinding, events: List<RemoteEvent>) {
        require(events.size <= PULL_BATCH_LIMIT)
        val profile = binding.serverProfileId.value
        val sync = database.syncDao()
        val appliedIds = mutableListOf<String>()
        var previous = 0L
        events.forEach { event ->
            if (event.sequence > 0) {
                // Server sequences are global; events filtered for this owner may legitimately gap.
                require(event.sequence > previous) { "SERVER_SEQUENCE_NOT_ASCENDING" }
                previous = event.sequence
                // Deferred events must be replayed once a client supports them.
                // A restored applied marker is not proof that its immutable interaction survived.
                // Replaying the insert repairs a missing fact and checks an existing one.
                if (event.eventType !in INTERACTION_TYPES && sync.isServerEventApplied(profile, event.eventId)) return@forEach
            }
            check(applyProjection(binding, event)) { "PROJECTION_INCOMPLETE" }
            // Snapshot IDs identify aggregates. A track and its preference can have the same ID.
            if (event.sequence > 0) {
                sync.markApplied(AppliedServerEventEntity(profile, event.eventId, event.sequence, nowMs()))
                appliedIds += event.eventId
            }
        }
        if (appliedIds.isNotEmpty()) sync.clearDeferred(profile, appliedIds)
    }

    private fun isProjectionSupported(event: RemoteEvent): Boolean = event.schemaVersion == 1 && (
        event.eventType in KNOWN_EVENT_TYPES || (event.eventType == COLLECTION_PROJECTED &&
            event.operation == "UPSERT" && event.aggregateType in COLLECTION_AGGREGATES)
        )

    /** Only CLEAN rows accept a remote projection. DIRTY rows retain local intent and get a conflict. */
    private suspend fun applyProjection(binding: ClientEventBinding, event: RemoteEvent): Boolean {
        if (event.eventType in CATALOG_ARTIST_EVENT_TYPES) return applyArtistCatalogProjection(binding, event)
        if (event.eventType in INTERACTION_TYPES) {
            val profile = binding.serverProfileId.value
            val sync = database.syncDao()
            val fact = RecommendationInteractionFactEntity(
                profile, event.eventId, event.eventType, event.payloadJson, nowMs(),
            )
            if (sync.insertInteractionFact(fact) == -1L) {
                val original = sync.interactionFact(profile, event.eventId)
                check(original != null && original.matchesInteraction(fact)) { "INTERACTION_REPLAY_CONFLICT" }
            }
            return true
        }
        if (event.eventType == "USER_TRACK_PREFERENCE_SET" || event.eventType == "PORTABLE_TRACK_PREFERENCE_PROJECTED" ||
            (event.eventType == COLLECTION_PROJECTED && event.aggregateType == "USER_TRACK_PREFERENCE")
        ) {
            return applyPreferenceProjection(binding, event)
        }
        if (event.eventType == "LISTENING_EVENT_RECORDED") return applyListeningProjection(binding, event)
        val serverId = event.aggregateServerId ?: return false
        val profile = binding.serverProfileId.value
        // Tombstones are authoritative facts even when the deleted relation was never pulled
        // (or its parent is unavailable). Never manufacture a live aggregate for a delete.
        if (event.operation == "DELETE") {
            val local = localIdFor(profile, event.aggregateType, serverId) ?: remoteLocalId(profile, serverId)
            if (localIdFor(profile, event.aggregateType, serverId) != null && isDirty(event.aggregateType, local)) {
                database.syncDao().upsertConflict(SyncConflictEntity(conflictId(profile, event.eventId), profile, event.aggregateType, local, null, event.eventId, "DELETE_VS_EDIT", null, event.payloadJson, "OPEN", null, nowMs(), null))
                return true
            }
            database.syncDao().upsertTombstone(TombstoneEntity(event.tombstoneId ?: token(), profile, event.aggregateType, local, serverId, event.eventId, nowMs(), event.retainUntilMs ?: nowMs() + TOMBSTONE_RETAIN_MS, true))
            if (localIdFor(profile, event.aggregateType, serverId) != null) applyDeleteProjection(event.aggregateType, local)
            return true
        }
        if (event.operation == "REDIRECT") {
            val canonical = event.redirectServerId ?: return false
            if (event.aggregateType == "RECORDING") {
                database.syncDao().upsertRedirect(AggregateRedirectEntity(profile, "RECORDING", remoteLocalId(profile, serverId), serverId, remoteLocalId(profile, canonical), canonical, event.sequence, nowMs()))
                return true
            }
            val local = localIdFor(binding.serverProfileId.value, event.aggregateType, serverId) ?: adoptServerAggregate(binding, event) ?: return false
            database.syncDao().upsertRedirect(AggregateRedirectEntity(profile, event.aggregateType, local, serverId, local, canonical, event.sequence, nowMs()))
            return true
        }
        // A snapshot can contain only the parent tombstone. A delayed entry must not recreate it.
        val playlistId = when (event.aggregateType) {
            "PLAYLIST" -> serverId
            "PLAYLIST_ENTRY" -> payloadId(event, "server_playlist_id")
            else -> null
        }
        if (playlistId != null && database.syncDao().tombstoneByServerId(profile, "PLAYLIST", playlistId) != null) return true
        val existing = localIdFor(binding.serverProfileId.value, event.aggregateType, serverId)
        val local = existing ?: adoptServerAggregate(binding, event) ?: return false
        val dirty = isDirty(event.aggregateType, local)
        if (event.aggregateType == "PLAYLIST_ENTRY" && event.operation == "UPSERT") {
            val current = database.playlistDao().entry(local)?.serverRowVersion
            val incoming = event.serverRowVersion
            if (current != null && incoming != null) {
                if (incoming < current) return true
                if (dirty && incoming == current &&
                    (event.sequence != 0L || !database.syncDao().hasLegacyPlaylistOrderConflict(profile, local))
                ) return true
            }
            if (dirty && storePlaylistOrderConflict(profile, local, serverId,
                    RemotePlaylistPosition.decode(event.payloadJson, incoming), null, event.eventId)
            ) return true
        }
        if (dirty) {
            database.syncDao().upsertConflict(SyncConflictEntity(conflictId(profile, event.eventId), profile, event.aggregateType, local, null, event.eventId, if (event.operation == "DELETE") "DELETE_VS_EDIT" else "STALE_VERSION", null, event.payloadJson, "OPEN", null, nowMs(), null))
            return true
        }
        val rename = existing != null && event.eventType == "PLAYLIST_METADATA_PATCHED"
        if (event.operation == "UPSERT" && !applyPayloadProjection(event.aggregateType, local, event.payloadJson, rename)) return false
        updateCleanVersion(event.aggregateType, local, event.serverRowVersion)
        return true
    }

    private suspend fun storePlaylistOrderConflict(
        profile: String,
        entryId: String,
        serverId: String,
        position: RemotePlaylistPosition?,
        localEventId: String?,
        serverEventId: String?,
    ): Boolean {
        position ?: return false
        val row = database.playlistDao().entry(entryId) ?: return false
        if (row.serverProfileId != profile || row.serverPlaylistEntryId != serverId ||
            row.removedAtMs != null || row.syncState != "DIRTY"
        ) return false
        val id = conflictId(profile, "playlist-order:$entryId")
        val dao = database.syncDao()
        val previous = dao.conflict(profile, id)
        val oldPosition = RemotePlaylistPosition.decode(previous?.serverSnapshotJson)
        if (oldPosition != null && (oldPosition.version > position.version ||
                (oldPosition.version == position.version && previous?.status == "OPEN"))
        ) return true
        if (row.serverRowVersion?.let { position.version < it } == true) return true
        val now = nowMs()
        dao.upsertConflict(SyncConflictEntity(id, profile, "PLAYLIST_ENTRY", entryId, localEventId, serverEventId,
            "PLAYLIST_ORDER", null, position.encode(), "OPEN", null, now, null))
        dao.supersedeLegacyPlaylistOrderConflicts(profile, entryId, now)
        return true
    }

    /** Applies canonical IDs only; names are display evidence and never identity/backfill keys. */
    private suspend fun applyArtistCatalogProjection(binding: ClientEventBinding, event: RemoteEvent): Boolean {
        if (event.operation != "UPSERT") return false
        val root = runCatching { Json.parseToJsonElement(event.payloadJson).jsonObject }.getOrNull() ?: return false
        val profile = binding.serverProfileId.value
        val version = event.serverRowVersion?.takeIf { it > 0 } ?: return false
        val deletedAtMs = runCatching {
            root["deleted_at"]?.jsonPrimitive?.contentOrNull?.let { java.time.Instant.parse(it).toEpochMilli() }
        }.getOrElse { return false }
        return when (event.eventType) {
            "CATALOG_EDITION_TRACK_UPSERTED" -> applyEditionTrack(event, root, profile, version, deletedAtMs != null)
            "CATALOG_ARTIST_UPSERTED" -> applyArtistProjection(event, root, profile, version, deletedAtMs)
            "CATALOG_ARTIST_CREDIT_UPSERTED" -> applyArtistCreditProjection(event, root, profile, version, deletedAtMs)
            "CATALOG_RECORDING_CREDIT_LINK_UPSERTED", "CATALOG_RELEASE_CREDIT_LINK_UPSERTED" ->
                applyArtistCreditLinkProjection(event, root, profile, version, deletedAtMs)
            else -> false
        }
    }

    private suspend fun applyEditionTrack(
        event: RemoteEvent, root: JsonObject, profile: String, version: Long, deleted: Boolean,
    ): Boolean {
        fun field(key: String) = (root[key] as? JsonPrimitive)?.contentOrNull
        fun id(key: String) = field(key)?.let(::canonicalUuid)
        val trackId = id("release_track_id") ?: return false
        if (event.aggregateType != "EDITION_TRACK" || event.aggregateServerId != trackId) return false
        val dao = database.catalogProjectionDao()
        val existing = dao.editionPosition(profile, trackId)
        if (existing != null && (existing.version > version ||
                (event.sequence > 0 && existing.sequence >= event.sequence))) return true
        val track = app.autplay.data.local.entity.CatalogEditionTrack(
            profile, trackId, id("release_id") ?: return false, id("recording_id") ?: return false,
            id("release_group_id") ?: return false, id("release_mbid"),
            field("album") ?: return false, field("album_artist") ?: return false,
            field("primary_type") ?: return false, field("release_date"),
            field("disc")?.toIntOrNull()?.takeIf { it > 0 } ?: return false,
            field("sequence_no")?.toIntOrNull()?.takeIf { it > 0 } ?: return false,
            field("number_text"), field("title") ?: return false, field("track_artist") ?: return false,
            field("duration_ms")?.toLongOrNull(), deleted, version, event.sequence, field("release_status"),
        )
        dao.putEditionTrack(track)
        return true
    }

    private suspend fun applyArtistProjection(
        event: RemoteEvent,
        root: JsonObject,
        profile: String,
        version: Long,
        deletedAtMs: Long?,
    ): Boolean {
        val id = root["artist_id"]?.jsonPrimitive?.contentOrNull ?: return false
        if (canonicalUuid(id) == null || event.aggregateType != "ARTIST" || event.aggregateServerId != id) return false
        val dao = database.catalogProjectionDao()
        if ((dao.artist(profile, id)?.serverRowVersion ?: -1) >= version) return true
        val name = root["name"]?.jsonPrimitive?.contentOrNull ?: return false
        dao.upsertArtists(listOf(ArtistProjectionEntity(
            remoteLocalId(profile, "artist:$id"), profile, id, name,
            root["sort_name"]?.jsonPrimitive?.contentOrNull,
            root["artist_type"]?.jsonPrimitive?.contentOrNull,
            root["disambiguation"]?.jsonPrimitive?.contentOrNull,
            root["country_code"]?.jsonPrimitive?.contentOrNull,
            root["identity_status"]?.jsonPrimitive?.contentOrNull,
            version, nowMs(), deletedAtMs,
        )))
        return true
    }

    private suspend fun applyArtistCreditProjection(
        event: RemoteEvent,
        root: JsonObject,
        profile: String,
        version: Long,
        deletedAtMs: Long?,
    ): Boolean {
        val id = root["artist_credit_id"]?.jsonPrimitive?.contentOrNull ?: return false
        if (canonicalUuid(id) == null || event.aggregateType != "ARTIST_CREDIT" || event.aggregateServerId != id) return false
        val dao = database.catalogProjectionDao()
        if ((dao.artistCredit(profile, id)?.serverRowVersion ?: -1) >= version) return true
        val displayName = root["display_name"]?.jsonPrimitive?.contentOrNull ?: return false
        val names = root["names"]?.jsonArray ?: return false
        if (names.size > MAX_ARTIST_CREDIT_NAMES) return false
        val members = ArrayList<ArtistCreditNameProjectionEntity>(names.size)
        val positions = HashSet<Int>(names.size)
        for (element in names) {
            val member = runCatching { element.jsonObject }.getOrNull() ?: return false
            val artistId = member["artist_id"]?.jsonPrimitive?.contentOrNull ?: return false
            if (canonicalUuid(artistId) == null) return false
            val position = member["position"]?.jsonPrimitive?.intOrNull ?: return false
            val creditedName = member["credited_name"]?.jsonPrimitive?.contentOrNull ?: return false
            val joinPhrase = member["join_phrase"]?.jsonPrimitive?.contentOrNull ?: return false
            val role = member["role"]?.jsonPrimitive?.contentOrNull ?: return false
            if (position < 0 || !positions.add(position)) return false
            members += ArtistCreditNameProjectionEntity(
                remoteLocalId(profile, "artist-credit-name:$id:$position"), profile, id,
                artistId, position, creditedName, joinPhrase, role,
            )
        }
        dao.upsertArtistCredits(listOf(ArtistCreditProjectionEntity(
            remoteLocalId(profile, "artist-credit:$id"), profile, id, displayName,
            version, nowMs(), deletedAtMs,
        )))
        dao.deleteArtistCreditNames(profile, id)
        if (members.isNotEmpty()) dao.upsertArtistCreditNames(members)
        return true
    }

    private suspend fun applyArtistCreditLinkProjection(
        event: RemoteEvent,
        root: JsonObject,
        profile: String,
        version: Long,
        deletedAtMs: Long?,
    ): Boolean {
        val type = if (event.eventType == "CATALOG_RECORDING_CREDIT_LINK_UPSERTED") "RECORDING" else "RELEASE"
        val aggregateType = if (type == "RECORDING") "RECORDING_ARTIST_CREDIT" else "RELEASE_ARTIST_CREDIT"
        val subjectKey = if (type == "RECORDING") "recording_id" else "release_id"
        val subjectId = root[subjectKey]?.jsonPrimitive?.contentOrNull ?: return false
        val creditId = root["artist_credit_id"]?.jsonPrimitive?.contentOrNull ?: return false
        if (canonicalUuid(subjectId) == null || canonicalUuid(creditId) == null) return false
        val ownerIds = root["owner_recording_ids"]?.jsonArray ?: return false
        if (ownerIds.isEmpty() || ownerIds.size > MAX_OWNER_RECORDING_PAGE) return false
        val canonicalOwnerIds = ownerIds.map { element ->
            canonicalUuid(runCatching { element.jsonPrimitive.content }.getOrNull() ?: return false)
                ?: return false
        }.toSortedSet()
        if (canonicalOwnerIds.size != ownerIds.size) return false
        val scopeId = root["owner_scope_id"]?.jsonPrimitive?.contentOrNull
            ?.takeIf(OWNER_SCOPE_PATTERN::matches) ?: return false
        val ownerPage = root["owner_recording_page"]?.jsonPrimitive?.intOrNull ?: return false
        val ownerPageCount = root["owner_recording_page_count"]?.jsonPrimitive?.intOrNull ?: return false
        if (ownerPageCount < 1 || ownerPage !in 0 until ownerPageCount) return false
        if (event.aggregateType != aggregateType || event.aggregateServerId != subjectId) return false
        val dao = database.catalogProjectionDao()
        val existing = dao.artistCreditLink(profile, type, subjectId)
        if (existing != null && existing.serverRowVersion > version) return true
        if (existing != null && event.sequence > 0 && existing.lastServerSequence >= event.sequence) return true
        val newScope = existing == null || existing.ownerScopeId != scopeId ||
            existing.serverRowVersion != version || existing.serverArtistCreditId != creditId
        if (newScope) {
            if (ownerPage != 0) return false
            dao.deleteArtistCreditLinkOwners(profile, type, subjectId)
        } else {
            val current = existing
            if (current.ownerPageCount != ownerPageCount) return false
            if (ownerPage <= current.lastOwnerPage) return true
            if (ownerPage != current.lastOwnerPage + 1) return false
        }
        dao.upsertArtistCreditLinkOwners(canonicalOwnerIds.map { ownerId ->
            CatalogArtistCreditLinkOwnerEntity(
                remoteLocalId(profile, "artist-credit-link-owner:$type:$subjectId:$scopeId:$ownerId"),
                profile, type, subjectId, scopeId, ownerId,
            )
        })
        dao.upsertArtistCreditLinks(listOf(CatalogArtistCreditLinkEntity(
            remoteLocalId(profile, "artist-credit-link:$type:$subjectId"), profile,
            type, subjectId, creditId, scopeId, ownerPageCount, ownerPage,
            ownerPage == ownerPageCount - 1, version, event.sequence, nowMs(), deletedAtMs,
        )))
        return true
    }

    private suspend fun applyAckProjection(binding: ClientEventBinding, event: OfflineJournalEventEntity, ack: SyncAck) {
        val type = ack.aggregateType ?: event.aggregateType
        val local = ack.aggregateLocalId ?: event.aggregateLocalId
        val server = ack.aggregateServerId
        // A duplicate replay must apply exactly the original terminal outcome, never manufacture a second projection.
        if (ack.outcome == "DUPLICATE" && ack.originalOutcome !in setOf("APPLIED", null)) return
        when (type) {
            "USER_TRACK_PREFERENCE" -> database.libraryDao().preference(local)?.takeIf {
                it.serverProfileId == binding.serverProfileId.value && it.lastLocalSequence == event.deviceSequence
            }?.let { database.libraryDao().upsertPreference(it.copy(syncState = "CLEAN")) }
            "USER_TRACK_REF" -> database.libraryDao().trackRef(local)?.let { database.libraryDao().upsertTrackRef(it.copy(serverUserTrackRefId = server ?: it.serverUserTrackRefId, serverRowVersion = ack.serverRowVersion ?: it.serverRowVersion, syncState = "CLEAN", serverProfileId = binding.serverProfileId.value)) }
            "LIBRARY_ENTRY" -> database.libraryDao().entry(local)?.let { database.libraryDao().upsertEntry(it.copy(serverLibraryEntryId = server ?: it.serverLibraryEntryId, serverRowVersion = ack.serverRowVersion ?: it.serverRowVersion, syncState = "CLEAN", serverProfileId = binding.serverProfileId.value)) }
            "PLAYLIST" -> database.playlistDao().playlist(local)?.let { row ->
                val dao = database.playlistDao()
                val profile = binding.serverProfileId.value
                dao.upsertPlaylist(row.copy(
                    serverPlaylistId = server ?: row.serverPlaylistId,
                    serverRowVersion = listOfNotNull(row.serverRowVersion, ack.serverRowVersion).maxOrNull(),
                    syncState = if (row.lastLocalSequence == event.deviceSequence) "CLEAN" else row.syncState,
                    serverProfileId = profile,
                ))
                if (event.eventType == "AGGREGATE_DELETED" && row.deletedAtMs != null) {
                    dao.applyPlaylistDeletion(profile, local, row.deletedAtMs, event.deviceSequence)
                }
            }
            "PLAYLIST_ENTRY" -> database.playlistDao().entry(local)?.let { row ->
                val version = listOfNotNull(row.serverRowVersion, ack.serverRowVersion).maxOrNull()
                database.playlistDao().upsertEntry(row.copy(
                    serverPlaylistEntryId = server ?: row.serverPlaylistEntryId,
                    serverRowVersion = version,
                    syncState = if (row.lastLocalSequence == event.deviceSequence) "CLEAN" else row.syncState,
                    serverProfileId = binding.serverProfileId.value,
                ))
            }
        }
        if (ack.redirectAliasServerId != null && ack.redirectCanonicalServerId != null) {
            database.syncDao().upsertRedirect(AggregateRedirectEntity(binding.serverProfileId.value, type, local, ack.redirectAliasServerId, local, ack.redirectCanonicalServerId, 0, nowMs()))
        }
    }

    /** Reject malformed or cross-profile acknowledgements before they can alter local ownership. */
    private suspend fun ackPreflight(binding: ClientEventBinding, event: OfflineJournalEventEntity, ack: SyncAck, outcome: String?): Boolean {
        if (ack.eventId != event.eventId || ack.aggregateType != event.aggregateType || ack.aggregateLocalId != event.aggregateLocalId) return false
        if (outcome != "APPLIED") return true
        val serverId = ack.aggregateServerId ?: return false
        if (ack.serverRowVersion == null || runCatching { UUID.fromString(serverId) }.isFailure) return false
        val profile = binding.serverProfileId.value
        return when (event.aggregateType) {
            "USER_TRACK_REF" -> database.libraryDao().trackRef(event.aggregateLocalId)?.let { (it.serverProfileId == profile || it.serverProfileId == LEGACY_PROFILE) && (it.serverUserTrackRefId == null || it.serverUserTrackRefId == serverId) } ?: false
            "LIBRARY_ENTRY" -> database.libraryDao().entry(event.aggregateLocalId)?.let { (it.serverProfileId == profile || it.serverProfileId == LEGACY_PROFILE) && (it.serverLibraryEntryId == null || it.serverLibraryEntryId == serverId) } ?: false
            "PLAYLIST" -> database.playlistDao().playlist(event.aggregateLocalId)?.let { (it.serverProfileId == profile || it.serverProfileId == LEGACY_PROFILE) && (it.serverPlaylistId == null || it.serverPlaylistId == serverId) } ?: false
            "PLAYLIST_ENTRY" -> database.playlistDao().entry(event.aggregateLocalId)?.let { (it.serverProfileId == profile || it.serverProfileId == LEGACY_PROFILE) && (it.serverPlaylistEntryId == null || it.serverPlaylistEntryId == serverId) } ?: false
            else -> true
        }
    }

    private suspend fun localIdFor(profile: String, type: String, serverId: String): String? = when (type) {
        "USER_TRACK_REF" -> database.libraryDao().trackRefByServerId(profile, serverId)?.localUserTrackRefId
        "LIBRARY_ENTRY" -> database.libraryDao().entryByServerId(profile, serverId)?.localLibraryEntryId
        "PLAYLIST" -> database.playlistDao().playlistByServerId(profile, serverId)?.localPlaylistId
        "PLAYLIST_ENTRY" -> database.playlistDao().entryByServerId(profile, serverId)?.localPlaylistEntryId
        else -> null
    }

    /** Remote IDs are profile-namespaced locally so equal server UUIDs cannot cross profile boundaries. */
    private suspend fun adoptServerAggregate(binding: ClientEventBinding, event: RemoteEvent): String? {
        val serverId = event.aggregateServerId ?: return null
        val profile = binding.serverProfileId.value
        val localId = remoteLocalId(profile, serverId)
        when (event.aggregateType) {
            "USER_TRACK_REF" -> {
                val existing = database.libraryDao().trackRef(localId)
                if (existing != null && existing.serverUserTrackRefId != serverId) return idCollision(binding, event)
                database.libraryDao().upsertTrackRef(app.autplay.data.local.entity.UserTrackRefEntity(localId, serverId, null, null, "UNRESOLVED", null, null, null, null, null, "CLEAN", event.serverRowVersion, 0, nowMs(), nowMs(), null, profile))
            }
            "PLAYLIST" -> {
                val existing = database.playlistDao().playlist(localId)
                if (existing != null && existing.serverPlaylistId != serverId) return idCollision(binding, event)
                database.playlistDao().upsertPlaylist(app.autplay.data.local.entity.PlaylistEntity(localId, serverId, "Remote playlist", null, "PRIVATE", "MANUAL", null, null, "CLEAN", event.serverRowVersion, 0, nowMs(), nowMs(), null, profile))
            }
            "LIBRARY_ENTRY" -> {
                val existing = database.libraryDao().entry(localId)
                if (existing != null && existing.serverLibraryEntryId != serverId) return idCollision(binding, event)
                val parentServerId = payloadId(event, "server_user_track_ref_id") ?: return null
                val trackId = localIdFor(profile, "USER_TRACK_REF", parentServerId) ?: adoptServerAggregate(binding, RemoteEvent("$serverId-parent", event.sequence, "USER_TRACK_REF_CREATED", 1, "{}", "USER_TRACK_REF", parentServerId, 1)) ?: return null
                // Import creates the nested server entry with the original local entry ID.
                // Keep its Room identity and any edits made after the parent import.
                val library = database.libraryDao()
                library.entryForTrack(trackId)?.let { imported ->
                    if (imported.localLibraryEntryId != serverId || imported.serverProfileId != profile ||
                        imported.serverLibraryEntryId != null) return idCollision(binding, event)
                    val track = library.trackRef(trackId) ?: return null
                    val importAcknowledged = track.syncState == "CLEAN" &&
                        track.lastLocalSequence == imported.lastLocalSequence
                    library.upsertEntry(imported.copy(serverLibraryEntryId = serverId,
                        syncState = if (importAcknowledged) "CLEAN" else imported.syncState))
                    return imported.localLibraryEntryId
                }
                library.upsertEntry(app.autplay.data.local.entity.LibraryEntryEntity(localId, serverId, trackId, nowMs(), "SYNC", "AVAILABLE", "CLEAN", event.serverRowVersion, 0, null, nowMs(), profile))
            }
            "PLAYLIST_ENTRY" -> {
                val existing = database.playlistDao().entry(localId)
                if (existing != null && existing.serverPlaylistEntryId != serverId) return idCollision(binding, event)
                val playlistServerId = payloadId(event, "server_playlist_id") ?: return null
                val trackServerId = payloadId(event, "server_user_track_ref_id") ?: return null
                val playlistId = localIdFor(profile, "PLAYLIST", playlistServerId) ?: adoptServerAggregate(binding, RemoteEvent("$serverId-playlist", event.sequence, "PLAYLIST_CREATED", 1, "{}", "PLAYLIST", playlistServerId, 1)) ?: return null
                val trackId = localIdFor(profile, "USER_TRACK_REF", trackServerId) ?: adoptServerAggregate(binding, RemoteEvent("$serverId-track", event.sequence, "USER_TRACK_REF_CREATED", 1, "{}", "USER_TRACK_REF", trackServerId, 1)) ?: return null
                database.playlistDao().upsertEntry(app.autplay.data.local.entity.PlaylistEntryEntity(localId, serverId, playlistId, trackId, "U$serverId", "U$serverId", null, nowMs(), "CLEAN", event.serverRowVersion, 0, null, profile))
                if (app.autplay.application.recommendation.PlaylistAnalysis.enabled) {
                    database.playlistDao().invalidateAnalysis(profile, playlistId, trackId, localId)
                }
            }
            else -> return null
        }
        return localId
    }

    private suspend fun idCollision(binding: ClientEventBinding, event: RemoteEvent): Nothing {
        database.syncDao().upsertConflict(SyncConflictEntity(conflictId(binding.serverProfileId.value, event.eventId), binding.serverProfileId.value, event.aggregateType, event.aggregateServerId ?: "unknown", null, event.eventId, "ID_COLLISION", null, event.payloadJson, "OPEN", null, nowMs(), null))
        throw IllegalStateException("ID_COLLISION")
    }

    private fun payloadId(event: RemoteEvent, key: String): String? = runCatching {
        Json.parseToJsonElement(event.payloadJson).jsonObject[key]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
    }.getOrNull()
    private fun payloadString(payload: String, key: String): String? = runCatching {
        Json.parseToJsonElement(payload).jsonObject[key]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
    }.getOrNull()
    private fun conflictId(profile: String, eventId: String): String = UUID.nameUUIDFromBytes("$profile:$eventId".toByteArray()).toString()

    private fun payloadLong(payload: String, key: String): Long? = runCatching { Json.parseToJsonElement(payload).jsonObject[key]?.jsonPrimitive?.longOrNull }.getOrNull()
    private fun payloadBoolean(payload: String, key: String): Boolean? = runCatching { Json.parseToJsonElement(payload).jsonObject[key]?.jsonPrimitive?.booleanOrNull }.getOrNull()
    private suspend fun isDirty(type: String, local: String): Boolean = when (type) {
        "USER_TRACK_REF" -> database.libraryDao().trackRef(local)?.syncState == "DIRTY"
        "LIBRARY_ENTRY" -> database.libraryDao().entry(local)?.syncState == "DIRTY"
        "PLAYLIST" -> database.playlistDao().playlist(local)?.syncState == "DIRTY"
        "PLAYLIST_ENTRY" -> database.playlistDao().entry(local)?.syncState == "DIRTY"
        else -> false
    }
    private suspend fun updateCleanVersion(type: String, local: String, version: Long?) {
        when (type) {
            "USER_TRACK_REF" -> database.libraryDao().trackRef(local)?.let { database.libraryDao().upsertTrackRef(it.copy(serverRowVersion = version, syncState = "CLEAN")) }
            "LIBRARY_ENTRY" -> database.libraryDao().entry(local)?.let { database.libraryDao().upsertEntry(it.copy(serverRowVersion = version, syncState = "CLEAN")) }
            "PLAYLIST" -> database.playlistDao().playlist(local)?.let { database.playlistDao().upsertPlaylist(it.copy(serverRowVersion = version, syncState = "CLEAN")) }
            "PLAYLIST_ENTRY" -> database.playlistDao().entry(local)?.let { database.playlistDao().upsertEntry(it.copy(serverRowVersion = version, syncState = "CLEAN")) }
        }
    }
    private suspend fun applyPayloadProjection(type: String, local: String, payload: String, rename: Boolean = false): Boolean {
        val root = runCatching { Json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: return false
        when (type) {
            "LIBRARY_ENTRY" -> {
                val row = database.libraryDao().entry(local) ?: return false
                val removed = when (val value = root["removed_at_ms"]) {
                    null -> row.removedAtMs
                    kotlinx.serialization.json.JsonNull -> null
                    else -> (value as? JsonPrimitive)?.longOrNull ?: return false
                }
                database.libraryDao().upsertEntry(row.copy(
                    source = root.projectRequiredText("source", row.source),
                    personalSave = root["personal_save"]?.jsonPrimitive?.booleanOrNull ?: row.personalSave,
                    availabilityStatus = root.projectRequiredText("availability_status", row.availabilityStatus),
                    removedAtMs = removed,
                ))
            }
            "USER_TRACK_REF" -> {
                val row = database.libraryDao().trackRef(local) ?: return false
                if (root.containsKey("metadata_v1")) {
                    val metadata = root["metadata_v1"] as? kotlinx.serialization.json.JsonObject ?: return false
                    if (!database.projectMetadata(row.serverProfileId, local, metadata)) return false
                }
                val recordingId = if (root.containsKey("recording_id")) {
                    val raw = runCatching { root["recording_id"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                    raw?.let(::canonicalUuid) ?: if (raw == null) null else return false
                } else row.serverRecordingId
                database.libraryDao().upsertTrackRef(row.copy(
                    serverRecordingId = recordingId,
                    resolutionStatus = root.projectRequiredText("resolution_status", row.resolutionStatus),
                    rawTitle = root.projectNullableText("title", row.rawTitle),
                    rawArtist = root.projectNullableText("artist", row.rawArtist),
                    rawAlbum = root.projectNullableText("album", row.rawAlbum),
                    // A snapshot can fill a missing duration, but must not replace a local measurement.
                    rawDurationMs = row.rawDurationMs?.takeIf { it > 0 }
                        ?: (root["duration_ms"] as? JsonPrimitive)?.takeUnless { it.isString }
                            ?.longOrNull?.takeIf { it in 1L..604_800_000L },
                ))
                database.refreshTrackSearch(local)
            }
            "PLAYLIST" -> database.playlistDao().playlist(local)?.let { row ->
                val name = root.projectRequiredText("name", row.name)
                database.playlistDao().upsertPlaylist(row.copy(
                    name = name,
                    // Snapshots include imported titles. Only a change to a known name proves a rename.
                    ownerNamed = if (row.name == name) row.ownerNamed else rename,
                    waveAnalysisJson = row.waveAnalysisJson?.takeIf { row.name == name },
                    description = root.projectNullableText("description", row.description),
                ))
            }
            "PLAYLIST_ENTRY" -> database.playlistDao().entry(local)?.takeIf { it.removedAtMs == null }?.let { row ->
                payloadString(payload, "position_key")?.let {
                    database.playlistDao().upsertEntry(row.copy(positionKey = it, activePositionKey = it))
                }
            }
        }
        return true
    }

    private fun canonicalUuid(value: String): String? = runCatching { UUID.fromString(value).toString() }
        .getOrNull()?.takeIf { it == value }
    private suspend fun applyDeleteProjection(type: String, local: String) {
        val now = nowMs()
        when (type) {
            "USER_TRACK_REF" -> database.libraryDao().trackRef(local)?.let { row ->
                database.libraryDao().upsertTrackRef(row.copy(deletedAtMs = now, syncState = "CLEAN", updatedAtMs = now))
                if (app.autplay.application.recommendation.PlaylistAnalysis.enabled) {
                    database.playlistDao().invalidateTrackAnalysis(row.serverProfileId, local)
                }
            }
            "LIBRARY_ENTRY" -> database.libraryDao().entry(local)?.let { database.libraryDao().upsertEntry(it.copy(removedAtMs = now, availabilityStatus = "REMOVED", syncState = "CLEAN", updatedAtMs = now)) }
            "PLAYLIST" -> database.playlistDao().playlist(local)?.let { row ->
                val dao = database.playlistDao()
                val removed = row.deletedAtMs ?: now
                dao.upsertPlaylist(row.copy(deletedAtMs = removed, waveAnalysisJson = null,
                    syncState = "CLEAN", updatedAtMs = now))
                dao.applyPlaylistDeletion(row.serverProfileId, local, removed,
                    row.lastLocalSequence.takeIf { row.deletedAtMs != null })
            }
            "PLAYLIST_ENTRY" -> database.playlistDao().entry(local)?.let { row ->
                val dao = database.playlistDao()
                dao.upsertEntry(row.copy(removedAtMs = now, activePositionKey = null, syncState = "CLEAN"))
                if (row.removedAtMs == null && app.autplay.application.recommendation.PlaylistAnalysis.enabled) {
                    dao.invalidateAnalysis(row.serverProfileId, row.localPlaylistId, row.localUserTrackRefId, local)
                }
            }
        }
    }
    private suspend fun applyPreferenceProjection(binding: ClientEventBinding, event: RemoteEvent): Boolean {
        val library = database.libraryDao()
        val profile = binding.serverProfileId.value
        val canonical = payloadString(event.payloadJson, "server_user_track_ref_id")
        val originLocal = payloadString(event.payloadJson, "local_user_track_ref_id")
        val track = if (canonical == null) {
            originLocal?.let {
                library.trackRef(it)?.takeIf { ref -> ref.serverProfileId == profile }?.localUserTrackRefId
                    ?: library.trackRefByServerId(profile, it)?.localUserTrackRefId
            }
        } else {
            library.trackRefByServerId(profile, canonical)?.localUserTrackRefId ?: run {
                if (event.eventType != "PORTABLE_TRACK_PREFERENCE_PROJECTED" || event.aggregateServerId != canonical) return false
                val parent = event.copy(aggregateType = "USER_TRACK_REF", eventType = "USER_TRACK_REF_PATCHED", serverRowVersion = null)
                val local = adoptServerAggregate(binding, parent) ?: return false
                if (!applyPayloadProjection("USER_TRACK_REF", local, event.payloadJson)) return false
                local
            }
        } ?: return false
        val existing = library.preference(track)
        if (existing?.syncState == "DIRTY") {
            // Older clients left an already acknowledged preference marked dirty.
            val cursor = requireCursor(binding)
            if (!database.journalDao().preferenceWasAcknowledged(
                    cursor.journalLineageId, track, existing.lastLocalSequence,
                )) return true
        }
        val preference = payloadString(event.payloadJson, "preference") ?: return false
        val rating = Json.parseToJsonElement(event.payloadJson).jsonObject.projectTrackRating(existing?.rating)
        library.upsertPreference(app.autplay.data.local.entity.UserTrackPreferenceEntity(
            track, preference, rating,
            payloadBoolean(event.payloadJson, "excluded_from_taste") ?: false, "CLEAN", existing?.lastLocalSequence ?: 0,
            payloadLong(event.payloadJson, "updated_at_ms") ?: event.publishedAtMs ?: nowMs(), profile,
            likedAtMs = if (preference == "LIKED") {
                payloadLong(event.payloadJson, "liked_at_ms")?.takeIf { it in 0..8_640_000_000_000_000L }
                    ?: existing?.takeIf { it.preference == "LIKED" }?.likedAtMs
            } else null,
        ))
        return true
    }
    private suspend fun applyListeningProjection(binding: ClientEventBinding, event: RemoteEvent): Boolean {
        val profile = binding.serverProfileId.value
        if (database.historyDao().event(profile, event.eventId) != null ||
            database.syncDao().isServerEventApplied(profile, event.eventId)) return true
        val library = database.libraryDao()
        val serverRef = payloadString(event.payloadJson, "server_user_track_ref_id")
        // Before the import ACK, the source phone only knows the local UUID adopted by Sona.
        val local = payloadString(event.payloadJson, "local_user_track_ref_id")
        val track = (serverRef ?: local)?.let { library.trackRefByServerId(profile, it)?.localUserTrackRefId }
            ?: local?.takeIf {
                val ref = library.trackRef(it)
                ref?.serverProfileId == profile && (serverRef == null || ref.serverUserTrackRefId == serverRef)
            } ?: return false
        val played = payloadLong(event.payloadJson, "played_ms") ?: return false
        val received = nowMs()
        val started = payloadLong(event.payloadJson, "started_at_ms") ?: event.publishedAtMs ?: received
        val duration = payloadLong(event.payloadJson, "track_duration_ms")
        val payload = Json.parseToJsonElement(event.payloadJson).jsonObject
        val attribution = payload["recommendation"] as? JsonObject
        val origin = payloadString(event.payloadJson, "event_origin") ?: "ORGANIC"
        val wave = WaveActivitySignal.read(payload)
        val surface = app.autplay.application.recommendation.variationSurface(origin,
            attribution?.get("surface")?.jsonPrimitive?.contentOrNull, payloadString(event.payloadJson, "variation_surface") == "personal_wave")
        database.historyDao().insertOnce(app.autplay.data.local.entity.ListeningEventEntity(
            event.eventId, track, payloadString(event.payloadJson, "recording_id"), started, played, duration,
            (payload["completion_ratio"] as? JsonPrimitive)?.doubleOrNull ?: duration?.takeIf { it > 0 }?.let { (played.toDouble() / it).coerceIn(0.0, 1.0) },
            origin, payloadString(event.payloadJson, "context") ?: "GENERAL",
            attribution?.get("recommendation_request_id")?.jsonPrimitive?.contentOrNull, payloadString(event.payloadJson, "explicit_feedback") ?: "NONE",
            payloadBoolean(event.payloadJson, "excluded_from_taste") ?: false, "CLEAN", received, recommendationAttributionJson = attribution?.toString(), serverProfileId = profile,
            variationSurface = surface, variationKind = payloadString(event.payloadJson, "variation_kind"),
            waveActivityId = wave?.id, waveSessionId = wave?.sessionId,
            waveMetadataRevision = wave?.metadataRevision, waveEndReason = wave?.endReason))
        return true
    }

    private suspend fun retry(
        cursor: SyncCursorEntity,
        event: OfflineJournalEventEntity,
        lease: String,
        code: String,
        retryAfterMs: Long?,
    ) {
        val decision = SyncAttemptPolicy.afterRetry(event.attemptCount, retryAfterMs)
        database.journalDao().finishAttempt(cursor.journalLineageId, event.eventId, lease, decision.state, if (decision.state == "PENDING") nowMs() + decision.delayMs else null, code)
    }

    private suspend fun compact(binding: ClientEventBinding) {
        val cursor = requireCursor(binding)
        val safeThrough = (cursor.lastAckedDeviceSequence - COMPACTION_SAFETY_WINDOW).coerceAtLeast(0)
        if (safeThrough == 0L) return
        database.withWriteTransaction {
            val rows = database.journalDao().compactable(cursor.journalLineageId, 1, COMPACTION_BATCH_LIMIT)
                .filter { it.deviceSequence <= safeThrough }
            if (rows.isNotEmpty()) database.journalDao().deleteTerminal(rows.map { it.eventId })
            database.syncDao().compactTombstones(binding.serverProfileId.value, nowMs())
        }
    }

    private suspend fun requireCurrentJournal(cursor: SyncCursorEntity) {
        check(database.syncDao().cursor(cursor.serverProfileId)?.journalLineageId == cursor.journalLineageId) {
            "SYNC_JOURNAL_CHANGED"
        }
    }

    private suspend fun requireCursor(binding: ClientEventBinding): SyncCursorEntity {
        val cursor = checkNotNull(database.syncDao().cursor(binding.serverProfileId.value)) { "SYNC_CURSOR_NOT_BOUND" }
        check(cursor.deviceId == binding.deviceId.value &&
            (binding.journalEpoch == null || binding.journalEpoch.value == cursor.journalEpoch)) { "SYNC_JOURNAL_CHANGED" }
        return cursor
    }

    private companion object {
        // Direct import sync can overlap the unique worker. A late response cannot publish over
        // the newer attempt, including two attempts started within the same clock millisecond.
        val latestAttempts = ConcurrentHashMap<Pair<AutPlayDatabase, String>, Any>()
        val STABLE_ERROR = Regex("[A-Z][A-Z0-9_]{2,99}")
        const val LEGACY_PROFILE = "legacy-unscoped"
        const val MAX_DRAIN_PAGES = 10
        val PAGE_BUDGET_NANOS = java.util.concurrent.TimeUnit.MINUTES.toNanos(2)
        const val MAX_PUSH_DRAIN_BATCHES = 5
        const val PUSH_BATCH_LIMIT = 100
        const val LEASE_MS = 60_000L
        const val BASE_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 3_600_000L
        const val MAX_ATTEMPTS = 8
        const val COMPACTION_SAFETY_WINDOW = 100L
        const val COMPACTION_BATCH_LIMIT = 500
        const val TOMBSTONE_RETAIN_MS = 30L * 24 * 60 * 60 * 1000
        const val MAX_ARTIST_CREDIT_NAMES = 1_000
        const val MAX_OWNER_RECORDING_PAGE = 100
        val OWNER_SCOPE_PATTERN = Regex("^[a-f0-9]{64}$")
        const val COLLECTION_PROJECTED = "EXTERNAL_COLLECTION_PROJECTED"
        val COLLECTION_AGGREGATES = setOf("USER_TRACK_REF", "LIBRARY_ENTRY", "USER_TRACK_PREFERENCE", "PLAYLIST", "PLAYLIST_ENTRY")
        val CATALOG_ARTIST_EVENT_TYPES = setOf("CATALOG_EDITION_TRACK_UPSERTED", "CATALOG_ARTIST_UPSERTED", "CATALOG_ARTIST_CREDIT_UPSERTED", "CATALOG_RECORDING_CREDIT_LINK_UPSERTED", "CATALOG_RELEASE_CREDIT_LINK_UPSERTED")
        val INTERACTION_TYPES = setOf("RECOMMENDATION_IMPRESSION_RECORDED", "RECOMMENDATION_FEEDBACK_RECORDED")
        val KNOWN_EVENT_TYPES = setOf("USER_TRACK_REF_CREATED", "USER_TRACK_REF_PATCHED", "LIBRARY_ENTRY_UPSERTED", "USER_TRACK_PREFERENCE_SET", "PORTABLE_TRACK_PREFERENCE_PROJECTED", "PLAYLIST_CREATED", "PLAYLIST_METADATA_PATCHED", "PLAYLIST_ENTRY_UPSERTED", "PLAYLIST_ENTRY_MOVED", "AGGREGATE_DELETED", "AGGREGATE_REDIRECT", "LISTENING_EVENT_RECORDED") + INTERACTION_TYPES + CATALOG_ARTIST_EVENT_TYPES
    }
}

private data class DrainOutcome(val hasMore: Boolean, val retryReason: String? = null)

/** Pure deterministic retry policy covered by host tests; immutable event ID/hash are never changed. */
object SyncAttemptPolicy {
    const val MAX_ATTEMPTS = 8
    private const val BASE_BACKOFF_MS = 1_000L
    private const val MAX_BACKOFF_MS = 3_600_000L
    data class Decision(val state: String, val delayMs: Long)
    fun afterRetry(previousAttempts: Int, retryAfterMs: Long?, connectionLost: Boolean = false): Decision {
        require(previousAttempts >= 0)
        val exponent = min(previousAttempts, 11) + 1
        val delay = retryAfterMs ?: min(MAX_BACKOFF_MS, BASE_BACKOFF_MS * (1L shl exponent))
        val exhausted = !connectionLost && previousAttempts >= MAX_ATTEMPTS - 1
        return Decision(if (exhausted) "DEAD_LETTER" else "PENDING", delay)
    }
}

class SyncStatusRepository(private val database: AutPlayDatabase) {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun observe(binding: ClientEventBinding): Flow<SyncStatus> =
        database.syncDao().observeCursor(binding.serverProfileId.value).flatMapLatest { cursor ->
            if (cursor == null || cursor.deviceId != binding.deviceId.value ||
                (binding.journalEpoch != null && binding.journalEpoch.value != cursor.journalEpoch) ||
                database.journalDao().lineageById(cursor.journalLineageId)?.userId != binding.userId.value
            ) flowOf(SyncStatus(0, 0, 0, null, "NOT_BOUND"))
            else combine(
                database.journalDao().observePendingCount(cursor.journalLineageId),
                database.journalDao().observeDeadLetterCount(cursor.journalLineageId),
                database.syncDao().observeOpenConflictCount(binding.serverProfileId.value),
                database.syncDao().observeRuntimeStatus(binding.serverProfileId.value),
            ) { pending, dead, conflicts, runtime ->
                SyncStatus(pending, dead, conflicts, runtime?.lastSuccessAtMs,
                    cursor.bootstrapState, runtime?.lastErrorCode, runtime?.lastAttemptAtMs)
            }
        }
}

internal fun remoteLocalId(profile: String, serverId: String): String =
    UUID.nameUUIDFromBytes("$profile:$serverId".toByteArray()).toString()
