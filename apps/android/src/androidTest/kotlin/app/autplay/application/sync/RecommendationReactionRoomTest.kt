package app.autplay.application.sync

import androidx.room3.testing.MigrationTestHelper
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.DeviceArtistExclusion
import app.autplay.data.local.MomentEntry
import app.autplay.data.local.MomentPlaylist
import app.autplay.data.local.entity.OfflineJournalEventEntity
import app.autplay.data.local.installHistoryRetention
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecommendationReactionRoomTest {
    private fun id() = LocalId.random().value

    // The exported 19.json is byte-identical to dev/sona-r15 at 10cf05a4.
    @Test fun originalR15FactsSurviveUpgradeAndRepair() = upgrade(19)
    @Test fun preMomentsFactsSurviveUpgradeAndRepair() = upgrade(33)

    private fun upgrade(version: Int): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "reaction-" + id() + ".db"
        val profile = id()
        val owner = ClientEventBinding(UserId(id()), DeviceId(id()), ServerProfileId(profile), LocalId.random())
        val impression = id()
        val feedback = id()
        val ref = id()
        val recording = id()
        val request = id()
        val shown = "RECOMMENDATION_IMPRESSION_RECORDED"
        val action = "RECOMMENDATION_FEEDBACK_RECORDED"
        val item = """"recommendation_request_id":"$request","recording_id":"$recording","source_rank":1,"surface":"home","source":"pack""""
        val display = """{"interaction_type":"$shown","recommendation":{$item,"display_position":1,"presentation_id":"${id()}"}}"""
        val response = """{"interaction_type":"$action","feedback_type":"DISMISSED","recommendation":{$item,"impression_event_local_id":"$impression"}}"""
        val expected = RecommendationReaction(feedback, impression, request, recording, 1, "DISMISSED")
        val moment = MomentPlaylist(profile, id(), "Clips", "SETS", 30, 2)
        val clip = MomentEntry(profile, id(), moment.id, recording, "Clip", "sha256:" + "a".repeat(64), 1000, 3000, 0, 2)
        val rule = DeviceArtistExclusion(profile, id(), null, null, "Artist", 1, true)
        val page = listOf(RemoteEvent(impression, 1, shown, 1, display), RemoteEvent(feedback, 2, action, 1, response))
        var next = PullPage("restored", false, page)
        val wire = object : SyncTransport {
            override suspend fun bind(binding: ClientEventBinding) = Unit
            override suspend fun push(binding: ClientEventBinding, events: List<OfflineJournalEventEntity>) = error("Unexpected push")
            override suspend fun pull(binding: ClientEventBinding, cursor: String?) = next
            override suspend fun bootstrap(binding: ClientEventBinding, snapshotId: String?, pageToken: String?, pendingCount: Int) =
                error("Unexpected bootstrap")
        }

        try {
            val helper = MigrationTestHelper(
                instrumentation, context.getDatabasePath(name), BundledSQLiteDriver(), AutPlayDatabase::class,
            )
            helper.createDatabase(version).use { sql ->
                if (version == 33) installHistoryRetention(sql, retainActivities = true)
                sql.execSQL("""INSERT INTO user_track_ref
                    (local_user_track_ref_id,server_recording_id,resolution_status,raw_title,
                     sync_state,last_local_sequence,created_at_ms,updated_at_ms,server_profile_id)
                    VALUES ('$ref','$recording','RESOLVED','Clip','CLEAN',0,1,1,'$profile')""")
                sql.execSQL("""INSERT INTO user_track_preference
                    (local_user_track_ref_id,preference,rating,excluded_from_taste,sync_state,
                     last_local_sequence,updated_at_ms,server_profile_id)
                    VALUES ('$ref','NEUTRAL',4,0,'CLEAN',0,1,'$profile')""")
                // A partially restored backup has both applied markers but only the display fact.
                sql.execSQL("""INSERT INTO recommendation_interaction_fact VALUES
                    ('$profile','$impression','$shown','$display',1)""")
                sql.execSQL("""INSERT INTO applied_server_event VALUES
                    ('$profile','$impression',1,1),('$profile','$feedback',2,2)""")
            }
            val migrated = AutPlayDatabase.open(context, name)
            try {
                val cursor = SyncBindingInitializer(migrated).ensure(owner)
                migrated.syncDao().upsertCursor(cursor.copy(bootstrapState = "READY", opaqueCursor = "before"))
                migrated.momentDao().put(moment)
                migrated.momentDao().put(clip)
                migrated.artistExclusions().put(rule)
                assertNull(migrated.restoreReaction(owner, feedback))
                assertTrue(SyncCoordinator(migrated, wire).run(owner))
                assertEquals(expected, migrated.restoreReaction(owner, feedback))
            } finally {
                migrated.close()
            }
            val restored = AutPlayDatabase.open(context, name)
            try {
                val sync = SyncCoordinator(restored, wire)
                val before = checkNotNull(restored.syncDao().interactionFact(profile, feedback))
                assertTrue(sync.run(owner))
                assertEquals(before, restored.syncDao().interactionFact(profile, feedback))
                assertEquals(expected, restored.restoreReaction(owner, feedback))
                assertNull(restored.restoreReaction(owner.copy(userId = UserId(id())), feedback))
                assertNull(restored.restoreReaction(owner.copy(serverProfileId = ServerProfileId(id())), feedback))
                val extra = page.first().copy(eventId = id(), sequence = 3)
                next = PullPage("invalid", false, listOf(extra,
                    page.last().copy(sequence = 4, payloadJson = response.replace("DISMISSED", "SELECTED"))))
                assertEquals("INTERACTION_REPLAY_CONFLICT", runCatching { sync.run(owner) }.exceptionOrNull()?.message)
                assertNull(restored.syncDao().interactionFact(profile, extra.eventId))
                assertEquals("restored", restored.syncDao().cursor(profile)?.opaqueCursor)
                assertEquals(expected, restored.restoreReaction(owner, feedback))
                assertEquals(4, restored.libraryDao().preference(ref)?.rating)
                assertEquals(clip, restored.momentDao().snapshot(profile, moment.id).single().entry)
                assertEquals(listOf(rule), restored.artistExclusions().rules(profile))
            } finally {
                restored.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
