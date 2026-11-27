package app.autplay.desktop.presentation

import app.autplay.application.desktop.account.AccountLease
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class CatalogFile(val bytes: ByteArray, val savedAt: Long)

/** Disposable copies of authenticated views. Each account has its own byte and entry budgets. */
internal class DesktopCatalogFiles(private val root: Path) {
    private fun folder(lease: AccountLease) = root.resolve("catalog-pages").resolve(lease.storeId.value)
        .resolve(lease.scopeId.value).resolve("snapshots")

    private fun safe(path: Path) = Files.isDirectory(path, NOFOLLOW_LINKS) &&
        path.toRealPath() == path.toAbsolutePath().normalize()

    suspend fun read(lease: AccountLease, name: String, limit: Int): CatalogFile? = withContext(Dispatchers.IO) {
        require(name.matches(Regex("[A-Za-z0-9_.-]+")) && !name.startsWith("."))
        val dir = folder(lease)
        val path = dir.resolve(name)
        try {
            if (!safe(dir) || !Files.isRegularFile(path, NOFOLLOW_LINKS)) return@withContext null
            val time = Files.getLastModifiedTime(path, NOFOLLOW_LINKS).toMillis()
            Files.newInputStream(path, NOFOLLOW_LINKS).use {
                val bytes = it.readNBytes(limit + 1)
                if (bytes.size in 1..limit) CatalogFile(bytes, time) else null
            }
        } catch (_: IOException) { null }
    }

    suspend fun write(lease: AccountLease, name: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
        require(name.matches(Regex("[A-Za-z0-9_.-]+")) && !name.startsWith("."))
        val dir = folder(lease)
        try {
            var parent = root
            if (!safe(parent)) return@withContext
            for (part in root.relativize(dir)) {
                parent = parent.resolve(part)
                try { Files.createDirectory(parent) } catch (_: java.nio.file.FileAlreadyExistsException) { }
                if (!safe(parent)) return@withContext
            }
            val temp = Files.createTempFile(dir, ".pending-", ".tmp")
            try {
                Files.write(temp, bytes)
                Files.move(temp, dir.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally { Files.deleteIfExists(temp) }
            val files = Files.newDirectoryStream(dir).use { entries ->
                entries.filter { !it.fileName.toString().startsWith(".") && Files.isRegularFile(it, NOFOLLOW_LINKS) }
                    .map { Triple(it, Files.getLastModifiedTime(it, NOFOLLOW_LINKS).toMillis(), Files.size(it)) }
                    .sortedByDescending { it.second }
            }
            var total = 0L
            files.forEachIndexed { index, file ->
                total += file.third
                if (index >= 512 || total > 64L * 1024 * 1024) Files.deleteIfExists(file.first)
            }
        } catch (_: IOException) { /* A read-only or full cache still permits online browsing. */ }
    }
}
