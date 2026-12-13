package app.autplay.application.library

import androidx.room3.withWriteTransaction
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.CatalogEditionTrack
import app.autplay.data.local.entity.UserTrackRefEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class TrackMetadataProjectionTest {
    @Test fun coverUsesUnambiguousOwnedEditionWhenTrackHasNoMetadata() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "catalog-edition-cover.db"
        context.deleteDatabase(name)
        val db = AutPlayDatabase.open(context, name)
        try {
            db.libraryDao().upsertTrackRef(UserTrackRefEntity("track", "server-track", null, "recording", "RESOLVED",
                "Title", "Artist", null, null, null, "CLEAN", 1, 1, 1, 1, null, "profile"))
            val edition = CatalogEditionTrack(
                "profile", "edition-track", "edition", "recording", "group", "edition-mbid",
                "Album", "Artist", "ALBUM", null, 1, 1, null, "Title", "Artist", null,
                deleted = false, version = 1, sequence = 1,
            )
            val catalog = db.catalogProjectionDao()
            catalog.putEditionTrack(edition)
            catalog.putEditionTrack(edition.copy(profile = "another-profile", releaseMbid = "foreign-mbid"))
            val covers = db.trackMetadataDao().coverSource("profile", "track")
            assertEquals("edition-mbid", covers.first()?.releaseMbid)

            catalog.putEditionTrack(edition.copy(trackId = "second-track", releaseMbid = "different-mbid", deleted = true))
            assertEquals("edition-mbid", covers.first()?.releaseMbid)
            catalog.putEditionTrack(edition.copy(trackId = "second-track", releaseMbid = "different-mbid"))
            assertNull(covers.first()?.releaseMbid)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun currentTrackReadsThroughMetadataAndArtworkCacheOnce() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "playback-metadata-cache.db"
        context.deleteDatabase(name)
        val db = AutPlayDatabase.open(context, name)
        var artworkFile: java.io.File? = null
        try {
            val profile = "test-playback-metadata"
            db.libraryDao().upsertTrackRef(UserTrackRefEntity("track", "server-track", null, null, "RESOLVED",
                "Original", "Artist", null, null, null, "CLEAN", 1, 7, 1, 1, null, profile))
            val image = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
            val bytes = java.io.ByteArrayOutputStream().use {
                image.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it)
                it.toByteArray()
            }
            image.recycle()
            val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val repository = TrackMetadataRepository(context, db)
            var textReads = 0
            var coverReads = 0
            suspend fun load(owner: String) = repository.loadForPlayback(owner, "track", { ref ->
                assertEquals("server-track", ref)
                textReads++
                buildJsonObject {
                    put("revision", 2); put("state", "READY"); put("artwork_sha256", sha)
                    put("fields", buildJsonObject { put("title", "Selected track") })
                }
            }, { ref, digest ->
                assertEquals("server-track", ref)
                assertEquals(sha, digest)
                coverReads++
                bytes
            })
            load("another-profile")
            assertEquals(0, textReads)
            load(profile)
            artworkFile = java.io.File(requireNotNull(db.trackMetadataDao().artwork(profile, sha)).filePath)
            load(profile)
            assertEquals(1, textReads)
            assertEquals(1, coverReads)
            assertEquals("Selected track", db.trackMetadataDao().get(profile, "track")!!.decoded().text("title"))
            assertArrayEquals(bytes, artworkFile.readBytes())
            check(artworkFile.delete())
            load(profile)
            assertEquals(1, textReads)
            assertEquals(2, coverReads)
            assertArrayEquals(bytes, artworkFile.readBytes())
        } finally {
            artworkFile?.delete()
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun fileMoodOverridesOnlyTheCurrentInferenceAndRespectsServerEdits() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "metadata-moods-${System.nanoTime()}.db"
        var db = AutPlayDatabase.open(context, name)
        try {
            db.libraryDao().upsertTrackRef(UserTrackRefEntity("track", "server-track", null, null, "UNRESOLVED",
                "Original", "Artist", null, null, null, "CLEAN", 1, 0, 1, 1, null, "profile"))
            suspend fun project(revision: Int, vararg labels: String, inferred: Boolean = false,
                userClear: Boolean = false): List<String> {
                val moods = JsonArray(labels.map(::JsonPrimitive))
                val root = buildJsonObject {
                    put("revision", revision)
                    put("state", if (revision == 0) "LOCAL" else "READY")
                    put("fields", buildJsonObject { if (moods.isNotEmpty()) put("moods", moods) })
                    if (inferred) put("audio_moods_v1", moods)
                    put("provenance", buildJsonObject {
                        if (revision == 0 && moods.isNotEmpty()) put("moods", buildJsonObject {
                            put("source", "EMBEDDED"); put("source_id", "local-file")
                        })
                        if (userClear) put("moods", buildJsonObject { put("source", "USER"); put("locked", true) })
                    })
                }
                db.withWriteTransaction { assertTrue(db.projectMetadata("profile", "track", root)) }
                return requireNotNull(db.trackMetadataDao().get("profile", "track")).decoded().moods()
            }

            assertEquals(listOf("energy"), project(4, "energy", inferred = true))
            assertEquals(listOf("calm"), project(0, "calm"))
            db.close()
            db = AutPlayDatabase.open(context, name)
            assertEquals(listOf("energy"), project(0))
            assertEquals(listOf("calm"), project(0, "calm"))
            assertEquals(listOf("calm"), project(5, "running", "energy", inferred = true))
            assertEquals(listOf("running", "energy"), project(0, "  "))

            // A new audio variant has no estimate yet. A delayed response cannot reinstate the old one.
            assertTrue(project(6).isEmpty())
            assertTrue(project(5, "energy", inferred = true).isEmpty())
            assertEquals(listOf("sad"), project(0, "sad"))
            assertTrue(project(0).isEmpty())

            // Older Sona only sends explicit fields, which are never treated as classifier output.
            assertEquals(listOf("workout"), project(7, "workout"))
            assertEquals(listOf("workout"), project(0, "calm"))
            assertTrue(project(8, userClear = true).isEmpty())
            assertTrue(project(0, "calm").isEmpty())
            assertEquals(listOf("calm"), project(9, "energy", inferred = true))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun moodVersionWithdrawalAndReplayRespectFileAndLockedTags() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "metadata-mood-upgrade-${System.nanoTime()}.db"
        val db = AutPlayDatabase.open(context, name)
        try {
            fun snapshot(revision: Int, labels: JsonArray? = null, version: Int? = null, locked: Boolean = false) =
                buildJsonObject {
                    put("revision", revision)
                    put("state", if (revision == 0) "LOCAL" else "READY")
                    put("fields", buildJsonObject {
                        if (labels != null) put("moods", labels) else if (locked) put("moods", JsonNull)
                    })
                    if (version != null) {
                        put("audio_mood_version", version)
                        put("audio_moods_v1", requireNotNull(labels))
                    }
                    put("provenance", buildJsonObject {
                        if (locked) put("moods", buildJsonObject {
                            put("source", "USER")
                            put("locked", true)
                        }) else if (revision == 0 && labels != null) put("moods", buildJsonObject {
                            put("source", "EMBEDDED")
                            put("source_id", "local-file")
                        })
                    })
                }

            val old = buildJsonArray { add("calm") }
            val fresh = buildJsonArray { add("energy"); add("running") }
            val file = buildJsonArray { add("sad") }
            val manual = buildJsonArray { add("happy") }
            val v5 = snapshot(41, old, version = 5)
            val withdrawn = snapshot(42)
            val v6 = snapshot(43, fresh, version = 6)
            for (track in listOf("plain", "tagged")) {
                db.libraryDao().upsertTrackRef(UserTrackRefEntity(track, "server-$track", null, null, "UNRESOLVED",
                    "Original", "Artist", null, null, null, "CLEAN", 1, 0, 1, 1, null, "profile"))
                suspend fun project(root: JsonObject, expected: JsonObject, visible: JsonElement?,
                    fromFile: Boolean = visible == file) {
                    db.withWriteTransaction { assertTrue(db.projectMetadata("profile", track, root)) }
                    val result = requireNotNull(db.trackMetadataDao().get("profile", track)).decoded()
                    assertEquals(expected["revision"]!!.jsonPrimitive.long, result.revision)
                    assertEquals(expected["audio_mood_version"], result.payload["audio_mood_version"])
                    assertEquals(expected["audio_moods_v1"], result.payload["audio_moods_v1"])
                    // Check raw arrays too, since moods() hides duplicates.
                    assertEquals(visible, result.fields["moods"])
                    assertEquals((visible as? JsonArray).orEmpty().map { it.jsonPrimitive.content }, result.moods())
                    val proof = result.provenance["moods"] as? JsonObject
                    val localProof = proof?.get("source_id") == JsonPrimitive("local-file")
                    assertEquals("Source of visible moods for $track", fromFile, localProof)
                    if (expected["provenance"]!!.jsonObject.containsKey("moods")) {
                        assertEquals(expected["provenance"]!!.jsonObject["moods"], proof)
                    }
                }

                val local = file.takeIf { track == "tagged" }
                if (local != null) {
                    val initial = snapshot(0, local)
                    project(initial, initial, local)
                }
                project(v5, v5, local ?: old)
                project(withdrawn, withdrawn, local)
                project(v5, withdrawn, local)
                repeat(2) { project(v6, v6, local ?: fresh) }
                if (local != null) {
                    project(snapshot(0), v6, fresh)
                    // The file and the classifier can use the same labels.
                    project(snapshot(0, fresh), v6, fresh, fromFile = true)
                    project(snapshot(0), v6, fresh)
                }

                val edit = snapshot(44, manual, locked = true)
                project(edit, edit, manual)
                project(snapshot(0, file), edit, manual)
                project(v6, edit, manual)
                val cleared = snapshot(45, locked = true)
                project(cleared, cleared, JsonNull)
                project(snapshot(0, file), cleared, JsonNull)
            }
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun profileRevisionAndExplicitClearSurviveReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "metadata-projection-proof.db"
        context.deleteDatabase(name)
        var db = AutPlayDatabase.open(context, name)
        try {
            db.libraryDao().upsertTrackRef(UserTrackRefEntity("track", "server-track", null, null, "UNRESOLVED", "Original", "Artist", null, null, null, "DIRTY", 1, 7, 1, 1, null, "profile"))
            fun payload(revision: Int, fields: JsonObject, local: Boolean = false) = buildJsonObject {
                put("revision", revision); put("state", if (local) "LOCAL" else "READY"); put("fields", fields)
                put("provenance", buildJsonObject { if (local) fields.keys.forEach { key -> put(key, buildJsonObject { put("source", "EMBEDDED"); put("source_id", "local-file") }) } })
            }
            db.withWriteTransaction {
                assertTrue(db.projectMetadata("profile", "track", payload(0, buildJsonObject { put("album", "File album") }, true)))
                assertFalse(db.projectMetadata("other", "track", payload(3, buildJsonObject { put("album", "Foreign") })))
                assertTrue(db.projectMetadata("profile", "track", payload(2, buildJsonObject { put("title", "New title") })))
            }
            assertEquals("File album", db.trackMetadataDao().get("profile", "track")!!.decoded().text("album"))
            db.withWriteTransaction {
                db.projectMetadata("profile", "track", payload(3, buildJsonObject { put("album", JsonNull); put("release_date", "2001-04") }))
                db.projectMetadata("profile", "track", payload(1, buildJsonObject { put("album", "Stale") }))
            }
            db.close(); db = AutPlayDatabase.open(context, name)
            val restored = db.trackMetadataDao().get("profile", "track")!!.decoded()
            assertEquals(3L, restored.revision)
            assertNull(restored.text("album", "Fallback"))
            assertEquals("2001-04", restored.text("release_date"))
            assertEquals("Original", db.libraryDao().trackRef("track")!!.rawTitle)
            assertEquals("DIRTY", db.libraryDao().trackRef("track")!!.syncState)
            db.withWriteTransaction {
                assertTrue(db.projectMetadata("profile", "track", payload(0, buildJsonObject { put("album", "Late local album"); put("label", "File label") }, true)))
            }
            val late = db.trackMetadataDao().get("profile", "track")!!.decoded()
            assertEquals(3L, late.revision)
            assertNull(late.text("album"))
            assertEquals("File label", late.text("label"))
        } finally { db.close(); context.deleteDatabase(name) }
    }
}
