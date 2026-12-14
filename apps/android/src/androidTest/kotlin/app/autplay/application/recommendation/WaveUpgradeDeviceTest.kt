package app.autplay.application.recommendation

import androidx.core.content.pm.PackageInfoCompat
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AutPlayRuntime
import app.autplay.application.playback.OrdinaryQueueReplacementGuard
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.server.ServerFeatureRepository
import app.autplay.application.server.ServerRecommendationResult
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.entity.ArtistCreditNameProjectionEntity
import app.autplay.data.local.entity.ArtistCreditProjectionEntity
import app.autplay.data.local.entity.ArtistProjectionEntity
import app.autplay.data.local.entity.CatalogArtistCreditLinkEntity
import app.autplay.data.local.entity.CatalogArtistCreditLinkOwnerEntity
import app.autplay.data.local.entity.QueueEntryEntity
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in. Requires the synthetic 1.1.6 QA installation and the loopback recommendation fixture. */
@RunWith(AndroidJUnit4::class)
class WaveUpgradeDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val db by lazy { AutPlayRuntime.database(context) }
    private val profile = ServerProfileId("11111111-1111-4111-8111-111111111111")
    private val user = UserId("22222222-2222-4222-8222-222222222222")
    private val device = DeviceId("33333333-3333-4333-8333-333333333333")
    private val library get() = db.libraryDao()
    private val credentials = object : CredentialStore {
        override suspend fun read(profileId: ServerProfileId): ByteArray? = if (profileId == profile)
            SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope("wave-fixture", null, 0)) else null
        override suspend fun write(profileId: ServerProfileId, material: ByteArray) = error("Unexpected rotation")
        override suspend fun clear(profileId: ServerProfileId) = Unit
    }
    private val origin = "http://127.0.0.1:18761"
    private val server by lazy { ServerFeatureRepository(origin, origin, profile, credentials) }
    private val rows = JSONArray()
    private val report = JSONObject().put("rows", rows)
    private val tracks = List(101) { id(1, it) }
    private val recordings = List(101) { id(2, it) }
    private fun id(digit: Int, i: Int) = UUID.fromString(
        digit.toString().repeat(8) + "-0000-4000-8000-" + i.toString().padStart(12, '0')).toString()

    private fun save(phase: String) {
        File(context.cacheDir, "wave-upgrade.json").writeText(report.put("phase", phase).toString())
    }

    private suspend fun migrated(): ClientEventBinding {
        val settings = applicationNonSecretSettingsStore(context).settings.first()
        check(settings.activeServerProfileId == profile && settings.activeUserId == user &&
            settings.deviceId == device && settings.serverBaseUrl == origin)
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        check(PackageInfoCompat.getLongVersionCode(info) == 56L && info.versionName == "1.1.7")
        val seed = JSONObject(File(context.filesDir, "wave-seed.json").readText())
        check(seed.getInt("versionCode") == 55 && seed.getInt("schema") == 24)
        val schema = db.useWriterConnection { connection ->
            connection.usePrepared("PRAGMA user_version") { check(it.step()); it.getLong(0) }
        }
        check(schema == 28L && db.queueDao().activeSnapshotOnce() == null)
        val cursor = requireNotNull(db.syncDao().cursor(profile.value))
        check(cursor.journalEpoch == seed.getString("journalEpoch") && cursor.journalLineageId == seed.getString("lineage"))
        val count = db.journalDao().eventCountForLineage(cursor.journalLineageId)
        check(count == 104 && count == seed.getInt("journalEvents"))
        check(library.preference(tracks[98])?.preference == "LIKED")
        for (i in tracks.indices) {
            check(library.entry(id(3, i))?.localUserTrackRefId == tracks[i])
            check(library.trackRef(tracks[i])?.serverRecordingId == recordings[i])
            check(db.localAudioDao().statesForPlayback(tracks[i], 1).single().status == "AVAILABLE")
        }
        for (i in 99..100) {
            val value = requireNotNull(db.historyDao().event(profile.value, id(4, i)))
            check(value.playedMs == 60_000L && value.localUserTrackRefId == tracks[i] &&
                value.startedAtMs == seed.getLong("playedAt") - (100 - i) * 65_000L)
        }
        val now = System.currentTimeMillis()
        val recent = library.recentWaveListens(profile.value, now - 86_400_000, now).map { tracks.indexOf(it.refId) }
        report.put("schema", schema).put("journal", count).put("liked", 98).put("tracks", tracks.size)
            .put("recent", JSONArray(recent)).put("lineagePreserved", true)
        check(recent == listOf(99, 100)) { "History did not reach the recommendation projection" }
        return ClientEventBinding(user, device, profile, LocalId(cursor.journalEpoch))
    }

    private suspend fun credits(byId: Boolean) {
        val members = tracks.take(32)
        val artist = id(8, 0)
        if (byId) db.withWriteTransaction {
            val catalog = db.catalogProjectionDao()
            val credit = id(8, 1)
            fun next() = LocalId.random().value
            catalog.upsertArtists(listOf(ArtistProjectionEntity(
                next(), profile.value, artist, "Joji", null, null, null, null, null, 1, 1)))
            catalog.upsertArtistCredits(listOf(ArtistCreditProjectionEntity(next(), profile.value, credit, "Joji", 1, 1)))
            catalog.upsertArtistCreditNames(listOf(
                ArtistCreditNameProjectionEntity(next(), profile.value, credit, artist, 1, "Joji", "", "PRIMARY")))
            for ((i, track) in members.withIndex()) {
                val ref = requireNotNull(library.trackRef(track))
                library.upsertTrackRef(ref.copy(rawArtist = "Credit $i"))
                val scope = next()
                catalog.upsertArtistCreditLinks(listOf(CatalogArtistCreditLinkEntity(
                    next(), profile.value, "RECORDING", recordings[i], credit, scope, 1, 0, true, 1, 0, 1)))
                catalog.upsertArtistCreditLinkOwners(listOf(CatalogArtistCreditLinkOwnerEntity(
                    next(), profile.value, "RECORDING", recordings[i], scope, recordings[i])))
            }
        }
        val candidates = library.waveRecordings(profile.value, tracks)
        val keys = waveArtistKeys(candidates)
        val expected = if (byId) "id:$artist" else "name:joji"
        check(keys.size == 101 && keys.filterValues { it == expected }.keys == members.toSet())
        val names = candidates.filter { it.refId in members }.map { it.artist }.distinct().size
        check(names == if (byId) 32 else 3)
        report.put("creditNames", names).put("artistMembers", members.size)
    }

    private fun indices(entries: List<QueueEntryEntity>) = entries.map { tracks.indexOf(it.localUserTrackRefId) }

    private fun verifyOrigin(entries: List<QueueEntryEntity>, source: String, request: String?) {
        check(entries.isNotEmpty())
        for (entry in entries) {
            if (source == "local") {
                check(entry.sourceOrigin == "WAVE" && entry.recommendationRequestId == null)
            } else {
                check(entry.sourceOrigin == "RECOMMENDED" && entry.recommendationRequestId == request)
                val attribution = JSONObject(requireNotNull(entry.recommendationAttributionJson))
                check(attribution.getString("source") == source)
                check(attribution.getString("recording_id") == recordings[tracks.indexOf(entry.localUserTrackRefId)])
            }
        }
    }

    private fun raw(row: JSONObject, field: String, request: String, order: List<String>) {
        val raw = order.map(recordings::indexOf)
        row.put(field + "Request", request).put(field, JSONArray(raw))
        check(raw.size == 50 && raw.distinct().size == raw.size && -1 !in raw)
    }

    private suspend fun checkReplay(response: ServerRecommendationResult) {
        val exact = server.exactRecommendationReplay(response.requestId)
        val replay = server.algorithmicRecommendationReplay(response.requestId)
        check(exact.replay == "exact" && replay.replay == "algorithmic")
        check(exact.items == response.items && replay.items == response.items)
    }

    private suspend fun runMode(mode: String, owner: ClientEventBinding, row: JSONObject) = coroutineScope {
        val queue = PersonalWaveQueue(db)
        val repo = PlaybackPersistenceRepository(db)
        val active = db.queueDao().activeSnapshotOnce()
        val guard = OrdinaryQueueReplacementGuard(active?.queueSnapshotId, active?.queueType, profile.value)
        val online = mode == "live" || mode == "prepared"
        val startSource = if (online) "online" else if (mode == "pack") "offline_pack" else "local"
        row.put("mode", mode).put("firstSource", startSource)
        val deferred = CompletableDeferred<List<LocalId>>()
        // Local playback initially sees only 16 of 32 focus tracks and 32 alternatives plus recent listens.
        val hidden = if (mode == "local") (16..31).toList() + (64..98).toList() else emptyList()
        val audio = db.localAudioDao()
        val rest = hidden.map { audio.statesForPlayback(tracks[it], 1).single() }
        var first: ServerRecommendationResult? = null
        suspend fun fetch(wave: PersonalWaveSession): ServerRecommendationResult {
            check(online && first == null)
            return server.startWave(wave).also { result ->
                raw(row, "raw", result.requestId, result.items.map { it.recordingId })
                first = result
            }
        }
        if (mode == "pack") {
            val pack = OfflineRecommendationRepository(db).refreshPack(owner,
                OkHttpRecommendationPackTransport("$origin/api/v1", credentials), System.currentTimeMillis(),
                RecommendationPackFetchRequest(limit = 50, seed = 41))
            check(!pack.isStale)
            raw(row, "raw", pack.recommendationRequestId, pack.items.sortedBy { it.packPosition }.map { it.recordingId })
        }
        if (hidden.isNotEmpty()) db.withWriteTransaction { rest.forEach { audio.upsertState(it.copy(status = "MISSING")) } }
        val preparation = if (mode == "prepared") launch {
            queue.prepare(owner, { _, wave -> fetch(wave) }) { deferred.complete(it) }
        } else null
        val snapshot = try {
            if (preparation != null) withTimeout(15_000) { deferred.await() }
            requireNotNull(queue.start(owner, guard, online, { true }) { _, wave ->
                check(mode == "live")
                fetch(wave)
            })
        } finally {
            preparation?.cancelAndJoin()
            if (hidden.isNotEmpty()) db.withWriteTransaction { rest.forEach { audio.upsertState(it) } }
        }
        val initial = db.queueDao().entries(snapshot.value, 200)
        val ids = indices(initial)
        row.put("first", JSONArray(ids))
        verifyOrigin(initial, startSource, if (mode == "local") null else row.getString("rawRequest"))
        if (mode == "prepared") check(deferred.await().map { it.value } == initial.take(3).map { it.localUserTrackRefId })
        if (online) {
            checkReplay(requireNotNull(first))
            row.put("replay", true)
        }
        save("refill")
        val request = requireNotNull(repo.prepareWaveContinuation(requireNotNull(repo.restoreActive()), owner))
        val excluded = request.excludedRecordingIds.map(recordings::indexOf)
        check(excluded.size == ids.size && excluded.toSet() == ids.toSet())
        row.put("excluded", JSONArray(excluded))
        val next = if (online) server.continueWave(request.session, request.excludedRecordingIds) else null
        if (next != null) raw(row, "next", next.requestId, next.items.map { it.recordingId })
        val more = repo.extendWave(snapshot.value, initial.last().queueEntryId, initial.size, owner, online, next)
        row.put("more", JSONArray(indices(more))).put("moreSource", if (online) "online" else "local")
        verifyOrigin(more, if (online) "online" else "local", next?.requestId)
        // Offline the remaining 51 tracks include 35 alternatives. The first 20 may be all alternatives.
        // Observe the next page too, to exercise artist spacing when the artist really comes back.
        val continuation = if (online) emptyList() else {
            val extra = repo.extendWave(snapshot.value, more.last().queueEntryId, ids.size + more.size, owner, false)
            row.put("secondMore", JSONArray(indices(extra)))
            check(extra.size == 20)
            verifyOrigin(extra, "local", null)
            indices(extra)
        }
        val added = indices(more) + continuation
        val all = ids + added
        check(indices(db.queueDao().entries(snapshot.value, 200)) == all)
        var current = 0
        var longest = 0
        for (index in all) {
            current = if (index in 0..31) current + 1 else 0
            longest = maxOf(longest, current)
        }
        row.put("longest", longest).put("recentRepeats", all.count { it >= 99 })
            .put("duplicates", all.size - all.distinct().size)
            .put("join", JSONArray(listOf(ids.last(), all[ids.size])))
        check(ids.size in 48..50 && more.size == 20 && all.distinct().size == all.size)
        check(all.all { it in 0..98 } && longest == 1)
        check(ids.any { it < 32 } && added.any { it < 32 })
        save("checked")
    }

    @Test fun firstWaveAfterInPlaceUpgrade(): Unit = runBlocking {
        val key = InstrumentationRegistry.getArguments().getString("waveUpgrade")
        assumeTrue(context.packageName == "app.autplay.qa.musicshare" && key in setOf("name", "catalog"))
        check(!File(context.cacheDir, "wave-upgrade.json").exists())
        report.put("key", key)
        save("migrating")
        try {
            val owner = migrated()
            save("credits")
            credits(key == "catalog")
            for (mode in listOf("live", "prepared", "local", "pack")) {
                val row = JSONObject()
                rows.put(row)
                save("start")
                runMode(mode, owner, row)
            }
            save("done")
        } catch (failure: Throwable) {
            report.put("failure", failure.javaClass.simpleName)
            save(report.getString("phase"))
            throw failure
        }
    }
}
