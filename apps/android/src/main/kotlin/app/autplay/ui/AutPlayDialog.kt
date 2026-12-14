package app.autplay.ui

import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

/** Shared surface treatment for app-owned confirmations and editors. */
@Composable
internal fun AutPlayDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    secure: Boolean = false,
    adjustForIme: Boolean = false,
    text: (@Composable () -> Unit)? = null,
) {
    // A dialog has its own window. Protect it from its first frame, even before the activity flag changes.
    if (secure) SecureAccountWindow(true)
    AlertDialog(
        properties = DialogProperties(
            securePolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
            decorFitsSystemWindows = !adjustForIme,
        ),
        onDismissRequest = onDismissRequest,
        confirmButton = confirmButton,
        modifier = if (adjustForIme) modifier.imePadding() else modifier,
        dismissButton = dismissButton,
        title = title,
        text = text,
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = AutPlayTokens.colors.raisedSurface,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = AutPlayTokens.colors.mutedText,
        tonalElevation = 0.dp,
    )
}
