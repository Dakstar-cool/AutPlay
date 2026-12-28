package app.autplay.application.portableaccount

import android.os.Build
import androidx.room3.useWriterConnection
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.artist.ArtistExclusions
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.security.CredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.domain.ServerProfileId
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * I16. Run on two dedicated emulators with a disposable Sona on adb reverse tcp:49186.
 * Stages in order: A publish, B remove, A replay, B converge, A verify, B verify.
 * Only temporary credentials and synthetic credits are used. No application profile is changed.
 */
@RunWith(AndroidJUnit4::class)
class ArtistExclusionSonaTest {
    @Test fun syncAcrossInstallations(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val stage = args.getString("i16Stage")
        assumeTrue(stage != null)
        check(Build.HARDWARE in setOf("ranchu", "goldfish", "ranchu64"))
        val run = UUID.fromString(args.getString("i16Run")).toString()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = File(context.noBackupFilesDir, "i16-client.txt").readLines()
        require(fixture.size == 3)
        val account = UUID.fromString(fixture[0]).toString()
        val device = UUID.fromString(fixture[1]).toString()
        val scope = ServerProfileId(portableUuidV5(device, "profile"))
        val credentials = object : CredentialStore {
            val encoded = SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope(fixture[2], null, 0))
            override suspend fun read(profileId: ServerProfileId) = if (profileId == scope) encoded.copyOf() else null
            override suspend fun write(profileId: ServerProfileId, material: ByteArray) = error("Unexpected rotation")
            override suspend fun clear(profileId: ServerProfileId) = error("Unexpected clear")
        }
        val name = "i16-$run.db"
        val db = AutPlayDatabase.open(context, name)
        try {
            val client = Client(db, account, device, run, credentials)
            when (stage) {
                "publish" -> client.publish()
                "remove" -> client.remove()
                "replay" -> client.replay()
                "converge" -> client.converge()
                "verify" -> client.verify()
                else -> error("Unknown I16 stage")
            }
        } finally {
            credentials.encoded.fill(0)
            db.close()
        }
    }

    private class Client(
        val db: AutPlayDatabase,
        val account: String,
        device: String,
        val run: String,
        val credentials: CredentialStore,
    ) {
        val profile = portableUuidV5(device, "profile")
        val track = portableUuidV5(device, "track")
        val artist = portableUuidV5(device, "artist")
        val mbid = portableUuidV5(run, "mbid")
        val key = "mb:$mbid"
        val tie = "mb:" + portableUuidV5(run, "tie")
        val repo = PortableAccountDataRepository(db)
        val editor = ArtistExclusions(db)
        val source = PortableAccountDataCodec.EXCLUSIONS_SOURCE
        val start = PortableDataCursor("1970-01-01T00:00:00Z", PortableAccountDataCodec.ZERO_ID)
        val filler = (1..31).map { record("mb:" + portableUuidV5(run, "page-$it"), 1, true) }

        fun record(id: String, counter: Long, excluded: Boolean): PortableDataRecord {
            val rule = ArtistExclusionRule(id, counter, excluded)
            return PortableAccountDataCodec.checked(rule.recordId(account), "ARTIST_EXCLUSION", rule.document())
        }

        fun transport(prefix: String = "") = OkHttpPortableAccountDataTransport(
            "http://127.0.0.1:49186$prefix/api/v1", ServerProfileId(profile), credentials,
        )

        suspend fun seed() {
            repo.persistOwnership(account, profile)
            db.useWriterConnection { writer ->
                suspend fun insert(sql: String) = writer.usePrepared(sql) { it.step() }
                insert("""INSERT INTO user_track_ref(local_user_track_ref_id,server_recording_id,
                    resolution_status,sync_state,last_local_sequence,created_at_ms,updated_at_ms,server_profile_id)
                    VALUES('$track','$track','RESOLVED','LOCAL_ONLY',0,1,1,'$profile')""")
                insert("INSERT INTO artist_credit_projection VALUES('$track','$profile','$track',NULL,1,1,NULL)")
                insert("""INSERT INTO catalog_artist_credit_link VALUES(
                    '$track','$profile','RECORDING','$track','$track','scope',1,1,1,1,1,1,NULL)""")
                insert("""INSERT INTO catalog_artist_credit_link_owner VALUES(
                    '$track','$profile','RECORDING','$track','scope','$track')""")
                insert("""INSERT INTO artist_projection VALUES(
                    '$artist','$profile','$artist','Test artist',NULL,NULL,NULL,NULL,'CONFIRMED',1,1,NULL)""")
                insert("""INSERT INTO artist_credit_name_projection VALUES(
                    '$artist','$profile','$track','$artist',0,'Test artist','', 'PERFORMER')""")
                insert("""INSERT INTO catalog_page VALUES(
                    '$profile','ranking-v2:$account:$artist','{"artist_mbid":"$mbid","artist_mbid_confirmed":true}',1)""")
            }
        }

        // Every continuation gets a new HTTP transport, as in PortableAccountDataWorker.
        suspend fun sync(prefix: String = "") {
            repeat(8) {
                val sync = PortableAccountDataSync(repo, transport(prefix))
                if (sync.run(account, profile) == PortableAccountDataSyncOutcome.COMPLETE) return
            }
            error("The account sync did not finish")
        }

        suspend fun expect(rule: PortableDataRecord) {
            val stored = requireNotNull(db.portableAccountDao().record(account, rule.recordId))
            assertEquals(rule, PortableAccountDataRepository.decode(stored))
        }

        suspend fun blocked(): Boolean = track in editor.blockedTracks(profile, listOf(track))

        suspend fun publish() {
            seed()
            val before = transport().download(account, source, start)
            assertTrue(before.records.isEmpty())
            val candidate = editor.artists(profile, track).single()
            assertTrue(candidate.portable)
            assertEquals(key, candidate.id)
            editor.setExcluded(profile, candidate, true)
            assertTrue(blocked())
            val pending = requireNotNull(repo.exclusionPage(account, profile))
            assertEquals(listOf(record(key, 1, true)), pending.records)
            for (prefix in listOf("/legacy", "/readonly")) {
                sync(prefix)
                assertEquals(pending, repo.exclusionPage(account, profile))
                assertNull(repo.uploadPage(account, profile))
                assertNull(repo.uploadPage(account, profile, artistPreferences = true))
            }
            sync()
            assertNull(repo.exclusionPage(account, profile))
            val published = transport().download(account, source, start)
            assertEquals(pending.records, published.records)
            repo.beginPass(account, profile)
            repo.applyPage(account, profile, source, published)
            repo.finishPass(account, profile)
            repo.beginPass(account, profile)
            val current = repo.cursor(account, profile, "remote:$source")
            assertFalse(current.complete)
            repo.applyPage(account, profile, source, before)
            assertEquals(current, repo.cursor(account, profile, "remote:$source"))
            sync()
        }

        suspend fun remove() {
            seed()
            val oldPage = transport().download(account, source, start)
            assertEquals(listOf(record(key, 1, true)), oldPage.records)
            sync()
            assertTrue(blocked())
            val entry = editor.excluded(profile).single { it.id == key }
            editor.setExcluded(profile, entry, false)
            assertFalse(blocked())
            repo.mergeRecords(account, listOf(record(tie, 2, false)))
            sync()
            val newerPage = transport().download(account, source, start)
            assertEquals(setOf(record(key, 2, false), record(tie, 2, false)), newerPage.records.toSet())
            repo.beginPass(account, profile)
            repo.applyPage(account, profile, source, newerPage)
            val newest = repo.cursor(account, profile, "remote:$source")
            repeat(2) { repo.applyPage(account, profile, source, oldPage) }
            assertEquals(newest, repo.cursor(account, profile, "remote:$source"))
            expect(record(key, 2, false))
            assertFalse(blocked())
            sync()
        }

        suspend fun replay() {
            assertTrue(blocked())
            val http = transport()
            http.download(account, "records", start)
            // Redeliver A's first authenticated write twice after B has already removed it.
            repeat(2) {
                assertEquals(listOf(record(key, 2, false)), http.uploadExclusions(account, listOf(record(key, 1, true))))
            }
            repo.mergeRecords(account, listOf(record(tie, 2, true)) + filler)
            sync()
            expect(record(key, 2, false))
            assertFalse(blocked())
            assertNull(repo.exclusionPage(account, profile))
            val first = http.download(account, source, start)
            val last = http.download(account, source, requireNotNull(first.next))
            assertEquals(32, first.records.size)
            assertEquals(1, last.records.size)
            assertNull(last.next)
            assertEquals((filler + record(key, 2, false) + record(tie, 2, true)).toSet(),
                (first.records + last.records).toSet())
        }

        suspend fun converge() {
            val http = transport()
            http.download(account, "records", start)
            assertEquals(listOf(record(tie, 2, true)), http.uploadExclusions(account, listOf(record(tie, 2, false))))
            sync()
            expect(record(tie, 2, true))
            assertFalse(blocked())
            editor.setExcluded(profile, editor.excluded(profile).single { it.id == tie }, false)
            sync()
            expect(record(tie, 3, false))
        }

        suspend fun verify() {
            sync()
            expect(record(key, 2, false))
            expect(record(tie, 3, false))
            for (rule in filler) expect(rule)
            assertFalse(blocked())
            assertEquals(filler.map { it.document.getValue("artist_id").jsonPrimitive.content }.toSet(),
                editor.excluded(profile).map { it.id }.toSet())
            assertNull(repo.exclusionPage(account, profile))
            val http = transport()
            for (scope in listOf("records", "artist_preferences")) {
                assertTrue(http.download(account, scope, start).records.none { it.kind == "ARTIST_EXCLUSION" })
            }
        }
    }
}
