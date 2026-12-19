package app.autplay.application.recommendation

import android.content.Context
import app.autplay.BuildConfig
import app.autplay.application.library.TrackMetadata
import app.autplay.data.local.entity.TrackMetadataEntity
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.*

/** Artwork uses shared explicit tags. Only the QA preview can supply extra window evidence. */
internal object PulsePalette {
    val qaSnapshotsEnabled = BuildConfig.DEBUG && BuildConfig.APPLICATION_ID in
        setOf("app.autplay.qa", "app.autplay.qa.musicshare")
    private val moods = setOf("fun", "sad", "happy", "calm", "energy", "aggressive", "melancholy", "romance",
        "sultry", "dreamy", "dark", "hope", "inspiration", "uplift", "positive", "humor", "emotional", "motivation", "mellow")
    private val activities = setOf("dance", "party", "running", "focus", "workout", "sport", "meditation", "sleep", "wake_up")
    private val genres = setOf("genre:electronic", "genre:rock", "genre:hip_hop", "genre:pop",
        "genre:classical", "genre:jazz", "other:metal", "other:folk", "other:country", "other:reggae",
        "other:rnb", "other:blues", "other:latin", "other:ambient")
    private val aliases = mapOf(
        "melancholic" to "melancholy", "romantic" to "romance", "love" to "romance",
        "sexy" to "sultry", "dream" to "dreamy", "hopeful" to "hope", "inspiring" to "inspiration",
        "uplifting" to "uplift", "funny" to "humor", "motivational" to "motivation", "meditative" to "meditation",
        "танцы" to "dance", "медитация" to "meditation", "мечтательное" to "dreamy",
    )

    fun key(id: String): String = when {
        id == "tag:r&b" -> "other:rnb"
        id.startsWith("tag:") -> "other:" + id.removePrefix("tag:")
        HomeWheelTags.isGenreCard(id) -> "genre:$id"
        else -> id
    }

    /** A local explicit value, even a cleared one, takes precedence over any score. */
    fun labels(card: TrackMetadata, evidence: PulseEvidence?): Set<String> {
        val proof = card.provenance["moods"] as? JsonObject
        val forced = (proof?.get("locked") as? JsonPrimitive)?.booleanOrNull == true ||
            (proof?.get("source") as? JsonPrimitive)?.content in setOf("USER", "EMBEDDED")
        val manual = forced || ("moods" in card.fields && card.payload["audio_moods_v1"] != card.fields["moods"])
        val explicit = if (!manual) emptySet() else card.moods().mapTo(mutableSetOf()) { raw ->
            val tag = raw.lowercase(Locale.ROOT).replace(' ', '_')
            HomeWheelTags.mood(raw) ?: aliases[tag] ?: tag
        }
        val genres = card.genres().mapNotNull(HomeWheelTags::genre)
            .map { key(HomeWheelTags.family(it) ?: it) }.toSet()
        val fixed = listOf(explicit.intersect(moods).singleOrNull(), explicit.intersect(activities).singleOrNull(),
            genres.singleOrNull())
        val explicitGenre = "genres" in card.fields || "genres" in card.provenance
        val variable = (if (manual) 0 else 3) or (if (explicitGenre) 0 else 4)
        return buildSet {
            // Compare complete combinations. Never combine independent winning pairs into a triple.
            for (mask in listOf(3, 5, 6, 7)) {
                val scored = mask and variable
                val choice = if (scored == 0) fixed else evidence?.choose(scored) ?: continue
                val labels = (0..2).mapNotNull { i ->
                    val bit = 1 shl i
                    when {
                        mask and bit == 0 -> null
                        scored and bit != 0 -> choice[i]
                        else -> fixed[i]
                    }
                }
                if (labels.size == Integer.bitCount(mask)) add(labels.joinToString("+"))
            }
        }
    }

    /** Ignore an expired, withdrawn or foreign snapshot. Never persist it in Room or sync it. */
    class Snapshot(val issued: Long, val expires: Long, val tracks: Map<String, PulseEvidence>)

