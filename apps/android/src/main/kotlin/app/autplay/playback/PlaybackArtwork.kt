package app.autplay.playback

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import app.autplay.application.library.markArtworkUsed
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** Media3 retains artwork for resolved queue entries and projects it to system controllers. */
internal class PlaybackArtwork(private val directory: File) {
    private val thumbnails = object : LruCache<String, ByteArray>(512 * 1024) {
        override fun sizeOf(key: String, value: ByteArray) = value.size
    }

    fun thumbnail(path: String?): ByteArray? {
        if (path == null) return null
        return try {
            val file = File(path).canonicalFile
            if (!file.toPath().startsWith(directory.canonicalFile.toPath()) || !file.isFile ||
                file.length() !in 1..2_097_152) return null
            // Metadata artwork filenames are immutable content hashes.
            file.markArtworkUsed()
            thumbnails.get(file.path) ?: decodeThumbnail(file)?.also { thumbnails.put(file.path, it) }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun decodeThumbnail(file: File): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth !in 1..500 || bounds.outHeight !in 1..500 || bounds.outMimeType != "image/jpeg") return null
        val edge = maxOf(bounds.outWidth, bounds.outHeight)
        if (edge <= MAX_EDGE && file.length() <= MAX_BYTES) return file.readBytes()
        val options = BitmapFactory.Options()
        // Each pass halves both dimensions in the decoder. Even a noisy cover fits at the next size.
        var sample = 1
        while ((edge + sample - 1) / sample > MAX_EDGE) sample *= 2
        while (sample <= edge * 2) {
            options.inSampleSize = sample
            val bitmap = BitmapFactory.decodeFile(file.path, options) ?: return null
            try {
                val output = ByteArrayOutputStream()
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output)) return null
                if (output.size() <= MAX_BYTES) return output.toByteArray()
            } finally { bitmap.recycle() }
            sample *= 2
        }
        return null
    }

    private companion object {
        const val MAX_EDGE = 192
        const val MAX_BYTES = 32 * 1024
    }
}
