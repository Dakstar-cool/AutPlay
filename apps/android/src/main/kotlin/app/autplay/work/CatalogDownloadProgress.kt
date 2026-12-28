package app.autplay.work

import androidx.work.Data
import androidx.work.WorkInfo
import androidx.work.workDataOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal data class CatalogDownloadProgress(
    val phase: String,
    val total: Int,
    val pending: Int,
    val saved: Int,
    val unavailable: Int,
    val retryAfterSeconds: Int = 0,
    val waitReason: String? = null,
    val sourceTotal: Int = 0,
    val sourceProcessed: Int = 0,
    val alreadyInVault: Int = 0,
    val newTracks: Int = 0,
) {
    val processed: Int get() = when (phase) {
        "inspect", "preview" -> total - pending
        else -> saved + unavailable
    }
    val savedFraction: Double? get() = if (phase == "discovery" || total <= 0) null else
        saved.coerceIn(0, total).toDouble() / total

    fun asData() = workDataOf("phase" to phase, "total" to total, "pending" to pending,
        "saved" to saved, "unavailable" to unavailable, "retryAfterSeconds" to retryAfterSeconds,
        "waitReason" to waitReason, "sourceTotal" to sourceTotal, "sourceProcessed" to sourceProcessed,
        "alreadyInVault" to alreadyInVault, "newTracks" to newTracks)

    // Keep only parsed counters. Never persist the server document or a stale retry timer.
    fun checkpoint(): String = buildJsonObject {
        put("phase", phase)
        put("total", total)
        putJsonObject("counts") {
            put("pending", pending)
            put("vault", saved)
            put("missing", unavailable)
        }
        putJsonObject("source_progress") {
            put("total", sourceTotal)
            put("processed", sourceProcessed)
        }
        putJsonObject("discography") {
            put("already", alreadyInVault)
            put("new", newTracks)
        }
    }.toString()

    companion object {
        fun restore(snapshot: String?): CatalogDownloadProgress? = snapshot?.let {
            runCatching { from(Json.parseToJsonElement(it).jsonObject) }.getOrNull()
        }

        const val WAIT_TAG = "catalog-wait:"
        const val GENERIC_WAIT = "catalog_download_waiting"

        fun currentWait(work: WorkInfo?, progress: CatalogDownloadProgress?): String? {
            if (work == null || work.state.isFinished) return null
            if (progress != null) {
                return progress.waitReason ?: GENERIC_WAIT.takeIf { progress.retryAfterSeconds > 0 }
            }
            return work.tags.firstOrNull { it.startsWith(WAIT_TAG) }?.removePrefix(WAIT_TAG)
        }

        fun from(data: Data): CatalogDownloadProgress? = data.getString("phase")?.let { phase ->
            CatalogDownloadProgress(phase, data.getInt("total", 0), data.getInt("pending", 0),
                data.getInt("saved", 0), data.getInt("unavailable", 0), data.getInt("retryAfterSeconds", 0),
                data.getString("waitReason"), data.getInt("sourceTotal", 0), data.getInt("sourceProcessed", 0),
                data.getInt("alreadyInVault", 0), data.getInt("newTracks", 0))
        }

        fun from(state: JsonObject): CatalogDownloadProgress? {
            val phase = state["phase"]?.jsonPrimitive?.contentOrNull ?: return null
            val counts = state["counts"]?.jsonObject ?: return null
            fun count(key: String) = counts[key]?.jsonPrimitive?.intOrNull ?: 0
            val total = state["total"]?.jsonPrimitive?.intOrNull ?: counts.values.sumOf { it.jsonPrimitive.intOrNull ?: 0 }
            val retryAfter = state["retry_after_seconds"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 86_400) ?: 0
            val source = state["source_progress"] as? JsonObject
            val sourceTotal = (source?.get("total") as? JsonPrimitive)?.intOrNull?.takeIf { it in 1..total } ?: 0
            val sourceProcessed = (source?.get("processed") as? JsonPrimitive)?.intOrNull?.coerceIn(0, sourceTotal) ?: 0
            val comparison = state["discography"] as? JsonObject
            fun compared(key: String) = (comparison?.get(key) as? JsonPrimitive)?.intOrNull?.takeIf { it in 0..total } ?: 0
            return CatalogDownloadProgress(phase, total, count("pending"), count("vault"),
                count("missing") + count("failed"), retryAfter,
                (state["wait_reason"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.length in 1..128 },
                sourceTotal, sourceProcessed, compared("already"), compared("new"))
        }
    }
}
