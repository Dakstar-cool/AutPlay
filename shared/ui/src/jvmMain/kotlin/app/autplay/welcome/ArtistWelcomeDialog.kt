package app.autplay.ui.welcome

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.autplay.application.library.ArtistWelcomeStatus
import app.autplay.application.library.WelcomeArtist
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class ArtistRow(val artists: List<WelcomeArtist>, val depth: Int)

internal fun insertRelated(rows: List<ArtistRow>, parent: String, artists: List<WelcomeArtist>): List<ArtistRow> {
    val anchor = rows.indexOfFirst { row -> row.artists.any { it.id == parent } }
    if (anchor < 0 || rows[anchor].depth >= 3) return rows
    val visible = rows.flatMap { it.artists }.mapTo(hashSetOf()) { it.id }
    val fresh = artists.filter { visible.add(it.id) }.take(2)
    if (fresh.isEmpty()) return rows
    return rows.toMutableList().apply { add(anchor + 1, ArtistRow(fresh, rows[anchor].depth + 1)) }
}

/** Returns true while the account welcome flow occupies the foreground. */
@Composable
fun showArtistWelcomeDialog(
    ru: Boolean,
    status: suspend () -> ArtistWelcomeStatus,
    browse: suspend (String?, String, List<String>) -> List<WelcomeArtist>,
    finish: suspend (List<String>, Boolean) -> Unit,
    online: Boolean = true,
    onFinished: () -> Unit = {},
    suspended: Boolean = false,
    importFavorites: @Composable (onSaved: () -> Unit, onClose: () -> Unit) -> Unit,
): Boolean {
    var step by rememberSaveable { mutableStateOf("check") }
    var requiredCount by rememberSaveable { mutableStateOf<Int?>(null) }
    var importedIds by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var selected by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var saveFailed by remember { mutableStateOf(false) }
    var importCheckFailed by remember { mutableStateOf(false) }
    var importCheckAttempt by remember { mutableIntStateOf(0) }
    val statusNow by rememberUpdatedState(status)
    val finishNow by rememberUpdatedState(finish)
    val finishedNow by rememberUpdatedState(onFinished)

    fun applyStatus(result: ArtistWelcomeStatus) {
        requiredCount = result.requiredCount
        importedIds = result.importedArtistIds
        selected = selected - importedIds.toSet()
    }

    LaunchedEffect(online) {
        if (online && step in setOf("check", "unavailable")) {
            try {
                val result = statusNow()
                applyStatus(result)
                step = when {
                    !result.pending -> "done"
                    result.requiredCount != null && importedIds.isNotEmpty() &&
                        importedIds.size >= requireNotNull(result.requiredCount) -> "check-import"
                    else -> "offer"
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { step = "unavailable" }
        }
    }
    if (step in setOf("done", "check", "unavailable", "later")) return false
    if (suspended) return true
    if (step == "import") {
        importFavorites({ step = "check-import" }, { step = "offer" })
        return true
    }
    if (step == "check-import") {
        LaunchedEffect(online, importCheckAttempt) {
            if (!online) {
                importCheckFailed = true
                return@LaunchedEffect
            }
            importCheckFailed = false
            try {
                val result = statusNow()
                applyStatus(result)
                val target = result.requiredCount
                when {
                    !result.pending -> step = "done"
                    target != null && target > 0 && importedIds.size >= target -> {
                        finishNow(selected, true)
                        step = "done"
                        finishedNow()
                    }
                    else -> step = "artists"
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { importCheckFailed = true }
        }
        AlertDialog(
            onDismissRequest = {},
            title = { Text(if (ru) "Любимые треки сохранены" else "Favorites saved") },
            text = {
                if (importCheckFailed) {
                    Text(if (ru) "Не удалось проверить исполнителей из коллекции." else
                        "Could not check the artists in your collection.")
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                if (importCheckFailed) Button(onClick = { importCheckAttempt++ }) {
                    Text(if (ru) "Повторить" else "Retry")
                }
            },
            dismissButton = {
                if (importCheckFailed) TextButton(onClick = { step = "offer" }) {
                    Text(if (ru) "Назад" else "Back")
                }
            },
        )
        return true
    }
    if (step == "offer") {
        AlertDialog(onDismissRequest = {},
            title = { Text(if (ru) "Настроим «Мою волну»" else "Set up My Wave") },
            text = { Text(if (ru) "Перенеси любимые треки или выбери исполнителей для первой подборки." else
                "Import your favorite tracks or choose artists for your first mix.") },
            confirmButton = { Button(onClick = { step = "import" }) {
                Text(if (ru) "Перенести любимые" else "Import favorites") } },
            dismissButton = { TextButton(onClick = { step = "artists" }) {
                Text(if (ru) "Сразу к выбору" else "Choose artists") } })
        return true
    }

    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val target = requiredCount ?: ArtistWelcomeStatus.DEFAULT_REQUIRED_COUNT
    val picked = importedIds.size + selected.size
    fun submit() {
        if (saving || picked < target) return
        saving = true
        saveFailed = false
        scope.launch {
            try {
                finishNow(selected, requiredCount != null)
                step = "done"
                finishedNow()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                saveFailed = true
                try { applyStatus(statusNow()) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* Keep the current choices on a network failure. */ }
            }
            finally { saving = false }
        }
    }
    val canDefer = !online || requiredCount == null
    ArtistPickerDialog(
        ru = ru,
        title = if (ru) "Кого ты любишь слушать?" else "Who do you like listening to?",
        browse = browse,
        selected = selected,
        changeSelection = { selected = it },
        target = target,
        importedIds = importedIds,
        hint = when {
            saveFailed -> if (ru) "Не удалось сохранить выбор. Попробуй ещё раз." else "Could not save your choices. Try again."
            requiredCount != null -> if (ru) "Выбор можно изменить в настройках, в разделе «Рекомендации»." else
                "You can change your choices under Recommendations in Settings."
            else -> null
        },
        saving = saving,
        canContinue = picked >= target,
        confirmLabel = if (ru) "Продолжить" else "Continue",
        onConfirm = ::submit,
        cancelLabel = if (canDefer) {
            if (ru) "Настроить позже" else "Set up later"
        } else if (ru) "Назад" else "Back",
        onCancel = { step = if (canDefer) "later" else "offer" },
        onDismiss = { step = "offer" },
    )
    return true
}

@Composable
fun EditWelcomeArtistsDialog(
    ru: Boolean,
    load: suspend () -> List<WelcomeArtist>,
    browse: suspend (String?, String, List<String>) -> List<WelcomeArtist>,
    save: suspend (List<String>) -> Unit,
    close: () -> Unit,
) {
    var savedArtists by remember { mutableStateOf<List<WelcomeArtist>?>(null) }
    var selected by rememberSaveable { mutableStateOf<List<String>?>(null) }
    var loadFailed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var confirming by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    val loadNow by rememberUpdatedState(load)
    val saveNow by rememberUpdatedState(save)
    val closeNow by rememberUpdatedState(close)
    val scope = rememberCoroutineScope()
    val title = if (ru) "Изменить выбор исполнителей" else "Change your artist choices"
    val cancel = if (ru) "Отмена" else "Cancel"
    LaunchedEffect(attempt) {
        loadFailed = false
        try {
            val result = loadNow()
            if (selected == null) selected = result.map { it.id }
            savedArtists = result
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { loadFailed = true }
    }
    val saved = savedArtists
    if (saved == null) {
        AlertDialog(
            onDismissRequest = close,
            title = { Text(title) },
            text = {
                if (loadFailed) Text(if (ru) "Не удалось загрузить выбор. Проверь подключение к Sona." else
                    "Could not load your choices. Check the connection to Sona.")
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            },
            confirmButton = {
                if (loadFailed) Button(onClick = { attempt++ }) { Text(if (ru) "Повторить" else "Retry") }
            },
            dismissButton = { TextButton(onClick = close) { Text(cancel) } },
        )
        return
    }
    val choices = selected.orEmpty()
    if (confirming) {
        val back = { if (!saving) confirming = false }
        AlertDialog(
            onDismissRequest = back,
            title = { Text(if (ru) "Сохранить выбор?" else "Save your choices?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (ru) "Новый выбор может заменить текущую подборку «Моей волны». История прослушиваний и отметки «Нравится» продолжат учитываться." else
                        "Your new choices may replace the current My Wave mix. Listening history and likes will still shape recommendations.")
                    if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (saveFailed) Text(if (ru) "Не удалось сохранить выбор. Попробуй ещё раз." else
                        "Could not save your choices. Try again.")
                }
            },
            confirmButton = {
                Button(enabled = !saving, onClick = {
                    saving = true
                    saveFailed = false
                    scope.launch {
                        try { saveNow(choices); closeNow() }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { saveFailed = true }
                        finally { saving = false }
                    }
                }) { Text(if (ru) "Сохранить выбор" else "Save choices") }
            },
            dismissButton = { TextButton(enabled = !saving, onClick = back) { Text(cancel) } },
        )
    } else {
        ArtistPickerDialog(
            ru = ru,
            title = title,
            browse = browse,
            savedArtists = saved,
            selected = choices,
            changeSelection = { selected = it },
            canContinue = choices.toSet() != saved.map { it.id }.toSet(),
            confirmLabel = if (ru) "Продолжить" else "Continue",
            onConfirm = { confirming = true; saveFailed = false },
            cancelLabel = cancel,
            onCancel = close,
        )
    }
}

@Composable
private fun ArtistPickerDialog(
    ru: Boolean,
    title: String,
    browse: suspend (String?, String, List<String>) -> List<WelcomeArtist>,
    selected: List<String>,
    changeSelection: (List<String>) -> Unit,
    canContinue: Boolean,
    confirmLabel: String,
    onConfirm: () -> Unit,
    cancelLabel: String,
    onCancel: () -> Unit,
    onDismiss: () -> Unit = onCancel,
    target: Int? = null,
    importedIds: List<String> = emptyList(),
    savedArtists: List<WelcomeArtist> = emptyList(),
    hint: String? = null,
    saving: Boolean = false,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var roots by remember { mutableStateOf(emptyList<ArtistRow>()) }
    var rootsLoaded by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf(emptyList<ArtistRow>()) }
    val searching = query.isNotBlank()
    val rows = if (searching) results else roots
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    val expanded = remember { mutableStateListOf<String>() }
    val cached = remember(query) { mutableStateMapOf<String, List<WelcomeArtist>>() }
    val listState = rememberLazyListState()
    var retryBranch by remember { mutableStateOf<String?>(null) }
    val pendingRows = remember { mutableStateListOf<String>() }
    val scope = rememberCoroutineScope()
    val browseNow by rememberUpdatedState(browse)
    LaunchedEffect(query, attempt) {
        failed = false
        if (!searching && rootsLoaded) return@LaunchedEffect
        loading = true
        try {
            if (searching) { expanded.removeAll { it.startsWith("$query/") }; results = emptyList(); delay(250) }
            val found = browseNow(null, query.trim(), emptyList())
            val artists = if (searching) found else (savedArtists + found).distinctBy { it.id }
            val first = artists.chunked(2).map { ArtistRow(it, 0) }
            if (searching) results = first else {
                roots = first
                rootsLoaded = true
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            if (!searching && roots.isEmpty()) roots = savedArtists.chunked(2).map { ArtistRow(it, 0) }
            failed = true
        }
        finally { loading = false }
    }
    val firstVisible by remember(rows, listState) {
        derivedStateOf { rows.getOrNull(listState.firstVisibleItemIndex) }
    }
    LaunchedEffect(firstVisible, query) {
        val visibleRow = firstVisible ?: return@LaunchedEffect
        if (visibleRow.depth >= 3) return@LaunchedEffect
        val seen = rows.flatMap { it.artists }.map { it.id }
        for (card in visibleRow.artists) {
            if (card.id in cached) continue
            try { cached[card.id] = browseNow(card.id, "", seen) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { return@LaunchedEffect }
        }
    }
    fun expand(id: String, depth: Int) {
        val term = query
        val branch = "$term/$id"
        if (depth == 3 || branch in expanded || branch in pendingRows) return
        pendingRows.add(branch)
        scope.launch {
            try {
                val seen = rows.flatMap { it.artists }.map { it.id }
                val children = cached[id] ?: browseNow(id, "", seen)
                if (query == term) {
                    if (searching) results = insertRelated(results, id, children)
                    else roots = insertRelated(roots, id, children)
                    expanded.add(branch)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { retryBranch = id; failed = true }
            finally { pendingRows.remove(branch) }
        }
    }
    fun toggle(id: String, depth: Int) {
        if (id in importedIds) return
        if (id in selected) { changeSelection(selected - id); return }
        if (selected.size >= 60) return
        changeSelection(selected + id)
        expand(id, depth)
    }
    val picked = importedIds.size + selected.size
    AlertDialog(onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (target != null && target > 0) Text(
                    if (picked > target) {
                        if (ru) "Выбрано: $picked" else "$picked selected"
                    } else {
                        if (ru) "Выбрано $picked из $target" else "$picked of $target selected"
                    },
                )
                if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall)
                if (importedIds.isNotEmpty()) Text(
                    if (ru) "Из любимых треков учтено: ${importedIds.size}" else
                        "From your favorites: ${importedIds.size}",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(query, { query = it.take(120) }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(if (ru) "Найти исполнителя" else "Find an artist") })
                if (loading || pendingRows.isNotEmpty() || saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (failed) TextButton(onClick = {
                    val id = retryBranch
                    retryBranch = null
                    failed = false
                    val row = rows.find { r -> r.artists.any { it.id == id } }
                    if (id != null && row != null) expand(id, row.depth) else attempt++
                }) { Text(if (ru) "Ошибка загрузки · повторить" else "Could not load · retry") }
                if (rows.isEmpty() && !loading && !failed) Text(if (ru) "Здесь пока нет исполнителей" else "No artists to show yet")
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 345.dp), state = listState, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    items(rows, key = { it.artists.first().id }) { row ->
                        Row(Modifier.fillMaxWidth().animateItem(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            row.artists.forEach { artist ->
                                val imported = artist.id in importedIds
                                FilterChip(modifier = Modifier.weight(1f), selected = imported || artist.id in selected,
                                    enabled = !saving && !imported && (artist.id in selected || selected.size < 60),
                                    onClick = { toggle(artist.id, row.depth) },
                                    label = { Column(Modifier.padding(vertical = 4.dp)) {
                                        Text(artist.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        Text(artist.track, style = MaterialTheme.typography.bodySmall,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    } })
                            }
                            if (row.artists.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        },
        confirmButton = { Button(enabled = !saving && canContinue, onClick = onConfirm) { Text(confirmLabel) } },
        dismissButton = { TextButton(enabled = !saving, onClick = onCancel) { Text(cancelLabel) } },
    )
}
