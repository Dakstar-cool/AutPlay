package app.autplay.download

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import java.util.UUID
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Per-operation membership can exceed WorkManager's 10 KiB data limit. */
internal class CollectionDownloadStore(context: Context) {
    private val prefs = context.getSharedPreferences("catalog-download-operations", Context.MODE_PRIVATE)

    fun operation(key: String): String? = prefs.getString(key, null)
    fun begin(key: String, operation: String, refs: Set<String>, missing: Int,
        artistTitle: String? = null, artistFromCatalog: Boolean? = null, preserveOrder: Boolean = false,
        vaultStage: Boolean = false, collectionTitle: String? = null) {
        val previous = this.operation(key)
        prefs.edit(commit = true) {
            if (previous != null && previous != operation) {
                remove("$previous:collectionTitle")
                remove("${phoneOperation(previous)}:preparing")
                for (field in listOf("requested", "requestedOrder", "missing", "device", "saved", "unavailable", "vault_stage", "phone_requested", "uploads_requested", "artistTitle", "artistFromCatalog", "artistPhase", "progress")) remove("$previous:$field")
            }
            putString(key, operation)
            putStringSet("$operation:requested", refs)
            if (preserveOrder) putString("$operation:requestedOrder", refs.joinToString("\n"))
            putInt("$operation:missing", missing)
            putBoolean("$operation:vault_stage", vaultStage)
            if (artistTitle != null) putString("$operation:artistTitle", artistTitle.take(300))
            if (collectionTitle != null) putString("$operation:collectionTitle", collectionTitle.take(300))
            if (artistFromCatalog != null) putBoolean("$operation:artistFromCatalog", artistFromCatalog)
        }
    }

    fun requested(operation: String): Set<String> = prefs.getStringSet("$operation:requested", emptySet()).orEmpty()
    fun requestedInOrder(operation: String): List<String> =
        prefs.getString("$operation:requestedOrder", null)?.let { if (it.isEmpty()) emptyList() else it.lines() }
            ?: requested(operation).toList()

    fun missing(operation: String) = prefs.getInt("$operation:missing", 0)
    fun vaultStage(operation: String) = prefs.getBoolean("$operation:vault_stage", false)
    fun uploadsRequested(operation: String): Set<String> = prefs.getStringSet("$operation:uploads_requested", emptySet()).orEmpty()
    fun rememberUploadRequest(operation: String, audioId: String) = prefs.edit(commit = true) {
        putStringSet("$operation:uploads_requested", uploadsRequested(operation) + audioId)
    }

    // WorkManager drops intermediate progress on retry, cancellation and process death.
    fun rememberProgress(operation: String, snapshot: String) = prefs.edit(commit = true) {
        if (artistPhase(operation) == "cancelled") return@edit
        putString("$operation:progress", snapshot)
    }

    fun progress(operation: String): String? = prefs.getString("$operation:progress", null)

    fun artistPhase(operation: String): String? = prefs.getString("$operation:artistPhase", null)

    fun setArtistPhase(operation: String, phase: String?) = prefs.edit(commit = true) {
        if (phase == "cancelled") remove("$operation:progress")
        if (phase == null) remove("$operation:artistPhase") else putString("$operation:artistPhase", phase)
    }

    fun phoneOperation(vaultOperation: String): String =
        UUID.nameUUIDFromBytes("collection-phone:$vaultOperation".toByteArray()).toString()

    fun phoneRequested(vaultOperation: String): Boolean = prefs.getBoolean("$vaultOperation:phone_requested", false)

    fun setPhoneRequested(vaultOperation: String, requested: Boolean) = prefs.edit(commit = true) {
        val phone = phoneOperation(vaultOperation)
        if (requested) {
            putBoolean("$vaultOperation:phone_requested", true)
            // Reusing the unique work name must not let an earlier result hide a new offline request.
            // Keep the old refs available for recovery until the worker replaces them.
            if (prefs.contains("$phone:saved")) putBoolean("$phone:preparing", true)
        } else {
            remove("$vaultOperation:phone_requested")
            remove("$phone:preparing")
        }
    }

    fun phoneChanges(vaultOperation: String) = callbackFlow {
        val operation = phoneOperation(vaultOperation)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == "$operation:saved" || changed == "$operation:device" || changed == "$operation:unavailable" ||
                changed == "$vaultOperation:phone_requested") trySend(Unit)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate()

