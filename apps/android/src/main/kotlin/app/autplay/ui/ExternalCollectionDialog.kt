package app.autplay.ui

import android.content.Intent
import androidx.core.net.toUri
import androidx.work.await
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.application.library.ExternalCollection
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.server.ServerFeatureStateRepository
import app.autplay.application.sync.ClientEventBinding
import app.autplay.work.DeferredWorkKind
import app.autplay.work.DeferredWorkRequest
import app.autplay.work.DeferredWorkSubject
import app.autplay.work.RemoteImportWorkScheduler
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// A resolved link can change kind, e.g. a SoundCloud set is a playlist or album.
// Check every response, including resumed imports, before exposing a confirm action.
internal suspend fun readImportPreview(
    initial: ExternalCollection,
    favoritesOnly: Boolean,
    resume: suspend (String) -> ExternalCollection,
    display: (ExternalCollection) -> Unit,
): ExternalCollection? {
    var page = initial
    while (true) {
        if (favoritesOnly && page.action != "FAVORITES") return null
        display(page)
        if (page.state != "READING") return page
        page = resume(page.operation)
    }
}

@Composable
internal fun ExternalCollectionDialog(binding: ClientEventBinding, initialLink: String, initialFavorites: Boolean,
                                      onFavoritesSaved: (() -> Unit)? = null, onClose: () -> Unit) =
    key(binding, initialLink, initialFavorites, onFavoritesSaved != null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    suspend fun service() = AutPlayRuntime.serverFeatures(context, binding)
    var link by rememberSaveable { mutableStateOf(initialLink) }
    var favorites by rememberSaveable { mutableStateOf(initialFavorites) }
    var newCopy by rememberSaveable { mutableStateOf(false) }
    var operation by rememberSaveable { mutableStateOf<String?>(null) }
    var artistOperation by rememberSaveable { mutableStateOf<String?>(null) }
    val artistLink = remember(link) { isYandexArtistLink(link) }
    val favoritesOnly = onFavoritesSaved != null
    val importFavorites = (favoritesOnly || favorites) && !artistLink
    var preview by remember { mutableStateOf<ExternalCollection?>(null) }
    var recent by remember { mutableStateOf(emptyList<Pair<String, String>>()) }
    var registered by remember { mutableStateOf<String?>(null) }
    var followUpPending by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableIntStateOf(0) }
    fun load(block: suspend () -> ExternalCollection) {
        if (busy) return
        busy = true
        error = 0
        followUpPending = false
        scope.launch {
            try {
                val page = readImportPreview(
                    block(), favoritesOnly, resume = { service().resumeCollection(it) }, display = { preview = it },
                )
                if (page == null) {
                    preview = null
                    operation = null
                    error = R.string.artist_setup_wrong_import
                    return@launch
                }
                if (page.state == "SAVED" && registered != page.operation) {
                    // The save is committed. Hand off local work even if the dialog closes.
                    val queued = withContext(NonCancellable) {
                        val syncQueued = runCatching {
                            AutPlayRuntime.syncScheduler(context).enqueue(DeferredWorkRequest(
                                DeferredWorkKind.SYNC, DeferredWorkSubject.Device(binding.deviceId), binding.serverProfileId,
                            ))
                        }.isSuccess
                        val reportQueued = runCatching {
                            page.job?.let { id ->
                                ServerFeatureStateRepository(AutPlayRuntime.database(context))
                                    .rememberCollectionImport(binding.serverProfileId, id, System.currentTimeMillis())
                                RemoteImportWorkScheduler.enqueue(context, id).await()
                            }
                        }.isSuccess
                        syncQueued && reportQueued
                    }
                    if (queued) {
                        registered = page.operation
                        if (page.action == "FAVORITES") onFavoritesSaved?.invoke()
                    } else {
                        followUpPending = true
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: ServerFeatureHttpException) {
                error = when (e.errorCode?.removePrefix("external_import_")) {
                    "soundcloud_not_configured", "spotify_not_configured" -> R.string.ext_not_configured
                    "choose_favorites" -> R.string.ext_choose_favorites
                    "artist_is_not_favorites" -> R.string.yandex_artist_favorites
                    "album_is_not_favorites" -> R.string.artist_setup_wrong_import
                    "collection_too_large" -> if (artistLink) R.string.yandex_artist_too_large else R.string.ext_failed
                    "source_access_required", "playlist_ownership_required" -> R.string.ext_access
                    "rate_limited" -> R.string.ext_rate
                    "catalog_album_not_found" -> R.string.ext_no_album
                    "unsupported_link" -> if (artistLink) R.string.yandex_artist_update else R.string.ext_failed
                    else -> if (artistLink && e.status == 404) R.string.yandex_artist_update else R.string.ext_failed
                }
                if (e.errorCode in setOf("external_import_source_access_required", "external_import_stale_preview")) preview = null
            }
            catch (_: Exception) { error = R.string.ext_failed }
            finally { busy = false }
        }
    }
    LaunchedEffect(binding) {
        try { recent = service().recentCollections(favoritesOnly) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* The link field can still be used. */ }
    }
    val page = preview
    val artistPreview = page != null && page.operation == artistOperation && page.action == "PLAYLIST"
    AutPlayDialog(onDismissRequest = onClose, title = {
        Column {
            Text(page?.name ?: stringResource(if (favoritesOnly || importFavorites) R.string.ext_favorites else R.string.ext_import))
            if (page?.state == "SAVED") Text(
                stringResource(when (page.action) {
                    "FAVORITES" -> R.string.ext_favorites_saved
                    "PLAYLIST" -> R.string.ext_playlist_saved
                    else -> R.string.ext_saved
                }),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (page == null) {
                OutlinedTextField(link, {
                    link = it.take(2048)
                    operation = null
                    artistOperation = null
                    error = 0
                    if (!favoritesOnly && isYandexArtistLink(link)) favorites = false
                }, singleLine = true, enabled = !busy, modifier = Modifier.testTag("external-link"),
                    label = { Text(stringResource(if (favoritesOnly) R.string.artist_setup_link else R.string.ext_link)) })
                if (artistLink) Text(stringResource(if (favoritesOnly) R.string.yandex_artist_favorites
                    else R.string.yandex_artist_import))
                if (!favoritesOnly && !artistLink) Row { Checkbox(favorites, { favorites = it; operation = null },
                    enabled = !busy, modifier = Modifier.testTag("external-favorites"))
                    Text(stringResource(R.string.ext_add_favorites)) }
                if (!favoritesOnly && !importFavorites) Row { Checkbox(newCopy, { newCopy = it; operation = null }, enabled = !busy)
                    Text(stringResource(R.string.ext_new_copy)) }
                if (recent.isNotEmpty()) Text(stringResource(R.string.ext_recent))
                recent.take(8).forEach { (id, name) ->
                    TextButton(enabled = !busy, onClick = { operation = id; load { service().resumeCollection(id) } }) { Text(name) }
                }
            } else {
                Text(stringResource(when (page.action) {
                    "FAVORITES" -> R.string.ext_favorites
                    "ALBUM" -> R.string.ext_album
                    else -> R.string.ext_playlist
                }))
                Text(stringResource(R.string.ext_counts, page.read, page.expected?.toString() ?: "?", page.identified, page.playable))
                page.likes?.let { Text(stringResource(R.string.ext_marks, it)) }
                page.sets?.let { Text(stringResource(R.string.ext_sets, it, page.expectedSets?.toString() ?: "?")) }
                if (!page.complete && page.state in setOf("PREVIEW", "SESSION_PREVIEW")) Text(stringResource(R.string.ext_partial))
                if (page.state == "SESSION_PREVIEW") Text(stringResource(R.string.ext_session))
                if (artistPreview && page.state == "PREVIEW") Text(stringResource(R.string.yandex_artist_import))
                if (!favoritesOnly) page.setLinks.forEach { (url, name) ->
                    TextButton(enabled = !busy, onClick = {
                        val id = UUID.randomUUID().toString()
                        load { service().startCollection(url, false, id, false) }
                    }) { Text(name) }
                }
                page.authorization?.let { auth -> TextButton(onClick = {
                    context.startActivity(Intent(Intent.ACTION_VIEW, auth.toUri()))
                }) { Text(stringResource(R.string.ext_connect)) } }
                page.missingOccurrences?.takeIf { it > 0 }?.let { Text(stringResource(R.string.ext_missing, it)) }
                if (page.state == "CANCELLED") Text(stringResource(R.string.ext_cancelled))
                page.tracks.forEach { Text(it.ifEmpty { stringResource(R.string.ext_unknown) }) }
            }
            if (page != null) {
                Row {
                    if (page.offset > 0) TextButton(enabled = !busy, onClick = {
                        load { service().collectionPage(page.operation, (page.offset - 50).coerceAtLeast(0)) }
                    }) { Text(stringResource(R.string.ext_previous)) }
                    page.nextOffset?.let { offset ->
                        TextButton(enabled = !busy, onClick = { load { service().collectionPage(page.operation, offset) } }) {
                            Text(stringResource(R.string.ext_more))
                        }
                    }
                }
                if (page.state !in setOf("SAVED", "CANCELLED")) TextButton(enabled = !busy, onClick = {
                    load { service().cancelCollection(page.operation) }
                }) { Text(stringResource(R.string.ext_cancel)) }
            }
            if (followUpPending) Text(stringResource(R.string.ext_sync_pending))
            if (error != 0) Text(stringResource(error))
            if (busy) LinearProgressIndicator()
        }
    }, confirmButton = {
        when {
            page == null -> TextButton(modifier = Modifier.testTag("external-preview"),
                enabled = !busy && !(favoritesOnly && artistLink) && ExternalCollection.isProviderLink(link), onClick = {
                val id = operation ?: UUID.randomUUID().toString().also { operation = it }
                artistOperation = id.takeIf { artistLink }
                val address = link.trim()
                load { service().startCollection(address, importFavorites, id, newCopy && !importFavorites) }
            }) { Text(stringResource(R.string.playlist_preview)) }
            page.state == "SAVED" && followUpPending -> TextButton(enabled = !busy, onClick = { load { page } }) {
                Text(stringResource(R.string.sync_retry))
            }
            page.state == "PREVIEW" || page.selectionKey != null -> TextButton(modifier = Modifier.testTag("external-confirm"),
                enabled = !busy, onClick = { load { service().confirmCollection(page) } }) {
                if (page.selectionKey != null) Text(stringResource(R.string.ext_catalog_selection, page.playable))
                else if (artistPreview) Text(stringResource(R.string.yandex_artist_confirm))
                else Text(stringResource(when (page.action) {
                    "FAVORITES" -> R.string.ext_add_favorites
                    "PLAYLIST" -> R.string.ext_save_playlist
                    else -> R.string.ext_save
                }))
            }
            page.state in setOf("AUTH_REQUIRED", "READING", "PARTIAL") -> TextButton(enabled = !busy, onClick = {
                load { service().resumeCollection(page.operation) }
            }) { Text(stringResource(R.string.ext_continue)) }
        }
    }, dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.ext_close)) } })
}
