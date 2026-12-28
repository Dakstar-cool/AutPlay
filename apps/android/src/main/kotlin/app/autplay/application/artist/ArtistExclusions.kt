package app.autplay.application.artist

import androidx.room3.withReadTransaction
import androidx.room3.withWriteTransaction
import app.autplay.application.portableaccount.PortableAccountDataCodec as Codec
import app.autplay.application.portableaccount.PortableAccountDataRepository as Records
import app.autplay.application.portableaccount.PortableDataRecord
import app.autplay.application.portableaccount.ArtistExclusionRule
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.DeviceArtistExclusion
import app.autplay.data.security.BindingAuthorityWriteGate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

internal data class ExclusionArtist(
    val id: String,
    val name: String,
    val portable: Boolean,
    internal val profile: String,
    internal val account: String?,
    internal val localId: String?,
    internal val track: String?,
)

/** Only complete owner-visible credits and attested MBIDs are identities. Never compare display text. */
internal class ArtistExclusions(private val database: AutPlayDatabase) {
    private val dao = database.artistExclusions()
    private val records = Records(database)

    private suspend fun owner(profile: String): String? =
        if (profile == Records.STANDALONE_PROFILE) null else database.portableAccountDao().scope(profile)?.accountId

    private fun key(mbid: String?): String? = mbid?.takeIf {
        it != Codec.ZERO_ID && runCatching { Codec.uuid(it) }.isSuccess
    }?.let { "mb:$it" }

    private fun record(account: String, key: String, excluded: Boolean, counter: Long): PortableDataRecord {
        val rule = ArtistExclusionRule(key, counter, excluded)
        return Codec.checked(rule.recordId(account), Codec.ARTIST_EXCLUSION, rule.document())
    }

    private suspend fun remote(account: String?): Map<String, ArtistExclusionRule> {
        if (account == null) return emptyMap()
        return dao.portable(account).associate { row ->
            val rule = ArtistExclusionRule.decode(Json.parseToJsonElement(row.documentJson).jsonObject)
            check(rule.recordId(account) == row.recordId) { "ACCOUNT_RECORD_IDENTITY_CONFLICT" }
            rule.artistId to rule
        }
    }

    private data class Link(val key: String, val name: String)
    private data class Rules(
        val local: Map<String, DeviceArtistExclusion>,
        val links: Map<String, Link>,
        val portable: Map<String, ArtistExclusionRule>,
    )

    /** A ranking page may arrive between sync passes. Project the same winners for the
     * picker, removal dialog, playback and durable promotion, including multiple aliases. */
    private suspend fun rules(profile: String, account: String?, picker: Boolean = false): Rules {
        val local = dao.rules(profile).filter { it.accountId == account }.associateBy { it.artistId }
        val portable = remote(account).toMutableMap()
        val links = mutableMapOf<String, Link>()
        if (account != null && (picker || local.isNotEmpty() || portable.isNotEmpty())) {
            for (row in local.values) {
                row.musicBrainzKey?.let { links[row.artistId] = Link(it, row.name) }
            }
            for (artist in dao.resolved(profile, account)) {
                val verified = key(artist.mbid) ?: continue
                links[artist.id] = Link(verified, artist.name)
                val row = local[artist.id] ?: continue
                if (row.musicBrainzKey != null) continue
                val pending = ArtistExclusionRule(verified, row.counter, row.excluded)
                portable[verified] = portable[verified]?.merge(pending) ?: pending
            }
        }
        return Rules(local, links, portable)
    }

    private fun distinguish(artists: List<ExclusionArtist>): List<ExclusionArtist> {
        val counts = artists.groupingBy { it.name }.eachCount()
        return artists.map { artist ->
            if (counts.getValue(artist.name) == 1) artist
            else artist.copy(name = artist.name + " · " + artist.id.takeLast(8))
        }
    }

    suspend fun artists(profileId: String?, trackId: String): List<ExclusionArtist> = database.withReadTransaction {
        val profile = profileId ?: Records.STANDALONE_PROFILE
        val account = owner(profile)
        val links = rules(profile, account, picker = true).links
        val choices = dao.credits(profile, listOf(trackId)).mapNotNull { credit ->
            if (credit.name.isBlank() || credit.artistId.isBlank()) return@mapNotNull null
            val stable = links[credit.artistId]?.key
            ExclusionArtist(stable ?: credit.artistId, credit.name, stable != null, profile, account, credit.artistId, trackId)
        }.distinctBy { it.id }
        distinguish(choices)
    }

    suspend fun excluded(profileId: String?): List<ExclusionArtist> = database.withReadTransaction {
        val profile = profileId ?: Records.STANDALONE_PROFILE
        val account = owner(profile)
        val state = rules(profile, account)
        val result = state.local.values.filter { it.artistId !in state.links && it.excluded }.map { row ->
            ExclusionArtist(row.artistId, row.name, false, profile, account, row.artistId, null)
        }.toMutableList()
        val labels = state.links.entries.associateBy { it.value.key }
        for ((id, rule) in state.portable) {
            if (!rule.excluded) continue
            val linked = labels[id]
            result += ExclusionArtist(id, linked?.value?.name ?: id, true, profile, account, linked?.key, null)
        }
        distinguish(result).sortedBy { it.name }
    }

