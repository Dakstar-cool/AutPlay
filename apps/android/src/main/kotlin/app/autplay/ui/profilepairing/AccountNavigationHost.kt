package app.autplay.ui.profilepairing

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.application.accountrecovery.AccountRecoveryRecipientState
import app.autplay.application.profilepairing.PairingState
import app.autplay.domain.DeviceId
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayIconButton
import app.autplay.ui.AutPlayPlatformIcon
import app.autplay.ui.AutPlayTokens
import app.autplay.ui.PreferenceSurface
import app.autplay.ui.UiDestination
import app.autplay.ui.settings.settingsPageMotion

internal enum class AccountPage {
    Home, Account, Connect, Methods, Server, Devices, Device, Access, Join, Invite, Owner, RecoveryCode, CancellationCode,
}

internal val LocalAccountNavigationHost = staticCompositionLocalOf<AccountNavigationHost?> { null }

/** Preserve scroll offsets on Back without retaining forms, passwords or invitation data. */
internal class AccountNavigationHost {
    private class Entry(val page: AccountPage, val title: String, val device: DeviceId?) {
        val scroll = ScrollState(0)
    }
    private var homeScroll by mutableStateOf(ScrollState(0))
    private var stack by mutableStateOf(emptyList<Entry>())
    val page get() = stack.lastOrNull()?.page ?: AccountPage.Home
    val scroll get() = stack.lastOrNull()?.scroll ?: homeScroll
    val title get() = stack.lastOrNull()?.title
    val device get() = stack.lastOrNull()?.device
    val onBack: (() -> Unit)? get() = if (stack.isEmpty()) null else ::back
    var direction by mutableIntStateOf(0)
        private set
    var busy = false

    fun open(target: AccountPage, label: String, device: DeviceId? = null) {
        if (page == target) return
        direction = 1
        stack = stack + Entry(target, label, device)
    }

    fun back() {
        if (busy || stack.isEmpty()) return
        direction = -1
        stack = stack.dropLast(1)
    }

    fun reset() {
        busy = false
        direction = 0
        stack = emptyList()
        homeScroll = ScrollState(0)
    }
}

@Composable
internal fun AccountPages(state: ProfilePairingUiState, modifier: Modifier, content: @Composable (AccountPage) -> Unit) {
    val external = LocalAccountNavigationHost.current
    val pages = external ?: remember { AccountNavigationHost() }
    val page = pages.page
    val connected = state.pairing is PairingState.Connected
    val invalid = when (page) {
        AccountPage.Devices -> !connected
        AccountPage.Access -> !connected || state.portableAccount?.let { it.status.publicId == null } == true
        AccountPage.Device -> !connected || state.devices.none { it.deviceId == pages.device }
        AccountPage.Account -> state.portableAccount == null
        AccountPage.Connect -> connected
        AccountPage.Methods -> state.pairing !is PairingState.AwaitingTrust || !state.trustConfirmed
        AccountPage.Server -> !connected || state.portableAccount?.bound != true || state.portableAccount.status.publicId == null
        AccountPage.Join -> state.pairing != PairingState.NotConnected || state.publicAccountRegistration == null
        AccountPage.Invite -> state.invitationManagement?.canCreate != true
        AccountPage.Owner -> state.ownerProvisioning?.available != true
        AccountPage.RecoveryCode, AccountPage.CancellationCode -> {
            val recovery = if (page == AccountPage.CancellationCode) state.accountDeletion?.cancellation else state.accountRecovery
            recovery?.canRecover != true || recovery.recipient != AccountRecoveryRecipientState.Idle
        }
        AccountPage.Home -> false
    } || state.portableAccount?.status?.pendingEnrollment == true && page != AccountPage.Home
    SideEffect {
        pages.busy = state.portableAccount?.status?.busy == true &&
            (page == AccountPage.Account || page == AccountPage.Connect)
        if (invalid) pages.reset()
    }
    val binding = (state.pairing as? PairingState.Connected)?.snapshot?.bindingCommitId
    DisposableEffect(pages, binding, state.portableAccount?.bound) { onDispose { pages.reset() } }
    BackHandler(enabled = pages.onBack != null) { pages.back() }
    CompositionLocalProvider(LocalAccountNavigationHost provides pages) {
        // Dispose the outgoing form immediately. Never keep two active password fields or QR codes.
        key(page, pages.device) {
            val direction = pages.direction
            val motion = if (direction == 0) Modifier else Modifier.settingsPageMotion(UiDestination.SettingsAccount, direction)
            Column(modifier.fillMaxWidth().then(motion), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (external == null && page != AccountPage.Home) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AutPlayIconButton(AutPlayIcon.Back, R.string.action_back, pages::back,
                            Modifier.testTag("account-page-back"))
                        Text(pages.title.orEmpty(), style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.semantics { heading() })
                    }
                }
                if (!invalid) content(page)
            }
        }
    }
}

@Composable
internal fun AccountSection(
    page: AccountPage,
    title: String,
    icon: AutPlayIcon,
    modifier: Modifier = Modifier,
    summary: String? = null,
    inline: Boolean = false,
    content: @Composable () -> Unit,
) {
    val pages = LocalAccountNavigationHost.current
    val home = pages == null || pages.page == AccountPage.Home
    val link = home && !inline && pages != null
    PreferenceSurface(modifier) {
        Column {
            if (home) {
                val click = if (link) Modifier.clickable(role = Role.Button) { pages.open(page, title) } else Modifier
                Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).then(click).padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AutPlayPlatformIcon(icon, null, Modifier.size(24.dp), MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(title, style = MaterialTheme.typography.titleMedium,
                            modifier = if (link) Modifier else Modifier.semantics { heading() })
                        summary?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = AutPlayTokens.colors.mutedText) }
                    }
                }
            }
            if (!link) Column(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = if (home) 0.dp else 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) { content() }
        }
    }
}
