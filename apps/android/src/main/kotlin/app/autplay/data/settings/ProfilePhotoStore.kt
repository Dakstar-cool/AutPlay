package app.autplay.data.settings

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.AtomicFile
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal class ProfilePhotoStore(private val context: Context, settings: NonSecretSettings) {
    private val owner = when {
        settings.accountSignedOut -> "local"
        settings.portableAccountId != null -> "portable:${settings.portableAccountId}"
        settings.activeUserId != null -> "server:${settings.activeServerProfileId?.value}:${settings.activeUserId.value}"
        else -> "local"
    }
    private val photo = AtomicFile(File(context.noBackupFilesDir, "profile-photo-${photoKey(owner)}.jpg"))

    suspend fun read(): Bitmap? = withContext(Dispatchers.IO) {
        try {
            photo.openRead().use { BitmapFactory.decodeStream(it) }
        } catch (_: IOException) {
            null
        }
    }

    suspend fun roomThumbnail(): ByteArray? = withContext(Dispatchers.IO) {
        read()?.let(::encodeRoomThumbnail)
    }

    suspend fun save(uri: Uri): Bitmap = withContext(Dispatchers.IO) {
        require(uri.scheme == "content")
        val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                val width = info.size.width
                val height = info.size.height
                val scale = PHOTO_SIZE.toFloat() / maxOf(width, height)
                if (scale < 1f) decoder.setTargetSize((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            decodeLegacy(uri)
        }
        val output = photo.startWrite()
        try {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 88, output)) throw IOException("PROFILE_PHOTO_ENCODE_FAILED")
            photo.finishWrite(output)
            photoChanges.update { it + 1 }
        } catch (error: Exception) {
            photo.failWrite(output)
            throw error
        }
        bitmap
    }

    suspend fun remove() = withContext(Dispatchers.IO) {
        photo.delete()
        photoChanges.update { it + 1 }
    }

    private fun decodeLegacy(uri: Uri): Bitmap {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        if (minOf(options.outWidth, options.outHeight) <= 0) throw IOException("PROFILE_PHOTO_INVALID")
        val sample = Integer.highestOneBit((maxOf(options.outWidth, options.outHeight) / PHOTO_SIZE).coerceAtLeast(1))
        val bitmap = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw IOException("PROFILE_PHOTO_INVALID")
        val scale = PHOTO_SIZE.toFloat() / maxOf(bitmap.width, bitmap.height)
        return if (scale >= 1f) bitmap else bitmap.scale(
            (bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1),
        )
    }

    companion object {
        private val photoChanges = MutableStateFlow(0L)
        val changes = photoChanges.asStateFlow()
        private const val PHOTO_SIZE = 320
        private fun photoKey(owner: String): String = MessageDigest.getInstance("SHA-256")
            .digest(owner.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}


/** Encode sRGB pixels only. Some Android JPEG encoders append an ICC profile even for sRGB. */
internal fun encodeRoomThumbnail(bitmap: Bitmap): ByteArray {
    val scale = minOf(1f, 160f / maxOf(bitmap.width, bitmap.height))
    val small = createBitmap(
        (bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1),
    )
    android.graphics.Canvas(small).drawBitmap(bitmap, null, android.graphics.Rect(0, 0, small.width, small.height),
        android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
    val encoded = ByteArrayOutputStream().use { out ->
        check(small.compress(Bitmap.CompressFormat.JPEG, 75, out))
        out.toByteArray()
    }
    val image = ByteArrayOutputStream(encoded.size)
    image.write(encoded, 0, 2)
    var offset = 2
    while (offset + 4 <= encoded.size) {
        check(encoded[offset].toInt() and 0xff == 0xff)
        val marker = encoded[offset + 1].toInt() and 0xff
        if (marker == 0xda) {
            image.write(encoded, offset, encoded.size - offset)
            return image.toByteArray().also { check(it.size <= 32_768) }
        }
        val size = ((encoded[offset + 2].toInt() and 0xff) shl 8) or (encoded[offset + 3].toInt() and 0xff)
        check(size >= 2 && offset + 2 + size <= encoded.size)
        if (marker !in 0xe0..0xef && marker != 0xfe) image.write(encoded, offset, 2 + size)
        offset += 2 + size
    }
    throw IOException("PROFILE_PHOTO_ENCODE_FAILED")
}
