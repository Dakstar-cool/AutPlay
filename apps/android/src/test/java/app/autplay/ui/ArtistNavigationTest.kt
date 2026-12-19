package app.autplay.ui

import app.autplay.application.artist.ArtistLocalTarget
import app.autplay.application.artist.CommaArtistCredits
import app.autplay.application.artist.displayArtists
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import org.junit.Assert.assertEquals
import org.junit.Test

class ArtistNavigationTest {
    @Test fun legacyListsRespectCompleteNamesAndIndependentEvidence() {
        val artists = listOf("Dimitri Vegas", "Like Mike", "Vini Vici", "Liquid Soul")
        val credit = artists.joinToString(", ")
        assertEquals(artists, displayArtists(credit))
        assertEquals(artists, displayArtists(credit, CommaArtistCredits(artists, emptyList())))
        assertEquals(listOf(credit), displayArtists(credit, CommaArtistCredits(artists + credit, artists)))
        val confirmed = CommaArtistCredits(listOf(credit), listOf(credit))
        assertEquals(listOf("Like Mike, Liquid Soul"), displayArtists("Like Mike, Liquid Soul", confirmed))
        val band = "Earth, Wind & Fire"
        val names = listOf("North", band, "South")
        val evidence = CommaArtistCredits(listOf(band), listOf("North", "South"))
        assertEquals(names, displayArtists(names.joinToString(", "), evidence))
        assertEquals(listOf("North", "South", band), displayArtists("North, South, $band", evidence))
        assertEquals(listOf("North, East, South"), displayArtists("North, East, South", evidence))
        assertEquals(listOf("North, , South"), displayArtists("North, , South", evidence))
        assertEquals(listOf("North", "South", "East"), displayArtists("North, South, East, North",
            CommaArtistCredits(emptyList(), listOf("North", "South", "East"))))
    }

    @Test fun ambiguousCommaPairsRequireCatalogOrRecurringCreditEvidence() {
        val lead = "100 Атмосфер"
        val first = "$lead, enemyofthedream"
        val second = "$lead, Катя Смолина"
        val verifiedBand = "Artist, The Band"
        val evidence = CommaArtistCredits(
            listOf(verifiedBand), listOf(lead, first, second, "Artist", "The Band"),
        )
        assertEquals(listOf(lead, "enemyofthedream"), displayArtists(first, evidence))
        assertEquals(listOf(lead, "Катя Смолина"), displayArtists(second, evidence))
        assertEquals(listOf(verifiedBand), displayArtists(verifiedBand, evidence))
        assertEquals(listOf(lead, verifiedBand), displayArtists("$lead feat. $verifiedBand", evidence))
        assertEquals(listOf(first), displayArtists(first, CommaArtistCredits(emptyList(), listOf(lead, first))))
    }

    @Test fun theLegacyKinoPairDoesNotTurnSlashesIntoGeneralSeparators() {
        assertEquals(listOf("Виктор Цой", "Кино"), displayArtists("Виктор Цой / группа Кино"))
        for (solo in listOf("Виктор Цой", "Кино", "AC/DC", "25/17", "Other/Group")) {
            assertEquals(listOf(solo), displayArtists(solo))
        }
    }

    @Test fun legacyKinoPairAlsoWorksInsideGuestListsWithoutSplittingVerifiedNames() {
        val pair = "Виктор Цой / группа Кино"
        val names = listOf("Север", "Виктор Цой", "Кино", "AC/DC", "Other/Group")
        val evidence = CommaArtistCredits(names, emptyList())
        assertEquals(names.take(3), displayArtists("Север feat. $pair"))
        assertEquals(names, displayArtists("Север (feat. $pair, AC/DC, Other/Group)", evidence))
        assertEquals(names.take(3), displayArtists("Север [FT. $pair, Кино]", evidence))
        val single = CommaArtistCredits(listOf(pair), emptyList())
        assertEquals(listOf("Север", pair), displayArtists("Север feat. $pair", single))
    }