    suspend fun setExcluded(profileId: String?, artist: ExclusionArtist, excluded: Boolean, valid: () -> Boolean = { true }) {
        BindingAuthorityWriteGate.serialized {
            database.withWriteTransaction {
                val profile = profileId ?: Records.STANDALONE_PROFILE
                val account = owner(profile)
                check(valid() && profile == artist.profile && account == artist.account)
                val state = rules(profile, account, picker = excluded)
                val before = state.local[artist.localId]
                val target = if (artist.portable) artist.id else state.links[artist.localId]?.key
                if (excluded) {
                    check(artist in artists(profileId, requireNotNull(artist.track)))
                } else if (artist.portable) {
                    check(state.portable[artist.id]?.excluded == true)
                } else {
                    // The dialog may still show a local rule while its first verified page arrives.
                    check(before != null && before.artistId == artist.id && before.musicBrainzKey == null && before.excluded)
                }
                check(valid())
                if (target != null) {
                    requireNotNull(account)
                    persistLinks(profile, account, state, target)
                    val current = state.portable[target]
                    if ((current?.excluded ?: false) != excluded) {
                        records.upsert(account, record(account, target, excluded, (current?.counter ?: 0L) + 1L))
                    }
                } else if ((before?.excluded ?: false) != excluded) {
                    val counter = (before?.counter ?: 0L) + 1
                    check(counter in 1..ArtistExclusionRule.MAX_COUNTER)
                    dao.put(DeviceArtistExclusion(profile, artist.id, account, null, artist.name, counter, excluded))
                }
                check(valid())
            }
        }
    }

    /** Retain the original edit counter. Acquiring an MBID is not another user action. */
    internal suspend fun bindVerified(account: String, profile: String) = database.withWriteTransaction {
        check(owner(profile) == account)
        persistLinks(profile, account, rules(profile, account))
    }

    private suspend fun persistLinks(profile: String, account: String, state: Rules, target: String? = null) {
        val promoted = mutableSetOf<String>()
        for ((id, link) in state.links) {
            if (target != null && target != link.key) continue
            val before = state.local[id]
            if (before != null && before.musicBrainzKey == null && promoted.add(link.key)) {
                val winner = state.portable.getValue(link.key)
                records.upsert(account, record(account, link.key, winner.excluded, winner.counter))
            }
            if (before == null && link.key !in state.portable && target == null) continue
            val mapping = DeviceArtistExclusion(profile, id, account, link.key, link.name, 0, false)
            if (mapping != before) dao.put(mapping)
        }
    }

    suspend fun blockedTracks(profileId: String?, trackIds: List<String>): Set<String> {
        if (trackIds.isEmpty()) return emptySet()
        return database.withReadTransaction {
            val profile = profileId ?: Records.STANDALONE_PROFILE
            val account = owner(profile)
            val state = rules(profile, account)
            if (state.local.isEmpty() && state.portable.isEmpty()) return@withReadTransaction emptySet()
            val blocked = mutableSetOf<String>()
            for (ids in trackIds.distinct().chunked(400)) {
                for (credit in dao.credits(profile, ids)) {
                    val mb = state.links[credit.artistId]?.key
                    val denied = if (mb == null) state.local[credit.artistId]?.excluded else state.portable[mb]?.excluded
                    if (denied == true) blocked += credit.trackId
                }
            }
            blocked
        }
    }

    // A normal listening upload also writes portable_account_record. It must not rebuild the queue.
    fun changes(profileId: String?): Flow<Unit> = combine(
        dao.observeRevision(profileId ?: Records.STANDALONE_PROFILE).distinctUntilChanged(),
        database.invalidationTracker.createFlow(
            "device_artist_exclusion", "catalog_page", "catalog_artist_credit_link", "artist_credit_projection",
            "artist_credit_name_projection", "catalog_artist_credit_link_owner", "artist_projection",
        ),
    ) { _, _ -> }

    /** The service supplies Media3 order (including shuffle). Keep Room order and entry IDs intact. */
    suspend fun pruneUpcoming(
        profileId: String?, snapshotId: String, currentEntry: String, upcoming: List<String>,
    ): Set<String> = database.withWriteTransaction {
        val queue = database.queueDao()
        val snapshot = queue.activeSnapshotOnce() ?: return@withWriteTransaction emptySet()
        if (snapshot.queueSnapshotId != snapshotId || snapshot.serverProfileId != profileId ||
            snapshot.currentEntryId != currentEntry || snapshot.queueType !in setOf("USER", "LIBRARY", "SEARCH", "PLAYLIST")
        ) return@withWriteTransaction emptySet()
        val ids = upcoming.toHashSet()
        ids.remove(currentEntry)
        val all = queue.entries(snapshotId, 10_000)
        val future = all.filter { it.automatic && it.queueEntryId in ids }
        val denied = blockedTracks(profileId, future.map { it.localUserTrackRefId })
        val remove = future.filter { it.localUserTrackRefId in denied }.map { it.queueEntryId }.toSet()
        if (remove.isNotEmpty()) {
            val remaining = all.filterNot { it.queueEntryId in remove }
            queue.deleteEntriesForSnapshot(snapshotId)
            queue.insertEntries(remaining.mapIndexed { index, row -> row.copy(position = index.toLong()) })
        }
        remove
    }
}
