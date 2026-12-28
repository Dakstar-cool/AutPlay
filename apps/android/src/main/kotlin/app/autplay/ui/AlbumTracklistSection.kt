package app.autplay.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalUriHandler

import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.albumEntryId
import app.autplay.slot
import app.autplay.application.library.CoreAlbumTrackIdentity
import app.autplay.application.library.CoreReleaseDetailTrack
import app.autplay.application.server.AlbumEditionChoice
import app.autplay.application.server.CATALOG_PAGE_FRESH_MS
import app.autplay.albumDocumentKey
import app.autplay.albumRecordingRefs
import app.autplay.savedAlbumDocument
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.server.readAlbumTracklist
import app.autplay.data.local.entity.CatalogPage
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.serialization.json.*
import app.autplay.application.server.AlbumTracklist
import app.autplay.application.artist.musicSearchKey
import app.autplay.application.sync.ClientEventBinding
import kotlinx.coroutines.CancellationException

data class AlbumTracklistState(val result: AlbumTracklist? = null, val loading: Boolean = false,
    val failed: Boolean = false, val selected: AlbumEditionChoice? = null,
    val recordingRefs: Map<String, String> = emptyMap(),
    val choose: (AlbumEditionChoice?) -> Unit = {})

@Composable
internal fun rememberAlbumTracklist(context: Context, binding: ClientEventBinding?, albumKey: String?,
    mbid: String?, title: String?, artist: String?, year: String?): AlbumTracklistState? {
    if (albumKey == null || binding == null) return null
    return key(binding, albumKey, mbid, title, artist, year) {
        var choice by remember { mutableStateOf<AlbumEditionChoice?>(null) }
        var attempt by remember { mutableIntStateOf(0) }
        var result by remember(choice) { mutableStateOf<AlbumTracklist?>(null) }
        var failed by remember(choice, attempt) { mutableStateOf(false) }
        var libraryRevision by remember { mutableStateOf<String?>(null) }
        val recordingRefs by key(result, libraryRevision) {
            produceState<Map<String, String>>(emptyMap()) {
                val ids = result?.tracks.orEmpty().mapNotNull { row ->
                    row.recording?.takeIf { row.inVault == true }
                }.toSet()
                if (ids.isNotEmpty()) value = albumRecordingRefs(context, binding, ids)
            }
        }
        LaunchedEffect(choice, attempt) {
            val profile = binding.serverProfileId.value
            val dao = AutPlayRuntime.database(context).catalogProjectionDao()
            val release = choice?.id?.takeIf { choice?.source == "musicbrainz" } ?: mbid
            val discogs = choice?.id?.takeIf { choice?.source == "discogs" }
            val key = albumDocumentKey(binding, release, discogs, title, artist, year)
            dao.observeAlbumLibraryRevision(profile).distinctUntilChanged().collectLatest { revision ->
                libraryRevision = revision
                var retry = attempt > 0
                var retryDelay = 15_000L
                while (true) {
                    val row = dao.catalogPage(profile, key)
                    val saved = savedAlbumDocument(row)
                    try {
                        readAlbumTracklist(saved, retry, System.currentTimeMillis(), { result = it; failed = false }, {
                            AutPlayRuntime.serverFeatures(context, binding)
                                .albumTracklistDocument(release, discogs, title, artist, year)
                        }, { document ->
                            val envelope = buildJsonObject { put("revision", revision); put("page", document) }
                            dao.putCatalogPage(CatalogPage(profile, key, envelope.toString(), System.currentTimeMillis()))
                            dao.trimCatalogPages(profile)
                        })
                        val lifetime = if (result?.tracks.isNullOrEmpty()) 60_000L else CATALOG_PAGE_FRESH_MS
                        val checked = dao.catalogPage(profile, key)?.observedAtMs ?: System.currentTimeMillis()
                        delay((checked + lifetime - System.currentTimeMillis()).coerceIn(1_000L, lifetime))
                        retryDelay = 15_000L
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        if (error is app.autplay.data.security.SessionRequiredException ||
                            error is ServerFeatureHttpException && error.status in setOf(401, 403, 404, 410)) {
                            result = null; failed = true
                            dao.deleteCatalogPage(profile, key)
                            return@collectLatest
                        }
                        failed = result == null
                        if (error !is java.io.IOException && (error !is ServerFeatureHttpException ||
                            error.status !in setOf(408, 429, 500, 502, 503, 504))) return@collectLatest
                        delay(maxOf(retryDelay, (error as? ServerFeatureHttpException)?.retryAfterMs ?: 0L))
                        retryDelay = (retryDelay * 2).coerceAtMost(300_000L)
                    }
                    retry = true
                }
            }
        }
        AlbumTracklistState(result, result == null && !failed, failed, choice, recordingRefs) { selected ->
            choice = selected
            attempt++
        }
    }
}

internal fun localEditionRows(result: AlbumTracklist?, local: List<CoreReleaseDetailTrack>): Map<Int, CoreReleaseDetailTrack> {
    if (result == null || local.isEmpty()) return emptyMap()
    val byId = local.groupBy { it.serverRecordingId }
    val byName = local.groupBy { musicSearchKey(it.title) to musicSearchKey(it.artistName) }
    return buildMap {
        result.tracks.forEachIndexed { index, row ->
            val identified = row.recording?.let { byId[it] }.orEmpty()
            val atPosition = identified.filter { track ->
                (track.mediumPosition ?: 1) == (row.disc ?: 1) &&
                    (track.numberText ?: track.sequenceNo?.toString()) == row.position
            }
            val candidates = atPosition.ifEmpty { identified }.ifEmpty {
                byName[musicSearchKey(row.title) to musicSearchKey(row.artist.orEmpty())].orEmpty().filter { track ->
                    val position = track.numberText ?: track.sequenceNo?.toString()
                    !position.isNullOrBlank() && position == row.position &&
                        (track.mediumPosition ?: 1) == (row.disc ?: 1) &&
                        (row.recording == null || track.serverRecordingId == null || row.recording == track.serverRecordingId) &&
                        (track.durationMs == null || row.durationMs?.let { kotlin.math.abs(it - track.durationMs) <= 3000L } != false)
                }
            }
            (candidates.singleOrNull() ?: candidates.singleOrNull { it.localUserTrackRefId != null })?.let { put(index, it) }
        }
    }
}