    fun finish(operation: String, refs: Set<String>, saved: Int, unavailable: Int, vaultStage: Boolean = false) = prefs.edit(commit = true) {
        remove("$operation:progress")
        remove("$operation:preparing")
        putStringSet("$operation:device", refs)
        putInt("$operation:saved", saved)
        putInt("$operation:unavailable", unavailable)
        putBoolean("$operation:vault_stage", vaultStage)
    }

    fun result(operation: String): DownloadBatchResult? {
        if (!prefs.contains("$operation:saved")) return null
        return DownloadBatchResult(prefs.getStringSet("$operation:device", emptySet()).orEmpty(),
            prefs.getInt("$operation:saved", 0), prefs.getInt("$operation:unavailable", 0),
            prefs.getBoolean("$operation:vault_stage", false))
    }

    /** Vault preparation happens before individual Media3 intents exist, even for one track. */
    fun pendingBatches(profile: String, user: String) = callbackFlow {
        val prefix = "$profile:$user:"
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == null || changed.startsWith(prefix) || changed.endsWith(":saved") || changed.endsWith(":preparing") ||
                changed.endsWith(":phone_requested") || changed.endsWith(":collectionTitle")) trySend(Unit)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate().map { pendingBatchTargets(prefs.all, profile, user, ::phoneOperation) }.distinctUntilChanged()

    fun pendingArtists(profile: String, user: String) = callbackFlow {
        val prefix = "$profile:$user:full-discography:"
        fun publish() {
            val values = prefs.all
            trySend(values.mapNotNull { (key, value) ->
                if (!key.startsWith(prefix) || !key.endsWith(":false")) return@mapNotNull null
                val operation = value as? String ?: return@mapNotNull null
                val phase = values["$operation:artistPhase"]
                if ("$operation:saved" in values || phase == "cancelled") return@mapNotNull null
                ArtistDownloadTarget(operation, key.removePrefix(prefix).removeSuffix(":false"),
                    values["$operation:artistTitle"] as? String, values["$operation:artistFromCatalog"] as? Boolean,
                    paused = phase == "paused", cancelling = phase == "cancelling")
            }.sortedBy { it.operationId })
        }
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> publish() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        publish()
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate().distinctUntilChanged()

    fun changes(key: String) = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            val operation = operation(key)
            if (changed == key || changed == "$operation:saved" || changed == "$operation:artistPhase") trySend(Unit)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate()
}

internal data class ArtistDownloadTarget(
    val operationId: String,
    val artistId: String,
    val title: String?,
    val fromCatalog: Boolean?,
    val paused: Boolean,
    val cancelling: Boolean = false,
)

internal data class DownloadBatchResult(val refs: Set<String>, val saved: Int, val unavailable: Int, val vaultStage: Boolean = false)

internal data class PendingBatch(
    val operationId: String,
    val kind: String,
    val title: String?,
    val phone: Boolean,
    val trackRef: String? = null,
)

internal fun pendingBatchTargets(
    values: Map<String, *>, profile: String, user: String, phoneOperation: (String) -> String,
): List<PendingBatch> {
    val prefix = "$profile:$user:"
    return values.mapNotNull { (key, value) ->
        if (value !is String || !key.startsWith(prefix) || !key.endsWith(":false")) return@mapNotNull null
        val target = key.removePrefix(prefix).removeSuffix(":false")
        val kind = target.substringBefore(':')
        when (kind) {
            "library_track", "recording", "release", "library_release", "playlist", "full-discography" -> Unit
            else -> return@mapNotNull null
        }
        val saved = values["$value:saved"] as? Int
        val operation = if (saved != null) {
            if (saved <= 0 || values["$value:phone_requested"] != true) return@mapNotNull null
            phoneOperation(value).takeUnless { "$it:saved" in values && values["$it:preparing"] != true }
                ?: return@mapNotNull null
        } else {
            // Discographies already have a separate, controllable Vault card.
            if (kind == "full-discography") return@mapNotNull null
            value
        }
        PendingBatch(operation, kind, values["$value:collectionTitle"] as? String ?: values["$value:artistTitle"] as? String,
            phone = saved != null, trackRef = target.substringAfter(':').takeIf { kind == "library_track" })
    }.distinctBy { it.operationId }.sortedBy { it.operationId }
}
