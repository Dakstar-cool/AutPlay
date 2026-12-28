package app.autplay.data.local

import android.content.Context
import androidx.room3.withReadTransaction
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import app.autplay.data.local.ProfileUpgradeCheck.Status
import app.autplay.data.local.ProfileUpgradeCheck.Step
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** One explicit opt-in before opening the main database. No intent extras, files or reports. */
internal object ProfileUpgradeCheck {
    enum class Step { WAITING, MATCH, UNAVAILABLE, INCONCLUSIVE }
    data class Status(
        val enabled: Boolean = false,
        val migration: Step = Step.WAITING,
        val queue: Step = Step.WAITING,
        val history: Step = Step.WAITING,
        val sync: Step = Step.WAITING,
        val repeatSync: Step = Step.WAITING,
        val extension: Step = Step.WAITING,
    )

    private val status = MutableStateFlow(Status())
    val state: StateFlow<Status> = status
    private var claimed = false
    @Volatile private var active: ProfileUpgradeSession? = null

    @Synchronized fun enable(): Boolean {
        if (claimed) return false
        if (active == null) active = ProfileUpgradeSession(status)
        return true
    }

    @Synchronized fun stop() {
        active?.stop()
        active = null
    }

    @Synchronized fun claim(): ProfileUpgradeSession? {
        if (claimed) return null
        claimed = true
        return active?.takeIf { status.value.enabled }
    }

    suspend fun completed(db: AutPlayDatabase, settings: NonSecretSettings, supportsWave: Boolean?) {
        val session = active?.takeIf { status.value.enabled } ?: return
        val account = settings.activeUserId?.value ?: return
        val profile = settings.activeServerProfileId?.value ?: return
        val lease = settings.m5Binding?.bindingCommitId ?: return
        session.completed(db, account, profile, lease, supportsWave)
    }

    fun beginExtension(): WaveAppendCheck? {
        val snapshot = status.value
        return if (snapshot.enabled && snapshot.migration == Step.MATCH && snapshot.extension == Step.WAITING)
            WaveAppendCheck() else null
    }

    fun extended(db: AutPlayDatabase, settings: NonSecretSettings, append: WaveAppendCheck) {
        active?.takeIf { status.value.enabled }?.extensionInBackground(db, settings, append)
    }
}

/** Only the comparison result crosses the write transaction boundary. */
internal class WaveAppendCheck {
    var unchanged = false
}

private const val READ_MS = 1_200L
private const val SESSION_MS = 15 * 60_000L