internal data class AlbumRowMatch(val local: CoreReleaseDetailTrack?, val online: Int?)

internal fun CoreAlbumTrackIdentity.matchAlbumRow(
    tracks: List<CoreReleaseDetailTrack>,
    result: AlbumTracklist?,
    linked: Map<Int, CoreReleaseDetailTrack>,
): AlbumRowMatch {
    fun matches(slot: String) = snapshotId != null && queueEntryId != null &&
        albumEntryId(snapshotId, slot).value == queueEntryId
    val exactLocal = tracks.firstOrNull { it.localUserTrackRefId == trackRefId && matches(it.localReleaseTrackId) }
    val local = exactLocal ?: findIn(tracks)
    if (result == null) return AlbumRowMatch(local, null)
    val candidates = result.tracks.indices.filter { index ->
        linked[index]?.localUserTrackRefId == trackRefId ||
            (serverRecordingId != null && result.tracks[index].recording == serverRecordingId)
    }
    val exact = candidates.firstOrNull { matches(result.slot(it)) }
    if (exact != null) return AlbumRowMatch(linked[exact] ?: local, exact)
    val online = if (local == null) candidates.singleOrNull() else
        linked.entries.firstOrNull { it.value.localReleaseTrackId == local.localReleaseTrackId }?.key
    return AlbumRowMatch(local, online)
}

internal fun LazyListScope.albumTracklistItems(state: AlbumTracklistState, local: Map<Int, CoreReleaseDetailTrack>,
    albumArtist: String?,
    play: (CoreReleaseDetailTrack) -> Unit, actions: AlbumRowActions, currentIndex: Int? = null) {
    val result = state.result
    item(key = "online-tracklist-header") {
        Column {
            Text(stringResource(R.string.catalog_edition_tracks), style = MaterialTheme.typography.titleMedium)
            when {
                state.loading -> LinearProgressIndicator()
                state.failed -> {
                    CatalogueErrorText("music_catalogue_unavailable")
                    TextButton(onClick = { state.choose(state.selected) }) { Text(stringResource(R.string.music_retry)) }
                }
                result?.edition != null -> {
                    Text(stringResource(R.string.catalogue_vault_count, result.tracks.count { it.inVault == true }, result.tracks.size))
                    val edition = result.edition
                    if (edition?.source == "discogs") {
                        val uri = LocalUriHandler.current
                        TextButton(onClick = { uri.openUri("https://www.discogs.com/release/" + edition.id) }) {
                            Text(stringResource(R.string.album_discogs_credit))
                        }
                    }
                }
                result?.choices?.isNotEmpty() == true -> Text(stringResource(R.string.album_select_edition))
                else -> Text(stringResource(R.string.album_no_tracklist))
            }

            if (state.failed || result != null && result.edition == null) {
                var input by remember { mutableStateOf("") }
                OutlinedTextField(input, { input = it.take(120) }, singleLine = true,
                    label = { Text(stringResource(R.string.album_discogs_id)) })
                val id = app.autplay.application.server.discogsReleaseId(input)
                if (id != null) TextButton(onClick = { state.choose(AlbumEditionChoice("discogs", id, "")) }) {
                    Text(stringResource(R.string.catalog_edition_tracks))
                }
            }
        }
    }
    result ?: return
    itemsIndexed(result.choices) { _, edition ->
        TextButton(onClick = { state.choose(edition) }) {
            Text(edition.label + " · " + edition.source + " #" + edition.id)
        }
    }
    val multipleDiscs = result.tracks.asSequence().map { it.disc ?: 1 }.distinct().take(2).count() > 1
    itemsIndexed(result.tracks, key = { index, _ -> "edition-position-$index" }) { index, row ->
        val match = local[index]?.takeIf { it.localUserTrackRefId != null }
        val number = row.position.ifBlank { (index + 1).toString() }
        val disc = row.disc ?: 1
        if (multipleDiscs && (index == 0 || (result.tracks[index - 1].disc ?: 1) != disc)) {
            AlbumDiscHeading(disc)
        }
        val ref = match?.localUserTrackRefId ?: state.recordingRefs[row.recording]
        val canResolve = row.inVault == true && row.recording != null && actions.playback != null
        val onPlay = when {
            actions.playback != null && (ref != null || canResolve) -> ({ actions.playback.playFrom(index) })
            match != null -> ({ play(match) })
            ref != null -> ({ actions.playTrack(ref) })
            else -> null
        }
        AlbumTrackRow(
            number, row.title, row.artist ?: match?.artistName, albumArtist, row.durationMs ?: match?.durationMs,
            onPlay, "edition-position-$index", actions, ref, index == currentIndex,
            resolve = if (canResolve) row else null,
            status = if (onPlay != null) null else stringResource(when (row.inVault) {
                true -> R.string.catalogue_in_vault
                false -> R.string.album_vault_absent
                null -> R.string.album_vault_unknown
            }),
        )
    }
}

@Composable
internal fun AlbumDiscHeading(disc: Int) {
    Text(stringResource(R.string.album_disc_heading, disc), Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleSmall)
}
