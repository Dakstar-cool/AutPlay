package app.autplay.voice

import app.autplay.application.voice.*
import app.autplay.application.voice.VoiceIntent.Transport
import app.autplay.application.voice.VoiceIntent.Volume
import org.junit.Assert.*
import org.junit.Test

class VoicePolicyTest {
    @Test fun maximumExpiresAndCannotBeReplayedOrTransferred() {
        fun pending() = MaximumConfirmation("a", 9L, 3, 100L)
        val ok = pending()
        assertTrue(ok.accept("a", 9L, 3, 10099L))
        assertFalse(ok.accept("a", 9L, 3, 10099L))
        assertFalse(pending().accept("a", 9L, 3, 10100L))
        assertFalse(pending().accept("a", 10L, 3, 110L))
        assertFalse(pending().accept("a", 9L, 4, 110L))
        assertFalse(pending().accept("b", 9L, 3, 110L))
        assertEquals(.35f, PlayerVolume(35).gain(false), .00001f)
    }

    @Test fun smallCommandSetAndNegativeControls() {
        val expected = mapOf(
            "пауза" to Transport.Pause,
            "продолжи" to Transport.Resume,
            "следующий трек" to Transport.Next,
            "предыдущий трек" to Transport.Previous,
            "тише" to Volume.Step(false),
            "громче" to Volume.Step(true),
            "выключи звук" to Volume.Mute(true),
            "верни звук" to Volume.Mute(false),
            "установи громкость на пятьдесят процентов" to Volume.Level(50),
            "повтори один раз" to Transport.RepeatOnce,
        )
        expected.forEach { (text, intent) ->
            assertEquals(intent, VoiceParser.parse(text))
            assertNull(VoiceParser.parse("не $text"))
            assertNull(VoiceParser.parse("$text и пауза"))
            assertNull(VoiceParser.parse("пауза затем $text"))
        }
        listOf("", "не ставь на паузу", "сегодня хорошая погода", "вернее звук", "повторе один раз",
            "выключи тише", "не на пауза", "[unk] тише", "не не на трек").forEach {
            assertNull(VoiceParser.parse(it))
        }
    }

    @Test fun allStepsAreClampedAndMaximumIsProtected() {
        for (start in 0..100) for (step in 1..20) for (muted in listOf(false, true)) {
            val volume = PlayerVolume(start, muted, step)
            val higher = volume.target(Volume.Step(true))
            val lower = volume.target(Volume.Step(false))
            assertEquals(minOf(100, start + step), higher.percent)
            assertEquals(maxOf(0, start - step), lower.percent)
            assertEquals(muted, higher.muted)
            assertEquals(muted, lower.muted)
            assertEquals(start < 100 && start + step >= 100, volume.needsConfirmation(higher))
            assertFalse(volume.needsConfirmation(lower))
            assertEquals(muted && start == 100, volume.needsConfirmation(volume.target(Volume.Mute(false))))
            assertEquals(volume.gain(false) * .25f, volume.gain(true), .00001f)
        }
    }

    @Test fun shortBurstAndLongUtteranceCannotCommit() {
        val silent = ShortArray(320)
        val loud = ShortArray(320) { -1300 }
        val noSpeech = SpeechWindow()
        repeat(3) { noSpeech.accept(loud) }
        repeat(146) { noSpeech.accept(silent) }
        assertEquals(SpeechWindow.State.Silence, noSpeech.accept(silent))
        val clipped = SpeechWindow()
        repeat(499) { clipped.accept(loud) }
        assertEquals(SpeechWindow.State.Truncated, clipped.accept(loud))
    }
}
