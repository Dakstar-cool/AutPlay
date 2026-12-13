package app.autplay.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.artist.StageCredits
import app.autplay.application.artist.artistSearchKey
import app.autplay.application.library.YandexArtistResults
import app.autplay.application.server.ServerFeatureHttpException
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.security.SessionRequiredException
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal fun hasExactArtist(query: String, names: List<String>): Boolean {
    val expected = artistSearchKey(StageCredits.display(query.trim()))
    return expected.isNotEmpty() && names.any { artistSearchKey(StageCredits.display(it.trim())) == expected }
}

private val artistHosts = setOf("music.yandex.ru", "music.yandex.com", "music.yandex.kz", "music.yandex.by")
private val artistPath = Regex("/artist/[1-9][0-9]{0,16}(?:/tracks)?/?")

internal fun isYandexArtistLink(link: String): Boolean = runCatching {
    val uri = URI(link.trim())
    uri.scheme == "https" && uri.rawAuthority?.lowercase() in artistHosts && artistPath.matches(uri.rawPath.orEmpty())
}.getOrDefault(false)

/** The provider receives a name only on a user click. Selection only opens the import form. */
@Composable
internal fun YandexArtistLookup(
    query: String,
    request: Int,
    binding: ClientEventBinding,
    lookup: suspend (String) -> YandexArtistResults,
    onSelected: (String) -> Unit,
) {
    val name = query.trim()
    if (name.isBlank() || request == 0) return
    key(name, request, binding) {
        val scope = rememberCoroutineScope()
        var loading by remember { mutableStateOf(false) }
        var error by remember { mutableIntStateOf(0) }
        var result by remember { mutableStateOf<YandexArtistResults?>(null) }
        val page = result
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (page == null) {
                Text(stringResource(R.string.yandex_artist_no_match), style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(
                    modifier = Modifier.testTag("yandex-artist-search"),
                    enabled = !loading,
                    onClick = {
                        if (name.codePointCount(0, name.length) > 160) {
                            error = R.string.yandex_artist_check_name
                        } else if (!loading) {
                            loading = true
                            error = 0
                            scope.launch {
                                try {
                                    val response = lookup(name)
                                    ensureActive()
                                    result = response
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (e: Exception) {
                                    ensureActive()
                                    error = when {
                                        e is SessionRequiredException -> R.string.music_need_server
                                        e is ServerFeatureHttpException && e.status == 404 -> R.string.yandex_artist_update
                                        e is ServerFeatureHttpException && e.status == 422 -> R.string.yandex_artist_check_name
                                        e is ServerFeatureHttpException && e.status == 429 -> R.string.ext_rate
                                        e is ServerFeatureHttpException && e.errorCode == "music_discovery_disabled" ->
                                            R.string.yandex_artist_disabled
                                        else -> R.string.yandex_artist_unavailable
                                    }
                                } finally {
                                    loading = false
                                }
                            }
                        }
                    },
                ) { Text(stringResource(R.string.yandex_artist_search)) }
            }
            val status = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            when {
                loading -> {
                    val label = stringResource(R.string.yandex_artist_loading)
                    LinearProgressIndicator(status.fillMaxWidth().testTag("yandex-artist-loading")
                        .semantics { contentDescription = label })
                }
                error != 0 -> Text(stringResource(error), status.testTag("yandex-artist-error"),
                    color = MaterialTheme.colorScheme.error)
                page != null && page.artists.isEmpty() -> Text(stringResource(R.string.yandex_artist_empty),
                    status.testTag("yandex-artist-empty"))
                page != null -> {
                    Text(stringResource(R.string.yandex_artist_choose), status, style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.yandex_artist_preview), style = MaterialTheme.typography.bodyMedium)
                    val select = stringResource(R.string.yandex_artist_open)
                    page.artists.forEach { artist ->
                        key(artist.id) {
                            OutlinedCard(Modifier.fillMaxWidth()) {
                                Column(
                                    Modifier.fillMaxWidth().testTag("yandex-artist-${artist.id}")
                                        .clickable(role = Role.Button, onClickLabel = select) {
                                            onSelected("https://music.yandex.ru/artist/${artist.id}")
                                        }
                                        .heightIn(min = 56.dp).padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(artist.name, style = MaterialTheme.typography.titleSmall)
                                    Text(artist.tracks.take(3).joinToString(" · ").ifBlank {
                                        stringResource(R.string.yandex_artist_id, artist.id)
                                    }, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                }
            }
            if (page?.truncated == true) Text(stringResource(R.string.yandex_artist_truncated),
                Modifier.testTag("yandex-artist-truncated"), style = MaterialTheme.typography.bodySmall)
        }
    }
}
