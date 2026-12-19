package app.autplay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.core.content.ContextCompat
import java.time.LocalTime

/** Keep the visit stable on ordinary ticks. Re-evaluate only on a clock or time-zone change. */
@Composable
internal fun rememberWheelHour(context: Context, visible: Boolean, owner: String): Int = key(visible, owner) {
    // The activity can be destroyed before the producer's cancellation runs.
    // Always use the same application context for the entire registration lifetime.
    val application = context.applicationContext
    produceState(LocalTime.now().hour, application) {
        if (!visible) return@produceState
        val changes = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                value = LocalTime.now().hour
            }
        }
        val filter = IntentFilter(Intent.ACTION_TIMEZONE_CHANGED).apply { addAction(Intent.ACTION_TIME_CHANGED) }
        ContextCompat.registerReceiver(application, changes, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        value = LocalTime.now().hour
        awaitDispose { application.unregisterReceiver(changes) }
    }.value
}
