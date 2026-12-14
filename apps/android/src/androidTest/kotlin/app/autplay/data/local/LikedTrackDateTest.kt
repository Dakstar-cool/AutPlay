package app.autplay.data.local

import androidx.room3.testing.MigrationTestHelper
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.library.LibraryVerticalSliceRepository
import app.autplay.domain.LocalId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LikedTrackDateTest {
    @Test fun v25KeepsUnknownDatesAndNewLikesSurviveTasteEditsUntilRemoved() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "liked-track-date-${System.nanoTime()}.db"
        val helper = MigrationTestHelper(instrumentation, context.getDatabasePath(name),
            BundledSQLiteDriver(), AutPlayDatabase::class)
        val profile = "legacy-unscoped"
        val ref = LocalId.random()
        try {
            helper.createDatabase(25).use { connection ->
                connection.execSQL("""
                    INSERT INTO user_track_ref (local_user_track_ref_id,resolution_status,raw_title,
                        sync_state,last_local_sequence,created_at_ms,updated_at_ms,server_profile_id)
                    VALUES ('${ref.value}','UNRESOLVED','Favorite','LOCAL_ONLY',0,1,1,'$profile')
                """.trimIndent())
                connection.execSQL("""
                    INSERT INTO user_track_preference (local_user_track_ref_id,preference,excluded_from_taste,
                        sync_state,last_local_sequence,updated_at_ms,server_profile_id)
                    VALUES ('${ref.value}','LIKED',0,'LOCAL_ONLY',0,1000,'$profile')
                """.trimIndent())
                connection.execSQL("""
                    INSERT INTO track_metadata_projection (server_profile_id,local_user_track_ref_id,
                        revision,payload_json,updated_at_ms)
                    VALUES ('$profile','${ref.value}',1,'{"revision":1,"state":"LOCAL","fields":{"genres":[" "," Rock ","Jazz"]}}',1)
                """.trimIndent())
            }
            helper.runMigrationsAndValidate(26, listOf(AutPlayDatabase.MIGRATION_25_26)).close()
            val db = AutPlayDatabase.open(context, name)
            try {
                val dao = db.libraryDao()
                val edits = LibraryVerticalSliceRepository(db)
                suspend fun favorite() = dao.browseLibrary(profile, -1).first().single { it.loved }
                suspend fun payload(id: LocalId) = Json.parseToJsonElement(
                    requireNotNull(db.journalDao().outbox(id.value)).payloadJson,
                ).jsonObject

                assertNull(favorite().likedAtMs)
                assertEquals("Rock", favorite().genre)
                assertTrue(dao.browseLibrary("other", -1).first().isEmpty())
                val taste = edits.setPreference(null, ref, LocalId.random(), "LIKED", true, null, 2000)
                assertNull(favorite().likedAtMs)
                assertEquals(JsonNull, payload(taste.changeId)["liked_at_ms"])

                edits.setPlaybackPreference(null, ref, LocalId.random(), "NEUTRAL", null, 3000)
                assertTrue(dao.browseLibrary(profile, -1).first().isEmpty())
                val like = edits.setPlaybackPreference(null, ref, LocalId.random(), "LIKED", null, 4000)
                assertEquals(4000L, favorite().likedAtMs)
                assertEquals(JsonPrimitive(4000L), payload(like.changeId)["liked_at_ms"])
                assertTrue(requireNotNull(dao.preference(ref.value)).excludedFromTaste)
                val updated = edits.setPreference(null, ref, LocalId.random(), "LIKED", false, null, 8_000_000_000)
                assertEquals(4000L, favorite().likedAtMs)
                assertEquals(JsonPrimitive(4000L), payload(updated.changeId)["liked_at_ms"])

                edits.setPlaybackPreference(null, ref, LocalId.random(), "DISLIKED", null, 8_000_000_001)
                assertNull(requireNotNull(dao.preference(ref.value)).likedAtMs)
                edits.setPlaybackPreference(null, ref, LocalId.random(), "LIKED", null, 8_000_000_002)
                assertEquals(8_000_000_002L, favorite().likedAtMs)
            } finally {
                db.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
