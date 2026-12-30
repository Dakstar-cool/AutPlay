package app.autplay.application.library

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import androidx.core.graphics.scale
import androidx.core.net.toUri
import app.autplay.AutPlayRuntime
import app.autplay.application.search.refreshTrackSearch
import app.autplay.application.server.ServerFeatureRepository
import androidx.room3.withWriteTransaction
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.MetadataArtworkEntity
import app.autplay.work.ArtworkMaintenanceWorker
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

class TrackMetadataRepository(
    private val context: Context,
    private val database: AutPlayDatabase = AutPlayRuntime.database(context),
) {

    /** Read through the cache for the current stream while ordinary library sync continues. */
    internal suspend fun loadForPlayback(
        profile: String,
        track: String,
        getMetadata: suspend (String) -> JsonObject,
        getArtwork: suspend (String, String) -> ByteArray,
    ) {
        val ref = database.libraryDao().trackRef(track) ?: return
        if (ref.serverProfileId != profile || ref.deletedAtMs != null) return
        val serverId = ref.serverUserTrackRefId ?: return
        val dao = database.trackMetadataDao()
        var cached = dao.get(profile, track)
        if (cached == null) {
            project(profile, track, getMetadata(serverId))
            cached = dao.get(profile, track)
        }
        val sha = cached?.artworkSha256?.takeUnless { it == MUZMO_PLACEHOLDER_ARTWORK_SHA256 } ?: return
        val artwork = dao.artwork(profile, sha)
        val usable = artwork != null && withContext(Dispatchers.IO) {
            val file = File(artwork.filePath)
            if (!file.isFile || artwork.byteSize !in 1..2_097_152 || file.length() != artwork.byteSize) return@withContext false
            file.markArtworkUsed()
            true
        }
        if (!usable) storeArtwork(profile, getArtwork(serverId, sha), sha)
    }

    suspend fun project(profile: String, track: String, root: JsonObject) {
        database.withWriteTransaction {
            check(database.projectMetadata(profile, track, root)) { "METADATA_INVALID" }
            database.refreshTrackSearch(track)
        }
    }

    /** A download may precede metadata sync, or be represented solely by a release. */
    internal suspend fun fetchDownloadCovers(profile: String, api: ServerFeatureRepository, after: String): String? =
        withContext(Dispatchers.IO) {
            val dao = database.trackMetadataDao()
            val tracks = dao.offlineCoverTargets(profile, after, 40)
            val covers = ArtworkCache(context.filesDir, context.cacheDir)
            for (track in tracks) {
                if (dao.get(profile, track) == null) {
                    try {
                        loadForPlayback(profile, track, api::trackMetadata, api::metadataArtwork)
                    } catch (error: Exception) {
                        if (error is kotlinx.coroutines.CancellationException || error.message != "SERVER_HTTP_404") throw error
                    }
                }
                val source = dao.coverSource(profile, track).first() ?: continue
                if (source.path != null) continue
                source.releaseMbid?.let { fetchReleaseCover(api, covers, it, offline = true) }
            }
            tracks.lastOrNull()?.takeIf { tracks.size == 40 }
        }

    internal suspend fun fetchReleaseCover(
        api: ServerFeatureRepository, covers: ArtworkCache, id: String, offline: Boolean,
    ): Int {
        if (runCatching { java.util.UUID.fromString(id).toString() }.getOrNull() != id) return 0
        val cached = if (offline) covers.hasOfflineRelease(id) else covers.catalogFile(id).isFile
        if (cached) return 0
        val missing = File(context.cacheDir, "catalog-art/$id.missing")
        if (missing.isFile && System.currentTimeMillis() - missing.lastModified() in 0 until MISSING_COVER_TTL) return 0
        val bytes = try { api.catalogCover(id) } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException || error.message != "SERVER_HTTP_404") throw error
            missing.parentFile?.mkdirs()
            missing.writeText("")
            ArtworkMaintenanceWorker.afterWrite(context)
            return 0
        }
        if (bytes.size !in 1..1_048_576) return 0
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..2048 || bounds.outHeight !in 1..2048) return 0
        covers.storeCatalog(id, bytes, offline)
        ArtworkMaintenanceWorker.afterWrite(context)
        return bytes.size
    }

    suspend fun fetchArtwork(profile: String, api: ServerFeatureRepository, shard: ArtworkShard, offset: Int = 0): ArtworkBatchResult = withContext(Dispatchers.IO) {
        require(offset >= 0)
        val dao = database.trackMetadataDao()
        val before = dao.missingArtworkCount(profile, shard.lowerSha, shard.upperSha)
        val batch = dao.missingArtwork(profile, shard.lowerSha, shard.upperSha, 40, offset)
        for (metadata in batch) {
            val ref = database.libraryDao().trackRef(metadata.localUserTrackRefId) ?: continue
            if (ref.serverProfileId != profile || ref.deletedAtMs != null) continue
            val serverId = ref.serverUserTrackRefId ?: continue
            val sha = metadata.artworkSha256 ?: continue
            val bytes = try { api.metadataArtwork(serverId, sha) } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                if (error.message == "SERVER_HTTP_404") {
                    // A removal or a newer cover must not block the rest of the batch.
                    try { project(profile, ref.localUserTrackRefId, api.trackMetadata(serverId)) }
                    catch (refresh: Exception) { if (refresh is kotlinx.coroutines.CancellationException) throw refresh }
                    continue
                }
                throw error
            }
            check(digest(bytes) == sha) { "METADATA_ARTWORK_INTEGRITY" }
            storeArtwork(profile, bytes, sha)
        }
        val remaining = dao.missingArtworkCount(profile, shard.lowerSha, shard.upperSha)
        // A stored cover or a refreshed 404 may remove several references at once.
        // Restart at the head after progress; otherwise skip this unavailable page.
        ArtworkBatchResult(remaining, when {
            remaining < before -> 0
            batch.isEmpty() -> remaining
            else -> offset + batch.size
        })
    }

    suspend fun storeArtwork(profile: String, bytes: ByteArray, sha: String = digest(bytes)): String = withContext(Dispatchers.IO) {
        artworkPublication.withLock { writeArtwork(profile, bytes, sha) }
        ArtworkMaintenanceWorker.afterWrite(context)
        sha
    }

    private suspend fun writeArtwork(profile: String, bytes: ByteArray, sha: String) {
        require(bytes.size in 1..2_097_152 && sha.matches(Regex("[a-f0-9]{64}")))
        require(digest(bytes) == sha)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth in 1..500 && bounds.outHeight in 1..500 && bounds.outMimeType == "image/jpeg")
        val directory = File(context.filesDir, "metadata-art/${artworkDirectory(profile)}").apply { mkdirs() }
        val target = File(directory, "$sha.jpg")
        val temporary = File.createTempFile("art-", ".part", directory)
        try {
            FileOutputStream(temporary).use { output -> output.write(bytes); output.fd.sync() }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            database.trackMetadataDao().upsertArtwork(MetadataArtworkEntity(profile, sha, target.absolutePath, bytes.size.toLong()))
        } finally { temporary.delete() }
    }

    /** Read only the user-selected local media; never retag or replace its bytes. */
    suspend fun readLocal(track: String, uri: Uri) = withContext(Dispatchers.IO) {
        val ref = database.libraryDao().trackRef(track) ?: return@withContext
        val existing = database.trackMetadataDao().get(ref.serverProfileId, track)?.decoded()
        val version = existing?.payload?.get("local_reader_version")?.jsonPrimitive?.intOrNull ?: 0
        if (version >= LOCAL_READER_VERSION) return@withContext
        val reader = MediaMetadataRetriever()
        try {
            try {
                reader.setDataSource(context, uri)
            } catch (error: RuntimeException) {
                throw java.io.IOException("Cannot open local audio metadata", error)
            }
            var hasDate = false
            val platformFields = buildJsonObject {
                reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE)?.let {
                    val genres = embeddedTags(listOf(it), genre = true)
                    if (genres.isNotEmpty()) put("genres", genres)
                }
                mapOf("title" to MediaMetadataRetriever.METADATA_KEY_TITLE, "artist" to MediaMetadataRetriever.METADATA_KEY_ARTIST,
                    "album" to MediaMetadataRetriever.METADATA_KEY_ALBUM, "album_artist" to MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST,
                    "composer" to MediaMetadataRetriever.METADATA_KEY_COMPOSER,
                    "release_date" to MediaMetadataRetriever.METADATA_KEY_DATE).forEach { (key, tag) ->
                    val value = reader.extractMetadata(tag)?.trim()?.takeIf { it.length in 1..500 }
                    if (value != null && (key != "release_date" || validMetadataDate(value))) { put(key, value); if (key == "release_date") hasDate = true }
                }
                if (!hasDate) reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR)
                    ?.takeIf { it.matches(Regex("[0-9]{4}")) }?.let { put("release_date", it) }
            }
            val values = JsonObject(platformFields + embeddedId3Fields(context, uri))
            val previousArtwork = (existing?.payload?.get("local_artwork_sha256") as? JsonPrimitive)?.contentOrNull
            val reuseArtwork = version == 3 || (version == 2 && previousArtwork != null)
            val artwork = if (reuseArtwork) null else reader.embeddedPicture?.takeIf { it.size <= 4_194_304 && digest(it) != MUZMO_PLACEHOLDER_ARTWORK_SHA256 }
                ?.let { normalizeArtwork(it) }
                ?: mediaStoreArtwork(uri)
            val sha = if (reuseArtwork) previousArtwork else artwork?.let(::digest)?.takeUnless { it == MUZMO_PLACEHOLDER_ARTWORK_SHA256 }
            val root = buildJsonObject {
                put("revision", 0); put("state", "LOCAL"); put("fields", values); put("local_reader_version", LOCAL_READER_VERSION)
                put("provenance", buildJsonObject { values.keys.forEach { field -> put(field, buildJsonObject {
                    put("source", "EMBEDDED"); put("source_id", "local-file"); put("locked", false)
                }) } })
                put("candidates", JsonArray(emptyList())); sha?.let { put("artwork_sha256", it) }
            }
            if (artwork != null && sha != null) {
                artworkPublication.withLock {
                    writeArtwork(ref.serverProfileId, artwork, sha)
                    project(ref.serverProfileId, track, root)
                }
            } else project(ref.serverProfileId, track, root)
        } finally {
            reader.release()
        }
    }

    /** Older phone imports already have a readable URI. Re-index them in pages on the first Home visits after upgrade. */
    internal suspend fun refreshLegacyTags(profile: String) = withContext(Dispatchers.IO) {
        var after = ""
        do {
            val rows = database.trackMetadataDao().olderLocalTags(profile, after, LOCAL_READER_VERSION, 32)
            for (row in rows) {
                try { readLocal(row.track, row.uri.toUri()) }
                catch (_: SecurityException) { /* The owner can restore access to this URI later. */ }
                catch (_: java.io.IOException) { /* Continue with the remaining local files. */ }
                catch (_: IllegalArgumentException) { /* An unsupported or missing source is not readable. */ }
            }
            if (rows.isNotEmpty()) after = rows.last().track
        } while (rows.size == 32)
    }

    private fun mediaStoreArtwork(uri: Uri): ByteArray? {
        if (Build.VERSION.SDK_INT < 29 || uri.scheme != "content" || uri.authority != MediaStore.AUTHORITY) return null
        val path = uri.pathSegments
        if (path.size != 4 || path[1] != "audio" || path[2] != "media" || path[3].toLongOrNull() == null) return null
        return try {
            val resolver = context.contentResolver
            val projection = arrayOf(MediaStore.Audio.Media.ALBUM_ID, MediaStore.Audio.Media.ALBUM)
            val id = resolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst() || cursor.isNull(0) || cursor.getString(1).isNullOrBlank() ||
                    cursor.getString(1) == MediaStore.UNKNOWN_STRING) null else cursor.getLong(0).takeIf { it > 0 }
            } ?: return null
            val album = ContentUris.withAppendedId(MediaStore.Audio.Albums.getContentUri(MediaStore.getVolumeName(uri)), id)
            normalizeBitmap(resolver.loadThumbnail(album, Size(500, 500), null))
        } catch (_: java.io.IOException) { null }
          catch (_: SecurityException) { null }
          catch (_: IllegalArgumentException) { null }
    }

    private fun normalizeArtwork(bytes: ByteArray): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..4096 || bounds.outHeight !in 1..4096) return null
        val sample = Integer.highestOneBit(maxOf(bounds.outWidth, bounds.outHeight) / 500).coerceAtLeast(1)
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        return normalizeBitmap(image)
    }

    private fun normalizeBitmap(image: Bitmap): ByteArray? {
        val factor = minOf(1f, 500f / maxOf(image.width, image.height))
        val resized = image.scale(maxOf(1, (image.width * factor).toInt()), maxOf(1, (image.height * factor).toInt()), true)
        return try { ByteArrayOutputStream().use { output -> if (resized.compress(Bitmap.CompressFormat.JPEG, 85, output)) output.toByteArray() else null } }
        finally { if (resized !== image) resized.recycle(); image.recycle() }
    }

    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

private const val LOCAL_READER_VERSION = 4

data class ArtworkBatchResult(val remaining: Int, val nextOffset: Int)

/** SHA-256 prefixes partition references without moving rows between concurrent workers. */
enum class ArtworkShard(val lowerSha: String, val upperSha: String) {
    FIRST("0", "4"), SECOND("4", "8"), THIRD("8", "c"), FOURTH("c", "g");

    companion object {
        fun fromIndex(index: Int): ArtworkShard? = entries.getOrNull(index)
    }
}
