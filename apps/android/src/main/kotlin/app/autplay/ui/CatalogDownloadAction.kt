package app.autplay.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.autplay.AutPlayRuntime
import app.autplay.R
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.download.CollectionDownloadStore
import app.autplay.download.DownloadBatchResult
import app.autplay.download.MediaDownloadComponents
import app.autplay.download.TransferProgress
import app.autplay.ui.downloads.DownloadProgressRing
import app.autplay.ui.downloads.catalogWaitLabel
import app.autplay.ui.downloads.currentDownloadsByTrack
import app.autplay.ui.downloads.collectionWaitLabel
import app.autplay.ui.downloads.downloadWaitText
import app.autplay.ui.downloads.transferWaitMinutes
import app.autplay.ui.downloads.waitSample
import app.autplay.work.CatalogDownloadProgress
import app.autplay.work.CatalogDownloadWorker
import java.util.UUID
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

private data class DeviceBatch(val ready: Int = 0, val active: Set<String> = emptySet(), val running: Boolean = false)

private fun deviceBatch(db: AutPlayDatabase, profile: String, refs: Set<String>) =
    if (refs.isEmpty()) flowOf(DeviceBatch()) else combine(refs.chunked(500).map { page ->
        combine(db.searchDao().offlineTrackIds(profile, page, permanentOnly = true), db.localAudioDao().collectionDownloads(profile, page)) { offline, intents ->
            val ready = offline.toSet()
            val active = intents.currentDownloadsByTrack({ it.localUserTrackRefId }, { it.state }, { it.updatedAtMs }).values.filter {
                it.localUserTrackRefId !in ready && it.state in setOf("REQUESTED", "QUEUED", "DOWNLOADING", "PAUSED")
            }.mapTo(mutableSetOf()) { it.media3DownloadId ?: it.downloadIntentId }
            DeviceBatch(ready.size, active, intents.any { it.state == "DOWNLOADING" && it.localUserTrackRefId !in ready })
        }
    }) { pages -> DeviceBatch(pages.sumOf { it.ready }, pages.flatMapTo(mutableSetOf()) { it.active }, pages.any { it.running }) }

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun transferFiles(activeIds: Set<String>): List<TransferProgress?> {
    if (activeIds.isEmpty()) return emptyList()
    val context = LocalContext.current
    return key(activeIds) {
        remember(context) { MediaDownloadComponents.get(context).transferProgress.map { live ->
            activeIds.map { live[it] }
        }.distinctUntilChanged() }.collectAsStateWithLifecycle(initialValue = emptyList()).value
    }
}

private fun List<TransferProgress?>.transferShare(total: Int): Double? =
    if (total == 1 && isNotEmpty()) firstOrNull()?.fraction else sumOf { it?.fraction ?: 0.0 }

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun discographySummary(progress: CatalogDownloadProgress?): String? {
    if (progress == null || progress.alreadyInVault <= 0 || progress.newTracks <= 0 ||
        progress.alreadyInVault != progress.total - progress.newTracks) return null
    return pluralStringResource(R.plurals.discography_comparison, progress.newTracks,
        progress.alreadyInVault, progress.newTracks)
}

@Composable
internal fun pausedCatalogLabel(progress: CatalogDownloadProgress?): String {
    val paused = stringResource(R.string.download_state_paused)
    if (progress == null || progress.total <= 0) return paused
    val count = stringResource(R.string.download_catalog_processed, progress.processed, progress.total)
    return "$paused · $count"
}

