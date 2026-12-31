package app.autplay

import android.content.Context
import android.net.ConnectivityManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.autplay.application.portableaccount.PortableAccountStore
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.profilepairing.ProfilePairingRuntime
import app.autplay.application.sync.ClientEventBinding
import app.autplay.application.sync.SyncBindingInitializer
import app.autplay.application.sync.SyncStatus
import app.autplay.application.sync.SyncWorkState
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.data.settings.profileBindingKey
import app.autplay.work.DeferredWorkScheduler
import app.autplay.work.PortableAccountWork
import app.autplay.work.SyncWorkSnapshot
import app.autplay.work.observeSyncWork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal data class AccountSyncActions(
    val status: SyncStatus,
    val syncNow: () -> Unit,
    val repair: () -> Unit,
)

internal fun NonSecretSettings.ownsSync(binding: ClientEventBinding, captured: NonSecretSettings): Boolean =
    !accountSignedOut && !captured.accountSignedOut && activeServerProfileId == binding.serverProfileId &&
        activeUserId == binding.userId && deviceId == binding.deviceId && serverBaseUrl == captured.serverBaseUrl &&
        if (captured.m5Binding == null) m5Binding == null
        else profileBindingKey()?.let { it == captured.profileBindingKey() } == true

private suspend fun repairSyncQueue(context: Context, binding: ClientEventBinding) {
    val database = AutPlayRuntime.database(context)
    val initializer = SyncBindingInitializer(database)
    initializer.retryInterruptedEvents(binding)
    val profile = binding.serverProfileId.value
    if (database.syncDao().hasLegacyPlaylistOrderConflict(profile) &&
        database.syncDao().cursor(profile)?.bootstrapState == "READY") {
        initializer.requestFullSnapshot(binding)
    }
}

