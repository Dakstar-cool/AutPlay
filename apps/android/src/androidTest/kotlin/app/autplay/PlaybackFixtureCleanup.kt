package app.autplay

import android.app.ActivityManager
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.playback.AutPlayPlaybackService
import app.autplay.playback.PlaybackRuntimeState
import app.autplay.playback.PlaybackShutdownPersistence
import app.autplay.playback.PlaybackUiState
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

/** An idle Media3 service may still own the previous Activity's Room database. */
internal suspend fun stopPlaybackService() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext
    instrumentation.runOnMainSync { context.stopService(Intent(context, AutPlayPlaybackService::class.java)) }
    val manager = context.getSystemService(ActivityManager::class.java)
    withTimeout(10_000) {
        @Suppress("DEPRECATION")
        while (manager.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == AutPlayPlaybackService::class.java.name
        }) delay(25)
    }
    instrumentation.waitForIdleSync()
    PlaybackShutdownPersistence.awaitPending()
    PlaybackRuntimeState.publish(PlaybackUiState())
}
