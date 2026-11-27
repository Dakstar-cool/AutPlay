package app.autplay.desktop.presentation

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import app.autplay.application.desktop.account.AccountLease
import app.autplay.desktop.sync.DomainRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal class DesktopCatalogArtwork(
    private val files: DesktopCatalogFiles,
    private val requireOwner: (AccountLease) -> Unit,
    private val fetch: suspend (AccountLease, DomainRoute.Cover) -> ByteArray?,
) {
    private val coverSlots = kotlinx.coroutines.sync.Semaphore(2)
    private val coverLocks = Array(32) { kotlinx.coroutines.sync.Mutex() }
    private data class CoverImage(val image: ImageBitmap, val savedAt: Long)
    private val covers = object : LinkedHashMap<Pair<AccountLease, String>, CoverImage>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<AccountLease, String>, CoverImage>?) = size > 128
    }

    fun visibleCover(lease: AccountLease, route: DomainRoute.Cover): ImageBitmap? {
        requireOwner(lease)
        return synchronized(covers) { covers[lease to route.path]?.image }
    }

    private suspend fun decodeCover(bytes: ByteArray): ImageBitmap? = withContext(Dispatchers.IO) {
        javax.imageio.stream.MemoryCacheImageInputStream(bytes.inputStream()).use { input ->
            val reader = javax.imageio.ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return@use null
            try {
                reader.input = input
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                if (width !in 1..2048 || height !in 1..2048) return@use null
                val options = reader.defaultReadParam
                val sample = ((maxOf(width, height) + 127) / 128).coerceAtLeast(1)
                options.setSourceSubsampling(sample, sample, 0, 0)
                reader.read(0, options).toComposeImageBitmap()
            } finally { reader.dispose() }
        }
    }

    suspend fun cover(lease: AccountLease, route: DomainRoute.Cover, show: (ImageBitmap) -> Unit) {
        val key = lease to route.path
        val file = "cover-" + route.path.removePrefix("/music/discovery/").replace('/', '-')
        coverLocks[(key.hashCode() and Int.MAX_VALUE) % coverLocks.size].withLock {
            requireOwner(lease)
            var cached = synchronized(covers) { covers[key] }
            if (cached == null) {
                files.read(lease, file, route.responseCap)?.let { entry ->
                    val bitmap = try { decodeCover(entry.bytes) } catch (_: java.io.IOException) { null }
                    if (bitmap != null) cached = CoverImage(bitmap, entry.savedAt)
                }
            }
            cached?.let {
                requireOwner(lease)
                synchronized(covers) { covers[key] = it }
                show(it.image)
                if (System.currentTimeMillis() - it.savedAt in 0 until 7L * 86_400_000L) return@withLock
            }
            val missing = files.read(lease, "$file.missing", 1)
            if (missing != null && System.currentTimeMillis() - missing.savedAt in 0 until 43_200_000L) return@withLock
            coverSlots.withPermit {
                val bytes = fetch(lease, route)
                if (bytes == null) {
                    requireOwner(lease)
                    files.write(lease, "$file.missing", byteArrayOf(1))
                    return@withPermit
                }
                try {
                    val bitmap = decodeCover(bytes) ?: return@withPermit
                    requireOwner(lease)
                    files.write(lease, file, bytes)
                    requireOwner(lease)
                    synchronized(covers) { covers[key] = CoverImage(bitmap, System.currentTimeMillis()) }
                    show(bitmap)
                } finally { bytes.fill(0) }
            }
        }
    }
}