    @Test fun aSemicolonInAVerifiedGuestNameDoesNotCreateAnotherArtist() {
        val band = "Name;Name"
        val evidence = CommaArtistCredits(listOf(band, "Name"), emptyList())
        assertEquals(listOf("Lead", band), displayArtists("Lead (feat. $band)", evidence))
        assertEquals(listOf("Lead", "A", band, "AC/DC"),
            displayArtists("Lead [FT. A, $band, AC/DC]", evidence))
        assertEquals(listOf("Lead", "A", "B", "AC/DC"),
            displayArtists("Lead [FT. A; B]; AC/DC", evidence))
    }

    @Test fun verifiedGuestInsideABareListKeepsItsSemicolon() {
        val members = listOf("Lead", "A", "Name;Name", "AC/DC")
        assertEquals(members, displayArtists("Lead feat. A, Name;Name, AC/DC", CommaArtistCredits(members, emptyList())))
    }

    @Test fun repeatedGuestMarkersInBracketsMatchTheBareList() {
        val members = listOf("Lead", "AC/DC", "B")
        val evidence = CommaArtistCredits(members, emptyList())
        for (credit in listOf("Lead (feat. AC/DC feat. B)", "Lead [FT. AC/DC feat. B]", "Lead feat. AC/DC ft. B")) {
            assertEquals(members, displayArtists(credit))
            assertEquals(members, displayArtists(credit, evidence))
        }
        val single = "AC/DC feat. B"
        val exact = CommaArtistCredits(listOf(single), emptyList())
        assertEquals(listOf("Lead", single), displayArtists("Lead (feat. $single)", exact))
        assertEquals(listOf("Lead", single), displayArtists("Lead feat. $single", exact))
    }

    @Test fun onlySemicolonsInsideVerifiedNamesAreProtected() {
        val names = listOf("A", "B", "Name;Name", "AC/DC")
        val evidence = CommaArtistCredits(names, emptyList())
        assertEquals(names, displayArtists("A; B feat. Name;Name; AC/DC", evidence))
        assertEquals(listOf("Name;Name", "B", "AC/DC"), displayArtists("Name;Name; B feat. AC/DC", evidence))
        assertEquals(listOf("A", "B", "Name;Name", "Unknown, Band"),
            displayArtists("A; B feat. Name;Name; Unknown, Band", evidence))
    }

    @Test fun explicitGuestsKeepTheirNamesAndOrderAcrossBracketStyles() {
        for (marker in listOf("(feat. Мая)", "[FT. Мая]", "(featuring Мая)")) {
            assertEquals(listOf("Север", "Мая"), displayArtists("Север $marker"))
        }
        assertEquals(listOf("Север", "Мая", "AC/DC"), displayArtists("Север (feat. Мая, AC/DC)"))
        assertEquals(listOf("Виктор Цой", "Кино", "Гость"), displayArtists("Виктор Цой/группа Кино feat. Гость"))
        assertEquals(listOf("Группа (Live)"), displayArtists("Группа (Live)"))
        assertEquals(listOf("Группа (feat. Мая]"), displayArtists("Группа (feat. Мая]"))
    }

    @Test fun guestPunctuationStaysInsideItsCredit() {
        assertEquals(listOf("Lead", "A", "B", "AC/DC"), displayArtists("Lead [FT. A; B]; AC/DC"))
        assertEquals(listOf("Lead", "A", "B"), displayArtists("Lead (feat. A) [FT. B]"))
    }

    @Test fun verifiedPunctuationSurvivesInsideLongerGuestLists() {
        val band = "Earth, Wind & Fire"
        val evidence = CommaArtistCredits(listOf(band, "Name;Name"), emptyList())
        assertEquals(listOf("Lead", "A", band, "AC/DC"),
            displayArtists("Lead (feat. A, $band, AC/DC)", evidence))
        assertEquals(listOf("Name;Name"), displayArtists("Name;Name", evidence))
    }