    fun snapshots(context: Context, owner: String): Flow<Map<String, PulseEvidence>> {
        if (!qaSnapshotsEnabled) return flowOf(emptyMap())
        return flow {
            val file = File(context.noBackupFilesDir, "pulse-palette-v1.jsonl")
            val stamp = file.lastModified() to file.length()
            val active = read(file, owner, System.currentTimeMillis())
            if (active != null) {
                emit(active.tracks)
                // Never poll when the preview is absent. A replacement needs a new visit.
                while (stamp == (file.lastModified() to file.length())) {
                    val now = System.currentTimeMillis()
                    if (now !in active.issued until active.expires) break
                    delay(minOf(active.expires - now, 2_000L))
                }
            }
            emit(emptyMap())
        }.flowOn(Dispatchers.IO)
    }

    fun read(file: File, owner: String, now: Long): Snapshot? {
        if (!file.isFile || file.length() !in 1..8_388_608L) return null
        return try {
            val result = mutableMapOf<String, PulseEvidence>()
            file.bufferedReader().use { input ->
                val header = Json.parseToJsonElement(input.readLine() ?: return null).jsonObject
                val scope = MessageDigest.getInstance("SHA-256").digest(owner.toByteArray())
                    .joinToString("") { "%02x".format(Locale.ROOT, it) }
                require(!(header["model"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank())
                if (header["version"] != JsonPrimitive(1) || header["owner_sha256"] != JsonPrimitive(scope) ||
                    header["granted"] != JsonPrimitive(true)) return null
                val issued = header.getValue("issued_ms").jsonPrimitive.long
                val expires = header.getValue("expires_ms").jsonPrimitive.long
                if (issued < 0 || now !in issued until expires) return null
                input.lineSequence().forEach { line ->
                    require(line.length <= 2048)
                    val row = Json.parseToJsonElement(line).jsonObject
                    val track = requireNotNull((row["track"] as? JsonPrimitive)?.contentOrNull)
                    require(track.isNotBlank() && track !in result)
                    val count = row.getValue("windows").jsonPrimitive.int
                    require(count > 0)
                    fun axes(name: String): List<String> = row.getValue(name).jsonArray.map { it.jsonPrimitive.content }
                        .also {
                            require(it.size == 3 && (it[0].isEmpty() || it[0] in moods) &&
                                (it[1].isEmpty() || it[1] in activities) && (it[2].isEmpty() || it[2] in genres))
                        }
                    fun counts(name: String, keys: List<String>): List<Int> {
                        val hits = row.getValue(name).jsonArray.map { it.jsonPrimitive.int }
                        require(hits.size == 7 && hits.all { it in 0..count })
                        for (i in 0..2) if (keys[i].isEmpty()) require(hits[(1 shl i) - 1] == 0)
                        for (mask in 1..7) for (bit in listOf(1, 2, 4)) {
                            require(hits[(mask or bit) - 1] <= hits[mask - 1])
                        }
                        return hits
                    }
                    val peak = axes("peak")
                    val mean = axes("mean")
                    result[track] = PulseEvidence(row.getValue("revision").jsonPrimitive.long,
                        row.getValue("updated_ms").jsonPrimitive.long, peak, mean,
                        row.getValue("agreed").jsonPrimitive.boolean, counts("hits", peak), counts("mean_hits", mean))
                }
                require(result.size == header.getValue("count").jsonPrimitive.int)
                Snapshot(issued, expires, result)
            }
        } catch (_: IOException) { null }
        catch (_: IllegalArgumentException) { null }
        catch (_: NoSuchElementException) { null }
    }
}

/** Bits 1, 2 and 4 represent mood, activity and genre. Counts are indexed by mask minus one. */
internal class PulseEvidence(
    private val revision: Long, private val updated: Long,
    private val peak: List<String>, private val mean: List<String>, private val agreed: Boolean,
    private val hits: List<Int>, private val meanHits: List<Int>,
) {
    fun matches(row: TrackMetadataEntity) = row.revision == revision && row.updatedAtMs == updated

    fun choose(mask: Int): List<String>? = when {
        agreed && hits[mask - 1] >= 3 -> peak
        // A pooled winner whose parts never co-occurred is not a joint symbol.
        meanHits[mask - 1] > 0 -> mean
        else -> null
    }
}