@Composable
internal fun CatalogDownloadAction(kind: String, id: String, itemTitle: String? = null, tracks: List<String?>? = null,
    libraryArtist: app.autplay.application.artist.ArtistSummary? = null, artistMbid: String? = null,
    compact: Boolean = false, foreground: Color = MaterialTheme.colorScheme.onSurface, iconOnly: Boolean = false) {
    val context = LocalContext.current
    val settings by remember(context) { applicationNonSecretSettingsStore(context).settings }.collectAsStateWithLifecycle(initialValue = null)
    val profile = settings?.activeServerProfileId?.value
    val user = settings?.activeUserId?.value
    val title = stringResource(when (kind) {
        "artist" -> R.string.catalog_download_artist
        "release", "library_release" -> R.string.catalog_download_release
        "playlist" -> R.string.download_playlist
        else -> R.string.catalog_download_track
    })
    if (profile == null || user == null || settings?.deviceId == null || settings?.accountSignedOut == true) {
        if (settings == null) return
        val refs = remember(tracks) { tracks?.filterNotNull()?.toSet().orEmpty() }
        val offline = key(refs, profile) {
            remember { deviceBatch(AutPlayRuntime.database(context), profile ?: "legacy-unscoped", refs) }
                .collectAsStateWithLifecycle(initialValue = DeviceBatch()).value.ready
        }
        val saved = refs.isNotEmpty() && tracks?.none { it == null } == true && offline == refs.size
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            AutPlayPlatformIcon(if (saved) AutPlayIcon.Downloaded else AutPlayIcon.Download,
                if (saved) stringResource(R.string.music_saved_offline) else "$title · ${stringResource(R.string.music_need_server)}",
                Modifier.size(26.dp), tint = if (compact) foreground.copy(alpha = if (saved) 1f else .55f)
                    else if (saved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
        }
        if (kind == "artist" && !compact) Text(stringResource(R.string.music_need_server), style = MaterialTheme.typography.bodySmall)
        return
    }
    val artistDownload = kind == "artist"
    val scope = if (artistDownload) "full-discography" else kind
    key(profile, user, scope, id) {
        val target = "$profile:$user:$scope:$id:false"
        val catalogTarget = artistMbid?.takeIf { kind == "artist" && it != id }
            ?.let { "$profile:$user:$scope:$it:false" }
        val store = remember { CollectionDownloadStore(context) }
        fun readSnapshot() = (store.operation(target) ?: catalogTarget?.let(store::operation)).let { operation ->
            Triple(operation, operation?.let(store::result), operation?.let(store::artistPhase))
        }
        val snapshot by remember(catalogTarget) {
            val changes = store.changes(target)
            catalogTarget?.let { combine(changes, store.changes(it)) { _, _ -> readSnapshot() } }
                ?: changes.map { readSnapshot() }
        }
            .collectAsStateWithLifecycle(initialValue = readSnapshot())
        val (operation, result, phase) = snapshot
        val catalogue = tracks == null
        val vaultMode = kind == "artist" || operation?.let(store::vaultStage) == true
        val manager = remember { WorkManager.getInstance(context) }
        val workList = key(operation) {
            if (operation == null) null else remember {
                manager.getWorkInfosForUniqueWorkFlow(CatalogDownloadWorker.workName(operation, start = true))
            }.collectAsStateWithLifecycle(initialValue = null).value
        }
        val work = workList?.firstOrNull { it.state == WorkInfo.State.RUNNING }
            ?: workList?.firstOrNull { !it.state.isFinished }
            ?: workList?.firstOrNull { it.state == WorkInfo.State.FAILED && it.outputData.getString("error") != null }
            ?: workList?.firstOrNull { it.state == WorkInfo.State.FAILED }
            ?: workList?.firstOrNull()
        val requested = remember(tracks) { tracks?.filterNotNull()?.toSet() }
        val missing = tracks?.count { it == null } ?: 0
        val refs = requested ?: result?.refs.orEmpty()
        val device = if (artistDownload) null else key(refs) {
            remember { deviceBatch(AutPlayRuntime.database(context), profile, refs) }
                .collectAsStateWithLifecycle(initialValue = null).value
        }
        val total = if (vaultMode) (result?.saved ?: 0) + (result?.unavailable ?: 0)
            else refs.size + (if (requested != null) missing else result?.unavailable ?: 0)
        val ready = if (vaultMode) result?.saved ?: 0 else device?.ready ?: 0
        val activeIds = device?.active.orEmpty()
        val transfers = transferFiles(activeIds)
        val transferShare = transfers.transferShare(total)
        var starting by remember { mutableStateOf<String?>(null) }
        var chooseDestination by remember { mutableStateOf(false) }
        LaunchedEffect(work, operation) { if (work != null && starting == operation) starting = null }
        val workerBusy = work != null && !work.state.isFinished || starting != null || (operation != null && workList == null)
        val busy = workerBusy || !vaultMode && activeIds.isNotEmpty()
        val complete = !busy && total > 0 && ready == total
        val liveProgress = work?.progress?.let(CatalogDownloadProgress::from)
        val progress = if (phase == "cancelled") null else liveProgress
            ?: operation?.let { CatalogDownloadProgress.restore(store.progress(it)) }
            ?: work?.outputData?.let(CatalogDownloadProgress::from)
        val comparison = if (artistDownload) discographySummary(progress) else null
        val waitReason = CatalogDownloadProgress.currentWait(work, liveProgress)
        val estimate = if (vaultMode) {
            collectionWaitLabel(operation, progress?.waitSample(waitReason).takeIf { phase != "paused" && phase != "cancelling" && busy })
        } else {
            downloadWaitText(if (device?.running == true) transferWaitMinutes(transfers) else null)
        }
        val fraction = when {
            workerBusy && result == null && (requested == null || vaultMode) -> if (vaultMode) progress?.savedFraction else null
            total > 0 && transferShare != null -> (ready + transferShare) / total
            else -> null
        }
        val failed = phase == null && !busy && !complete && work?.state == WorkInfo.State.FAILED
        val partial = !busy && !complete && result != null && (vaultMode || device != null)
        val caption = when {
            phase == "cancelling" || progress?.phase == "cancelling" -> stringResource(R.string.download_catalog_cancelling)
            phase == "paused" -> pausedCatalogLabel(progress)
            failed -> stringResource(R.string.download_retry_inline)
            complete && artistDownload -> comparison ?: stringResource(R.string.download_saved_count, ready, total)
            partial && total == 0 -> stringResource(R.string.music_internet_empty)
            partial && requested != null && ready == 0 && result.refs.isEmpty() && result.unavailable > 0 ->
                stringResource(R.string.download_no_vault_audio)
            partial -> stringResource(R.string.download_partial, ready, total)
            complete && vaultMode -> stringResource(R.string.download_saved_count, ready, total)
            busy && waitReason != null -> listOfNotNull(
                stringResource(catalogWaitLabel(waitReason)),
                progress?.takeIf { it.sourceTotal > 0 }?.let {
                    stringResource(R.string.download_catalog_sources_checked, it.sourceProcessed, it.sourceTotal)
                } ?: progress?.takeIf { it.total > 0 }?.let {
                    stringResource(R.string.download_catalog_processed, it.processed, it.total)
                },
            ).joinToString(" · ")
            busy && comparison != null -> comparison
            busy && result == null && (requested == null || vaultMode) -> when (progress?.phase) {
                "discovery" -> stringResource(R.string.download_catalog_found, progress.total)
                "inspect", "preview" -> stringResource(R.string.download_catalog_checked, progress.processed, progress.total)
                "downloading", "complete" -> stringResource(R.string.download_catalog_processed, progress.processed, progress.total)
                else -> null
            }
            busy && total > 1 -> stringResource(R.string.download_saved_count, ready, total)
            else -> null
        }
        val label = when {
            complete && vaultMode -> stringResource(R.string.catalog_download_vault_complete)
            complete -> stringResource(R.string.music_saved_offline)
            busy -> stringResource(if (vaultMode && work?.state == WorkInfo.State.RUNNING || device?.running == true)
                R.string.music_downloading else R.string.download_state_queued)
            else -> title
        }
        val enabled = phase != "paused" && phase != "cancelling" && !busy && (!complete || vaultMode) && tracks?.isEmpty() != true && (refs.isEmpty() || device != null)
        val description = listOfNotNull(label, itemTitle, caption, estimate).joinToString(" · ")
        fun beginDownload(alsoOnPhone: Boolean, deepCheck: Boolean) {
            if (!artistDownload && alsoOnPhone && complete && vaultMode && operation != null) {
                store.setPhoneRequested(operation, true)
                CatalogDownloadWorker.enqueuePhone(context, profile, user, operation, catalogue)
                return
            }
            val previousError = work?.outputData?.getString("error")
            val resume = !deepCheck && phase != "cancelled" && tracks == null && result == null &&
                previousError !in setOf("catalog_download_missing", "music_operation_conflict")
            val op = operation?.takeIf { resume } ?: UUID.randomUUID().toString()
            starting = op
            store.begin(target, op, requested.orEmpty(), missing,
                artistTitle = itemTitle.takeIf { kind == "artist" },
                collectionTitle = itemTitle.takeUnless { kind == "artist" },
                artistFromCatalog = (libraryArtist == null).takeIf { kind == "artist" }, preserveOrder = kind == "playlist", vaultStage = true)
            store.setPhoneRequested(op, alsoOnPhone)
            CatalogDownloadWorker.enqueue(context, profile, user, op, kind, if (tracks == null) artistMbid ?: id else op, false, true,
                resolveArtist = libraryArtist?.takeIf { artistMbid == null }, vaultStage = true, deepCheck = deepCheck)
        }
        Column {
            Row(modifier = Modifier.testTag("download-$kind-$id").semantics { contentDescription = description }
                .clickable(enabled = enabled, role = Role.Button) { chooseDestination = true },
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    when {
                        busy -> DownloadProgressRing(fraction, Modifier.size(40.dp),
                            tint = if (compact) foreground else MaterialTheme.colorScheme.primary)
                        complete -> AutPlayPlatformIcon(AutPlayIcon.Downloaded, null,
                            Modifier.size(28.dp).testTag("download-saved-$id"),
                            tint = if (compact) foreground else MaterialTheme.colorScheme.primary)
                        else -> AutPlayPlatformIcon(AutPlayIcon.Download, null, Modifier.size(26.dp),
                            tint = if (enabled) foreground else if (compact) foreground.copy(alpha = .55f)
                                else MaterialTheme.colorScheme.outline)
                    }
                }
                if (!iconOnly && ((vaultMode && !artistDownload) || caption != null || estimate != null)) Column {
                    val captionColor = if (compact) foreground else Color.Unspecified
                    if (vaultMode && !artistDownload) Text(stringResource(R.string.catalog_download_artist_vault_label),
                        style = MaterialTheme.typography.labelSmall, color = captionColor)
                    if (caption != null) Text(caption, style = MaterialTheme.typography.labelSmall, color = captionColor)
                    if (estimate != null) Text(estimate, style = MaterialTheme.typography.labelSmall, color = captionColor)
                }
            }
            if (failed) work.outputData.getString("error")?.let { CatalogueErrorText(it) }
            if (vaultMode && operation != null && phase != "cancelled" && phase != "cancelling") {
                PhoneDownloadAction(profile, user, operation, result, phase == "paused", catalogue, iconOnly)
            }
        }
        if (chooseDestination) {
            var deepCheck by rememberSaveable { mutableStateOf(false) }
            DownloadDestinationDialog(onDismiss = { chooseDestination = false }, options = {
                if (artistDownload && catalogue) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("discography-deep-check")
                        .toggleable(value = deepCheck, role = Role.Checkbox) { deepCheck = it },
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = deepCheck, onCheckedChange = null)
                        Text(stringResource(R.string.discography_deep_check))
                    }
                }
            }) { alsoOnPhone ->
                chooseDestination = false
                beginDownload(alsoOnPhone, deepCheck)
            }
        }
    }
}