    @Test fun ambiguousGuestNamesRequireEvidenceAndRespectConfirmedBands() {
        val band = "Earth, Wind & Fire"
        val evidence = CommaArtistCredits(listOf(band, "Simon & Garfunkel", "North", "South"), emptyList())
        assertEquals(listOf("Lead", band), displayArtists("Lead (feat. $band)", evidence))
        assertEquals(listOf("Lead", "Simon & Garfunkel"), displayArtists("Lead feat. Simon & Garfunkel", evidence))
        assertEquals(listOf("Lead", "North", "South"), displayArtists("Lead feat. North & South", evidence))
        assertEquals(listOf("Lead", "North & South"), displayArtists("Lead feat. North & South"))
        assertEquals(listOf("Simon & Garfunkel"), displayArtists("Simon & Garfunkel", evidence))
        assertEquals(listOf("AC/DC", "25/17"), displayArtists("AC/DC feat. 25-17, AC/DC"))
    }

    @Test fun existingGuestAliasAndTitleCreditIdentifyTheSameArtist() {
        val stage = "Публика Выбирает Сама"
        for ((artist, expected) in listOf(
            "Lead [FT. Е. Алехин]" to "Lead [FT. $stage]",
            "Lead (feat. A, Е. Алехин)" to "Lead (feat. A, $stage)",
            "Lead feat. AC/DC & Е. Алёхин" to "Lead feat. AC/DC & $stage",
        )) {
            val names = app.autplay.application.artist.trackNames("Song (feat. Е. Алехин)", artist)
            assertEquals("Song", names.title)
            assertEquals(expected, names.artist)
            assertEquals(names, app.autplay.application.artist.trackNames(names.title, names.artist))
        }
        assertEquals(listOf("Lead", "A", stage), displayArtists("Lead [FT. A, Е. Алехин]"))
        val broken = "Lead [FT. Е. Алехин)"
        assertEquals(listOf(broken), displayArtists(broken))
    }

    @Test fun guestAliasesAreNormalizedBeforeDuplicatesAreRemoved() {
        val stage = "Публика Выбирает Сама"
        for ((lead, guest, expected) in listOf(
            Triple("Другой", "Е. Алехин", "Другой feat. $stage"),
            Triple(stage, "Е. Алехин", stage),
            Triple("25/17", "25-17", "25/17"),
        )) {
            val names = app.autplay.application.artist.trackNames("Трек (feat. $guest)", lead)
            assertEquals("Трек", names.title)
            assertEquals(expected, names.artist)
            assertEquals(names, app.autplay.application.artist.trackNames(names.title, names.artist))
        }
    }

    @Test fun commasInBareCreditsKeepArtistNamesWhole() {
        val band = "Chunk! No, Captain Chunk!"
        assertEquals(listOf(band), app.autplay.application.artist.displayArtists(band))
        assertEquals(listOf("Earth, Wind & Fire"), app.autplay.application.artist.displayArtists("Earth, Wind & Fire"))
        assertEquals(listOf(band, "Guest"), app.autplay.application.artist.displayArtists("$band feat. Guest"))
        assertEquals(listOf("First", "Second"), app.autplay.application.artist.displayArtists("First; Second"))
    }

    @Test fun legacyCoHeadlinerListCreatesSeparateArtistsInCreditOrder() {
        assertEquals(
            listOf("Kris Wu", "Rich Brian", "Trippie Redd", "Joji", "Baauer"),
            app.autplay.application.artist.displayArtists("Kris Wu, Rich Brian, Trippie Redd, Joji & Baauer"),
        )
    }

