package app.autplay.ui.player

import app.autplay.application.portableaccount.ProfileLoadFailure
import app.autplay.application.profilepairing.PairingConnectionFailure
import app.autplay.application.profilepairing.PairingConnectionIssue
import app.autplay.application.profilepairing.PairingFailure
import app.autplay.application.profilepairing.PairingState
import app.autplay.application.profilepairing.isUnavailableStatus
import app.autplay.application.sync.SyncStatus

enum class PlayerServerConnection { Offline, Checking, Connected }

internal enum class VerifiedServerConnection {
    CONNECTED, CHECKING, OFFLINE, SIGN_IN, ACCESS_DENIED, TRUST_ERROR, ATTENTION,
}

/** A sync deadline does not invalidate a previously verified session. A pending
 * verification cannot be completed by an unrelated request or an old Room row. */
internal fun verifiedServerConnection(
    pairing: PairingState,
    sync: SyncStatus?,
    issue: PairingConnectionIssue? = null,
    profileFailure: ProfileLoadFailure? = null,
): VerifiedServerConnection {
    val blocked = (pairing as? PairingState.Blocked)?.code
    val current = (pairing as? PairingState.Connected)?.let { verified ->
        sync?.takeIf { (it.lastAttemptAtMs ?: 0) > verified.verifiedAtMs }
    }
    return when {
        blocked == PairingFailure.SERVER_IDENTITY_CHANGED || blocked == PairingFailure.CAPABILITY_ROLLBACK_DETECTED ||
            issue?.failure == PairingConnectionFailure.TLS || current?.trustError == true ||
            profileFailure == ProfileLoadFailure.TRUST -> VerifiedServerConnection.TRUST_ERROR
        profileFailure == ProfileLoadFailure.OWNER_MISMATCH -> VerifiedServerConnection.ATTENTION
        blocked == PairingFailure.AUTH_ATTENTION_REQUIRED || issue?.status == 401 ||
            current?.sessionRequired == true || profileFailure == ProfileLoadFailure.SESSION_REQUIRED ->
            VerifiedServerConnection.SIGN_IN
        issue?.status == 403 || current?.accessDenied == true || profileFailure == ProfileLoadFailure.DENIED ->
            VerifiedServerConnection.ACCESS_DENIED
        sync?.networkAvailable == false || current?.serverUnavailable == true -> VerifiedServerConnection.OFFLINE
        blocked == PairingFailure.SERVER_UNAVAILABLE -> when {
            issue == null || issue.status?.isUnavailableStatus() == true -> VerifiedServerConnection.OFFLINE
            issue.status != null && issue.status !in 200..299 -> VerifiedServerConnection.ATTENTION
            issue.failure == PairingConnectionFailure.DNS || issue.failure == PairingConnectionFailure.TIMEOUT ||
                issue.failure == PairingConnectionFailure.TRANSPORT -> VerifiedServerConnection.OFFLINE
            else -> VerifiedServerConnection.ATTENTION
        }
        pairing is PairingState.Connected -> VerifiedServerConnection.CONNECTED
        blocked != null || pairing is PairingState.AwaitingTrust || pairing is PairingState.AwaitingConfirmation ||
            pairing == PairingState.Cancelled -> VerifiedServerConnection.ATTENTION
        else -> VerifiedServerConnection.CHECKING
    }
}

internal fun playerServerConnection(
    signedInToServer: Boolean, hasPairingCheckpoint: Boolean, pairing: PairingState, sync: SyncStatus,
    issue: PairingConnectionIssue? = null, profileFailure: ProfileLoadFailure? = null,
): PlayerServerConnection {
    if (!signedInToServer) return PlayerServerConnection.Offline
    if (!hasPairingCheckpoint) return when {
        !sync.networkAvailable || sync.serverUnavailable || sync.sessionRequired ||
            sync.accessDenied || sync.trustError -> PlayerServerConnection.Offline
        sync.lastSuccessAtMs == null -> PlayerServerConnection.Checking
        else -> PlayerServerConnection.Connected
    }
    return when (verifiedServerConnection(pairing, sync, issue, profileFailure)) {
        VerifiedServerConnection.CONNECTED -> PlayerServerConnection.Connected
        VerifiedServerConnection.CHECKING -> PlayerServerConnection.Checking
        else -> PlayerServerConnection.Offline
    }
}
