package app.autplay.application.recommendation

import app.autplay.data.local.dao.WaveRecordingRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveRecordingVersionsTest {
    private fun track(title: String, artist: String = "Artist", kind: String? = null, version: String? = null) =
        waveVersion(WaveRecordingRow("ref", title, artist, kind, version))

    @Test fun remixAndCreditedCoverReferToTheOriginalPerformerAndSong() {
        val original = track("Song")
        for (version in listOf(track("Song (DJ Remix)"), track("Song", kind = "REMIX"),
            track("Song – Remix"), track("Song [Artist Cover]", "Band"),
            track("Song", "Band", version = "Originally by Artist"))) {
            assertTrue(version.alternate)
            assertEquals(original.song, version.song)
        }
        assertEquals(track("Side A - Side B").song, track("Side A - Side B (Live)").song)
        assertFalse(track("Live and Let Die").alternate)
    }

    @Test fun anUncreditedCoverCannotUnlockThroughATitleOrItsOwnPerformer() {
        val cover = track("Song (Cover)", "Band")
        assertTrue(cover.alternate)
        assertNull(cover.song)
        assertTrue(track("Песня (кавер на Автор)", "Группа").song == track("Песня", "Автор").song)
        assertTrue(track("Song (Remix)", "Other").song != track("Song").song)
    }

    @Test fun confirmedCoverWithAmbiguousOriginalNeverFallsBackToItsDisplayCredit() {
        val row = WaveRecordingRow("ref", "Song (Artist Cover)", "Band", null, null,
            recordingMbid = "cover", workMbid = "work", performanceRole = "COVER")
        assertTrue(waveVersion(row).alternate)
        assertNull(waveVersion(row).song)
        assertNull(waveVersion(row.copy(originalRecordingMbid = "cover")).song)
    }

    @Test fun waveSpacesVariationsAndNeverFillsAnIncompleteSlot() {
        val originals = (1..38).map { WaveRecordingRow("o$it", "Song $it", "Artist", null, null) }
        val mixes = (1..4).map { WaveRecordingRow("m$it", "Different $it", "DJ", null, null,
            recordingMbid = "mix$it", performanceRole = "REMIX", originalRecordingMbid = "source$it") }
        val queue = selectSongs(mixes + originals, emptyList(), wave = true)
        assertEquals(40, queue.size)
        assertEquals(listOf(20, 40), queue.mapIndexedNotNull { i, id -> (i + 1).takeIf { id.startsWith("m") } })
        assertEquals(18, selectSongs(mixes + originals.take(18), emptyList(), wave = true).size)
        assertEquals(4, selectSongs(mixes, emptyList(), wave = false).size)
    }

    @Test fun importedSongsAreSpreadAcrossAllAvailableGaps() {
        val dominant = (1..100).map { WaveRecordingRow("a$it", "Song $it", "A", null, null) }
        val others = (1..12).flatMap { index ->
            listOf(
                WaveRecordingRow("b$index", "Song $index", "B", null, null),
                WaveRecordingRow("c$index", "Song $index", "C", null, null),
            )
        }
        val result = selectSongs(dominant + others, emptyList(), true,
            repeatPolicy = WaveRepeatPolicy(emptyList(), emptySet(), 0, 0, balanceArtists = true))
        assertEquals(124, result.distinct().size)
        assertTrue(result.windowed(5).all { window -> window.any { !it.startsWith("a") } })
        assertTrue(result.filterNot { it.startsWith("a") }.zipWithNext().all { (a, b) -> a.first() != b.first() })
    }

    @Test fun waveDistributesAnImportedArtistAcrossOtherCreditsAndAcrossBatches() {
        val tracks = listOf("Joji", "joji", "Joji feat. Guest", "Other", "Third")
            .mapIndexed { index, artist -> WaveRecordingRow("$index", "Song $index", artist, null, null) }
        assertEquals(listOf("0", "3", "1", "4", "2"), selectSongs(tracks, emptyList(), wave = true))
        assertEquals(listOf("3", "0", "4", "1", "2"),
            selectSongs(tracks, listOf(WaveRecordingRow("old", "Old song", "Joji", null, null)), wave = true,
                repeatPolicy = WaveRepeatPolicy(emptyList(), emptySet(), 0, 1)))
        assertEquals(listOf("0", "1", "2"), selectSongs(tracks.take(3), emptyList(), wave = true))
        assertEquals(listOf("0", "1", "2", "3", "4"), selectSongs(tracks, emptyList(), wave = false))
    }

    @Test fun primaryCreditsBridgeAliasesButKeepKnownNamesakesAndUnknownsSeparate() {
        fun row(ref: String, name: String, artistId: String? = null) =
            WaveRecordingRow(ref, "Song $ref", name, null, null, primaryArtistId = artistId)
        val rows = listOf(row("1", "Joji", "a"), row("2", "  ＪＯＪＩ feat. Guest "),
            row("3", "Alias", "a"), row("4", "Alias; Other"), row("5", "Same", "b"),
            row("6", "Same", "c"), row("7", "Same"), row("8", "<unknown>"),
            row("9", "AC/DC"), row("10", "AC"))
        val keys = waveArtistKeys(rows)
        assertEquals(1, rows.take(4).map { keys[it.refId] }.distinct().size)
        assertEquals(3, rows.subList(4, 7).map { keys[it.refId] }.distinct().size)
        assertNull(keys["8"])
        assertFalse(keys["9"] == keys["10"])
    }

    @Test fun eightAliasesAlternateWithEightOtherArtistsIncludingThePreviousBatchTail() {
        val joji = (1..8).map { WaveRecordingRow("j$it", "Song $it", "Alias $it", null, null, primaryArtistId = "j") }
        val others = (1..8).map { WaveRecordingRow("o$it", "Other $it", "Other $it", null, null) }
        val previous = joji.first().copy(refId = "old", title = "Old", artist = "Joji")
        val keys = waveArtistKeys(joji + others + previous)
        for (seed in 1..10) {
            val result = selectSongs((joji + others).shuffled(kotlin.random.Random(seed)), listOf(previous), true,
                repeatPolicy = WaveRepeatPolicy(emptyList(), emptySet(), 0, 1, true, keys))
            assertEquals(16, result.distinct().size)
            assertTrue((listOf(previous.refId) + result).map(keys::getValue).zipWithNext().none { it.first == it.second })
        }
    }

    @Test fun downloadedDiscographyIsBalancedAcrossEveryWindowIncludingTheTail() {
        fun songs(artist: String, count: Int) = (1..count).map {
            WaveRecordingRow("$artist$it", "Song $it", artist, null, null)
        }
        val rest = listOf("B", "C", "D", "E").flatMap { songs(it, 10) }
        for (size in listOf(10, 160)) {
            val catalog = rest + songs("A", size)
            val keys = waveArtistKeys(catalog)
            repeat(10) { seed ->
                val random = kotlin.random.Random(seed)
                val page = if (seed % 2 == 0) 20 else 200
                val queue = mutableListOf<WaveRecordingRow>()
                val byId = catalog.associateBy { it.refId }
                while (queue.size < catalog.size) {
                    val remaining = catalog.filterNot(queue.toHashSet()::contains).shuffled(random)
                    val more = selectSongs(remaining, queue, true,
                        repeatPolicy = WaveRepeatPolicy(emptyList(), emptySet(), 0, queue.size, true, keys)).take(page)
                    assertTrue(more.isNotEmpty())
                    queue.addAll(more.map(byId::getValue))
                }
                val result = queue.map { it.refId }
                val maxRun = if (size == 10) 1 else 4
                val maxInTwenty = if (size == 10) 4 else 16
                assertTrue(result.windowed(maxRun + 1).none { window -> window.all { it.startsWith("A") } })
                assertTrue(result.windowed(20).all { window -> window.count { it.startsWith("A") } <= maxInTwenty })
                assertEquals(catalog.size, result.toSet().size)
            }
        }
    }

    @Test fun waveUsesTheLongestCooldownWithEnoughDistinctSongs() {
        val now = 30 * WAVE_DAY_MS
        val tracks = (1..5).map { WaveRecordingRow("$it", "Song $it", "Artist", null, null) }

        fun pick(agesInDays: List<Double>): List<String> {
            val recent = tracks.zip(agesInDays).map { (track, age) ->
                track to now - (age * WAVE_DAY_MS).toLong()
            }
            return selectSongs(tracks, emptyList(), wave = true,
                repeatPolicy = WaveRepeatPolicy(recent, emptySet(), now, 0))
        }

        assertEquals(listOf("1", "2", "3"), pick(listOf(8.0, 7.0, 9.0, 4.0, 2.0)))
        assertEquals(listOf("1", "2", "3"), pick(listOf(8.0, 4.0, 3.0, 2.0, 0.1)))
        assertEquals(listOf("1", "2", "3"), pick(listOf(4.0, 2.0, 1.0, 0.5, 0.1)))
        assertEquals(listOf("5", "4", "3", "2", "1"), pick(listOf(0.1, 0.2, 0.3, 0.4, 0.5)))
        assertEquals(listOf("4"), pick(listOf(0.1, 0.2, 0.3, 1.0, 0.5)))
    }

    @Test fun smallLibrariesRelaxOnlyAgeWhenEveryAvailableSongIsRecent() {
        val now = 30 * WAVE_DAY_MS
        for (size in listOf(1, 2, 3, 20)) {
            val rows = List(size) { WaveRecordingRow("$it", "Song $it", "Artist $it", null, null) }
            for (hours in listOf(23, 24)) {
                val policy = WaveRepeatPolicy(rows.map { it to now - hours * WAVE_DAY_MS / 24 }, emptySet(), now, 0)
                assertEquals(rows.map { it.refId }, selectSongs(rows, emptyList(), true, repeatPolicy = policy))
                assertTrue(selectSongs(rows, rows, true, repeatPolicy = policy).isEmpty())
                assertEquals(rows.drop(1).map { it.refId }, selectSongs(rows, rows.take(1), true, repeatPolicy = policy))
            }
        }
        val mix = WaveRecordingRow("mix", "Song (Remix)", "DJ", null, null)
        assertTrue(selectSongs(listOf(mix), emptyList(), true,
            repeatPolicy = WaveRepeatPolicy(listOf(mix to now), emptySet(), now, 0)).isEmpty())
    }

    @Test fun threeAlternativesSeparateTwentySongsIntoFourRunsOfFive() {
        val rows = List(23) { WaveRecordingRow("$it", "Song $it", if (it < 20) "A" else "Other $it", null, null) }
        val ids = selectSongs(rows, emptyList(), true,
            repeatPolicy = WaveRepeatPolicy(emptyList(), emptySet(), 0, 0, true))
        assertEquals(23, ids.distinct().size)
        assertEquals(listOf(5, 11, 17), ids.indices.filter { ids[it].toInt() >= 20 })
    }

    @Test fun reservedFavoriteYieldsAtTheBatchBoundaryWithoutChangingItsIdentity() {
        val rows = listOf("A", "B", "C", "A").mapIndexed { i, name ->
            WaveRecordingRow("$name$i", "Song $i", name, null, null)
        }
        val tail = WaveRecordingRow("tail", "Old", "A", null, null)
        val policy = WaveRepeatPolicy(listOf(rows.last() to 0L), setOf("A3"), 2 * WAVE_DAY_MS, 9, true)
        assertEquals(listOf("B1", "A3", "C2", "A0"), selectSongs(rows, listOf(tail), true, repeatPolicy = policy))
    }

    @Test fun variationKeepsItsMinimumSpacingAndAvoidsThePreviousArtist() {
        val mix = WaveRecordingRow("mix", "Song (Remix)", "DJ", null, null)
        val rows = List(21) { WaveRecordingRow("$it", "Song $it", if (it == 18) "DJ" else "Artist $it", null, null) }
        val result = selectSongs(listOf(mix) + rows, emptyList(), true,
            repeatPolicy = WaveRepeatPolicy(emptyList(), emptySet(), 0, 0))
        assertEquals(19, result.indexOf("mix"))
        assertTrue(result.zipWithNext().none { (a, b) -> setOf(a, b) == setOf("mix", "18") })
    }

    @Test fun homonymsDoNotMergeUnlessTheyShareAConfirmedRecording() {
        fun echo(id: String) = WaveRecordingRow(id, "Home", "Echo", null, null,
            catalogRecordingId = "rec$id", primaryArtistId = id)
        val policy = WaveRepeatPolicy(emptyList(), emptySet(), 0, 0)
        val refs = listOf(echo("1"), echo("2"), echo("3").copy(catalogRecordingId = "rec2"))
        assertEquals(listOf("1", "2"), selectSongs(refs, emptyList(), true, repeatPolicy = policy))
    }

    @Test fun namesakesKeepTheirOwnVersionsAndHistoryEvenWithAnUnidentifiedCredit() {
        val first = WaveRecordingRow("a", "Home", "Echo", null, null, primaryArtistId = "one")
        val second = first.copy(refId = "b", artist = " ECHO ", primaryArtistId = "two")
        val unknown = first.copy(refId = "u", primaryArtistId = null)
        val live = first.copy(refId = "live", title = "Home (Live)")
        val rows = listOf(first, second, unknown, unknown.copy(refId = "copy"), live)
        assertEquals(listOf("a", "b", "u"), selectSongs(rows, emptyList(), false))
        assertEquals(listOf("b", "u"), selectSongs(rows, listOf(live), true))
        assertEquals(listOf("a"), selectSongs(listOf(first, unknown), emptyList(), true))
        assertEquals(listOf("a", "u"), selectSongs(listOf(first, unknown), listOf(second.copy(title = "Other")), false))
        val policy = WaveRepeatPolicy(listOf(live to 99L), emptySet(), 100L, 0)
        assertEquals(listOf("b", "u"), selectSongs(rows, emptyList(), true, repeatPolicy = policy))
        val identities = WaveArtistIdentities(rows)
        assertEquals(identities.song(first, waveVersion(first)), identities.song(live, waveVersion(live)))
        assertFalse(identities.song(second, waveVersion(second)) == identities.song(live, waveVersion(live)))
    }

    @Test fun confirmedWorkAndSourceOverrideANameConflict() {
        val original = WaveRecordingRow("a", "Home", "Echo", null, null, primaryArtistId = "one",
            recordingMbid = "original", workMbid = "work", performanceRole = "PERFORMANCE")
        val other = original.copy(refId = "b", primaryArtistId = "two", recordingMbid = "second")
        val remix = other.copy(refId = "remix", workMbid = null, performanceRole = "REMIX",
            originalRecordingMbid = "original", recordingMbid = "mix")
        assertEquals(listOf("a"), selectSongs(listOf(original, other), emptyList(), true))
        assertEquals(emptyList<String>(), selectSongs(listOf(original), listOf(remix), true))
        assertEquals(listOf("a", "b"), selectSongs(listOf(original, other.copy(workMbid = "other")), emptyList(), true))
        assertEquals(listOf("a"), selectSongs(listOf(original, other.copy(workMbid = null, recordingMbid = "original")),
            emptyList(), false))
    }

    @Test fun waveFavoritesKeepTheirSlotsAcrossBatchesAndRespectHardExclusions() {
        val now = 30 * WAVE_DAY_MS
        fun song(id: String) = WaveRecordingRow(id, "Song $id", "Artist $id", null, null)
        val ordinary = (1..12).map { song("$it") }
        val favorites = listOf("favorite1", "favorite2", "tooSoon", "queued").map(::song)
        val queuedAlias = favorites.last().copy(refId = "queued-other-copy")
        val recent = favorites.map {
            it to now - if (it.refId == "tooSoon") WAVE_DAY_MS / 8 else WAVE_DAY_MS / 4
        }
        val policy = WaveRepeatPolicy(recent, favorites.mapTo(hashSetOf()) { it.refId }, now, queueSize = 8)
        val selected = selectSongs(favorites + ordinary, listOf(queuedAlias), wave = true, repeatPolicy = policy)

        assertEquals("favorite1", selected[1])
        assertEquals("favorite2", selected[11])
        assertEquals(2, selected.count { it in policy.favorites })
    }

    @Test fun retitledVersionsShareCooldownAndOneSlotRegardlessOfCredit() {
        val original = WaveRecordingRow("a", "Day", "Singer", null, null, recordingMbid = "recording")
        val mix = WaveRecordingRow("b", "Night", "DJ", null, null, recordingMbid = "mix",
            workMbid = "work", performanceRole = "REMIX", originalRecordingMbid = "recording")
        val live = WaveRecordingRow("c", "Another title", "Band", null, null, recordingMbid = "live",
            workMbid = "work", performanceRole = "VERSION")
        assertEquals(listOf("b"), selectSongs(listOf(mix, live, original), emptyList(), wave = false))
        assertEquals(listOf("a"), selectSongs(listOf(original, live, mix), emptyList(), wave = false))
        assertTrue(selectSongs(listOf(original, live), listOf(mix), wave = false).isEmpty())
    }
}
