package app.autplay.application.storage

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StorageFilesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun countsEachFileOnceAndClearsOnlyFinishedTemporaryPortraits() = runBlocking {
        val base = folder.newFolder("app")
        val stream = File(base, "cache/media3-stream-cache")
        val files = StorageFiles(base, stream)
        fun put(name: String, size: Int) = File(base, name).apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(size))
        }
        val id = "550e8400-e29b-41d4-a716-446655440000"
        val protected = listOf(
            put("files/media3-download-cache/1/1.1.1.v3.exo", 112),
            put("files/artist-portraits/$id", 12),
            put("files/offline-catalog-art/$id", 13),
            put("files/metadata-art/profile/hash.jpg", 11),
            put("databases/autplay.db", 24),
            put("databases/autplay.db-wal", 5),
            put("no_backup/vosk-model-small-ru-0.22-version/graph/1", 50),
            put("cache/autoplay-update/autoplay-55.apk", 7),
            put("files/datastore/settings", 3),
            put("cache/artist-portraits/$id.new", 5),
            put("cache/media3-stream-cache/0/1.1.1.v3.exo", 15),
            put("cache/media3-stream-cache/cache.uid", 2),
        )
        val temporary = listOf(put("cache/artist-portraits/$id", 20),
            put("cache/catalog-art/artist-$id", 30), put("cache/sona-artist-portraits/profile-mb-$id", 4))
        val usage = files.measure(app = 90, artwork = 24, removable = 11)
        assertEquals(StorageUsage(112, 25, 29, 50, 7, 90, 10, 15, 11, 54), usage)
        assertEquals(80L, usage.cache)
        assertEquals(90L + (protected + temporary).sumOf { it.length() }, usage.total)
        repeat(2) { files.clearPortraits() }
        assertTrue(protected.all { it.isFile })
        assertTrue(temporary.none { it.exists() })
        assertEquals(usage.copy(portraits = 0), files.measure(90, 24, 11))
    }
}
