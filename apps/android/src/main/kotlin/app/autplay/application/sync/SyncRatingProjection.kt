package app.autplay.application.sync

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Legacy preference events omit the account rating. Only an explicit null clears it. */
internal fun JsonObject.projectTrackRating(current: Int?): Int? {
    val value = this["rating"] ?: return current
    if (value === JsonNull) return null
    val rating = (value as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull()
    require(rating != null && rating in 1..5) { "PROJECTION_RATING_INVALID" }
    return rating
}
