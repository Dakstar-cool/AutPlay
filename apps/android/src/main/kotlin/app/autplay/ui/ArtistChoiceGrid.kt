package app.autplay.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.autplay.R
import app.autplay.application.library.WelcomeArtist
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
internal fun ArtistChoiceGrid(
    browse: BrowseArtists,
    initial: List<WelcomeArtist>,
    target: Int?,
    selected: List<String>,
    imported: List<String>,
    onToggle: (String) -> Boolean,
    saving: Boolean,
    saveFailed: Boolean,
    canContinue: Boolean,
    canDefer: Boolean,
    suspended: Boolean,
    onCancel: () -> Unit,
    onContinue: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val term = query.trim()
    val currentSelection by rememberUpdatedState(selected)
    val pageSaver = remember { ArtistSuggestions.saver { currentSelection } }
    val roots = rememberSaveable(saver = pageSaver) { ArtistSuggestions(initial) }
    val rootScroll = rememberLazyGridState()
    val page = if (term.isEmpty()) roots else rememberSaveable(term, saver = pageSaver) { ArtistSuggestions() }
    val scroll = if (term.isEmpty()) rootScroll else key(term) { rememberLazyGridState() }
    val browseNow by rememberUpdatedState(browse)
    val relatedScope = rememberCoroutineScope()
    val editing = target == null
    val canClose = editing || canDefer || roots.failed || saveFailed
    val animations = rememberInterfaceAnimationsEnabled()
    val colors = MaterialTheme.colorScheme
    val picked = selected.size + imported.size
    val count = if (target != null && target > 0 && picked <= target) {
        stringResource(R.string.artist_setup_progress, picked, target)
    } else stringResource(R.string.artist_setup_selected, picked)
    LaunchedEffect(roots) { roots.load("", browseNow) }
    if (page !== roots) LaunchedEffect(page) { page.load(term, browseNow) }
    if (suspended) return

    Dialog(
        onDismissRequest = {
            if (!saving) {
                if (query.isNotEmpty()) query = ""
                else if (canClose) onCancel()
            }
        },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val focus = LocalFocusManager.current
        val backdrop = Brush.verticalGradient(listOf(
            colors.primaryContainer.copy(alpha = .46f), colors.background, colors.background,
        ))
        Surface(Modifier.fillMaxSize().testTag("artist-choices"), color = colors.background) {
            BoxWithConstraints(
                Modifier.fillMaxSize().background(backdrop).safeDrawingPadding().imePadding()
                    .padding(horizontal = AutPlayTokens.dimensions.screenPadding),
                contentAlignment = Alignment.TopCenter,
            ) {
                val columns = when {
                    maxWidth >= 720.dp -> 6
                    maxWidth >= 540.dp -> 5
                    else -> 3
                }
                val largeText = LocalDensity.current.fontScale > 1.4f
                val compact = maxHeight < 460.dp || largeText
                val title = stringResource(if (editing) R.string.settings_edit_artist_choices else R.string.artist_setup_title)
                val header: @Composable () -> Unit = {
                    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center,
                            modifier = Modifier.semantics { heading() })
                        if (!editing) {
                            Text(stringResource(R.string.artist_setup_hint), color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                        }
                        if (imported.isNotEmpty()) {
                            Text(stringResource(R.string.artist_setup_imported, imported.size),
                                style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                Column(Modifier.widthIn(max = 840.dp).fillMaxSize()) {
                    if (!compact) header()
                    OutlinedTextField(
                        value = query, onValueChange = { query = it.take(120) },
                        modifier = Modifier.fillMaxWidth().testTag("artist-search"),
                        enabled = !saving, singleLine = true, shape = MaterialTheme.shapes.large,
                        placeholder = { Text(stringResource(R.string.artist_setup_search), maxLines = 1,
                            overflow = TextOverflow.Ellipsis) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_autplay_search), null) },
                        trailingIcon = if (query.isNotEmpty()) {
                            { IconButton(enabled = !saving, onClick = { query = "" }) {
                                Icon(painterResource(R.drawable.ic_autplay_close), stringResource(R.string.artist_setup_clear))
                            } }
                        } else null,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                    )
                    Box(Modifier.fillMaxWidth().height(8.dp), contentAlignment = Alignment.Center) {
                        if (animations && (page.loading || roots.expanding || saving)) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                    }
                    val status = when {
                        saveFailed -> R.string.artist_setup_save_failed
                        saving -> R.string.artist_setup_saving
                        !animations && (page.loading || roots.expanding) -> R.string.artist_setup_loading
                        selected.size == MAX_ARTIST_CHOICES -> R.string.artist_setup_limit
                        else -> null
                    }
                    if (status != null) Text(stringResource(status), style = MaterialTheme.typography.bodyMedium,
                        color = if (saveFailed) colors.error else colors.onSurfaceVariant,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    // A change of search term cancels the search, never an explicit selection.
                    key(page) {
                        val scope = rememberCoroutineScope()
                        fun expand(id: String) {
                            relatedScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                roots.expand(id, columns, page.takeUnless { it === roots }, browseNow)
                            }
                        }
                        val retry = roots.retryId?.takeIf { id -> page.cards.any { it.id == id } }
                        if (page.failed || retry != null) {
                            TextButton(enabled = !saving, onClick = {
                                if (page.failed) scope.launch { page.load(term, browseNow) }
                                else retry?.let(::expand)
                            }) { Text(stringResource(R.string.artist_setup_retry_load)) }
                        }
                        ArtistTiles(
                            modifier = Modifier.weight(1f).fillMaxWidth(), page = page, columns = columns, scroll = scroll,
                            header = if (compact && term.isEmpty()) header else null, searching = term.isNotEmpty(),
                            selected = selected, imported = imported, saving = saving, animations = animations,
                            toggle = { artist ->
                                focus.clearFocus()
                                if (onToggle(artist.id)) {
                                    if (page !== roots) roots.include(artist)
                                    expand(artist.id)
                                } else {
                                    roots.deselect(artist.id)
                                }
                            },
                        )
                    }
                    HorizontalDivider(color = colors.outlineVariant)
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (canClose) IconButton(onClick = onCancel, enabled = !saving) {
                            Icon(painterResource(R.drawable.ic_autplay_close),
                                stringResource(if (editing) R.string.artist_setup_cancel else R.string.artist_setup_later))
                        }
                        val shortCount = if (target != null && target > 0 && picked <= target) "$picked/$target" else "$picked"
                        // Keep the count readable when a large localized button needs to wrap.
                        val countWidth = if (largeText) Modifier else Modifier.weight(1f)
                        Text(if (compact) shortCount else count, style = MaterialTheme.typography.labelLarge,
                            modifier = countWidth.semantics {
                                contentDescription = count
                                liveRegion = LiveRegionMode.Polite
                            })
                        Button(onClick = onContinue, enabled = !saving && canContinue,
                            modifier = if (largeText) Modifier.weight(1f) else Modifier,
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
                            Text(stringResource(R.string.artist_setup_continue))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArtistTiles(
    modifier: Modifier,
    page: ArtistSuggestions,
    columns: Int,
    scroll: LazyGridState,
    header: (@Composable () -> Unit)?,
    searching: Boolean,
    selected: List<String>,
    imported: List<String>,
    saving: Boolean,
    animations: Boolean,
    toggle: (WelcomeArtist) -> Unit,
) {
    var revealed by remember(page) { mutableStateOf(page.lastExpanded) }
    LaunchedEffect(page.lastExpanded) {
        val parent = page.lastExpanded ?: return@LaunchedEffect
        if (parent == revealed) return@LaunchedEffect
        revealed = parent
        val count = page.cards.size + if (header != null) 1 else 0
        val layout = snapshotFlow { scroll.layoutInfo }.first { it.totalItemsCount >= count }
        if (scroll.isScrollInProgress) return@LaunchedEffect
        val anchor = layout.visibleItemsInfo.firstOrNull { it.key == parent } ?: return@LaunchedEffect
        // Reveal suggestions at the bottom without scrolling the selected artist off screen.
        val delta = (anchor.offset.y + anchor.size.height * 2 - layout.viewportEndOffset)
            .coerceAtMost(anchor.offset.y - layout.viewportStartOffset)
        if (delta > 0) {
            if (animations) scroll.animateScrollBy(delta.toFloat()) else scroll.scrollBy(delta.toFloat())
        }
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns), state = scroll, modifier = modifier.testTag("artist-grid"),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(14.dp),
        contentPadding = PaddingValues(vertical = 10.dp),
    ) {
        if (header != null) item(span = { GridItemSpan(maxLineSpan) }) { header() }
        if (page.empty) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(stringResource(if (searching) R.string.artist_setup_no_results else R.string.artist_setup_empty),
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)
            }
        }
        items(page.cards, key = { it.id }) { artist ->
            val locked = artist.id in imported
            val picked = locked || artist.id in selected
            ArtistTile(
                artist, picked, enabled = !saving && !locked && (picked || selected.size < MAX_ARTIST_CHOICES),
                modifier = if (animations) Modifier.animateItem() else Modifier, onClick = { toggle(artist) },
            )
        }
    }
}

@Composable
private fun ArtistTile(artist: WelcomeArtist, picked: Boolean, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val portrait = rememberCatalogArtistPortrait(artist.artistMbid, welcomeArtistId = artist.id)
    val image = rememberArtworkPainter(portrait?.bitmap)
    val credit = portrait?.credit
    var showCredit by remember { mutableStateOf(false) }
    Column(
        modifier.clip(MaterialTheme.shapes.medium)
            .combinedClickable(
                enabled = enabled, role = Role.Checkbox, onClick = onClick,
                onLongClickLabel = if (credit != null) stringResource(R.string.artist_setup_photo) else null,
                onLongClick = if (credit == null) null else ({ showCredit = true }),
            )
            .semantics { selected = picked }
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f).clearAndSetSemantics {}) {
            val ring = if (picked) Modifier.border(3.dp, colors.primary, CircleShape) else Modifier
            ArtistAvatar(artist.name, image, Modifier.fillMaxSize().then(ring).padding(5.dp))
            if (picked) {
                Icon(painterResource(R.drawable.ic_autplay_check), null, tint = colors.onPrimary,
                    modifier = Modifier.align(Alignment.BottomEnd).size(28.dp)
                        .background(colors.primary, CircleShape).padding(3.dp))
            }
        }
        Text(artist.name, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center,
            color = if (picked) colors.primary else colors.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    if (showCredit && credit != null) {
        val uri = LocalUriHandler.current
        AutPlayDialog(
            onDismissRequest = { showCredit = false },
            title = { Text(artist.name) },
            text = {
                Column {
                    TextButton(onClick = { uri.openUri(credit.source) }) { Text(credit.author ?: credit.provider) }
                    if (credit.license != null && credit.licenseUrl != null) {
                        TextButton(onClick = { uri.openUri(credit.licenseUrl) }) { Text(credit.license) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showCredit = false }) { Text(stringResource(R.string.ext_close)) } },
        )
    }
}
