package app.autplay.application.storage

import android.content.Context
import app.autplay.AutPlayRuntime
import app.autplay.application.library.ArtworkCache
import app.autplay.application.library.cancelWaveArtwork
import app.autplay.playback.clearStreamCache
import app.autplay.playback.streamCacheDirectory
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class StorageUsage(
    val downloads: Long,
    val savedArtwork: Long,
    val databases: Long,
    val voice: Long,
    val updates: Long,
    val app: Long,
    val other: Long,
    val streams: Long,
    val covers: Long,
    val portraits: Long,
) {
    val cache get() = streams + covers + portraits
    val total get() = cache + downloads + savedArtwork + databases + voice + updates + app + other
}

internal data class StorageResult(val usage: StorageUsage, val freed: Long? = null, val partial: Boolean = false)

private val storageOperation = Mutex()
private val portraitId = Regex("[a-f0-9-]{36}")
private val sonaPortrait = Regex(".+-(mb|library)-[a-f0-9-]{36}")

/** Inventory only app-owned files. Do not initialize Media3, visit external music, or follow links. */
internal class StorageFiles(private val data: File, private val streams: File) {
    private val cache = File(data, "cache")
    private val downloads = File(data, "files/media3-download-cache").toPath()
    private val savedPortraits = File(data, "files/artist-portraits").toPath()
    private val updates = File(cache, "autoplay-update").toPath()
    private val databases = File(data, "databases").toPath()
    private val noBackup = File(data, "no_backup").toPath()
    private val voice = Regex("vosk-model-.+")
    private val photos = File(cache, "artist-portraits").toPath()
    private val overrides = File(cache, "sona-artist-portraits").toPath()
    private val catalog = File(cache, "catalog-art").toPath()

    private fun isPortrait(parent: Path?, name: String): Boolean = when (parent) {
        photos -> portraitId.matches(name)
        overrides -> sonaPortrait.matches(name)
        catalog -> name.startsWith("artist-") && portraitId.matches(name.removePrefix("artist-"))
        else -> false
    }

    suspend fun measure(app: Long, artwork: Long, removable: Long): StorageUsage {
        val scope = currentCoroutineContext()
        var music = 0L
        var pinned = 0L
        var db = 0L
        var model = 0L
        var apk = 0L
        var other = 0L
        var audio = 0L
        var portraits = 0L
        Files.walkFileTree(data.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                scope.ensureActive()
                if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                val size = attrs.size()
                val name = path.fileName.toString()
                when {
                    path.startsWith(downloads) -> music += size
                    path.startsWith(streams.toPath()) && name.endsWith(".exo") -> audio += size
                    path.startsWith(savedPortraits) -> pinned += size
                    path.startsWith(updates) -> apk += size
                    path.startsWith(databases) || path.parent == noBackup && ".db" in name -> db += size
                    path.startsWith(noBackup) && voice.matches(noBackup.relativize(path).getName(0).toString()) -> model += size
                    isPortrait(path.parent, name) -> portraits += size
                    else -> other += size
                }
                return FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                if (exc is NoSuchFileException) FileVisitResult.CONTINUE else throw exc
        })
        // The artwork snapshot covers multiple directories, including release fallbacks already
        // moved out of cacheDir. Subtract it exactly once from unclassified files.
        return StorageUsage(music, pinned + artwork - removable, db, model, apk, app,
            (other - artwork).coerceAtLeast(0), audio, removable, portraits)
    }

    fun clearPortraits() {
        if (Files.isSymbolicLink(cache.toPath())) return
        for (parent in listOf(photos, overrides, catalog)) {
            if (Files.isSymbolicLink(parent)) continue
            parent.toFile().listFiles()?.forEach { file ->
                if (isPortrait(parent, file.name) && !Files.isSymbolicLink(file.toPath()) && file.isFile) file.delete()
            }
        }
    }
}

internal suspend fun appStorage(context: Context, clear: Boolean): StorageResult = withContext(Dispatchers.IO) {
    storageOperation.withLock {
        val database = AutPlayRuntime.database(context)
        val covers = ArtworkCache(context.filesDir, context.cacheDir)
        val files = StorageFiles(context.dataDir, streamCacheDirectory(context))
        val info = context.applicationInfo
        val app = (listOf(info.sourceDir) + info.splitSourceDirs.orEmpty()).distinct().sumOf { File(it).length() }
        if (clear) cancelWaveArtwork()
        val plan = covers.inspect(database)
        val before = files.measure(app, plan.totalBytes, plan.removableBytes)
        if (!clear) return@withLock StorageResult(before)
        var partial = false
        suspend fun attempt(action: suspend () -> Unit) {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { partial = true }
        }
        // A rotation after confirmation must not cancel a batch between deleting files and
        // committing the corresponding Room rows. The final inventory remains cancellable.
        withContext(NonCancellable) {
            attempt { covers.execute(database, plan) }
            attempt { files.clearPortraits() }
            attempt { clearStreamCache(context) }
        }
        val remaining = covers.inspect(database)
        val after = files.measure(app, remaining.totalBytes, remaining.removableBytes)
        StorageResult(after, (before.cache - after.cache).coerceAtLeast(0L), partial || after.cache > 0L)
    }
}
