package app.autplay.ui.profilepairing

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.autplay.R
import app.autplay.application.profilepairing.PairingConnectionFailure
import app.autplay.application.profilepairing.PairingConnectionIssue

@Composable
internal fun PairingConnectionDiagnostic(issue: PairingConnectionIssue) {
    val message = when (issue.failure) {
        PairingConnectionFailure.DNS -> stringResource(R.string.pairing_diagnostic_dns)
        PairingConnectionFailure.TLS -> stringResource(R.string.pairing_diagnostic_tls)
        PairingConnectionFailure.TIMEOUT -> stringResource(R.string.pairing_diagnostic_timeout)
        PairingConnectionFailure.TRANSPORT -> stringResource(R.string.pairing_diagnostic_transport)
        PairingConnectionFailure.RESPONSE -> stringResource(R.string.pairing_diagnostic_response)
        PairingConnectionFailure.HTTP -> issue.status?.let { stringResource(R.string.pairing_diagnostic_http, it) }
            ?: stringResource(R.string.pairing_diagnostic_response)
    }
    Text(message, color = MaterialTheme.colorScheme.error)
    if (issue.requestId.isNotBlank()) {
        Text(stringResource(R.string.pairing_diagnostic_id, issue.requestId), style = MaterialTheme.typography.bodySmall)
    }
}
