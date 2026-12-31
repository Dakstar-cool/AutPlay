package app.autplay.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.autplay.R

@Composable
internal fun AccountEntryHeading(title: Int, onBack: (() -> Unit)? = null, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            IconButton(onClick = onBack, enabled = enabled) {
                Icon(painterResource(R.drawable.ic_autplay_back), stringResource(R.string.onboarding_change_connection))
            }
        }
        Canvas(Modifier.size(36.dp).background(colors.primaryContainer, CircleShape).padding(7.dp)) {
            listOf(.24f, .62f, .94f, .48f, .72f, .3f).forEachIndexed { index, height ->
                val x = size.width * (index + .5f) / 6
                val delta = height * center.y
                drawLine(colors.onPrimaryContainer, Offset(x, center.y - delta), Offset(x, center.y + delta),
                    strokeWidth = size.width / 10, cap = StrokeCap.Round)
            }
        }
        Text("AutPlay", Modifier.padding(start = 10.dp), style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold)
    }
    Text(stringResource(title), modifier = Modifier.semantics { heading() }.padding(top = 8.dp),
        style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
}

@Composable
internal fun AccountEntryModes(signingIn: Boolean, enabled: Boolean, select: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    @Composable fun Choice(login: Boolean, modifier: Modifier) {
        val active = signingIn == login
        Box(modifier.heightIn(min = 48.dp).clip(CircleShape)
            .background(if (active) colors.primary else colors.surfaceVariant)
            .selectable(selected = active, enabled = enabled, role = Role.Tab, onClick = { select(login) })
            .padding(vertical = 10.dp, horizontal = 12.dp), contentAlignment = Alignment.Center) {
            Text(stringResource(if (login) R.string.onboarding_sign_in_mode else R.string.onboarding_register_mode),
                color = if (active) colors.onPrimary else colors.onSurfaceVariant,
                style = MaterialTheme.typography.titleSmall, fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                textAlign = TextAlign.Center)
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup()) {
        if (maxWidth < 270.dp * LocalDensity.current.fontScale) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Choice(true, Modifier.fillMaxWidth())
                Choice(false, Modifier.fillMaxWidth())
            }
        } else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Choice(true, Modifier.weight(1f))
            Choice(false, Modifier.weight(1f))
        }
    }
}

@Composable
internal fun AccountEntryOption(
    title: Int, icon: Int, onClick: () -> Unit, detail: Int? = null, primary: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
        color = if (primary) scheme.primaryContainer else scheme.surfaceContainer,
        contentColor = if (primary) scheme.onPrimaryContainer else scheme.onSurface) {
        Row(Modifier.heightIn(min = 62.dp).padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(icon), null, Modifier.size(24.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(stringResource(title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (detail != null) Text(stringResource(detail), style = MaterialTheme.typography.bodyMedium,
                    color = if (primary) scheme.onPrimaryContainer else scheme.onSurfaceVariant)
            }
        }
    }
}