/** A single observer and admission state for the overview, diagnostics and the player. */
@Composable
internal fun rememberAccountSync(
    binding: ClientEventBinding?,
    settings: NonSecretSettings,
    settingsStore: NonSecretSettingsStore,
    scheduler: DeferredWorkScheduler,
    accountStore: PortableAccountStore,
    pairing: ProfilePairingRuntime,
    stored: SyncStatus,
): AccountSyncActions {
    if (binding == null || settings.accountSignedOut) return AccountSyncActions(stored, {}, {})
    val commit = settings.m5Binding?.bindingCommitId
    return key(binding, commit, settings.serverBaseUrl, settings.m5Binding?.sessionFamilyId) {
        val context = LocalContext.current.applicationContext
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val scope = rememberCoroutineScope()
        val manager = remember { context.getSystemService(ConnectivityManager::class.java) }
        val initiallyOnline = remember { manager.activeNetwork != null }
        val online by remember { networkAvailability(manager) }.collectAsState(initial = initiallyOnline)
        val work by remember { observeSyncWork(context, binding) }.collectAsState(initial = SyncWorkSnapshot())
        var submitting by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        var accountEnqueueFailed by remember { mutableStateOf(false) }
        val status = stored.copy(
            work = if (submitting && work.work != SyncWorkState.RUNNING) SyncWorkState.QUEUED else work.work,
            accountWork = if (accountEnqueueFailed && work.accountWork == SyncWorkState.IDLE) SyncWorkState.FAILED
                else work.accountWork,
            networkAvailable = online, enqueueFailed = failed,
        )
        val latest by rememberUpdatedState(status)
        val request = remember { syncWorkRequest(binding) }

        suspend fun enqueueAccount() {
            try {
                if (settings.m5Binding != null && accountStore.ownership()?.accountId == binding.userId.value &&
                    settingsStore.settings.first().ownsSync(binding, settings)) {
                    PortableAccountWork.enqueue(context, binding.userId.value, binding.serverProfileId.value)
                    accountEnqueueFailed = false
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                accountEnqueueFailed = true
            }
        }

        fun submit(repair: Boolean, includeAccount: Boolean = true) {
            if (repair && latest.journalMismatch) return
            if (submitting || latest.work == SyncWorkState.RUNNING || latest.work == SyncWorkState.QUEUED) return
            submitting = true
            failed = false
            scope.launch {
                try {
                    if (!settingsStore.settings.first().ownsSync(binding, settings)) return@launch
                    if (repair) {
                        repairSyncQueue(context, binding)
                        if (!settingsStore.settings.first().ownsSync(binding, settings)) return@launch
                    }
                    scheduler.enqueueManual(request, latest.networkAvailable)
                    if (includeAccount && !latest.journalMismatch) enqueueAccount()
                    if (repair && latest.networkAvailable && settingsStore.settings.first().ownsSync(binding, settings)) {
                        AutPlayRuntime.reconcileListeningSync(context, binding)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failed = true
                } finally {
                    submitting = false
                }
            }
        }

        val observingSince = remember { System.currentTimeMillis() }
        var accountIdleSince by remember { mutableLongStateOf(observingSince) }
        // A large account transfer can outlast the library polling interval. Start
        // its quiet period at completion, not at screen creation or library success.
        LaunchedEffect(work.accountWork) {
            if (work.accountWork == SyncWorkState.IDLE) accountIdleSince = System.currentTimeMillis()
        }
        var lostNetwork by remember { mutableStateOf(!initiallyOnline) }
        LaunchedEffect(online) {
            if (!online) {
                lostNetwork = true
            } else if (lostNetwork) {
                lostNetwork = false
                // Only advance a network retry. Never advance business backoff (such
                // as rate limiting), replay enrolment or replace a running exchange.
                if (latest.shouldResumeAfterNetworkLoss()) submit(false, includeAccount = false)
            }
        }
        LaunchedEffect(work.work, stored.lastAttemptAtMs) {
            if (work.work == SyncWorkState.RUNNING || (stored.lastAttemptAtMs ?: 0L) >= observingSince) failed = false
        }
        // A successful worker can be the first evidence of recovery on an unchanged Wi-Fi link.
        // Never replay enrollment. Only a fresh capabilities check can restore a blocked binding.
        LaunchedEffect(stored.lastSuccessAtMs) {
            val completed = stored.lastSuccessAtMs ?: return@LaunchedEffect
            if (commit != null && completed >= observingSince && settingsStore.settings.first().ownsSync(binding, settings)) {
                pairing.recoverUnavailableBinding(commit)
            }
        }

        LaunchedEffect(lifecycle, scheduler, stored.bootstrapState == "LOADING") {
            // Start when Room has reported the binding, not five seconds after an empty initial frame.
            if (stored.bootstrapState == "LOADING") return@LaunchedEffect
            val foreground = AutPlayRuntime.syncScheduler(context)
            var checkedConstraints = false
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    try {
                        val current = latest
                        if (!checkedConstraints) {
                            if (settingsStore.settings.first().ownsSync(binding, settings)) {
                                foreground.restoreNetworkPolicy(request)
                            }
                            checkedConstraints = true
                        }
                        val verified = (pairing.state.value.pairing as? PairingState.Connected)?.verifiedAtMs
                        if (!submitting && current.shouldPoll(verified, System.currentTimeMillis()) &&
                            settingsStore.settings.first().ownsSync(binding, settings)) {
                            foreground.enqueueIfIdle(request)
                            // The account worker owns its own backoff and retry budget.
                            // After a terminal failure, leave it for an explicit refresh.
                            if (latest.shouldPollAccount(accountIdleSince, System.currentTimeMillis())) enqueueAccount()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Room retains the queue for a later foreground tick.
                    }
                    delay(5_000L)
                }
            }
        }
        AccountSyncActions(status, { submit(false) }, { submit(true) })
    }
}

private const val IDLE_POLL_INTERVAL_MS = 30_000L

// MainActivity already schedules an initial account pass immediately after persisting ownership.
// A fast response can finish before Room emits its first sync status. KEEP alone cannot join it then.
internal fun SyncStatus.shouldPollAccount(idleSince: Long, nowMs: Long): Boolean =
    accountWork == SyncWorkState.IDLE &&
        (pending > 0 || nowMs - idleSince !in 0L until IDLE_POLL_INTERVAL_MS)

internal fun SyncStatus.shouldResumeAfterNetworkLoss(): Boolean =
    networkAvailable && work == SyncWorkState.RETRY &&
        (serverUnavailable || timedOut || lastErrorCode == "NETWORK_INTERRUPTED")

internal fun SyncStatus.shouldPoll(verifiedAtMs: Long?, nowMs: Long): Boolean {
    if (bootstrapState == "LOADING" || work == SyncWorkState.RUNNING || work == SyncWorkState.QUEUED ||
        work == SyncWorkState.RETRY) return false
    if (sessionRequired || trustError || accessDenied) return (verifiedAtMs ?: 0L) > (lastAttemptAtMs ?: 0L)
    if (journalMismatch || lastErrorCode == "SYNC_PAGE_STALLED" || work == SyncWorkState.FAILED) return false
    // Keep checking local changes every five seconds. Do not start two empty exchanges
    // on every tick or immediately after the user just refreshed the same profile.
    val elapsed = lastSuccessAtMs?.let { nowMs - it }
    return pending > 0 || bootstrapState != "READY" || lastErrorCode != null ||
        elapsed == null || elapsed !in 0L until IDLE_POLL_INTERVAL_MS
}