    @Test fun explicitGuestsMoveTogetherWithTheTitle() {
        fun check(title: String, artist: String, expectedTitle: String, expectedArtist: String) {
            val names = app.autplay.application.artist.trackNames(title, artist)
            assertEquals(expectedTitle, names.title)
            assertEquals(expectedArtist, names.artist)
            assertEquals(names, app.autplay.application.artist.trackNames(names.title, names.artist))
        }
        check("Рядом быть feat. Хелависа&#x20;", "После 11", "Рядом быть", "После 11 feat. Хелависа")
        check("Song [Ft. A & B] (Live)", "Lead feat. A", "Song (Live)", "Lead feat. A, B")
        check("Song featuring Guest", "Lead, Guest", "Song", "Lead, Guest")
        check("death bed | Feat. beabadoobee", "Powfu", "death bed", "Powfu feat. beabadoobee")
        check("Song feat. B", "Lead (feat. A)", "Song", "Lead (feat. A, B)")
        check("6 ft Under", "Singer", "6 ft Under", "Singer")
        check("[IKO NICE ft DJ BEN]", "NAITA", "IKO NICE", "NAITA feat. DJ BEN")
        check("[NAITA ft DJ BEN]", "NAITA", "[NAITA ft DJ BEN]", "NAITA")
        check("Be Your Friend (Vigiland Feat. Alexander Tidebrink)", "Vigiland", "Be Your Friend", "Vigiland feat. Alexander Tidebrink")
        check("Duet (Rock Remix feat. Tom)", "Singer", "Duet (Rock Remix)", "Singer feat. Tom")
        check("Duet +feat. Tom #live", "Singer", "Duet #live", "Singer feat. Tom")
        check("Song (Guest feat. B Remix)", "Lead", "Song (Guest feat. B Remix)", "Lead")
    }
    @Test fun normalizedTitlesRetainVersionsAndCreditsRetainPartners() {
        assertEquals("песня - live", app.autplay.application.artist.musicSearchKey("  Песня\u00a0—　Live "))
        assertEquals("Песня (Remix)", app.autplay.application.artist.musicDisplayTitle("Песня   (Remix)"))
        assertEquals(listOf("25/17", "AC/DC"), app.autplay.application.artist.displayArtists("25-17/AC/DC"))
        assertEquals(listOf("Хаски", "25/17"), app.autplay.application.artist.displayArtists("Хаски/25 17"))
    }

    @Test fun sourceTitlesSeparatePerformanceCreditsFromVideoLabels() {
        val cases = listOf(
            Triple("Left You At The Farm @16 тонн", "Chinawoman", "Left You At The Farm (Live at 16 тонн)"),
            Triple("Life is wasted on the living | Monitor Sessions", "Moto Boy", "Life is wasted on the living (Monitor Sessions)"),
            Triple("Play With Fire | Stabal Session", "Sam Tinnesz", "Play With Fire (Stabal Session)"),
            Triple("Play With Fire [Stabal ssesion]", "Sam Tinnesz", "Play With Fire (Stabal Session)"),
            Triple("The Session", "Artist", "The Session"),
            Triple("По разные стороны (Mood Video)", "Максим Свобода", "По разные стороны"),
            Triple("Song [Mood Video] (Acoustic)", "Artist", "Song (Acoustic)"),
            Triple("Song [ОФИЦИАЛЬНАЯ ПРЕМЬЕРА ТРЕКА!] (Acoustic)", "Artist", "Song (Acoustic)"),
            Triple("Song (Live) — официальная премьера трека", "Artist", "Song (Live)"),
            Triple("Song официальная премьера трека!", "Artist", "Song"),
            Triple("Официальная премьера трека", "Artist", "Официальная премьера трека"),
            Triple("Mood Video", "Artist", "Mood Video"),
            Triple("Hello @someone", "Artist", "Hello @someone"),
            Triple("молчи speed up", "кис-кис", "молчи (Sped Up)"),
            Triple("icantbelieveiletyougetaway | High quality instrumental", "aldn", "icantbelieveiletyougetaway (Instrumental)"),
            Triple("Song [super slowed + reverb]", "Artist", "Song (Super Slowed + Reverb)"),
            Triple("Take It Slow", "Artist", "Take It Slow"),
            Triple("Speed Up", "Artist", "Speed Up"),
        )
        for ((raw, artist, expected) in cases) {
            val names = app.autplay.application.artist.trackNames(raw, artist)
            assertEquals(expected, names.title)
            assertEquals(artist, names.artist)
            assertEquals(expected, app.autplay.application.artist.trackNames(expected, artist).title)
        }
    }

