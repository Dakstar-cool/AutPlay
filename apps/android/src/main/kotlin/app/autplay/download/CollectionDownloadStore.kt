package app.autplay.download

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged

/** Per-operation membership can exceed WorkManager's 10 KiB data limit. */
internal class CollectionDownloadStore(context: Context) {
    private val prefs = context.getSharedPreferences("catalog-download-operations", Context.MODE_PRIVATE)

    fun operation(key: String): String? = prefs.getString(key, null)
    fun begin(key: String, operation: String, refs: Set<String>, missing: Int,
        artistTitle: String? = null, artistFromCatalog: Boolean? = null, preserveOrder: Boolean = false) {
        val previous = this.operation(key)
        prefs.edit(commit = true) {
            if (previous != null && previous != operation) {
                for (field in listOf("requested", "requestedOrder", "missing", "device", "saved", "unavailable", "artistTitle", "artistFromCatalog", "artistPhase")) remove("$previous:$field")
            }
            putString(key, operation)
            putStringSet("$operation:requested", refs)
            if (preserveOrder) putString("$operation:requestedOrder", refs.joinToString("\n"))
            putInt("$operation:missing", missing)
            if (artistTitle != null) putString("$operation:artistTitle", artistTitle.take(300))
            if (artistFromCatalog != null) putBoolean("$operation:artistFromCatalog", artistFromCatalog)
        }
    }

    fun requested(operation: String): Set<String> = prefs.getStringSet("$operation:requested", emptySet()).orEmpty()
    fun requestedInOrder(operation: String): List<String> =
        prefs.getString("$operation:requestedOrder", null)?.let { if (it.isEmpty()) emptyList() else it.lines() }
            ?: requested(operation).toList()

    fun missing(operation: String) = prefs.getInt("$operation:missing", 0)

    fun artistPhase(operation: String): String? = prefs.getString("$operation:artistPhase", null)

    fun setArtistPhase(operation: String, phase: String?) = prefs.edit(commit = true) {
        if (phase == null) remove("$operation:artistPhase") else putString("$operation:artistPhase", phase)
    }

    fun finish(operation: String, refs: Set<String>, saved: Int, unavailable: Int) = prefs.edit(commit = true) {
        putStringSet("$operation:device", refs)
        putInt("$operation:saved", saved)
        putInt("$operation:unavailable", unavailable)
    }

    fun result(operation: String): DownloadBatchResult? {
        if (!prefs.contains("$operation:saved")) return null
        return DownloadBatchResult(prefs.getStringSet("$operation:device", emptySet()).orEmpty(),
            prefs.getInt("$operation:saved", 0), prefs.getInt("$operation:unavailable", 0))
    }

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
                    paused = phase == "paused")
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
)

internal data class DownloadBatchResult(val refs: Set<String>, val saved: Int, val unavailable: Int)
