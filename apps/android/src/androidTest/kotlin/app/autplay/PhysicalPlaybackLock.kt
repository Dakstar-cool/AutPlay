package app.autplay

import android.app.KeyguardManager
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry

/** Runs only for an explicitly selected test on the dedicated release-check installation. */
internal fun physicalPlaybackProbeEnabled(): Boolean {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    return instrumentation.targetContext.packageName == "app.autplay.qa.releasecheck" &&
        InstrumentationRegistry.getArguments().getString("physicalPlaybackReturn") == "true"
}

internal fun physicalPlaybackLockCycle(whileLocked: () -> Unit = {}): Long {
    check(physicalPlaybackProbeEnabled())
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext
    val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    fun keyEvent(key: String) {
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("input keyevent $key")
        ).use { it.readBytes() }
    }
    fun awaitState(label: String, timeoutMs: Long, ready: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeoutMs
        while (!ready()) {
            check(SystemClock.elapsedRealtime() < until) { label }
            SystemClock.sleep(100)
        }
    }

    check(power.isInteractive && !keyguard.isKeyguardLocked) { "Unlock the QA phone before starting the probe." }
    try {
        keyEvent("KEYCODE_SLEEP")
        awaitState("Phone did not sleep and show its lock screen.", 30_000) {
            !power.isInteractive && keyguard.isKeyguardLocked
        }
        Log.i("AutPlayLockProbe", "Physical lock observed")
        whileLocked()
    } finally {
        keyEvent("KEYCODE_WAKEUP")
    }
    Log.i("AutPlayLockProbe", "Wake sent; unlock the phone normally if prompted")
    var lastWakeAt = SystemClock.elapsedRealtime()
    awaitState("Physical unlock did not complete in five minutes.", 300_000) {
        val now = SystemClock.elapsedRealtime()
        if (!power.isInteractive && now - lastWakeAt >= 30_000) {
            keyEvent("KEYCODE_WAKEUP")
            lastWakeAt = now
        }
        power.isInteractive && !keyguard.isKeyguardLocked
    }
    val unlockedAt = SystemClock.elapsedRealtime()
    Log.i("AutPlayLockProbe", "Physical unlock observed")
    return unlockedAt
}

internal fun recordPhysicalControlsReady(source: String, unlockedAt: Long) {
    val delayMs = SystemClock.elapsedRealtime() - unlockedAt
    Log.i("AutPlayLockProbe", "$source controls ready after unlock in ${delayMs}ms")
}
