package app.autplay.application.library

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.metadata.id3.Id3Util
import androidx.media3.extractor.metadata.id3.Id3Decoder
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import java.io.DataInputStream
import kotlinx.serialization.json.*

/** Some platform retrievers omit ID3v2.4 dates. Decode bounded text frames with Media3. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun embeddedId3Fields(context: Context, uri: Uri): JsonObject = try {
    context.contentResolver.openInputStream(uri)?.use { raw ->
        val input = DataInputStream(raw)
        val header = ByteArray(10)
        input.readFully(header)
        if (String(header, 0, 3, Charsets.US_ASCII) != "ID3" || (6..9).any { header[it].toInt() < 0 }) return@use JsonObject(emptyMap())
        val length = (6..9).fold(0) { value, index -> (value shl 7) or header[index].toInt() }
        if (length !in 1..4_194_304) return@use JsonObject(emptyMap())
        val bytes = ByteArray(length + 10)
        header.copyInto(bytes)
        input.readFully(bytes, 10, length)
        val decoded = Id3Decoder { _, first, _, _, _ -> first == 'T'.code }.decode(bytes, bytes.size)
            ?: return@use JsonObject(emptyMap())
        val frames = (0 until decoded.length()).mapNotNull { decoded[it] as? TextInformationFrame }
        val fields = linkedMapOf<String, JsonElement>()
        for ((key, ids) in mapOf("genres" to setOf("TCON", "TCO"), "moods" to setOf("TMOO"))) {
            val tags = embeddedTags(frames.filter { it.id in ids }.flatMap { it.values }, genre = key == "genres")
            if (tags.isNotEmpty()) fields[key] = tags
        }
        frames.sortedBy { if (it.id in setOf("TYER", "TYE", "TORY")) 0 else 1 }.forEach { frame ->
            val text = when (frame.id) {
                "TPE1", "TP1", "TCOM", "TCM" -> frame.values.joinToString("; ") { it.trim() }
                else -> frame.values.firstOrNull()?.trim()
            }
            val value = text?.takeIf { it.length in 1..500 && it.none { c -> c.code < 32 } } ?: return@forEach
            val key = when (frame.id) {
                "TIT2", "TT2" -> "title"; "TPE1", "TP1" -> "artist"; "TALB", "TAL" -> "album"
                "TCOM", "TCM" -> "composer"
                "TPE2", "TP2" -> "album_artist"; "TPUB", "TPB" -> "label"
                "TDRC", "TDRL", "TYER", "TYE" -> "release_date"; "TDOR", "TORY" -> "original_release_date"
                "TRCK", "TRK" -> "track_number"; "TPOS", "TPA" -> "disc_number"
                else -> null
            } ?: return@forEach
            if (key.endsWith("_date")) {
                if (validMetadataDate(value)) fields[key] = JsonPrimitive(value)
            } else if (key.endsWith("_number")) {
                value.substringBefore('/').toIntOrNull()?.takeIf { it in 1..9999 }?.let { fields[key] = JsonPrimitive(it) }
            } else fields[key] = JsonPrimitive(value)
        }
        JsonObject(fields)
    } ?: JsonObject(emptyMap())
} catch (_: java.io.IOException) { JsonObject(emptyMap())
} catch (_: RuntimeException) { JsonObject(emptyMap()) }

private val numericGenre = Regex("""(?:\((\d{1,3})\)|(\d{1,3}))""")

@androidx.annotation.OptIn(UnstableApi::class)
internal fun embeddedTags(values: List<String>, genre: Boolean): JsonArray {
    val result = values.flatMap { it.split(';', '\u0000') }.map(String::trim).mapNotNull { tag ->
        val code = if (genre) numericGenre.matchEntire(tag)?.let { match ->
            match.groupValues.drop(1).first(String::isNotEmpty).toInt()
        } else null
        if (code != null) Id3Util.resolveV1Genre(code) else tag
    }.filter { it.length in 1..100 && it.none(Char::isISOControl) }
        .distinctBy { it.lowercase(java.util.Locale.ROOT) }.take(12)
    return JsonArray(result.map(::JsonPrimitive))
}

internal fun validMetadataDate(value: String): Boolean = runCatching {
    require(value.matches(Regex("[0-9]{4}(-[0-9]{2})?(-[0-9]{2})?")))
    when (value.length) {
        4 -> require(java.time.Year.parse(value).value in 1..9999)
        7 -> require(java.time.YearMonth.parse(value).year in 1..9999)
        10 -> require(java.time.LocalDate.parse(value).year in 1..9999)
        else -> error("date")
    }
}.isSuccess
