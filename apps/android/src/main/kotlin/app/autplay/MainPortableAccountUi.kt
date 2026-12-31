package app.autplay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import app.autplay.application.portableaccount.PortableAccountRuntime
import app.autplay.application.portableaccount.PortableRecoveryFile
import app.autplay.application.portableaccount.forSettings
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.profilepairing.ProfilePairingRuntimeState
import app.autplay.data.settings.NonSecretSettings
import app.autplay.ui.profilepairing.PortableAccountActions
import app.autplay.ui.profilepairing.PortableAccountUiState
import java.io.InputStream
import kotlinx.coroutines.launch

internal data class MainPortableAccountUi(
    val state: PortableAccountUiState, val actions: PortableAccountActions, val runtime: PortableAccountRuntime,
    val restore: AccountRestoreState = AccountRestoreState(),
) {
    val showRestore: Boolean get() = restore.page != null || state.status.pendingRotation != null
}

@Composable
internal fun rememberPortableAccountUi(runtime: PortableAccountRuntime, settings: NonSecretSettings,
    pairing: ProfilePairingRuntimeState, reportError: (String) -> Unit): MainPortableAccountUi {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val observed by runtime.state.collectAsState()
    val status = remember(observed, settings) { observed.forSettings(settings) }
    val resetBinding = settings.activeServerProfileId?.let { profile ->
        val user = settings.activeUserId
        val device = settings.deviceId
        if (user != null && device != null && !settings.accountSignedOut) {
            app.autplay.application.sync.ClientEventBinding(user, device, profile)
        } else null
    }
    val restore = remember(runtime) { AccountRestoreState() }
    // A postponed backup stays available in the profile across cold starts.
    val initialKey = remember(runtime) { settings.portableAccountKeyThumbprint }
    val ready = settings.portableAccountKeyThumbprint != initialKey &&
        hasCompletedOnboarding(settings) && !status.pendingEnrollment && !status.busy &&
        !status.refreshing && status.recoveryUnsaved && status.publicId == settings.pendingPublicId
    LaunchedEffect(ready, settings.portableAccountKeyThumbprint) {
        if (ready) settings.portableAccountKeyThumbprint?.let(restore::offerFileAfterCreation)
    }
    return MainPortableAccountUi(PortableAccountUiState(status, settings.activeServerProfileId != null,
        pairing.pairing is PairingState.AwaitingTrust && pairing.trustConfirmed, status.serverPublicId ?: settings.pendingPublicId),
        PortableAccountActions(create = runtime::create, connect = runtime::connect, registerNew = runtime::registerNew,
            registerProfile = runtime::registerProfile,
            signOut = runtime::signOut,
            refreshProfile = { scope.launch { runtime.refresh() } },
            revokeOtherDevice = runtime::revokeOtherDevice,
            exportRecovery = { restore.showCopy(code = false) },
            openRecoveryCode = { restore.showCopy(code = true) },
            openRestore = { restore.openProfile(settings.serverBaseUrl, status.publicId ?: settings.pendingPublicId) },
            retry = {
                val target = status.pendingConnection
                if (target != null) scope.launch { runtime.resume(target) }
                else reportError("ACCOUNT_OPERATION_FAILED")
            },
            musicReset = resetBinding?.let { binding ->
                app.autplay.ui.profilepairing.MusicResetActions(
                    status = { AutPlayRuntime.musicResetStatus(context, binding) },
                    reset = { operation, expected ->
                        AutPlayRuntime.resetMusicAccount(context, binding, operation, expected)
                    },
                )
            }), runtime, restore)
}

/** A one-byte oversize sentinel bounds both stream consumption and allocation on Android API 26. */
internal fun readBoundedPortableRecoveryBytes(input: InputStream): ByteArray {
    val buffer = ByteArray(PortableRecoveryFile.MAX_BYTES + 1)
    var total = 0
    try {
        while (total < buffer.size) {
            val count = input.read(buffer, total, buffer.size - total)
            if (count < 0) break
            if (count == 0) {
                val next = input.read()
                if (next < 0) break
                buffer[total++] = next.toByte()
            } else total += count
        }
        require(total in 2..PortableRecoveryFile.MAX_BYTES) { "ACCOUNT_RECOVERY_INVALID" }
        return buffer.copyOf(total)
    } finally { buffer.fill(0) }
}
