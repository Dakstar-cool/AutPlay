package app.autplay.ui.settings

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.ProfilePhotoStore
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayPlatformIcon
import app.autplay.ui.AutPlayDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SettingsProfileAvatar(settings: NonSecretSettings, modifier: Modifier = Modifier) {
    val store = rememberProfilePhotoStore(settings)
    key(store) {
        var bitmap by remember { mutableStateOf<Bitmap?>(null) }
        var loaded by remember { mutableStateOf(false) }
        var saving by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        LaunchedEffect(store) {
            bitmap = store.read()
            loaded = true
        }
        val picker = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
            if (uri != null && !saving) {
                saving = true
                failed = false
                scope.launch {
                    try {
                        bitmap = store.save(uri)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        failed = true
                    } finally {
                        saving = false
                    }
                }
            }
        }
        var menuOpen by remember { mutableStateOf(false) }
        val label = stringResource(R.string.settings_avatar_actions)
        Box(modifier.size(56.dp).testTag("settings-avatar-actions")
            .clickable(enabled = loaded && !saving, role = Role.Button) { menuOpen = true }
            .semantics { contentDescription = label }) {
            ProfileAvatar(bitmap, Modifier.fillMaxSize().testTag("settings-profile-avatar"))
            Surface(
                modifier = Modifier.align(Alignment.BottomEnd).size(22.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary,
            ) {
                AutPlayPlatformIcon(AutPlayIcon.Edit, null, Modifier.padding(4.dp))
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.settings_avatar_choose)) }, onClick = {
                    menuOpen = false
                    picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                })
                if (bitmap != null) DropdownMenuItem(
                    text = { Text(stringResource(R.string.settings_avatar_remove)) },
                    onClick = {
                        menuOpen = false
                        saving = true
                        scope.launch {
                            try {
                                store.remove()
                                bitmap = store.read()
                                failed = bitmap != null
                            } finally {
                                saving = false
                            }
                        }
                    },
                )
            }
        }
        if (failed) AutPlayDialog(
            onDismissRequest = { failed = false },
            title = { Text(stringResource(R.string.settings_avatar_error)) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { failed = false }) {
                    Text(stringResource(R.string.music_close))
                }
            },
        )
    }
}

@Composable
internal fun RoomProfileAvatar(settings: NonSecretSettings, modifier: Modifier) {
    val store = rememberProfilePhotoStore(settings)
    val bitmap by key(store) { produceState<Bitmap?>(initialValue = null) { value = store.read() } }
    ProfileAvatar(bitmap, modifier)
}

@Composable
internal fun ProfileAvatar(bitmap: Bitmap?, modifier: Modifier) {
    Surface(modifier, shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
        Box(contentAlignment = Alignment.Center) {
            if (bitmap == null) AutPlayPlatformIcon(AutPlayIcon.Profile, null, Modifier.fillMaxSize(.56f),
                tint = MaterialTheme.colorScheme.onPrimaryContainer)
            else Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

@Composable
internal fun rememberProfilePhotoStore(settings: NonSecretSettings): ProfilePhotoStore {
    val context = LocalContext.current.applicationContext
    return remember(context, settings.portableAccountId, settings.activeUserId, settings.activeServerProfileId,
        settings.accountSignedOut) { ProfilePhotoStore(context, settings) }
}
