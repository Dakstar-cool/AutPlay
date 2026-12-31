package app.autplay.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.library.ArtistWelcomeStatus
import app.autplay.application.library.WelcomeArtist
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal typealias BrowseArtists = suspend (String?, String, List<String>) -> List<WelcomeArtist>

private enum class SetupStep { Check, Unavailable, Choose, Offer, Import, Done }

/** Called inside the profile/user key. A completed account never sees the offer again. */
@Composable
internal fun showArtistSetup(
    status: suspend () -> ArtistWelcomeStatus,
    browse: BrowseArtists,
    finish: suspend (List<String>, Boolean) -> Unit,
    online: Boolean = true,
    justRegistered: Boolean = false,
    onChecked: () -> Unit = {},
    onFinished: () -> Unit = {},
    suspended: Boolean = false,
    importFavorites: @Composable (onSaved: () -> Unit, onClose: () -> Unit) -> Unit,
): Boolean {
    var step by rememberSaveable { mutableStateOf(SetupStep.Check) }
    var required by rememberSaveable { mutableStateOf<Int?>(null) }
    var imported by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var attempt by remember { mutableIntStateOf(0) }
    val statusNow by rememberUpdatedState(status)
    val finishNow by rememberUpdatedState(finish)
    val checkedNow by rememberUpdatedState(onChecked)
    val finishedNow by rememberUpdatedState(onFinished)

    fun applyStatus(result: ArtistWelcomeStatus) {
        required = result.requiredCount
        imported = result.importedArtistIds.distinct()
    }

    LaunchedEffect(online, attempt) {
        if (step != SetupStep.Check && step != SetupStep.Unavailable) return@LaunchedEffect
        if (!online) {
            if (justRegistered) step = SetupStep.Unavailable
            return@LaunchedEffect
        }
        step = SetupStep.Check
        try {
            val result = statusNow()
            if (step != SetupStep.Check) return@LaunchedEffect
            applyStatus(result)
            step = if (result.pending) SetupStep.Choose else SetupStep.Done
            checkedNow()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { if (step == SetupStep.Check) step = SetupStep.Unavailable }
    }

    fun complete() {
        if (step == SetupStep.Done) return
        step = SetupStep.Done
        finishedNow()
    }

    if (step == SetupStep.Done) return false
    // Keep selections and an in-flight save alive while a shared-music window covers the picker.
    if (suspended && step != SetupStep.Choose && step != SetupStep.Import) return true
    when (step) {
        SetupStep.Check, SetupStep.Unavailable -> {
            // Keep normal launches local-first. Only the registration handoff waits for Sona.
            if (!justRegistered) return false
            ArtistSetupLoading(step == SetupStep.Unavailable, { attempt++ }, close = {
                checkedNow()
                step = SetupStep.Done
            })
        }
        SetupStep.Choose -> ArtistChoiceScreen(
            browse = browse,
            target = required ?: ArtistWelcomeStatus.DEFAULT_REQUIRED_COUNT,
            importedIds = imported,
            suspended = suspended,
            canDefer = !online || required == null,
            onCancel = { step = SetupStep.Done },
            save = { ids ->
                try {
                    finishNow(ids, required != null)
                } catch (e: CancellationException) { throw e }
                catch (failure: Exception) {
                    // A lost response may follow a committed finish. Also refresh a changed minimum.
                    val latest = try { statusNow() }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { throw failure }
                    applyStatus(latest)
                    if (latest.pending) throw failure
                }
                step = SetupStep.Offer
            },
        )
        SetupStep.Offer -> AutPlayDialog(
            onDismissRequest = ::complete,
            title = { Text(stringResource(R.string.artist_setup_offer)) },
            text = { Text(stringResource(R.string.artist_setup_offer_body)) },
            confirmButton = {
                Button(onClick = { step = SetupStep.Import }) { Text(stringResource(R.string.ext_favorites)) }
            },
            dismissButton = {
                TextButton(onClick = ::complete) { Text(stringResource(R.string.artist_setup_later)) }
            },
        )
        SetupStep.Import -> {
            val state = rememberSaveableStateHolder()
            if (!suspended) state.SaveableStateProvider("favorites") {
                importFavorites(::complete, { if (step == SetupStep.Import) step = SetupStep.Offer })
            }
        }
        SetupStep.Done -> return false
    }
    return true
}

@Composable
internal fun EditArtistChoices(
    load: suspend () -> List<WelcomeArtist>,
    browse: BrowseArtists,
    save: suspend (List<String>) -> Unit,
    close: () -> Unit,
) {
    var saved by remember { mutableStateOf<List<WelcomeArtist>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    val loadNow by rememberUpdatedState(load)
    val closeNow by rememberUpdatedState(close)
    LaunchedEffect(attempt) {
        failed = false
        try { saved = loadNow().distinctBy { it.id } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    val initial = saved
    if (initial == null) {
        ArtistSetupLoading(failed, { attempt++ }, close, editing = true)
    } else {
        ArtistChoiceScreen(
            browse = browse, savedArtists = initial, onCancel = close,
            save = { ids -> save(ids); closeNow() },
        )
    }
}

@Composable
private fun ArtistSetupLoading(failed: Boolean, retry: () -> Unit, close: () -> Unit, editing: Boolean = false) {
    val canDismiss = failed || editing
    AutPlayDialog(
        onDismissRequest = { if (canDismiss) close() },
        title = { Text(stringResource(if (editing) R.string.settings_edit_artist_choices else R.string.artist_setup_title)) },
        text = {
            if (failed) Text(stringResource(R.string.artist_setup_load_failed))
            else if (rememberInterfaceAnimationsEnabled()) LinearProgressIndicator(Modifier.fillMaxWidth())
            else Text(stringResource(R.string.artist_setup_loading))
        },
        confirmButton = {
            if (failed) Button(onClick = retry) { Text(stringResource(R.string.artist_setup_retry)) }
        },
        dismissButton = {
            if (canDismiss) TextButton(onClick = close) {
                Text(stringResource(if (editing) R.string.artist_setup_cancel else R.string.artist_setup_later))
            }
        },
    )
}

@Composable
internal fun ArtistChoiceScreen(
    browse: BrowseArtists,
    savedArtists: List<WelcomeArtist> = emptyList(),
    target: Int? = null,
    importedIds: List<String> = emptyList(),
    canDefer: Boolean = false,
    suspended: Boolean = false,
    onCancel: () -> Unit,
    save: suspend (List<String>) -> Unit,
) {
    val editing = target == null
    val original = remember(savedArtists) { savedArtists.map { it.id } }
    var chosen by rememberSaveable { mutableStateOf(original) }
    val selected = chosen - importedIds.toSet()
    val picked = selected.size + importedIds.size
    var confirming by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    val saveNow by rememberUpdatedState(save)
    val scope = rememberCoroutineScope()
    val canContinue = if (target != null) picked >= target else selected.toSet() != original.toSet()

    fun toggle(id: String): Boolean {
        // Read the latest state even if the second tap arrived before recomposition.
        val current = chosen - importedIds.toSet()
        if (saving || id in importedIds) return false
        val adding = id !in current
        if (adding && current.size >= MAX_ARTIST_CHOICES) return false
        chosen = if (adding) current + id else current - id
        saveFailed = false
        return adding
    }

    fun submit() {
        val ids = chosen - importedIds.toSet()
        if (saving || !canContinue || ids != selected) return
        saving = true
        saveFailed = false
        scope.launch {
            try { saveNow(ids) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { saveFailed = true }
            finally { saving = false }
        }
    }

    ArtistChoiceGrid(
        browse = browse, initial = savedArtists, target = target, selected = selected, imported = importedIds,
        onToggle = ::toggle,
        saving = saving, saveFailed = saveFailed && !confirming, canContinue = canContinue,
        canDefer = canDefer, suspended = suspended, onCancel = onCancel,
        onContinue = { if (editing) confirming = true else submit() },
    )
    if (confirming) {
        val back = { if (!saving) { confirming = false; saveFailed = false } }
        AutPlayDialog(
            onDismissRequest = back,
            title = { Text(stringResource(R.string.artist_setup_confirm)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.artist_setup_warning))
                    if (saving) Text(stringResource(R.string.artist_setup_saving))
                    if (saveFailed) Text(stringResource(R.string.artist_setup_save_failed))
                }
            },
            confirmButton = {
                Button(enabled = !saving, onClick = ::submit) { Text(stringResource(R.string.artist_setup_save)) }
            },
            dismissButton = {
                TextButton(enabled = !saving, onClick = back) { Text(stringResource(R.string.artist_setup_cancel)) }
            },
        )
    }
}
