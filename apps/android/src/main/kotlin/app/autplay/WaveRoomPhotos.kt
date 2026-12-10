package app.autplay

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.autplay.application.wave.WaveCoordinator
import app.autplay.application.wave.WaveProfilePhotosUnavailableException
import app.autplay.application.wave.WaveRoomProfilePhotos
import app.autplay.application.wave.WaveUiState
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.ProfilePhotoStore
import app.autplay.domain.wave.WaveRuntimeState
import app.autplay.ui.settings.ProfileAvatar
import app.autplay.ui.settings.rememberProfilePhotoStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class WaveRoomPhotosState(
    private val fetch: suspend (String?) -> WaveRoomProfilePhotos?,
    private val publish: suspend (ByteArray?) -> Unit,
    val deviceId: String,
) {
    var roster by mutableStateOf<WaveRoomProfilePhotos?>(null)
        private set
    var thumbnail by mutableStateOf<ByteArray?>(null)
        private set
    var failed by mutableStateOf(false)
        private set
    var updating by mutableStateOf(false)
        private set
    private val lock = Mutex()

    suspend fun refresh(store: ProfilePhotoStore, reloadPhoto: Boolean): Boolean = lock.withLock {
        try {
            if (reloadPhoto) thumbnail = store.roomThumbnail()
            val latest = fetch(roster?.revision) ?: roster
            val shared = latest?.photos?.find { it.deviceId == deviceId }
            if (shared != null && !shared.jpeg.contentEquals(thumbnail)) {
                publish(thumbnail)
                roster = fetch(null)
            } else {
                roster = latest
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: WaveProfilePhotosUnavailableException) {
            roster = null
            true
        } catch (_: Exception) {
            roster = null
            false
        }
    }

    suspend fun share(show: Boolean) = lock.withLock {
        if (roster == null || (show && thumbnail == null)) return@withLock
        updating = true
        failed = false
        try {
            publish(if (show) thumbnail else null)
            roster = fetch(null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: WaveProfilePhotosUnavailableException) {
            roster = null
        } catch (_: Exception) {
            failed = true
        } finally {
            updating = false
        }
    }
}

@Composable
internal fun rememberWaveRoomPhotos(
    coordinator: WaveCoordinator?, room: WaveUiState, settings: NonSecretSettings, visible: Boolean,
): WaveRoomPhotosState? {
    val roomId = room.roomId ?: return null
    val deviceId = settings.deviceId?.value ?: return null
    if (coordinator == null || settings.accountSignedOut || settings.activeUserId == null ||
        room.state in setOf(WaveRuntimeState.REJOINING, WaveRuntimeState.CLOSED, WaveRuntimeState.DEGRADED)) return null
    val store = rememberProfilePhotoStore(settings)
    val state = remember(coordinator, roomId, deviceId, store) {
        WaveRoomPhotosState(
            fetch = { revision -> coordinator.roomProfilePhotos(roomId, revision) },
            publish = { jpeg -> coordinator.setRoomProfilePhoto(roomId, jpeg) },
            deviceId = deviceId,
        )
    }
    val version by ProfilePhotoStore.changes.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(state, version, visible, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var reload = true
            do {
                val ok = state.refresh(store, reload)
                reload = !ok
                if (ok && !visible) break
                delay(8_000)
            } while (true)
        }
    }
    return state
}

@Composable
internal fun WaveRoomPhotoPanel(state: WaveRoomPhotosState) {
    val photos = state.roster?.photos ?: return
    val sharing = photos.any { it.deviceId == state.deviceId }
    val scope = rememberCoroutineScope()
    if (photos.isNotEmpty()) Text(stringResource(R.string.wave_photo_members), style = MaterialTheme.typography.titleMedium)
    photos.forEach { photo ->
        key(photo.deviceId, photo.jpeg) {
            val bitmap by produceState<Bitmap?>(null) {
                value = withContext(Dispatchers.Default) {
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(photo.jpeg, 0, photo.jpeg.size, options)
                    if (options.outWidth in 1..192 && options.outHeight in 1..192 && options.outMimeType == "image/jpeg")
                        BitmapFactory.decodeByteArray(photo.jpeg, 0, photo.jpeg.size) else null
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                ProfileAvatar(bitmap, Modifier.size(40.dp))
                Text(photo.name, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
    if (sharing || state.thumbnail != null) TextButton(
        enabled = !state.updating,
        onClick = { scope.launch { state.share(!sharing) } },
    ) { Text(stringResource(if (sharing) R.string.wave_photo_hide else R.string.wave_photo_share)) }
    if (state.failed) Text(stringResource(R.string.wave_photo_retry), color = MaterialTheme.colorScheme.error)
}