    @Test fun publicationAndPromotionNoticesAreRemovedFromSourceTitles() {
        val premieres = listOf(
            "Премьера трека", "Премьера песни", "Премьера сингла", "Премьера клипа",
            "Официальная премьера", "Official Track Premiere",
        )
        val otherNotices = listOf(
            "Официальное аудио", "Официальный видеоклип", "Лирик-видео", "Текст песни",
            "Видео с текстом", "Новый трек", "Новая песня", "Новинка 2026", "New Song",
            "Официальный клип", "Official Music Video", "Official Audio",
        )
        fun sourceTitle(value: String) = app.autplay.application.artist.trackNames(value, null).title

        for (notice in premieres + otherNotices) {
            assertEquals("Song (Live)", sourceTitle("Song [$notice] (Live)"))
            assertEquals("Song (Live)", sourceTitle("Song (Live) — $notice"))
        }
        for (notice in premieres) {
            assertEquals("Song", sourceTitle("Song $notice"))
        }
        assertEquals("Song (Live)", sourceTitle("Song — Новый трек | Official Track Premiere (Live)"))
        for (literal in listOf(
            "Премьера", "Официальная премьера трека - Song", "Очень новая песня",
            "Я пишу текст песни", "Song (Remix 2026)",
        )) {
            assertEquals(literal, sourceTitle(literal))
        }
    }

    @Test fun auditedNoticesAndVersionsAreCleanedInDisplayedTitles() {
        val cases = listOf(
            "Курорт (Премьера клипа, 2020)" to "Курорт",
            "Мен таулума | Премьера трека 2026" to "Мен таулума",
            "Выпуская дым | 2019 Премьера" to "Выпуская дым",
            "Лететь как птица (Премьера)" to "Лететь как птица",
            "Suffer (Music Video)" to "Suffer",
            "Fighter (Official HD Video)" to "Fighter",
            "Sapés comme jamais (Clip officiel)" to "Sapés comme jamais",
            "We Are The Hearts (Lyrics) [CC]" to "We Are The Hearts",
            "Моё молчание (Lyric video 2024)" to "Моё молчание",
            "Firefly [NCS Release]" to "Firefly",
            "Smile (Calvin Logue Edit) [FREE DOWNLOAD]" to "Smile",
            "Song (Original Mix / Visualizer) [Preview]" to "Song",
            "Zombie (No Need To Argue - Full Album)" to "Zombie",
            "Прочь от всех (альбом «Прочь от всех», 2016)" to "Прочь от всех",
            "Song (Album Version (Explicit)) - Song with Lyrics" to "Song",
            "Снег (Live Music Video 2023) | Official Snippet" to "Снег",
            "Live and Let Die" to "Live and Let Die",
            "Preview" to "Preview",
        )
        for ((raw, title) in cases) {
            assertEquals(title, app.autplay.application.artist.trackNames(raw, null, displayOnly = true).title)
        }
        assertEquals("Video", app.autplay.application.artist.trackNames("Artist - Video", "Artist", displayOnly = true).title)
    }

    @Test fun downloadSiteTagsAreRemovedFromSourceTitlesAndCredits() {
        val names = app.autplay.application.artist.trackNames("[muzmo.ru] молчи speed up - Mp3on.net.mp3", "кис-кис | hitmos")
        assertEquals("молчи (Sped Up)", names.title)
        assertEquals("кис-кис", names.artist)
        assertEquals(null, app.autplay.application.artist.trackNames("Track", "[muzmo.ru] hitmos").artist)
        assertEquals("Hitmosaic", app.autplay.application.artist.trackNames("Hitmosaic", "AC/DC").title)
        assertEquals("Band.fm", app.autplay.application.artist.trackNames("Track", "Band.fm").artist)
    }

