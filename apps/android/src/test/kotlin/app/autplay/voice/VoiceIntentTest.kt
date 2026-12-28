package app.autplay.voice

import app.autplay.application.voice.*
import app.autplay.application.voice.VoiceIntent.*
import app.autplay.playback.PlaybackCommand
import app.autplay.playback.playbackCommand
import org.junit.Assert.*
import org.junit.Test

class VoiceIntentTest {
    @Test fun wholePhraseOnly() {
        val expected = mapOf(
            "Пауза!" to PlaybackCommand.Pause, "поставь на паузу" to PlaybackCommand.Pause,
            "Продолжить" to PlaybackCommand.Resume, "продолжи" to PlaybackCommand.Resume,
            "следующий трек" to PlaybackCommand.Next, "Поставь следующий трек" to PlaybackCommand.Next,
            "предыдущий" to PlaybackCommand.Previous, "повтори один раз" to PlaybackCommand.SetRepeatMode("ONCE"),
            "выключи повтор" to PlaybackCommand.SetRepeatMode("OFF"),
            "повторяй трек" to PlaybackCommand.SetRepeatMode("ONE"),
            "перемешай очередь" to PlaybackCommand.SetShuffleEnabled(true),
            "выключи перемешивание" to PlaybackCommand.SetShuffleEnabled(false),
        )
        for ((text, command) in expected) assertEquals(text, command, (VoiceParser.parse(text) as Transport).playbackCommand())
        for (text in listOf("", "не надо", "нет пауза", "не ставь на паузу", "пауза и громче",
            "пауза затем продолжить", "не включи альбом", "включи песню и поставь на паузу",
            "какая погода", "громче на 0 процентов", "тише на 21 процент", "громче на пять децибел",
            "установи громкость на 101%", "громкость 20 минут", "пятнадцать", "пауза пауза",
            "вернее звук", "повторе один раз", "выключи тише", "да", "включи плейлист",
            "включи киш и мне нравится этот трек", "включи песню [unk]", "включи альбом -")) {
            assertNull(text, VoiceParser.parse(text))
        }
    }

    @Test fun levelsAndMute() {
        val current = PlayerVolume(60)
        fun change(text: String, start: PlayerVolume = current) = start.target(VoiceParser.parse(text) as Volume)
        assertEquals(50, change("тише").percent)
        assertEquals(61, change("громче на один процент").percent)
        assertEquals(40, change("тише на двадцать процентов").percent)
        assertEquals(50, change("установи громкость на пятьдесят процентов").percent)
        assertEquals(15, change("громкость пятнадцать процентов").percent)
        assertEquals(15, change("громкость 15%").percent)
        assertEquals(current, change("какая громкость?"))
        assertEquals(0, change("тише", PlayerVolume(2)).percent)
        assertEquals(0f, change("выключи звук").gain(true), .00001f)
        assertEquals(.15f, current.gain(true), .00001f)
        val max = PlayerVolume(95)
        assertTrue(max.needsConfirmation(change("громче", max)))
        assertTrue(current.needsConfirmation(change("максимальная громкость")))
        assertEquals(60, PlayerVolume().percent)
        assertFalse(PlayerVolume(100).needsConfirmation(change("максимальная громкость")))
        assertTrue(PlayerVolume(100, true).needsConfirmation(change("верни звук", PlayerVolume(100, true))))
        assertEquals(PlayerVolume(0), change("верни звук", PlayerVolume(0, true)))
        assertEquals(PlayerVolume(65, true), change("громче", PlayerVolume(55, true)))
    }

    @Test fun libraryAndTaste() {
        val table = mapOf(
            "Включи Короля и Шута" to Find(Kind.Any, "короля и шута"),
            "Включи КиШ" to Find(Kind.Any, "киш"),
            "Включи любимые песни Короля и Шута" to Find(Kind.Favorites, "короля и шута"),
            "Включи мои любимые треки" to Find(Kind.Favorites, ""),
            "Включи альбом Рок" to Find(Kind.Album, "рок"),
            "Включи песню Лесник" to Find(Kind.Track, "лесник"),
            "Включи плейлист Фон" to Find(Kind.Playlist, "фон"),
            "Поставь следующим Лесник" to Find(Kind.Any, "лесник", true),
            "Добавь этот трек в очередь" to Action.AppendCurrent,
            "Убери следующий трек" to Action.RemoveNext,
            "Очисти оставшуюся очередь" to Action.Clear,
            "Добавь в избранное" to Action.Like,
            "Убери из избранного" to Action.Unlike,
            "Мне нравится этот трек" to Action.Like,
            "Мне не нравится этот трек" to Action.Dislike,
            "Включи мою волну" to Action.StartWave,
            "Поставь что-нибудь похожее" to Action.Similar,
            "Больше не включай этого исполнителя" to Action.Exclude,
        )
        table.forEach { (text, intent) -> assertEquals(text, intent, VoiceParser.parse(text)) }
    }

    @Test fun vadBoundsAndTruncation() {
        val silence = ShortArray(320)
        val voice = ShortArray(320) { 900 }
        val empty = SpeechWindow()
        repeat(149) { assertEquals(SpeechWindow.State.Listening, empty.accept(silence)) }
        assertEquals(SpeechWindow.State.Silence, empty.accept(silence))
        val window = SpeechWindow()
        repeat(10) { window.accept(voice) }
        repeat(159) { assertEquals(SpeechWindow.State.Listening, window.accept(silence)) }
        assertEquals(SpeechWindow.State.Complete, window.accept(silence))
        val cut = SpeechWindow()
        repeat(499) { assertEquals(SpeechWindow.State.Listening, cut.accept(voice)) }
        assertEquals(SpeechWindow.State.Truncated, cut.accept(voice))
    }
}
