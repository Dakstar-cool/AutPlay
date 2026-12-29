package app.autplay.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/**
 * Keep a single owner-scoped Room subscription across edits. Neither the artist credits
 * nor the album catalogue should be rebuilt from disk at each pause in typing.
 * Call under the owner's composition key, only while the Auto field is non-blank.
 */
@Composable
internal fun <T> rememberVaultMatches(
    query: String?,
    source: () -> Flow<List<T>>,
    matches: (String, List<T>) -> List<T>,
): List<T> {
    val submitted by rememberUpdatedState(query)
    val result by remember {
        val requests = snapshotFlow { submitted }.filterNotNull()
        flow<Pair<String, List<T>>> {
            requests.first()
            emitAll(combine(source(), requests) { entries, term ->
                term to matches(term, entries)
            })
        }.flowOn(Dispatchers.Default)
    }.collectAsState(initial = null)
    return result?.takeIf { it.first == query }?.second.orEmpty()
}