    @Test fun libraryFindsJoinedSpellingsInEitherDirection() {
        val spaced = "I can’t believe I let you get away"
        val joined = "icantbelieveiletyougetaway"
        val query = app.autplay.application.artist.TrackTitleQuery(spaced)
        assertEquals(true, query.matches("$joined (Instrumental)"))
        assertEquals(true, app.autplay.application.artist.TrackTitleQuery(joined).matches(spaced))
        assertEquals(false, query.matches("icantbelieveyouletmegetaway"))
        assertEquals(true, app.autplay.application.artist.TrackTitleQuery("[muzmo.ru] Play With Fire | Stabal Session")
            .matches("Play With Fire (Stabal Session)"))
    }

    @Test fun filenameLabelsKeepUnverifiedNumbersAndManualFields() {
        val raw = "The_Winery_Dogs_-_The_Dying_64218614.mp3"
        val names = app.autplay.application.artist.trackNames(raw, "Unknown artist")
        assertEquals("The Dying 64218614", names.title)
        assertEquals("The Winery Dogs", names.artist)
        val manual = app.autplay.application.artist.trackNames(raw, null, "My_Mix.mp3", true, true)
        assertEquals("My_Mix.mp3", manual.title)
        assertEquals(null, manual.artist)
        assertEquals("Muse/Ellie Goulding", app.autplay.application.artist.trackNames(
            "Hush_(Live).mp3", "Muse/Ellie Goulding").artist)
    }

    @Test fun unpackedTitlesPreserveArtistSpellingsAndEditVersions() {
        val raw = "рай_открыт_для_всех_Е_Алехин_публика_выбирает_сама"
        assertEquals("рай открыт для всех", app.autplay.application.artist.trackNames(raw, "Публика Выбирает Сама").title)
        assertEquals("SHUM (Single Edit)", app.autplay.application.artist.trackNames(
            "Go_A - SHUM (Official Lyric Video - Single Edit)", "Go_A").title)
        assertEquals("artifact_001", app.autplay.application.artist.trackNames("artifact_001", null).title)
        assertEquals("my_song", app.autplay.application.artist.trackNames("my_song", null, "my_song", hasTitle = true).title)
    }

    @Test fun stageCreditsRecognizeExplicitRolesForOtherPerformers() {
        val names = app.autplay.application.artist.trackNames(
            "Evening_song_Lina_Ray_Silver_Echo", "Lina Ray (stage name: Silver Echo)")
        assertEquals("Evening song", names.title)
        assertEquals("Silver Echo", names.artist)
        assertEquals("Evening song Silver Echo", app.autplay.application.artist.trackNames(
            "Evening_song_Silver_Echo", "Silver Echo").title)
        assertEquals("Письмо для Мая", app.autplay.application.artist.trackNames("Письмо_для_Мая.mp3", "Мая").title)
        assertEquals("Север feat. Мая", app.autplay.application.artist.trackNames(
            "Трек", "Север (настоящее имя Иван Л.) feat. Мая").artist)
        assertEquals("Mercy (LoSt. Remix)", app.autplay.application.artist.trackNames("Mercy (LoSt. Remix)", "LoSt.").title)
        assertEquals("Duet", app.autplay.application.artist.trackNames(
            "Duet_feat._Silver_Echo.mp3", "Silver Echo").title)
    }

    @Test
    fun ownerVisibleAppearancesMapOnlyToLocalDetailTargets() {
        assertEquals(
            DetailTarget(DetailKind.Track, "local-track"),
            ArtistLocalTarget.Track("local-track").toDetailTarget(),
        )
        assertEquals(
            DetailTarget(DetailKind.Release, "local-release"),
            ArtistLocalTarget.Release("local-release").toDetailTarget(),
        )
    }
}
