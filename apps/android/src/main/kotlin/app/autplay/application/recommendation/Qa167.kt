package app.autplay.application.recommendation

import app.autplay.application.library.TrackMetadata
import app.autplay.application.library.protectsTags
import app.autplay.data.local.dao.WaveMetadataRow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** QA167 grants axes and specific intersections separately. Never take their Cartesian product. */
internal class Qa167 private constructor(val axes: Set<String>, val branches: Set<String>) {
    companion object {
        private val empty = Qa167(emptySet(), emptySet())
        private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", RegexOption.IGNORE_CASE)

        fun read(card: TrackMetadata, recordingId: String? = null): Qa167 {
            val label = card.payload["qa167_v1"] as? JsonObject ?: return empty
            val recording = (label["recording_id"] as? JsonPrimitive)?.content ?: return empty
            val variant = (label["audio_variant_id"] as? JsonPrimitive)?.content ?: return empty
            if (!uuid.matches(recording) || !uuid.matches(variant) ||
                recordingId != null && !recording.equals(recordingId, ignoreCase = true)) return empty
            val tags = label["tags"] as? JsonArray ?: return empty
            val waves = label["waves"] as? JsonArray ?: return empty
            if (tags.size > MueWheel.axes.size || waves.size > MueWheel.directions.size) return empty
            val genres = !card.protectsTags("genres")
            val moods = !card.protectsTags("moods")
            val axes = tags.mapNotNullTo(mutableSetOf()) { tag ->
                val key = (tag as? JsonPrimitive)?.content ?: return@mapNotNullTo null
                if (key !in MueWheel.axes) return@mapNotNullTo null
                key.takeIf { if (HomeWheelTags.isGenreCard(key)) genres else moods }
            }
            val branches = waves.mapNotNullTo(mutableSetOf()) { item ->
                val name = (item as? JsonPrimitive)?.content ?: return@mapNotNullTo null
                val key = "mue:$name"
                val required = MueWheel.branches[key] ?: return@mapNotNullTo null
                key.takeIf { axes.containsAll(required) }
            }
            return Qa167(axes, branches)
        }
    }
}

/** Room nulls mean that the track is unlinked, so even a well-formed old label cannot apply. */
internal class WheelCard(val metadata: TrackMetadata, val qa: Qa167) {
    companion object {
        fun read(row: WaveMetadataRow): WheelCard? {
            val metadata = HomeWheelRanking.metadata(row.metadata.payloadJson) ?: return null
            return WheelCard(metadata, Qa167.read(metadata, row.recordingId.orEmpty()))
        }
    }
}
