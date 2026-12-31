package app.autplay.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.util.LruCache
import app.autplay.data.settings.NonSecretSettings
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import app.autplay.AutPlayRuntime
import app.autplay.application.artist.ArtistSummary
import app.autplay.application.artist.ArtistPortraitCredit
import app.autplay.application.artist.ArtistPortraitStore
import app.autplay.application.artist.musicSearchKey
import app.autplay.application.server.ArtistPortraitTarget
import app.autplay.application.server.CatalogArtworkPending
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.application.library.TrackMetadataRepository
import app.autplay.application.library.ArtworkCache
import app.autplay.application.library.MISSING_COVER_TTL
import app.autplay.application.library.markArtworkUsed
import app.autplay.work.ArtworkMaintenanceWorker
import app.autplay.networkAvailability
import app.autplay.playback.PlaybackNetworkPriority
import app.autplay.rememberArtistRanking
import kotlinx.serialization.json.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

private val coverRequests = Semaphore(2)
private val coverWrites = java.util.concurrent.atomic.AtomicInteger()

private fun trimPortraitFiles(directory: File) {
    if (coverWrites.getAndIncrement() % 16 != 0) return
    val entries = directory.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") } ?: return
    var total = 0L
    entries.sortedByDescending { it.lastModified() }.forEachIndexed { index, file ->
        total += file.length()
        if (index >= 1024 || total > 96L * 1024 * 1024) file.delete()
    }
}

internal val LocalArtworkSettings = compositionLocalOf<NonSecretSettings?> { null }

@Composable
internal fun artworkSettings(): NonSecretSettings? {
    LocalArtworkSettings.current?.let { return it }
    val context = LocalContext.current
    return remember(context) { applicationNonSecretSettingsStore(context).settings }.collectAsState(initial = null).value
}

private data class CachedBitmap(val bitmap: Bitmap, val savedAt: Long)
private val decodedImages = object : LruCache<String, CachedBitmap>(
    (Runtime.getRuntime().maxMemory() / 8).coerceAtMost(32L * 1024 * 1024).toInt()
) {
    override fun sizeOf(key: String, value: CachedBitmap) = value.bitmap.allocationByteCount
}
private const val COVER_TTL = 604_800_000L
private const val METADATA_COVER_MAX_BYTES = 2_097_152

@Composable
internal fun rememberCatalogCover(id: String?, portrait: Boolean = false): Painter? =
    rememberArtworkPainter(rememberCatalogBitmap(id, portrait))

