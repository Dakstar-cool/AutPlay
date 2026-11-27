package app.autplay.desktop.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import app.autplay.application.desktop.account.AccountLease
import app.autplay.application.desktop.account.AccountUuid
import app.autplay.application.server.AlbumEditionChoice
import app.autplay.application.server.AlbumTracklist
import kotlinx.coroutines.CancellationException

@Composable
internal fun DesktopAlbumTracklist(service: DesktopOnlineMusic, lease: AccountLease, ru: Boolean,
    title: String?, artist: String?, mbid: AccountUuid? = null, year: String? = null) {
    key(service, lease, title, artist, mbid, year) {
        var choice by remember { mutableStateOf<AlbumEditionChoice?>(null) }
        var retry by remember { mutableIntStateOf(0) }
        var result by remember(choice) { mutableStateOf<AlbumTracklist?>(null) }
        var failed by remember(choice, retry) { mutableStateOf(false) }
        var page by remember(choice, retry) { mutableIntStateOf(0) }
        val sync by service.syncState.collectAsState()
        var revision by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(sync.busy) {
            if (!sync.busy) try { revision = service.libraryRevision(lease) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* The tracklist request handles owner and connection errors. */ }
        }
        LaunchedEffect(choice, retry, revision) {
            var force = retry != 0
            var backoff = 15_000L
            while (true) {
                try {
                    service.albumTracklist(lease, title, artist,
                        choice?.takeIf { it.source == "musicbrainz" }?.let { AccountUuid(it.id) } ?: mbid,
                        choice?.takeIf { it.source == "discogs" }?.id, year, force) {
                        result = it
                        failed = false
                    }
                    kotlinx.coroutines.delay(if (result?.tracks.isNullOrEmpty()) 60_000L else app.autplay.application.server.CATALOG_PAGE_FRESH_MS)
                    backoff = 15_000L
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) {
                    if (!retryableMusicRequest(error)) { result = null; failed = true; break }
                    failed = result == null
                    kotlinx.coroutines.delay(maxOf(backoff, (error as? app.autplay.desktop.sync.DesktopSyncException)?.retryAfterMs ?: 0L))
                    backoff = (backoff * 2).coerceAtMost(300_000L)
                }
                force = true
            }
        }
        val data = result
        Column {
            Text(if (ru) "Полный трек-лист издания" else "Full edition tracklist", style = MaterialTheme.typography.titleMedium)
            when {
                failed -> TextButton(onClick = { retry++ }) { Text(if (ru) "Не удалось загрузить. Повторить" else "Could not load. Retry") }
                data == null -> LinearProgressIndicator()
                data.choices.isNotEmpty() -> {
                    Text(if (ru) "Выберите издание" else "Choose an edition")
                    data.choices.forEach { option -> TextButton(onClick = { choice = option }) {
                        Text(option.label + " · " + option.source + " #" + option.id)
                    } }
                }
                data.edition == null -> Text(if (ru) "Треклист издания не найден" else "Edition tracklist not found")
                else -> {
                    val count = data.tracks.count { it.inVault == true }
                    Text(if (ru) "В Vault $count из ${data.tracks.size}" else "$count of ${data.tracks.size} in Vault")
                    val uri = LocalUriHandler.current
                    if (data.edition?.source == "discogs") TextButton(onClick = {
                        uri.openUri("https://www.discogs.com/release/" + data.edition?.id)
                    }) { Text("Data provided by Discogs ↗") }
                    val multiDisc = data.tracks.any { (it.disc ?: 1) > 1 }
                    val edition = requireNotNull(data.edition)
                    val artwork = rememberReleaseCover(service, lease, edition.source, edition.id)
                    data.tracks.drop(page * 25).take(25).forEachIndexed { index, row ->
                        val number = row.position.ifBlank { (page * 25 + index + 1).toString() }
                        val position = if (multiDisc && row.disc != null) "${row.disc}.$number" else number
                        val status = when (row.inVault) {
                            true -> if (ru) "В Vault" else "In Vault"
                            false -> if (ru) "Нет в доступном Vault" else "Not in your available Vault"
                            null -> if (ru) "Наличие в Vault не подтверждено" else "Vault availability unconfirmed"
                        }
                        val disc = row.disc ?: 1
                        if (multiDisc && (index == 0 || (data.tracks[page * 25 + index - 1].disc ?: 1) != disc))
                            Text(if (ru) "Диск $disc" else "Disc $disc", Modifier.semantics { heading() },
                                style = MaterialTheme.typography.titleSmall)
                        ListItem(headlineContent = { Text(row.title) }, leadingContent = {
                            ReleaseThumbnail(title.orEmpty(), artwork, Modifier.semantics {
                                contentDescription = if (ru) "Позиция трека $position" else "Track position $position"
                            })
                        },
                            supportingContent = { Text(listOfNotNull(row.artist, status).joinToString(" · ")) })
                    }
                    Row {
                        if (page > 0) TextButton(onClick = { page-- }) { Text(if (ru) "Назад" else "Previous") }
                        if ((page + 1) * 25 < data.tracks.size) TextButton(onClick = { page++ }) { Text(if (ru) "Далее" else "Next") }
                    }
                }
            }
            if (choice != null && (failed || data != null)) {
                TextButton(onClick = { choice = null }) { Text(if (ru) "Сменить издание" else "Change edition") }
            }
            if (failed || data != null && data.edition == null) {
                var input by remember { mutableStateOf("") }
                OutlinedTextField(input, { input = it.take(120) }, singleLine = true,
                    label = { Text(if (ru) "Ссылка на издание Discogs или его ID" else "Discogs release link or ID") })
                app.autplay.application.server.discogsReleaseId(input)?.let { id ->
                    TextButton(onClick = { choice = AlbumEditionChoice("discogs", id, "") }) { Text(if (ru) "Открыть треклист" else "Open tracklist") }
                }
            }
        }
    }
}
