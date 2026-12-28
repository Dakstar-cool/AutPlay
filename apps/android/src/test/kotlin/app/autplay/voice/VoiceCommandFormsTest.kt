package app.autplay.voice

import app.autplay.application.voice.PlayerVolume
import app.autplay.application.voice.needsConfirmation
import app.autplay.application.voice.target
import app.autplay.application.voice.VoiceIntent
import app.autplay.application.voice.VoiceIntent.*
import app.autplay.application.voice.VoiceParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceCommandFormsTest {
    private fun expect(intent: VoiceIntent, vararg phrases: String) {
        for (phrase in phrases) assertEquals(phrase, intent, VoiceParser.parse(phrase))
    }

    @Test fun verbFormsAndCaseErrorsKeepTheSameTransportCommand() {
        expect(Transport.Pause, "Пауза", "Паузу", "На паузу", "Поставь на пауза",
            "Поставить на паузу", "Поставьте музыку на паузу", "Ставь на паузу")
        expect(Transport.Resume, "Продолжи", "Продолжайте", "Продолжить воспроизведение",
            "Продолжай воспроизведение", "Продолжите воспроизведения", "ПРОДОЛЖИ   МУЗЫКУ!",
            "Продолжить играть", "Продолжай воспроизведенье")
        expect(Transport.Next, "Следующая песня", "Включи следующую песню", "Поставьте следующий трек")
        expect(Transport.Previous, "Предыдущую песню", "Поставить предыдущий трек")
        expect(Transport.RepeatOnce, "Повторить один раз")
        expect(Transport.RepeatOne, "Повторяйте трек")
        expect(Transport.RepeatOff, "Выключить повтор")
        expect(Transport.Shuffle, "Перемешайте очередь")
        expect(Transport.Ordered, "Выключите перемешивание")
    }

    @Test fun favoritesKeepTheirArtistAndDoNotFallBackToAnUnfilteredSearch() {
        val band = Find(Kind.Favorites, "короля и шута")
        expect(band, "Включи любимые песни Короля и Шута", "Включи любимых песен Короля и Шута",
            "Включить любимую песню Короля и Шута", "Включите мои любимые треки Короля и Шута",
            "Включи любимые песню Короля и Шута", "Включи моих любимых треков Короля и Шута")
        expect(Find(Kind.Favorites, "киш"), "Включи любимые песни КиШ", "Включите любимых треков КиШ")
        expect(Find(Kind.Favorites, ""), "Включить мои любимые песни", "Включи моих любимых треков",
            "Включи моё избранное", "Запустите избранное")
        expect(Find(Kind.Playlist, "избранное"), "Включи плейлист Избранное")
        expect(Find(Kind.Track, "любимая"), "Включи песню Любимая")
        expect(Find(Kind.Track, "моя волна"), "Включить песня Моя волна")
        expect(Find(Kind.Track, "любимые песни"), "Включи трек Любимые песни")
        expect(Find(Kind.Album, "песни короля и шута"), "Включи альбом Песни Короля и Шута")
        expect(Find(Kind.Playlist, "дорога"), "Включить плейлиста Дорога")
        expect(Find(Kind.Artist, "король и шут"), "Включите исполнителя Король и Шут")
        expect(Find(Kind.Any, "короля и шута"), "Включите Короля и Шута")
        expect(Find(Kind.Track, "север", next = true), "Поставьте следующей песню Север")
        expect(Action.StartWave, "Включить мою волну", "Включи моя волна")
    }

    @Test fun volumeAndQueueArgumentsAreStillMandatory() {
        expect(Volume.Level(50), "Установить громкость на пятьдесят процентов")
        expect(Volume.Step(false, 10), "Сделайте тише на десять процентов")
        expect(Volume.Mute(true), "Выключите звук")
        expect(Volume.Mute(false), "Вернуть звук")
        expect(Action.Like, "Добавить в избранное")
        expect(Action.Unlike, "Уберите из избранного")
        expect(Action.AppendCurrent, "Добавьте этот трек в очередь")
        expect(Action.RemoveNext, "Убрать следующий трек")
        expect(Action.Clear, "Очистите оставшуюся очередь")
        expect(Action.Similar, "Поставить что-нибудь похожее")
    }

    @Test fun noActionOnConversationFragmentsQuestionsAndMissingSlots() {
        for (phrase in listOf(
            "пау", "пауза в разговоре", "сейчас пауза", "паузами", "поставили на паузу",
            "мы поставим на паузу", "продолжение следует", "продолжил воспроизведение",
            "я продолжаю воспроизведение", "продолжим завтра", "продолжать ли воспроизведение",
            "продолжай рассказывать", "продолжи мой рассказ", "продолжай [unk]", "продолжи не надо",
            "включили любимые песни", "включать музыку не будем", "включить ли музыку",
            "не продолжайте воспроизведение", "не ставьте на паузу", "не включайте любимые треки",
            "не надо включать", "отмени паузу", "никогда не включи волну", "включи песню не надо",
            "включи песню север и", "включи песню и", "включить альбома", "включите плейлист",
            "включи любимые", "включите моих любимых", "включи любимую песню",
            "поставьте следующим любимые песни Короля и Шута", "поставить следующим",
            "поставь следующей песню", "убрать трек", "очистить очередь", "добавьте",
            "тише или громче", "сделайте тише на 21 процент", "установить громкость на сто один процент",
            "включи песню север или продолжайте", "включи песню дорога и мне не нравится этот трек",
            "включи любимые песни КиШ и поставьте на паузу", "включить песню Север затем выключить звук",
            "включи трек Дорога и включите альбом Утро", "включи песню Север и продолжай",
            "включи трек Дорога и следующую песню", "включи песню Север и на паузу",
            "включи песню Дорога и мне нравится этот трек", "включи песню Дорога и какая громкость",
        )) assertNull(phrase, VoiceParser.parse(phrase))
    }


    @Test fun absoluteVolumeWithOrWithoutUnitsAndRelativeStepsStayDistinct() {
        for (value in 0..100) {
            for (pattern in listOf("громкость $value", "громкость на $value", "звук $value%",
                "установите громкость до $value процентов", "поставь громкость $value из 100")) {
                expect(Volume.Level(value), pattern)
            }
        }
        expect(Volume.Level(50), "Громкость половина", "Громкость на половину", "Сделай звук наполовину",
            "Половина громкости", "На полгромкости", "Громкость 1/2", "Громкость пятьдесят",
            "Выставь громкость на пятьдесят", "Громкость пятьдесят из ста", "Звук на 50 процентов")
        expect(Volume.Level(15), "Громкость пятнадцать")
        expect(Volume.Level(0), "Установи громкость до нуля", "Звук на минимум", "Громкость ноль")
        expect(Volume.Level(25), "Четверть громкости", "Громкость на четверть")
        expect(Volume.Level(75), "Поставь громкость на три четверти", "Громкость 3/4")
        expect(Volume.Level(99), "громкость девяносто девять")
        val starting = PlayerVolume(60)
        for (phrase in listOf("на всю громкость", "сделай на полную громкость",
            "звук на максимум", "громкость сто", "громкость 100%")) {
            val command = VoiceParser.parse(phrase) as Volume
            assertEquals(Volume.Level(100), command)
            assertEquals(true, starting.needsConfirmation(starting.target(command)))
        }
        expect(Volume.Step(true), "погромче", "сделай чуть громче", "прибавь звук", "повысь громкость")
        expect(Volume.Step(false), "потише", "убавь звук", "немного потише", "снизить громкость")
        expect(Volume.Step(true, 10), "сделай громче на десять", "прибавь на 10", "увеличь громкость на 10%",
            "добавь громкости на десять процентов")
        expect(Volume.Step(false, 5), "потише на пять", "убавьте звук на 5 процентов", "уменьшить громкость на 5")
        expect(Volume.Mute(true), "отключить звук", "уберите звук", "сделай без звука")
        expect(Volume.Mute(false), "Включить звук", "верните звук обратно")
        expect(Volume.Read, "какой уровень громкости?", "какая сейчас громкость", "скажи громкость")
    }

    @Test fun rejectAmbiguousAmountsAndNonMusicRequests() {
        for (phrase in listOf("пятьдесят", "пятьдесят процентов", "половина", "сделать 50%", "поставь на 50",
            "увеличить на 10", "повысь", "снизить", "звук на 101", "громкость -1", "громкость 1.5",
            "громкость пять десятков", "громкость 100 из 100 из ста", "громкость в два раза",
            "громкость на половину процента", "громкость 50 60", "громкость половина или максимум",
            "прибавь на ноль", "прибавить звук на 50", "погромче 21", "сделай тише на половину",
            "звук 100 и тише", "громкость на 50 минут", "звук на 10 децибел", "включи свет",
            "включи песню Дорога и трек назад", "включи КиШ и звук на максимум",
            "включи трек Север и пятьдесят процентов громкости", "Продолжить воспроизведение?",
            "Включить любимые песни?", "Не добавь в избранное", "Не убирай лайк", "мне не нравится фильм",
            "мне нравится этот трек и следующий", "не надо исключать этого исполнителя",
            "больше не включай этого исполнителя и убери лайк", "исключи исполнителя", "исключи других",
            "включить любимые песни группы", "включи любимые песни и выключи повтор")) {
            assertNull(phrase, VoiceParser.parse(phrase))
        }
    }

    @Test fun colloquialPhrasesAcrossThePlayerAndPersonalLibrary() {
        expect(Transport.Pause, "приостановить воспроизведение", "включи паузу", "поставь трек на паузу",
            "поставьте на паузу музыку")
        expect(Transport.Resume, "Сними с паузы", "играй дальше", "возобновить проигрывание",
            "пожалуйста продолжи воспроизведение музыки", "возобновить воспроизведение трека", "продолжи с паузы")
        expect(Transport.Next, "переключить на следующий трек", "пропустите эту песню", "трек вперёд")
        expect(Transport.Previous, "перейди на предыдущую композицию", "трек назад")
        expect(Transport.RepeatOne, "поставь на повтор", "включи повтор трека")
        expect(Transport.RepeatOnce, "повторите ещё раз")
        expect(Transport.RepeatOff, "отключите повтор", "убери повтор")
        expect(Transport.Shuffle, "включи случайный порядок", "перемешать песни")
        expect(Transport.Ordered, "играй по порядку", "отключи перемешивание")
        expect(Find(Kind.Track, "север"), "поставь песню Север", "воспроизведи композицию Север")
        expect(Find(Kind.Album, "утро"), "запусти альбом Утро")
        expect(Find(Kind.Playlist, "дорога"), "поставить плейлист Дорога")
        expect(Find(Kind.Favorites, "король и шут"), "включи любимые песни группы Король и Шут")
        expect(Find(Kind.Favorites, "киш"), "включить мои любимые композиции исполнителя КиШ")
        expect(Find(Kind.Track, "север", next = true), "добавить следующим трек Север")
        expect(Action.Like, "мне нравится эта песня", "поставьте лайк", "добавь этот трек в избранное")
        expect(Action.Unlike, "снять лайк", "удалите из избранного")
        expect(Action.Dislike, "мне не нравится эта песня", "поставь дизлайк")
        expect(Action.AppendCurrent, "добавить этот трек в конец очереди", "добавьте эту песню в очередь")
        expect(Action.RemoveNext, "удали следующую песню из очереди")
        expect(Action.Clear, "очистить остаток очереди")
        expect(Action.StartWave, "запусти мою волну", "включи волну")
        expect(Action.Similar, "подбери похожий трек", "включи что-то похожее")
        expect(Action.Exclude, "больше не включайте этого артиста", "исключить эту группу из рекомендаций")
    }

    @Test fun rejectNegationAndMultipleCommandsIncludingInsideSearch() {
        val commands = listOf("пауза", "поставить на паузу", "продолжайте", "продолжи воспроизведения",
            "трек назад", "звук на максимум", "пятьдесят процентов громкости", "громкость 50", "погромче",
            "следующую песню", "выключите звук", "вернуть звук", "сделайте громче",
            "перемешайте очередь", "очистить оставшуюся очередь", "уберите следующий трек",
            "добавьте этот трек в очередь", "включите альбом утро", "включить мою волну",
            "включи песню север", "включить любимые песни КиШ", "включи мои любимые песни",
            "звук на четверть", "поставьте следующим трек Дорога")
        for (command in commands) {
            for (prefix in listOf("не", "нет", "не надо", "нельзя", "отмена", "я сказал", "как")) {
                assertNull("$prefix $command", VoiceParser.parse("$prefix $command"))
            }
            for (other in commands) for (join in listOf(" и ", " или ", " затем ", " ")) {
                val pair = command + join + other
                assertNull(pair, VoiceParser.parse(pair))
            }
        }
    }
}
