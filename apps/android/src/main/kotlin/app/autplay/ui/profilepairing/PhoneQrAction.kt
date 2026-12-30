package app.autplay.ui.profilepairing

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayPlatformIcon
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.PreferenceSurface

@Composable
internal fun PhoneQrAction(scan: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    PreferenceSurface {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 84.dp)
                .background(Brush.horizontalGradient(listOf(colors.primary.copy(alpha = .14f), Color.Transparent)))
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(48.dp).background(colors.primary, MaterialTheme.shapes.medium),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(R.drawable.ic_autplay_mobile), null, Modifier.size(32.dp), tint = colors.onPrimary)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(if (scan) R.string.self_pairing_scan else R.string.self_pairing_add),
                    style = MaterialTheme.typography.titleMedium)
                Text(stringResource(if (scan) R.string.self_pairing_scan_summary else R.string.self_pairing_add_summary),
                    style = MaterialTheme.typography.bodySmall, color = AutPlayTokens.colors.mutedText)
            }
            AutPlayPlatformIcon(AutPlayIcon.ChevronDown, null, Modifier.size(20.dp).rotate(-90f), colors.primary)
        }
    }
}

@Composable
internal fun QrActionLabel(@StringRes title: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        val icon = when (title) {
            R.string.profile_scan_server_qr -> R.drawable.ic_autplay_server
            R.string.self_pairing_scan, R.string.account_start_second_phone -> R.drawable.ic_autplay_mobile
            else -> R.drawable.ic_autplay_scan
        }
        Icon(painterResource(icon), null, Modifier.size(22.dp))
        Text(stringResource(title))
    }
}
