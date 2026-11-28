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
        artistTitle: String? = null, artistFromCatalog: Boolean? = null) {
        val previous = this.operation(key)
        prefs.edit(commit = true) {
            if (previous != null && previous != operation) {
                for (field in listOf("requested", "missing", "device", "saved", "unavailable", "artistTitle", "artistFromCatalog")) remove("$previous:$field")
            }
            putString(key, operation)
            putStringSet("$operation:requested", refs)
            putInt("$operation:missing", missing)
            if (artistTitle != null) putString("$operation:artistTitle", artistTitle.take(300))
            if (artistFromCatalog != null) putBoolean("$operation:artistFromCatalog", artistFromCatalog)
        }
    }

    fun requested(operation: String): Set<String> = prefs.getStringSet("$operation:requested", emptySet()).orEmpty()
    fun missing(operation: String) = prefs.getInt("$operation:missing", 0)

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
                if ("$operation:saved" in values) return@mapNotNull null
                ArtistDownloadTarget(operation, key.removePrefix(prefix).removeSuffix(":false"),
                    values["$operation:artistTitle"] as? String, values["$operation:artistFromCatalog"] as? Boolean)
            }.sortedBy { it.operationId })
        }
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> publish() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        publish()
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate().distinctUntilChanged()

    fun changes(key: String) = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == key || changed == "${operation(key)}:saved") trySend(Unit)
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
)

internal data class DownloadBatchResult(val refs: Set<String>, val saved: Int, val unavailable: Int)
