package app.autplay.voice

import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.library.MomentRepository
import app.autplay.application.library.projectMetadata
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.OrdinaryQueueReplacementGuard
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.playback.QueueEditFailure
import app.autplay.application.playback.QueueEditGuard
import app.autplay.application.search.refreshTrackSearch
import app.autplay.application.voice.VoiceIntent
import app.autplay.application.voice.VoiceParser
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.LibraryEntryEntity
import app.autplay.data.local.entity.LocalAudioStateEntity
import app.autplay.data.local.entity.PlaylistEntity
import app.autplay.data.local.entity.PlaylistEntryEntity
import app.autplay.data.local.entity.UserTrackPreferenceEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.domain.LocalId
import app.autplay.playback.MomentClip
import app.autplay.playback.MomentMode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoiceLibrarySearchRoomTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "voice-library-" + LocalId.random().value + ".db"
    private lateinit var db: AutPlayDatabase
    private lateinit var search: VoiceLibrarySearch

    @Before fun setup() {
        db = AutPlayDatabase.open(context, name)
        search = VoiceLibrarySearch(db, null) { emptySet() }
    }

    @After fun close() {
        db.close()
        context.deleteDatabase(name)
    }

    private suspend fun seed(artist: String, title: String, favorite: Boolean, profile: String = "legacy-unscoped"): String {
        val id = LocalId.random().value
        db.libraryDao().upsertTrackRef(UserTrackRefEntity(id, LocalId.random().value, null,
            LocalId.random().value, "RESOLVED", title, artist, "Альбом", 180000, 1.0, "CLEAN",
            1, 0, 1, 1, null, profile))
        db.libraryDao().upsertEntry(LibraryEntryEntity(LocalId.random().value, null, id, 1, "LOCAL",
            "LOCAL", "CLEAN", null, 0, null, 1, profile))
        if (favorite) db.libraryDao().upsertPreference(UserTrackPreferenceEntity(id, "LIKED", 5,
            false, "CLEAN", 0, 1, profile, likedAtMs = 1))
        db.withWriteTransaction { db.refreshTrackSearch(id) }
        return id
    }

    @Test fun aliasesPickTheSameCardAndAnEmptyIntersectionNeverExpands() = runBlocking {
        seed("Король и Шут", "Обычная песня", false)
        seed("Другая группа", "Любимая песня", true)
        val short = VoiceParser.parse("Включи КиШ") as VoiceIntent.Find
        val loved = VoiceParser.parse("Включи любимые песни Короля и Шута") as VoiceIntent.Find
        val artist = requireNotNull(search.find(short).automatic)
        val favoriteArtist = requireNotNull(search.find(loved).automatic)
        assertEquals(artist.artistKey, favoriteArtist.artistKey)
        assertTrue(search.resolve(loved, favoriteArtist).rows.isEmpty())
        val allowed = seed("Король и Шут", "Ещё одна песня", true)
        val selected = search.resolve(loved, requireNotNull(search.find(loved).automatic))
        assertTrue(selected.favorites)
        assertEquals(listOf(allowed), selected.rows.map { it.second })
    }

    @Test fun sameTitlesNeedAChoiceAndOnlyPersonalRowsAreCandidates() = runBlocking {
        val command = VoiceParser.parse("Включи песню Север") as VoiceIntent.Find
        assertTrue(search.find(command).items.isEmpty())
        val one = seed("Первый", "Север", false)
        val two = seed("Второй", "Север", false)
        seed("Чужой профиль", "Север", true, LocalId.random().value)
        val found = search.find(command)
        assertNull(found.automatic)
        assertEquals(setOf(one, two), found.items.map { it.id }.toSet())
        val choice = found.items.single { it.id == two }
        assertEquals(listOf(two), search.resolve(command, choice).rows.map { it.second })
    }

    @Test fun playlistPreservesRepeatedTracksAndOmitsOnlyTheHiddenOccurrence() = runBlocking {
        val playlist = LocalId.random().value
        val a = seed("Исполнитель", "Север", false)
        val b = seed("Исполнитель", "Дорога", false)
        db.playlistDao().upsertPlaylist(PlaylistEntity(playlist, null, "Дорога", null, "PRIVATE", "MANUAL",
            null, null, "CLEAN", null, 0, 1, 1, null))
        val rows = listOf(b, b, a, b).map { LocalId.random().value to it }
        for (index in rows.indices.reversed()) {
            val (entry, ref) = rows[index]
            val position = index.toString()
            db.playlistDao().upsertEntry(PlaylistEntryEntity(entry, null, playlist, ref, position, position,
                null, 1, "CLEAN", null, 0, null))
        }
        val query = VoiceParser.parse("Включи плейлист Дорога") as VoiceIntent.Find
        val filtered = VoiceLibrarySearch(db, null) { id ->
            assertEquals(playlist, id)
            setOf(rows[1].first)
        }
        val choice = requireNotNull(filtered.find(query).automatic)
        val selected = filtered.resolve(query, choice)
        assertTrue(selected.playlist)
        assertEquals(playlist, selected.collection)
        assertEquals(listOf(rows[0], rows[2], rows[3]), selected.rows)
    }

    @Test fun momentListsPreserveOccurrencesAndRejectStaleSelections(): Unit = runBlocking {
        val ref = seed("Исполнитель", "Песня", false)
        val repo = MomentRepository(db, "legacy-unscoped")
        val id = repo.configure(null, "Для подхода", MomentMode.SETS, 30)
        MomentRepository(db, LocalId.random().value).configure(null, "Для подхода", MomentMode.SETS, 45)
        val first = MomentClip("sha256:" + "a".repeat(64), 1000, 5000)
        repo.save(id, ref, first)
        repo.save(id, ref, first.copy(startMs = 8000, endMs = 11000))
        val query = VoiceParser.parse("Включи плейлист Для подхода") as VoiceIntent.Find
        val choice = requireNotNull(search.find(query).automatic)
        val selection = search.resolve(query, choice)
        val clips = requireNotNull(selection.moments)
        assertEquals(id, clips.playlist.id)
        assertEquals(listOf(ref, ref), selection.rows.map { it.second })
        assertEquals(2, selection.rows.map { it.first }.distinct().size)
        assertTrue(search.find(query.copy(next = true, kind = VoiceIntent.Kind.Any)).items.isEmpty())
        val guard = OrdinaryQueueReplacementGuard(null, null, null, QueueEditGuard(null, emptyList()) { true })
        repo.save(id, ref, first.copy(endMs = 4000), clips.rows.first().entry)
        val failure = runCatching { repo.activate(LocalId.random(), clips.rows.first(), clips, guard) }.exceptionOrNull()
        assertTrue(failure is QueueEditFailure)
        assertNull(db.queueDao().activeSnapshotOnce())
        db.playlistDao().upsertPlaylist(PlaylistEntity(id, null, "Для подхода", null, "PRIVATE", "MANUAL",
            null, null, "CLEAN", null, 0, 1, 1, null))
        val ambiguous = search.find(query)
        assertNull(ambiguous.automatic)
        assertEquals(2, ambiguous.items.size)
    }

    @Test fun similarSkipsTheQueueAndRechecksActualAudioBeforeFallingBack() = runBlocking {
        suspend fun song(title: String, genre: String, mood: String): String {
            val id = seed("Группа", title, false)
            db.localAudioDao().upsertState(LocalAudioStateEntity(
                LocalId.random().value, id, null, null, "content://media/audio/$id", true, null,
                null, null, null, null, null, null, null, null, 180000, "AVAILABLE", "USER_IMPORT",
                null, null, null, 1, 1,
            ))
            db.withWriteTransaction {
                assertTrue(db.projectMetadata("legacy-unscoped", id, buildJsonObject {
                    put("revision", 1)
                    put("state", "READY")
                    putJsonObject("fields") {
                        put("genres", JsonArray(listOf(JsonPrimitive(genre))))
                        put("moods", JsonArray(listOf(JsonPrimitive(mood))))
                    }
                }))
            }
            return id
        }
        val source = song("Источник", "punk rock", "energy")
        val queued = song("Следом", "punk rock", "energy")
        val first = song("Оба", "punk rock", "energy")
        val second = song("Точный", "punk rock", "calm")
        val third = song("Семейство", "rock", "energy")
        song("Только настроение", "jazz", "energy")
        val queue = LocalId.random()
        val entries = listOf(source, queued).map {
            NewPlaybackQueueEntry(LocalId.random(), LocalId(it), "LIBRARY", "LOCAL_THEN_VAULT")
        }
        PlaybackPersistenceRepository(db).activateQueue(queue, entries, "LIBRARY", null, null, "GENERAL", 1)
        val similar = SimilarTrackSearch(db, null, null, false)
        val attempts = mutableListOf<String>()
        val picked = requireNotNull(similar.choose(queue.value, source) { candidate ->
            attempts += candidate
            candidate == third
        })
        assertEquals(listOf(first, second, third), attempts)
        assertEquals(third, picked.entry.trackRefId.value)
        assertTrue(picked.entry.automatic)
        assertNull(picked.entry.recommendationAttributionJson)
        assertNull(similar.choose(queue.value, source) { false })
        assertEquals(2, db.queueDao().entries(queue.value, 10).size)
    }
}
