package app.autplay.application.library

import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.DownloadIntentEntity
import app.autplay.data.local.entity.MetadataArtworkEntity
import app.autplay.data.local.entity.TrackMetadataEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArtworkCacheDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    @get:Rule val folder = TemporaryFolder(context.cacheDir)

    @Test fun trimPreservesOfflineAndEmbeddedImagesAcrossRestartsWithoutRefillingTheLibrary() = runBlocking {
        val files = folder.newFolder("files")
        val cache = folder.newFolder("cache")
        val name = "artwork-trim-${System.nanoTime()}.db"
        var db = AutPlayDatabase.open(context, name)
        val now = 1_800_000_000_000L
        val shared = "a".repeat(64)
        val plain = "b".repeat(64)
        val embedded = "c".repeat(64)
        val release = "550e8400-e29b-41d4-a716-446655440000"
        suspend fun track(id: String, sha: String, payload: String = "{}") {
            db.libraryDao().upsertTrackRef(UserTrackRefEntity(id, "server-$id", null, null, "RESOLVED",
                id, null, null, null, null, "CLEAN", 1, 1, 1, 1, null, "owner"))
            db.trackMetadataDao().upsert(TrackMetadataEntity("owner", id, 1, payload, sha, now))
        }
        suspend fun image(profile: String, sha: String): File {
            val file = File(files, "metadata-art/${artworkDirectory(profile)}/$sha.jpg")
            file.parentFile!!.mkdirs()
            file.writeBytes(byteArrayOf(1, 2, 3))
            check(file.setLastModified(now - COVER_MAX_AGE))
            db.trackMetadataDao().upsertArtwork(MetadataArtworkEntity(profile, sha, file.path, file.length()))
            return file
        }
        fun download(id: String, state: String) = DownloadIntentEntity(id, id, null, id, "USER_DOWNLOAD",
            "DIRECT_ORIGINAL", "VAULT_ONLY", state, null, 1, 1, null, "owner")
        try {
            track("download", shared, """{"fields":{"mb_release_id":"$release"}}""")
            track("online", shared)
            track("ordinary", plain, """{"local_artwork_sha256":"$embedded"}""")
            db.localAudioDao().upsertDownloadIntent(download("download", "COMPLETED"))
            val offline = image("owner", shared)
            val other = image("other", shared)
            val online = image("owner", plain)
            val local = image("owner", embedded)
            val orphan = File(offline.parentFile, "d".repeat(64) + ".jpg").apply {
                writeText("old")
                check(setLastModified(now - 321L))
            }
            val temp = File(offline.parentFile, "art-test.part").apply { writeText("pending") }
            val missing = image("owner", "e".repeat(64))
            check(missing.delete())
            val covers = ArtworkCache(files, cache)
            covers.storeCatalog(release, byteArrayOf(42))
            val scan = covers.inspect(db, now)
            // A real access within the same second must still protect the updated file.
            check(orphan.setLastModified(now - 123L))
            covers.execute(db, scan)
            assertTrue(orphan.isFile)
            covers.trim(db, now, budget = 0)
            db.close()
            db = AutPlayDatabase.open(context, name)
            ArtworkCache(files, cache).trim(db, now, budget = 0)
            val dao = db.trackMetadataDao()
            assertTrue(offline.isFile && local.isFile && temp.isFile)
            assertFalse("ordinary cover remained", online.exists())
            assertFalse("same digest of another profile remained", other.exists())
            assertFalse("unindexed file remained", orphan.exists())
            assertEquals(2, dao.artworkIndex().size)
            assertEquals(offline.path, dao.coverSource("owner", "download").first()?.path)
            assertEquals(plain, dao.coverSource("owner", "ordinary").first()?.sha)
            assertNull(dao.coverSource("owner", "ordinary").first()?.path)
            assertEquals(0, dao.missingArtworkCount("owner", "0", "g"))
            val saved = ArtworkCache(files, folder.newFolder("empty-cache")).catalogFile(release)
            assertArrayEquals(byteArrayOf(42), saved.readBytes())

            db.localAudioDao().upsertDownloadIntent(download("ordinary", "REQUESTED"))
            assertEquals("ordinary", dao.missingArtwork("owner", "0", "g", 40).single().localUserTrackRefId)
            val restored = image("owner", plain)
            db.localAudioDao().upsertDownloadIntent(download("download", "CANCELLED"))
            covers.trim(db, now, budget = 0)
            assertTrue(restored.isFile && local.isFile)
            assertFalse(offline.exists() || saved.exists())
            assertEquals(0, dao.missingArtworkCount("owner", "0", "g"))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