@Composable
internal fun rememberCatalogBitmap(id: String?, portrait: Boolean = false, discogs: Boolean = false): Bitmap? {
    if (portrait) return if (discogs) null else rememberCatalogArtistPortrait(id)?.bitmap
    if (id == null) return null
    if (discogs) {
        if (!id.matches(Regex("[1-9][0-9]{0,15}"))) return null
    } else if (runCatching { UUID.fromString(id).toString() }.getOrNull() != id) return null
    val context = LocalContext.current
    val settings = artworkSettings() ?: return null
    val user = settings.activeUserId ?: return null
    val device = settings.deviceId ?: return null
    val profile = settings.activeServerProfileId ?: return null
    val name = when {
        discogs -> "discogs-$id"
        else -> id
    }
    val cacheKey = "catalog:$name"
    val bitmap by key(profile, user, device, name) {
        produceState(initialValue = decodedImages.get(cacheKey)?.bitmap) {
            decodedImages.get(cacheKey)?.let { cached ->
                if (System.currentTimeMillis() - cached.savedAt in 0 until COVER_TTL) {
                    value = cached.bitmap
                    return@produceState
                }
            }
            withContext(Dispatchers.IO) {
                val directory = File(context.cacheDir, "catalog-art").apply { mkdirs() }
                val covers = ArtworkCache(context.filesDir, context.cacheDir)
                val missing = File(directory, "$name.missing")
                try {
                    fun showCachedOrMissing(): Boolean {
                        val cached = decodedImages.get(cacheKey)
                        if (cached != null && System.currentTimeMillis() - cached.savedAt in 0 until COVER_TTL) {
                            value = cached.bitmap
                            return true
                        }
                        val file = covers.catalogFile(name)
                        if (file.isFile && file.length() in 1..1_048_576) {
                            val image = cached?.takeIf { it.savedAt == file.lastModified() }?.bitmap
                                ?: decodeCover(file.readBytes())
                            if (image != null) {
                                value = image
                                decodedImages.put(cacheKey, CachedBitmap(image, file.lastModified()))
                                if (System.currentTimeMillis() - file.lastModified() in 0 until COVER_TTL) return true
                            }
                        }
                        return missing.isFile && System.currentTimeMillis() - missing.lastModified() in 0 until MISSING_COVER_TTL
                    }
                    if (showCachedOrMissing()) return@withContext
                    PlaybackNetworkPriority.current.awaitAudio()
                    val lock = downloadLocks[(name.hashCode() and Int.MAX_VALUE) % downloadLocks.size]
                    lock.withLock {
                        if (showCachedOrMissing()) return@withLock
                        val api = AutPlayRuntime.serverFeatures(context, ClientEventBinding(user, device, profile))
                        val bytes = awaitCatalogArtwork {
                            when {
                                discogs -> api.discogsCover(id)
                                else -> api.catalogCover(id)
                            }
                        } ?: return@withLock
                        val image = decodeCover(bytes) ?: return@withLock
                        covers.storeCatalog(name, bytes)
                        decodedImages.put(cacheKey, CachedBitmap(image, System.currentTimeMillis()))
                        ArtworkMaintenanceWorker.afterWrite(context)
                        value = image
                    }
                } catch (cancelled: CancellationException) { throw cancelled } catch (error: Exception) {
                    if (error.message == "SERVER_HTTP_404") runCatching { missing.writeText(""); ArtworkMaintenanceWorker.afterWrite(context) }
                }
            }
        }
    }
    return bitmap
}

private suspend fun awaitCatalogArtwork(fetch: suspend () -> ByteArray): ByteArray? {
    repeat(6) { attempt ->
        try {
            return coverRequests.withPermit { fetch() }
        } catch (pending: CatalogArtworkPending) {
            if (attempt == 5) return null
            delay(maxOf(pending.retryAfterMillis, (attempt + 1) * 1_000L))
        }
    }
    return null
}

