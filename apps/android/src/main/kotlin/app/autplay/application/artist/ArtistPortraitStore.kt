package app.autplay.application.artist

import android.content.Context
import android.util.AtomicFile
import app.autplay.application.server.CatalogArtworkPending
import app.autplay.application.server.ServerFeatureRepository
import app.autplay.application.server.catalogueUuid
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class ArtistPortrait(val bytes: ByteArray, val credit: ArtistPortraitCredit)

internal data class ArtistPortraitCredit(
    val provider: String,
    val source: String,
    val author: String?,
    val license: String?,
    val licenseUrl: String?,
)

internal class ArtistPortraitStore(private val context: Context) {
    suspend fun saved(id: String): ArtistPortrait? = withContext(Dispatchers.IO) {
        catalogueUuid(id)
        read(file(id, pinned = true))?.portrait ?: read(file(id, pinned = false))?.portrait
    }

    // The old catalogue cache stored verified portrait bytes without credit.
    suspend fun legacyBytes(id: String): ByteArray? = withContext(Dispatchers.IO) {
        catalogueUuid(id)
        runCatching {
            java.io.RandomAccessFile(File(context.cacheDir, "catalog-art/artist-$id"), "r").use { file ->
                val length = file.length()
                require(length in 1..MAX_BYTES.toLong())
                ByteArray(length.toInt()).also(file::readFully)
            }
        }.getOrNull()
    }

    suspend fun load(id: String, server: ServerFeatureRepository, pinned: Boolean = false): ArtistPortrait? =
        withContext(Dispatchers.IO) {
            catalogueUuid(id)
            locks[(id.hashCode() and Int.MAX_VALUE) % locks.size].withLock {
                read(file(id, pinned = true))?.let { return@withLock it.portrait }
                val cached = read(file(id, pinned = false))
                if (cached != null && (pinned || System.currentTimeMillis() - cached.at in 0 until CACHE_LIFETIME_MS)) {
                    if (pinned) write(file(id, pinned = true), cached)
                    return@withLock cached.portrait
                }
                val response = fetch(id, server) ?: return@withLock cached?.portrait
                val portrait = unpack(response.first, response.second) ?: return@withLock cached?.portrait
                write(file(id, pinned), StoredPortrait(portrait, requireNotNull(response.second), System.currentTimeMillis()))
                portrait
            }
        }

    private fun file(id: String, pinned: Boolean): File =
        File(File(if (pinned) context.filesDir else context.cacheDir, "artist-portraits"), id)

    private fun read(file: File): StoredPortrait? = runCatching {
        require(file.length() <= MAX_BYTES + MAX_CREDIT + 32)
        DataInputStream(AtomicFile(file).openRead()).use { input ->
            val at = input.readLong()
            val encoded = input.readUTF()
            val count = input.readInt()
            require(count in 1..MAX_BYTES)
            val bytes = ByteArray(count)
            input.readFully(bytes)
            unpack(bytes, encoded)?.let { StoredPortrait(it, encoded, at) }
        }
    }.getOrNull()

    private fun write(file: File, entry: StoredPortrait) {
        val directory = requireNotNull(file.parentFile)
        directory.mkdirs()
        val destination = AtomicFile(file)
        val output = destination.startWrite()
        try {
            val data = DataOutputStream(output)
            data.writeLong(entry.at)
            data.writeUTF(entry.encoded)
            data.writeInt(entry.portrait.bytes.size)
            data.write(entry.portrait.bytes)
            destination.finishWrite(output)
        } catch (error: java.io.IOException) {
            destination.failWrite(output)
            throw error
        }
        if (directory.parentFile == context.cacheDir) {
            directory.listFiles()?.filter { it.name.matches(Regex("[a-f0-9-]{36}")) }
                ?.sortedByDescending(File::lastModified)?.drop(96)?.forEach { it.delete() }
        }
    }

    private suspend fun fetch(id: String, server: ServerFeatureRepository): Pair<ByteArray, String?>? {
        repeat(5) { attempt ->
            try {
                return server.catalogArtistPortrait(id)
            } catch (pending: CatalogArtworkPending) {
                if (attempt < 4) delay(pending.retryAfterMillis)
            }
        }
        return null
    }

    private fun unpack(bytes: ByteArray, encoded: String?): ArtistPortrait? = runCatching {
        require(bytes.size in 1..MAX_BYTES && encoded != null && encoded.length in 1..MAX_CREDIT)
        val document = Json.parseToJsonElement(Base64.getDecoder().decode(encoded).toString(Charsets.UTF_8)).jsonObject
        fun field(name: String): String? = document[name]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
        fun link(name: String, hosts: Set<String>): String? {
            val url = field(name)?.toHttpUrlOrNull() ?: return null
            return url.toString().takeIf { url.isHttps && url.host in hosts && url.username.isEmpty() && url.password.isEmpty() }
        }
        val provider = requireNotNull(field("provider"))
        val source = requireNotNull(link("source", setOf("www.deezer.com", "commons.wikimedia.org")))
        val author = field("author")
        val license = field("license")
        val licenseUrl = link("license_url", setOf("creativecommons.org"))
        require(provider == "Deezer" || provider == "Wikimedia Commons" && author != null && license != null && licenseUrl != null)
        ArtistPortrait(bytes, ArtistPortraitCredit(provider, source, author, license, licenseUrl))
    }.getOrNull()

    private data class StoredPortrait(val portrait: ArtistPortrait, val encoded: String, val at: Long)

    private companion object {
        const val MAX_BYTES = 1_048_576
        const val MAX_CREDIT = 8_192
        const val CACHE_LIFETIME_MS = 604_800_000L
        val locks = Array(16) { Mutex() }
    }
}