@Composable
internal fun rememberTrackDownloadPicker(
    ownerKey: String,
    canPick: (String) -> Boolean,
    onSelect: (String, Boolean) -> Unit,
): (String) -> Unit {
    var selectedTrack by rememberSaveable(ownerKey) { mutableStateOf<String?>(null) }
    val latestCanPick by rememberUpdatedState(canPick)
    selectedTrack?.let { trackId ->
        DownloadDestinationDialog(onDismiss = { selectedTrack = null }) { alsoOnPhone ->
            selectedTrack = null
            if (latestCanPick(trackId)) onSelect(trackId, alsoOnPhone)
        }
    }
    return remember(ownerKey) {
        { trackId -> if (latestCanPick(trackId)) selectedTrack = trackId }
    }
}

@Composable
internal fun DownloadDestinationDialog(onDismiss: () -> Unit, options: @Composable () -> Unit = {},
    onSelect: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.catalog_download_destination)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                options()
                OutlinedButton(modifier = Modifier.fillMaxWidth().testTag("download-target-vault"), onClick = {
                    onSelect(false)
                }) { Text(stringResource(R.string.catalog_download_artist_vault_only)) }
                OutlinedButton(modifier = Modifier.fillMaxWidth().testTag("download-target-vault-phone"), onClick = {
                    onSelect(true)
                }) { Text(stringResource(R.string.catalog_download_artist_vault_and_phone)) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun PhoneDownloadAction(profile: String, user: String, vaultOperation: String, vault: DownloadBatchResult?,
    paused: Boolean, catalogue: Boolean, iconOnly: Boolean) {
    val context = LocalContext.current
    val store = remember(context) { CollectionDownloadStore(context) }
    val operation = remember(vaultOperation) { store.phoneOperation(vaultOperation) }
    fun snapshot() = store.phoneRequested(vaultOperation) to store.result(operation)
    val phone by remember(vaultOperation) { store.phoneChanges(vaultOperation).map { snapshot() } }
        .collectAsStateWithLifecycle(initialValue = snapshot())
    val (requested, result) = phone
    val inVault = vault?.saved ?: 0
    if (!requested && inVault == 0) return

    val work = if (requested) key(operation) {
        remember(context) { WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(CatalogDownloadWorker.workName(operation, true)) }
            .collectAsStateWithLifecycle(initialValue = null).value
    } else emptyList()
    val activeWork = work?.any { !it.state.isFinished } ?: true
    val refs = result?.refs.orEmpty()
    val device = key(profile, refs) {
        remember(context) { deviceBatch(AutPlayRuntime.database(context), profile, refs) }
            .collectAsStateWithLifecycle(initialValue = DeviceBatch()).value
    }
    val total = result?.let { refs.size + it.unavailable } ?: (inVault + (vault?.unavailable ?: 0))
    val busy = activeWork || device.active.isNotEmpty()
    val complete = refs.isNotEmpty() && device.ready == refs.size
    val failed = !busy && !complete && work.orEmpty().any { it.state == WorkInfo.State.FAILED }
    val transfers = transferFiles(device.active)
    val share = transfers.transferShare(total)
    val fraction = share?.takeIf { refs.isNotEmpty() }?.let { (device.ready + it) / refs.size }
    val estimate = downloadWaitText(if (device.running) transferWaitMinutes(transfers) else null)
    val label = when {
        vault == null && paused -> stringResource(R.string.download_state_paused)
        vault == null -> stringResource(R.string.catalog_download_artist_phone_after_vault)
        inVault == 0 -> stringResource(R.string.download_no_vault_audio)
        failed -> stringResource(R.string.download_retry_inline)
        activeWork && work != null && work.none { it.state == WorkInfo.State.RUNNING } ->
            stringResource(R.string.download_state_queued)
        activeWork && work != null -> stringResource(R.string.catalog_download_artist_phone_working)
        result != null -> stringResource(R.string.catalog_download_artist_phone_count, device.ready, total)
        busy -> stringResource(R.string.catalog_download_artist_phone_working)
        else -> stringResource(R.string.catalog_download_artist_phone)
    }
    Row(Modifier.testTag("download-phone-$vaultOperation")
        .semantics { if (iconOnly) contentDescription = listOfNotNull(label, estimate).joinToString(" · ") }
        .clickable(enabled = inVault > 0 && !busy && !complete, role = Role.Button) {
            store.setPhoneRequested(vaultOperation, true)
            CatalogDownloadWorker.enqueuePhone(context, profile, user, vaultOperation, catalogue)
        }, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(if (iconOnly) 48.dp else 44.dp), contentAlignment = Alignment.Center) {
            if (busy) DownloadProgressRing(fraction, Modifier.size(32.dp))
            else AutPlayPlatformIcon(when {
                complete -> AutPlayIcon.Downloaded
                iconOnly -> AutPlayIcon.Devices
                else -> AutPlayIcon.Download
            }, null, Modifier.size(24.dp))
        }
        if (!iconOnly) Column {
            Text(label, style = MaterialTheme.typography.labelSmall)
            if (estimate != null) Text(estimate, style = MaterialTheme.typography.labelSmall)
        }
    }
}