internal fun decodeCover(bytes: ByteArray, maxBytes: Int = 1_048_576): Bitmap? {
    if (bytes.size !in 1..maxBytes) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth !in 1..2048 || bounds.outHeight !in 1..2048) return null
    val options = BitmapFactory.Options()
    while (maxOf(bounds.outWidth, bounds.outHeight) / options.inSampleSize.coerceAtLeast(1) > 768) {
        options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

@Composable
internal fun rememberArtistPortrait(
    name: String, tracks: List<String>, artists: List<String>, libraryArtistId: String? = null,
): Painter? = rememberArtworkPainter(
    rememberChosenArtistPortrait(artistPortraitTarget(libraryArtistId, false))
        ?: rememberLibraryPortraitBitmap(name, tracks, artists),
)

internal data class ArtistPortraitImage(
    val bitmap: Bitmap,
    val credit: ArtistPortraitCredit?,
    val serverOverride: Boolean = false,
)

private data class PortraitCheck(val revision: Long, val atMs: Long)
private val portraitChecks = LruCache<String, PortraitCheck>(256)
private val portraitRevision = MutableStateFlow(0L)

internal fun invalidateChosenArtistPortraits() = portraitRevision.update { it + 1 }

internal fun artistPortraitTarget(id: String?, musicbrainz: Boolean): ArtistPortraitTarget? =
    id?.takeIf { runCatching { UUID.fromString(it).toString() }.getOrNull() == it }
        ?.let { ArtistPortraitTarget(it, musicbrainz) }

@Composable
internal fun portraitBinding(): ClientEventBinding? {
    val settings = artworkSettings()?.takeIf { it.accountSignedOut != true } ?: return null
    return ClientEventBinding(
        settings.activeUserId ?: return null,
        settings.deviceId ?: return null,
        settings.activeServerProfileId ?: return null,
    )
}

@Composable
internal fun rememberChosenArtistPortrait(target: ArtistPortraitTarget?, includeCatalog: Boolean = false): Bitmap? {
    if (target == null) return null
    val binding = portraitBinding() ?: return null
    val context = LocalContext.current.applicationContext
    val revision by portraitRevision.collectAsState()
    val source = if (includeCatalog) "welcome" else if (target.musicbrainz) "mb" else "library"
    val name = "${binding.serverProfileId.value}-$source-${target.id}"
    val cacheKey = "sona-portrait:$name"
    return key(binding, target, includeCatalog) {
        produceState(initialValue = decodedImages.get(cacheKey)?.bitmap, revision) {
            withContext(Dispatchers.IO) {
                val directory = File(context.cacheDir, "sona-artist-portraits")
                val file = File(directory, name)
                try {
                    val memory = decodedImages.get(cacheKey)
                    value = memory?.bitmap ?: file.takeIf { it.isFile && it.length() in 1..METADATA_COVER_MAX_BYTES }
                        ?.readBytes()?.let { decodeCover(it, METADATA_COVER_MAX_BYTES) }?.also {
                            decodedImages.put(cacheKey, CachedBitmap(it, file.lastModified()))
                        }
                    PlaybackNetworkPriority.current.awaitAudio()
                    val lock = downloadLocks[(name.hashCode() and Int.MAX_VALUE) % downloadLocks.size]
                    lock.withLock {
                        val checked = portraitChecks.get(cacheKey)
                        if (checked?.revision == revision &&
                            System.currentTimeMillis() - checked.atMs in 0 until 60_000L) {
                            value = decodedImages.get(cacheKey)?.bitmap
                            return@withLock
                        }
                        val bytes = coverRequests.withPermit {
                            AutPlayRuntime.serverFeatures(context, binding).artistPortraitOverride(target, includeCatalog)
                        }
                        val savedAt = System.currentTimeMillis()
                        if (bytes == null) {
                            file.delete()
                            decodedImages.remove(cacheKey)
                            value = null
                        } else {
                            val bitmap = decodeCover(bytes, METADATA_COVER_MAX_BYTES) ?: return@withLock
                            directory.mkdirs()
                            val temp = File.createTempFile("portrait-", ".tmp", directory)
                            try {
                                temp.writeBytes(bytes)
                                temp.renameTo(file)
                            } finally {
                                temp.delete()
                            }
                            decodedImages.put(cacheKey, CachedBitmap(bitmap, savedAt))
                            trimPortraitFiles(directory)
                            value = bitmap
                        }
                        portraitChecks.put(cacheKey, PortraitCheck(revision, savedAt))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Keep the last server portrait available when the connection drops.
                }
            }
        }.value
    }
}

@Composable
internal fun rememberCatalogArtistPortrait(id: String?, welcomeArtistId: String? = null): ArtistPortraitImage? {
    if (welcomeArtistId != null) {
        rememberChosenArtistPortrait(artistPortraitTarget(welcomeArtistId, false), includeCatalog = true)?.let {
            return ArtistPortraitImage(it, null)
        }
    }
    if (id == null || runCatching { UUID.fromString(id).toString() }.getOrNull() != id) return null
    if (welcomeArtistId == null) rememberChosenArtistPortrait(artistPortraitTarget(id, true))?.let {
        return ArtistPortraitImage(it, null, serverOverride = true)
    }
    val context = LocalContext.current.applicationContext
    val settings = artworkSettings()
    val user = settings?.activeUserId
    val profile = settings?.activeServerProfileId
    val device = settings?.deviceId
    val binding = if (user != null && profile != null && device != null) ClientEventBinding(user, device, profile) else null
    return key(id, binding) {
        produceState<ArtistPortraitImage?>(initialValue = null) {
            val store = ArtistPortraitStore(context)
            withContext(Dispatchers.IO) {
                val cached = store.saved(id)?.let { photo ->
                    decodeCover(photo.bytes)?.let { ArtistPortraitImage(it, photo.credit) }
                }
                value = cached ?: store.legacyBytes(id)?.let(::decodeCover)?.let { ArtistPortraitImage(it, null) }
                if (binding != null && cached == null) {
                    suspend fun fetch(): Boolean = try {
                        val photo = store.load(id, AutPlayRuntime.serverFeatures(context, binding))
                        val image = photo?.let { decodeCover(it.bytes) }
                        if (photo != null && image != null) value = ArtistPortraitImage(image, photo.credit)
                        image != null
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                    if (!fetch() && value != null) {
                        networkAvailability(context.getSystemService(ConnectivityManager::class.java))
                            .first { connected -> connected && fetch() }
                    }
                }
            }
        }.value
    }
}

@Composable
internal fun rememberPlaybackArtistPortrait(name: String, artist: ArtistSummary?, trackId: String?): Painter? {
    rememberChosenArtistPortrait(artistPortraitTarget(artist?.key?.artistId?.value, false))?.let {
        return rememberArtworkPainter(it)
    }
    val tracks = remember(trackId, artist) { listOfNotNull(trackId) + artist?.portraitTrackIds.orEmpty() }
    val library = rememberLibraryPortraitBitmap(name, tracks, artist?.portraitArtistIds.orEmpty())
    if (library != null) return rememberArtworkPainter(library)
    if (artist == null) return null
    val settings = artworkSettings() ?: return null
    val user = settings.activeUserId ?: return null
    val device = settings.deviceId ?: return null
    val profile = settings.activeServerProfileId?.takeIf { it == artist.key.profileId } ?: return null
    val identity = rememberArtistRanking(
        LocalContext.current, ClientEventBinding(user, device, profile), artist.key.artistId.value, artist,
        forArtwork = true,
    )
    return rememberCatalogCover(identity.artistMbid, portrait = true)
}

@Composable
internal fun rememberTrackOrArtistArtworkBitmap(
    trackId: String?,
    artistName: String?,
    artist: ArtistSummary? = null,
    artistMbid: String? = null,
    releaseMbid: String? = null,
): Bitmap? {
    (rememberTrackArtworkBitmap(trackId) ?: rememberCatalogBitmap(releaseMbid))?.let { return it }
    val name = (artist?.name ?: artistName)?.takeIf { it.isNotBlank() } ?: return null
    val trackIds = remember(trackId, artist) { listOfNotNull(trackId) + artist?.portraitTrackIds.orEmpty() }
    return rememberLibraryPortraitBitmap(name, trackIds, artist?.portraitArtistIds.orEmpty())
        ?: rememberCatalogBitmap(artistMbid, portrait = true)
}

@Composable
internal fun rememberLibraryPortraitBitmap(name: String, tracks: List<String>, artists: List<String>): Bitmap? {
    if (tracks.isEmpty() && artists.isEmpty()) return null
    val context = LocalContext.current
    val settings = artworkSettings() ?: return null
    val user = settings.activeUserId ?: return null
    val device = settings.deviceId ?: return null
    val profile = settings.activeServerProfileId ?: return null
    val database = remember(context) { AutPlayRuntime.database(context) }
    val evidence by key(database, profile, user, tracks, artists) {
        remember {
            val ids = tracks.distinct().chunked(400)
            val credits = artists.distinct().chunked(400)
            val queries = List(maxOf(ids.size, credits.size)) { i ->
                database.trackMetadataDao().portraitSources(profile.value, ids.getOrElse(i) { emptyList() }, credits.getOrElse(i) { emptyList() })
            }
            if (queries.size == 1) queries.single() else kotlinx.coroutines.flow.combine(queries) { pages ->
                pages.flatMap { it }.distinctBy { it.ref }
            }
        }.collectAsState(initial = emptyList())
    }
    val portraits = remember(evidence, name) {
        val artistName = musicSearchKey(name)
        evidence.mapNotNull { row ->
            val image = runCatching { Json.parseToJsonElement(row.image).jsonObject }.getOrNull() ?: return@mapNotNull null
            fun field(key: String) = (image[key] as? JsonPrimitive)?.contentOrNull
            val artist = field("artist_id")?.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val sha = field("sha256") ?: return@mapNotNull null
            val provider = field("provider")
            if (provider in setOf("DEEZER", "YANDEX") && field("name")?.let(::musicSearchKey) == artistName &&
                sha.matches(Regex("[a-f0-9]{64}"))) Triple(row.ref, provider to artist, sha) else null
        }
    }
    if (portraits.isEmpty()) return null
    val byProvider = portraits.groupBy { it.second.first }
    if (byProvider.values.any { group -> group.map { it.second.second }.distinct().size > 1 }) return null
    val (ref, _, sha) = byProvider.values.maxBy { it.size }.first()
    return rememberMetadataBitmap(profile.value, sha, ref, ClientEventBinding(user, device, profile))
}

private val downloadLocks = Array(32) { kotlinx.coroutines.sync.Mutex() }

@Composable
internal fun rememberMetadataBitmap(
    profile: String,
    sha: String,
    ref: String?,
    binding: ClientEventBinding?,
    path: String? = null,
    previewOnly: Boolean = false,
): Bitmap? {
    val context = LocalContext.current
    val database = remember(context) { AutPlayRuntime.database(context) }
    val cacheKey = "metadata:$profile:${binding?.userId?.value}:$sha"
    return key(profile, sha, ref, binding, path, previewOnly) {
        produceState(initialValue = decodedImages.get(cacheKey)?.bitmap) {
            decodedImages.get(cacheKey)?.let { value = it.bitmap; return@produceState }
            value = withContext(Dispatchers.IO) {
                val dao = database.trackMetadataDao()
                fun decodeCached(path: String?): Bitmap? {
                    if (path == null) return null
                    val file = File(path)
                    val root = File(context.filesDir, "metadata-art").canonicalPath + File.separator
                    return if (file.canonicalPath.startsWith(root) && file.isFile && file.length() in 1..METADATA_COVER_MAX_BYTES)
                        BitmapFactory.decodeFile(file.path)?.also { file.markArtworkUsed() } else null
                }
                try {
                    decodeCached(path ?: dao.artwork(profile, sha)?.filePath)?.let {
                        decodedImages.put(cacheKey, CachedBitmap(it, 0L))
                        return@withContext it
                    }
                    if (binding == null || ref == null) return@withContext null
                    PlaybackNetworkPriority.current.awaitAudio()
                    downloadLocks[(sha.hashCode() and Int.MAX_VALUE) % downloadLocks.size].withLock {
                        decodedImages.get(cacheKey)?.let { return@withLock it.bitmap }
                        val image = decodeCached(dao.artwork(profile, sha)?.filePath) ?:
                            coverRequests.withPermit {
                                val bytes = AutPlayRuntime.serverFeatures(context, binding).metadataArtwork(ref, sha)
                                if (previewOnly) {
                                    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
                                    if (digest == sha) decodeCover(bytes, METADATA_COVER_MAX_BYTES) else null
                                } else {
                                    TrackMetadataRepository(context, database).storeArtwork(profile, bytes, sha)
                                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                }
                            }
                        image?.also { decodedImages.put(cacheKey, CachedBitmap(it, 0L)) }
                    }
                } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
            }
        }.value
    }
}
