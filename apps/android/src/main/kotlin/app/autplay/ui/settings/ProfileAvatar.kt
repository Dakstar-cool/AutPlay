package app.autplay.ui.settings

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.unit.dp
import app.autplay.R
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.ProfilePhotoStore
import app.autplay.ui.AutPlayIcon
import app.autplay.ui.AutPlayPlatformIcon
import app.autplay.ui.TrackActionsMenu
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SettingsProfileAvatar(settings: NonSecretSettings) {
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
        Box(Modifier.size(112.dp), contentAlignment = Alignment.Center) {
            ProfileAvatar(bitmap, Modifier.size(88.dp).testTag("settings-profile-avatar"))
            if (loaded && !saving) {
                Box(Modifier.align(Alignment.BottomEnd)) {
                    TrackActionsMenu(Modifier.testTag("settings-avatar-actions"), R.string.settings_avatar_actions) { dismiss ->
                        DropdownMenuItem(text = { Text(stringResource(R.string.settings_avatar_choose)) }, onClick = {
                            dismiss()
                            picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                        })
                        if (bitmap != null) DropdownMenuItem(
                            text = { Text(stringResource(R.string.settings_avatar_remove)) },
                            onClick = {
                                dismiss()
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
            }
        }
        if (failed) Text(stringResource(R.string.settings_avatar_error), color = MaterialTheme.colorScheme.error)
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
