package app.autplay.application.library

import app.autplay.data.local.dao.ArtworkReference
import app.autplay.data.local.dao.EmbeddedArtwork
import app.autplay.data.local.entity.MetadataArtworkEntity
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArtworkCacheTest {
    @get:Rule val folder = TemporaryFolder()
    private val now = 1_800_000_000_000L

    @Test fun oneBudgetAcrossProfilesAndCatalogWithExactAgeAndSizeBoundaries() {
        val recent = CachedCover(File("owner/a.jpg"), now - 1, 50)
        val catalog = CachedCover(File("catalog/b"), now - 2, 46, catalog = true)
        val oldest = CachedCover(File("other/c.jpg"), now - COVER_MAX_AGE + 1, 4)
        val expired = CachedCover(File("owner/d.jpg"), now - COVER_MAX_AGE, 8)
        val files = listOf(recent, expired, catalog, oldest)
        assertEquals(listOf(expired, oldest), evictionOrder(files, now, budget = 96))
        assertEquals(listOf(expired), evictionOrder(files, now, budget = 100))
        assertTrue(evictionOrder(listOf(recent, catalog), now, budget = 96).isEmpty())
        assertEquals(96L * 1024 * 1024, COVER_BUDGET)
        assertEquals(30L * 86_400_000, COVER_MAX_AGE)
    }

    @Test fun zeroByteNotFoundMarkersExpireAndCatalogKeepsItsFileCountLimit() {
        val missing = CachedCover(File("x.missing"), now - MISSING_COVER_TTL, 0, catalog = true)
        val catalog = List(1025) { CachedCover(File("album-$it"), now - it, 1, catalog = true) }
        assertEquals(listOf(missing, catalog.last()), evictionOrder(catalog + missing, now))
    }

    @Test fun readingAnOldJpegPreventsEvictionAndThrottlesWrites() {
        val file = folder.newFile("cover.jpg")
        file.writeText("a")
        assertTrue(file.setLastModified(now - COVER_MAX_AGE))
        file.markArtworkUsed(now)
        file.markArtworkUsed(now + 10_000)
        assertEquals(now, file.lastModified())
        assertTrue(evictionOrder(listOf(CachedCover(file)), now).isEmpty())
    }

    @Test fun savedReleaseSurvivesCacheLossAndRefreshInPlace() = runBlocking {
        val files = folder.newFolder("files")
        val cache = folder.newFolder("cache")
        val covers = ArtworkCache(files, cache)
        val id = "550e8400-e29b-41d4-a716-446655440000"
        covers.storeCatalog(id, byteArrayOf(1), offline = true)
        val saved = covers.catalogFile(id)
        assertTrue(saved.toPath().startsWith(files.toPath()))
        assertArrayEquals(byteArrayOf(1), ArtworkCache(files, folder.newFolder("empty")).catalogFile(id).readBytes())
        covers.storeCatalog(id, byteArrayOf(2))
        assertArrayEquals(byteArrayOf(2), saved.readBytes())
        assertTrue(runCatching { covers.catalogFile("../$id") }.isFailure)
    }

    @Test fun actualCleanupRechecksNewDownloadsAndLeavesLocalFilesAndOtherDirectoriesAlone() = runBlocking {
        val files = folder.newFolder("files")
        val cache = folder.newFolder("cache")
        val covers = ArtworkCache(files, cache)
        val rows = mutableListOf<MetadataArtworkEntity>()
        fun image(profile: String, letter: String): File {
            val sha = letter.repeat(64)
            val file = File(files, "metadata-art/${artworkDirectory(profile)}/$sha.jpg")
            file.parentFile!!.mkdirs()
            file.writeText("jpeg")
            check(file.setLastModified(now - COVER_MAX_AGE))
            rows.add(MetadataArtworkEntity(profile, sha, file.path, file.length()))
            return file
        }
        val offline = image("owner", "a")
        val other = image("foreign", "a")
        val embedded = image("owner", "b")
        val requested = image("owner", "c")
        val touched = image("owner", "d")
        val missing = image("owner", "e")
        assertTrue(missing.delete())
        val outside = folder.newFile("unrelated")
        rows.add(MetadataArtworkEntity("owner", "1".repeat(64), outside.path, 1))
        val orphan = File(offline.parentFile, "f".repeat(64) + ".jpg").apply { writeText("old") }
        val part = File(offline.parentFile, "art-test.part").apply { writeText("writing") }
        val release = "550e8400-e29b-41d4-a716-446655440000"
        covers.storeCatalog(release, byteArrayOf(42))
        val initial = listOf(ArtworkReference("owner", "a".repeat(64), null, release))
        val plan = covers.plan({ rows }, initial, now, budget = 0) { listOf(EmbeddedArtwork("owner", "b".repeat(64))) }
        assertEquals(24L, plan.totalBytes)
        assertEquals(15L, plan.removableBytes)
        touched.markArtworkUsed(now)
        val updated = initial + ArtworkReference("owner", "c".repeat(64), null, null)
        val removed = covers.applyBatch(plan, plan.candidates, updated)
        assertEquals(setOf(other.path, missing.path, outside.path), removed.map { it.filePath }.toSet())
        assertFalse(other.exists() || orphan.exists())
        assertTrue(listOf(offline, embedded, requested, touched, part, outside).all { it.isFile })
        val restart = ArtworkCache(files, folder.newFolder("empty-cache"))
        assertArrayEquals(byteArrayOf(42), restart.catalogFile(release).readBytes())
        val second = restart.plan({ rows - removed.toSet() }, updated, now, budget = 4) {
            listOf(EmbeddedArtwork("owner", "b".repeat(64)))
        }
        assertTrue(second.candidates.isEmpty())
    }
}
