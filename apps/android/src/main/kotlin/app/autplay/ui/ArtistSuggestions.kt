package app.autplay.ui

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import app.autplay.application.library.WelcomeArtist
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlin.coroutines.coroutineContext

internal const val MAX_ARTIST_CHOICES = 60
private const val MAX_SEEN = 350

/** The main grid owns related requests, including those started from transient search results. */
internal class ArtistSuggestions(initial: List<WelcomeArtist> = emptyList()) {
    var cards by mutableStateOf(initial.distinctBy { it.id })
        private set
    var loading by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    private var loaded by mutableStateOf(false)
    private val expanded = mutableSetOf<String>()
    private val pending = mutableStateMapOf<String, Job>()
    private val retries = mutableStateListOf<String>()
    val expanding: Boolean get() = pending.isNotEmpty()
    val retryId: String? get() = retries.firstOrNull()
    val empty: Boolean get() = loaded && cards.isEmpty()
    var lastExpanded by mutableStateOf<String?>(null)
        private set

    fun include(artist: WelcomeArtist) {
        if (cards.none { it.id == artist.id }) cards = cards + artist
    }

    suspend fun load(term: String, browse: BrowseArtists) {
        if (loaded || loading) return
        loading = true
        failed = false
        try {
            if (term.isNotEmpty()) delay(250)
            val result = browse(null, term, emptyList())
            cards = (cards + result).distinctBy { it.id }
            loaded = true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
        finally { loading = false }
    }

    fun deselect(id: String) {
        retries.remove(id)
        pending.remove(id)?.cancel()
    }

    suspend fun expand(
        id: String,
        columns: Int,
        search: ArtistSuggestions? = null,
        browse: BrowseArtists,
    ) {
        if (id in pending || id in expanded || cards.none { it.id == id }) return
        val request = coroutineContext.job
        pending[id] = request
        retries.remove(id)
        try {
            // Two taps can receive the same candidates. Rebase against the latest
            // page after each response and retry once if another tap took all of them.
            repeat(2) {
                val before = cards
                val seen = (before + search?.cards.orEmpty()).map { it.id }.distinct().takeLast(MAX_SEEN)
                val result = browse(id, "", seen)
                request.ensureActive()
                val known = cards.mapTo(hashSetOf()) { it.id }
                search?.cards?.mapTo(known) { it.id }
                val fresh = result.filter { known.add(it.id) }.take(3)
                if (fresh.isNotEmpty()) {
                    cards = insertArtistSuggestions(cards, id, fresh, columns)
                    if (search != null && search.cards.any { it.id == id }) {
                        search.cards = insertArtistSuggestions(search.cards, id, fresh, columns)
                        search.lastExpanded = id
                    }
                    expanded.add(id)
                    lastExpanded = id
                    return
                }
                if (cards === before || result.isEmpty()) return
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { if (request.isActive) retries.add(id) }
        finally { if (pending[id] === request) pending.remove(id) }
    }

    // Exploring and deselecting branches can grow the grid beyond the API's seen window.
    // Bound the saved state without hiding a selection that the user may want to undo.
    fun cardsForRestore(selected: List<String>): List<WelcomeArtist> {
        if (cards.size <= MAX_SEEN) return cards
        val keep = selected.toSet()
        var remaining = MAX_SEEN - cards.count { it.id in keep }
        return cards.filter { it.id in keep || remaining-- > 0 }
    }

    companion object {
        fun saver(selected: () -> List<String>) = listSaver<ArtistSuggestions, String>(
            save = { page ->
                page.cardsForRestore(selected()).flatMap { listOf(it.id, it.name, it.artistMbid.orEmpty()) }
            },
            restore = { values ->
                ArtistSuggestions(values.chunked(3).map { (id, name, mbid) ->
                    WelcomeArtist(id, name, "", mbid.ifEmpty { null })
                })
            },
        )
    }
}

internal fun insertArtistSuggestions(
    cards: List<WelcomeArtist>, parent: String, incoming: List<WelcomeArtist>, columns: Int,
): List<WelcomeArtist> {
    val index = cards.indexOfFirst { it.id == parent }
    if (index < 0) return cards
    val known = cards.mapTo(hashSetOf()) { it.id }
    val fresh = incoming.filter { known.add(it.id) }.take(3)
    if (fresh.isEmpty()) return cards
    val position = ((index / columns + 1) * columns).coerceAtMost(cards.size)
    return cards.toMutableList().apply { addAll(position, fresh) }
}