/** Disposable RAM-only state. Room callbacks never modify the database or start a sync. */
internal class ProfileUpgradeSession(
    private val status: MutableStateFlow<Status> = MutableStateFlow(Status()),
) {
    val state: StateFlow<Status> = status
    private val jobs = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val key = ByteArray(32)
    @Volatile private var binding: ByteBuffer? = null
    @Volatile private var original: Before? = null
    @Volatile private var pending: Status? = null
    @Volatile private var readFailed = false
    private var synced: ByteBuffer? = null

    init {
        status.value = Status(enabled = true)
        jobs.launch {
            delay(SESSION_MS)
            stop()
        }
    }

    fun stop() {
        synchronized(this) {
            status.value = Status()
            key.fill(0)
            original = null
            binding = null
            synced = null
            pending = null
        }
        jobs.cancel()
    }

    private fun identity(account: String, profile: String, lease: String): ByteBuffer =
        digest(key).apply { field(account); field(profile); field(lease) }.finish()

    private fun same(settings: NonSecretSettings): Boolean =
        !settings.accountSignedOut && settings.activeUserId?.value != null &&
            settings.activeServerProfileId != null && settings.m5Binding != null &&
            settings.portableAccountId == settings.activeUserId.value &&
            identity(settings.activeUserId.value, settings.activeServerProfileId.value, settings.m5Binding.bindingCommitId) == binding

    suspend fun observe(block: suspend () -> Unit) {
        if (!status.value.enabled) return
        try {
            if (withTimeoutOrNull(READ_MS + 500) { block() } == null) readFailed = true
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            readFailed = true
        }
    }

    suspend fun capture(context: Context, db: SQLiteConnection, afterMigration: Boolean = false) {
        if (!status.value.enabled) return
        val settings = applicationNonSecretSettingsStore(context).settings
        val current = withTimeoutOrNull(400) { settings.first() } ?: run { readFailed = true; return }
        if (current.accountSignedOut || current.portableAccountId != current.activeUserId?.value) return
        val account = current.activeUserId?.value ?: return
        val profile = current.activeServerProfileId?.value ?: return
        val lease = current.m5Binding?.bindingCommitId ?: return
        if (afterMigration) return after(db, account, profile, lease)
        before(db, account, profile, lease)
        // Observe the active lease, not credentials. A change discards even already visible results.
        if (binding != null) jobs.launch {
            try {
                settings.first { !same(it) }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
            stop()
        }
    }

    suspend fun before(db: SQLiteConnection, account: String, profile: String, lease: String) {
        if (!status.value.enabled) return
        SecureRandom().nextBytes(key)
        val owner = identity(account, profile, lease)
        val snapshot = withTimeoutOrNull(READ_MS) {
            val reader = Reader(key, account, profile) { sql, read -> db.prepare(sql).use(read) }
            check(reader.one("SELECT user_version=24 FROM pragma_user_version"))
            reader.before()
        } ?: run { readFailed = true; return }
        synchronized(this) {
            if (status.value.enabled) {
                binding = owner
                original = snapshot
            }
        }
    }

    suspend fun after(db: SQLiteConnection, account: String, profile: String, lease: String) {
        val old = original ?: return
        if (binding != identity(account, profile, lease)) return stop()
        val result = withTimeoutOrNull(READ_MS) {
            val reader = Reader(key, account, profile) { sql, read -> db.prepare(sql).use(read) }
            reader.compare(old)
        } ?: return
        synchronized(this) { if (status.value.enabled) pending = result }
    }

    fun opened() {
        if (!status.value.enabled || status.value.migration != Step.WAITING) return
        val fallback = if (original == null && !readFailed) Step.UNAVAILABLE else Step.INCONCLUSIVE
        status.update {
            if (!it.enabled) it else pending?.takeUnless { readFailed }
                ?: Status(true, fallback, fallback, fallback, fallback, fallback, fallback)
        }
    }

    suspend fun completed(db: AutPlayDatabase, account: String, profile: String, lease: String, supportsWave: Boolean?) {
        if (supportsWave == false || !status.value.enabled || status.value.repeatSync != Step.WAITING) return
        // A fresh worker may finish an upload-only continuation without any capability response.
        inspect(db, account, profile, lease, append = null, knownCapability = supportsWave != null)
    }

    suspend fun extended(db: AutPlayDatabase, account: String, profile: String, lease: String, append: WaveAppendCheck) {
        if (!status.value.enabled || status.value.extension != Step.WAITING) return
        inspect(db, account, profile, lease, append)
    }

    fun extensionInBackground(db: AutPlayDatabase, settings: NonSecretSettings, append: WaveAppendCheck) {
        if (status.value.extension != Step.WAITING) return
        jobs.launch {
            extended(db, settings.activeUserId?.value ?: return@launch, settings.activeServerProfileId?.value ?: return@launch,
                settings.m5Binding?.bindingCommitId ?: return@launch, append)
        }
    }

    private suspend fun inspect(db: AutPlayDatabase, account: String, profile: String, lease: String,
        append: WaveAppendCheck?, knownCapability: Boolean = true) {
        val extension = append != null
        lock.withLock {
            val old = original ?: return
            val state = status.value
            if (!state.enabled || state.migration != Step.MATCH) return
            // A second callback may have been queued before a terminal result was published.
            if (extension && state.extension != Step.WAITING) return
            if (!extension && state.repeatSync != Step.WAITING) return
            var result: ByteBuffer? = null
            try {
                if (binding != identity(account, profile, lease)) return stop()
                check(knownCapability && append?.unchanged != false)
                result = withTimeoutOrNull(READ_MS) {
                    db.withReadTransaction {
                        val reader = Reader(key, account, profile) { sql, read -> usePrepared(sql) { read(it) } }
                        if (extension) reader.extension(old) else reader.synced(old)
                    }
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
            synchronized(this) {
                if (!status.value.enabled) return
                val check = if (result != null) Step.MATCH else Step.INCONCLUSIVE
                status.value = when {
                    extension -> state.copy(extension = check)
                    result == null && synced == null ->
                        state.copy(sync = Step.INCONCLUSIVE, repeatSync = Step.INCONCLUSIVE)
                    synced == null -> {
                        synced = result
                        state.copy(sync = check)
                    }
                    else -> state.copy(repeatSync = if (result == synced) Step.MATCH else Step.INCONCLUSIVE)
                }
            }
        }
    }
}

private data class Wave(val header: ByteBuffer, val context: ByteBuffer, val entries: List<ByteBuffer>)
private data class Before(val wave: Wave?, val history: ByteBuffer, val required: Set<ByteBuffer>)
private typealias Query = suspend (String, (SQLiteStatement) -> Unit) -> Unit

private fun digest(key: ByteArray) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
private fun Mac.finish() = ByteBuffer.wrap(doFinal())
private fun Mac.field(text: String) {
    check(text.length <= 8192)
    val bytes = text.toByteArray(Charsets.UTF_8)
    update(ByteBuffer.allocate(4).putInt(bytes.size).array())
    update(bytes)
}

private class Reader(
    private val key: ByteArray, private val account: String, private val profile: String, private val query: Query,
) {
    private val start = System.nanoTime()
    private var budget = 48_000
    private val scoped = " FROM portable_account_scope WHERE account_id=?1 AND profile_id=?2"
    private val active = " FROM queue_snapshot WHERE server_profile_id=?2 AND is_active=1"
    private val portable = " FROM portable_account_record WHERE account_id=?1 AND kind='LISTENING'"
    private val aliases = " FROM portable_listening_alias a JOIN portable_account_record r ON a.account_id=r.account_id" +
        " AND a.record_id=r.record_id WHERE a.account_id=?1 AND r.kind='LISTENING'"

    private suspend fun rows(sql: String, read: (SQLiteStatement) -> Unit) {
        query(sql) { s ->
            if ("?1" in sql) s.bindText(1, account)
            if ("?2" in sql) s.bindText(2, profile)
            while (s.step()) {
                check(--budget >= 0 && System.nanoTime() - start < READ_MS * 1_000_000L)
                read(s)
            }
        }
    }

    suspend fun one(sql: String): Boolean {
        var count = 0
        var yes = false
        rows(sql) { count++; yes = it.getLong(0) == 1L }
        return count == 1 && yes
    }

    private fun Mac.put(s: SQLiteStatement) {
        update(0x7e.toByte())
        repeat(s.getColumnCount()) { col ->
            if (s.isNull(col)) update(0.toByte()) else {
                update(1.toByte())
                field(s.getText(col))
            }
        }
    }

    private suspend fun hash(vararg sql: String): ByteBuffer {
        val mac = digest(key)
        for (statement in sql) {
            mac.update(0x7f.toByte())
            rows(statement) { mac.put(it) }
        }
        return mac.finish()
    }

    private suspend fun wave(): Wave? {
        if (!one("SELECT count(*)=1$active AND queue_type='USER' AND instr(source_context_id,'PERSONAL_WAVE_V1|'||?1||'|')=1"))
            return null
        val context = hash("SELECT queue_snapshot_id,source_context_id,listening_context$active")
        val header = hash("SELECT current_entry_id,current_position_ms,shuffle_mode,repeat_mode,seed,generation_version$active")
        val entries = mutableListOf<ByteBuffer>()
        val mac = digest(key)
        rows("SELECT queue_entry_id,local_user_track_ref_id,position,source_origin,source_audio_policy FROM queue_entry " +
            "WHERE queue_snapshot_id IN (SELECT queue_snapshot_id$active) ORDER BY position,queue_entry_id") {
            check(entries.size < 4096 && it.getLong(2) == entries.size.toLong())
            mac.put(it)
            entries.add(mac.finish())
        }
        check(entries.isNotEmpty() && one("SELECT count(*)=1$active AND EXISTS (SELECT 1 FROM queue_entry e " +
            "WHERE e.queue_snapshot_id=queue_snapshot.queue_snapshot_id AND e.queue_entry_id=queue_snapshot.current_entry_id)"))
        return Wave(header, context, entries)
    }

    // Schema 24 lacks wave columns. Mirror localListeningPage's identity and ownership rules only.
    private val localListens = """
        WITH retained(id,played,created) AS (
            SELECT listening_event_id,played_ms,created_at_ms FROM listening_event WHERE server_profile_id=?2
            UNION ALL
            SELECT listening_event_id,played_ms,created_at_ms FROM portable_listening_pending WHERE server_profile_id=?2
        )
        SELECT e.id,e.played,o.materialized_event_id FROM retained e
        LEFT JOIN local_mutation_outbox o ON o.local_change_id=e.id
        WHERE e.created >= (SELECT owner_since_ms$scoped)
        UNION ALL
        SELECT o.local_change_id,json_extract(o.payload_json,'$.played_ms'),o.materialized_event_id
        FROM local_mutation_outbox o JOIN user_track_ref u
          ON u.local_user_track_ref_id=json_extract(o.payload_json,'$.local_user_track_ref_id')
        WHERE o.event_type='LISTENING_EVENT_RECORDED' AND u.server_profile_id=?2
          AND o.occurred_at_ms >= (SELECT owner_since_ms$scoped)
          AND o.materialization_state=CASE WHEN ?2='legacy-unscoped' THEN 'UNMATERIALIZED' ELSE 'MATERIALIZED' END
          AND NOT EXISTS (SELECT 1 FROM retained e WHERE e.id=o.local_change_id)
          AND NOT EXISTS (
              SELECT 1 FROM portable_listening_alias a WHERE a.account_id=?1 AND a.event_id=o.local_change_id
              AND (o.materialized_event_id IS NULL OR EXISTS (
                  SELECT 1 FROM portable_listening_alias b WHERE b.account_id=a.account_id
                  AND b.record_id=a.record_id AND b.event_id=o.materialized_event_id
              ))
          )
        ORDER BY 1
    """

    private suspend fun history(): ByteBuffer = hash(
        "SELECT owner_since_ms$scoped",
        localListens,
        "SELECT listening_event_id,local_user_track_ref_id,server_recording_id,started_at_ms,played_ms,track_duration_ms," +
            "completion_ratio,event_origin,context,excluded_from_taste,session_start_position_ms,session_end_position_ms," +
            "variation_surface,variation_kind FROM listening_event WHERE server_profile_id=?2 ORDER BY listening_event_id",
        "SELECT listening_event_id,local_user_track_ref_id,started_at_ms,played_ms,track_duration_ms,excluded_from_taste," +
            "event_origin,context FROM portable_listening_pending WHERE server_profile_id=?2 ORDER BY listening_event_id",
        "SELECT local_user_track_ref_id,server_recording_key,play_session_count,listened_ms,last_started_at_ms " +
            "FROM listening_track_totals WHERE server_profile_id=?2 ORDER BY local_user_track_ref_id,server_recording_key",
        "SELECT record_id,content_hash,revision,document_json$portable ORDER BY record_id",
        "SELECT a.event_id,a.record_id$aliases ORDER BY a.event_id",
    )

    // Event ID aliases can be merged during handoff. The played time must follow every old ID.
    private suspend fun events(local: Boolean): Set<ByteBuffer> {
        val mac = digest(key)
        val events = hashSetOf<ByteBuffer>()
        fun event(id: String, played: String): ByteBuffer {
            mac.field(id)
            mac.field(played)
            return mac.finish()
        }
        fun link(a: String, b: String) {
            if (a == b) return
            mac.update(2.toByte())
            mac.field(minOf(a, b))
            mac.field(maxOf(a, b))
            events.add(mac.finish())
        }
        // Check both directions: the account record and the reverse index must agree.
        rows("SELECT r.record_id, j.value, a.record_id, json_extract(r.document_json,'$.played_ms') " +
            "FROM portable_account_record r LEFT JOIN json_each(r.document_json,'$.event_ids') j " +
            "LEFT JOIN portable_listening_alias a ON a.account_id=r.account_id AND a.event_id=j.value " +
            "WHERE r.account_id=?1 AND r.kind='LISTENING'") {
            check(!it.isNull(1) && !it.isNull(2) && !it.isNull(3) && it.getText(0) == it.getText(2))
            check(events.add(event(it.getText(1), it.getText(3))))
        }
        check(one("SELECT count(*)=${events.size} FROM portable_listening_alias WHERE account_id=?1"))
        // A merged play may gain aliases. The old aliases must continue to refer to one play.
        rows("SELECT a.event_id,b.event_id FROM portable_listening_alias a JOIN portable_listening_alias b " +
            "ON a.account_id=b.account_id AND a.record_id=b.record_id AND a.event_id<b.event_id WHERE a.account_id=?1") {
            link(it.getText(0), it.getText(1))
        }
        if (local) rows(localListens) {
            check(!it.isNull(1))
            val id = it.getText(0)
            val played = it.getText(1)
            events.add(event(id, played))
            if (!it.isNull(2)) {
                val materialized = it.getText(2)
                events.add(event(materialized, played))
                link(id, materialized)
            }
        }
        return events
    }

    suspend fun before(): Before {
        check(one("SELECT count(*)=1$scoped"))
        return Before(wave(), history(), events(true))
    }

    suspend fun compare(old: Before): Status {
        val wave = when {
            old.wave == null -> Step.UNAVAILABLE
            old.wave == wave() && one("SELECT count(*)=0$active AND active_wave_metadata_revision IS NOT NULL") -> Step.MATCH
            else -> Step.INCONCLUSIVE
        }
        val clean = listOf("listening_event", "portable_listening_pending").all {
            one("SELECT count(*)=0 FROM $it WHERE server_profile_id=?2 AND (wave_activity_id IS NOT NULL OR " +
                "wave_session_id IS NOT NULL OR wave_metadata_revision IS NOT NULL OR wave_end_reason IS NOT NULL)")
        } && one("SELECT count(*)=0$portable AND wave_started_at_ms IS NOT NULL")
        val history = when {
            !clean || old.history != history() -> Step.INCONCLUSIVE
            old.required.isEmpty() -> Step.UNAVAILABLE
            else -> Step.MATCH
        }
        val migrated = when {
            wave == Step.INCONCLUSIVE || history == Step.INCONCLUSIVE -> Step.INCONCLUSIVE
            wave == Step.UNAVAILABLE && history == Step.UNAVAILABLE -> Step.UNAVAILABLE
            else -> Step.MATCH
        }
        val ready = if (migrated == Step.MATCH) Step.WAITING else migrated
        return Status(true, migrated, wave, history, ready, ready, if (old.wave == null) Step.UNAVAILABLE else ready)
    }

    suspend fun synced(old: Before): ByteBuffer {
        val cursors = " FROM portable_account_cursor WHERE account_id=?1 AND profile_id=?2"
        check(one("SELECT count(*)=1$scoped"))
        check(one("SELECT count(*)=8$cursors AND complete=1 AND source IN ('pass','remote:records','remote:history'," +
            "'remote:preferences','remote:playlists','remote:playlist_entries','remote:tastes','remote:artist_preferences')"))
        check(one("SELECT count(*)=0$cursors AND complete=0 AND source IN ('wave-activity-retry','like-date-retry')"))
        check(one("SELECT count(*)=0 FROM portable_account_scope s WHERE s.account_id=?1 AND (SELECT count(*)" +
            "$cursors AND complete=1 AND source IN ('local:'||s.profile_id||':LISTENING','local:'||s.profile_id||':PREFERENCE'," +
            "'local:'||s.profile_id||':PLAYLIST','local:'||s.profile_id||':PLAYLIST_ENTRY','local:'||s.profile_id||':TASTE'))<>5"))
        check(one("SELECT count(*)=0 FROM portable_account_record r WHERE r.account_id=?1 AND r.revision > coalesce(" +
            "(SELECT uploaded_revision$cursors AND source=CASE WHEN r.kind='ARTIST_PREFERENCE' THEN 'artist-upload' " +
            "WHEN r.kind='ARTIST_EXCLUSION' THEN 'exclusion-upload' " +
            "WHEN r.kind IN ('MOMENT_LIST','MOMENT_ENTRY') THEN 'upload:moments_v1' ELSE 'upload' END),0)"))
        check(one("SELECT count(*)=0 FROM portable_listening_pending WHERE server_profile_id=?2 " +
            "AND created_at_ms >= (SELECT owner_since_ms$scoped)"))
        if (old.wave != null) verifyWave(old.wave, requireAddition = false)
        check(events(false).containsAll(old.required))
        return hash("SELECT record_id,content_hash,revision,document_json,wave_started_at_ms$portable ORDER BY record_id",
            "SELECT a.event_id,a.record_id$aliases ORDER BY a.event_id")
    }

    suspend fun extension(old: Before): ByteBuffer = verifyWave(requireNotNull(old.wave), requireAddition = true)

    private suspend fun verifyWave(start: Wave, requireAddition: Boolean): ByteBuffer {
        val next = requireNotNull(wave())
        // The listener may have played forward to reach the tail after both paused sync checks.
        // During an append the repository compares the actual before/after snapshot atomically.
        check(start.context == next.context)
        if (!requireAddition) check(start.header == next.header)
        if (!requireAddition && start.entries == next.entries) return next.context
        check(next.entries.size > start.entries.size && next.entries.subList(0, start.entries.size) == start.entries)
        check(one("SELECT count(*)=${next.entries.size} AND count(*)=count(DISTINCT coalesce(u.server_recording_id," +
            "u.local_recording_id,u.local_user_track_ref_id)) FROM queue_entry e JOIN user_track_ref u USING(local_user_track_ref_id) " +
            "WHERE u.server_profile_id=?2 AND e.queue_snapshot_id IN (SELECT queue_snapshot_id$active)"))
        return next.context
    }
}
