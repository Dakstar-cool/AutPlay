package app.autplay.voice

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Real APK, JNI, model and decoder. Abort before starting the microphone. */
@RunWith(AndroidJUnit4::class)
class VoiceModelTest {
    private class StopBeforeRecording : Exception()

    @Test fun loadBundledModelCancelAndReloadFromPrivateStorage() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var opened = 0
        repeat(2) {
            try {
                OfflineSpeech.recognize(context, authorize = { error("Unexpected recording") }, beforeCapture = {
                    opened++
                    throw StopBeforeRecording()
                }, listening = { error("Unexpected recording") }, processing = { error("Unexpected audio") })
                error("Unexpected result")
            } catch (_: StopBeforeRecording) {
                // Both first extraction and loading a verified installation must get this far.
            } finally {
                OfflineSpeech.release()
            }
        }
        assertEquals(2, opened)
    }
}
