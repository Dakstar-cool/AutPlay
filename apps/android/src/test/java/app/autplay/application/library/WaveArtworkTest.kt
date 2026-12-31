package app.autplay.application.library

import app.autplay.WaveConnection
import app.autplay.availableWaveArtwork
import app.autplay.application.artist.firstWaveArtists
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.dao.CoverSource
import app.autplay.data.local.dao.WaveCover
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.domain.wave.WavePrefetchMode
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WaveArtworkTest {
    private val owner = ClientEventBinding(UserId(UUID.randomUUID().toString()),
        DeviceId(UUID.randomUUID().toString()), ServerProfileId(UUID.randomUUID().toString()))

    private fun rows(ids: List<String>) = ids.reversed().map {
        WaveCover(it, true, CoverSource(it.substringBefore(':'), it, null, null))
    }

    @Test fun meteredArtworkWorksWithAudioOffButCannotReviveClearedOrForeignRequests() = runBlocking {
        val request = WaveArtworkRequest(owner, listOf("first"))
        suspend fun selected(link: WaveConnection, binding: ClientEventBinding = owner) =
            flowOf(request).availableWaveArtwork(binding, flowOf(link)).first()

        assertEquals(WavePrefetchMode.OFF, WaveConnection.METERED.prefetch(false))
        assertEquals(WavePrefetchMode.NEXT, WaveConnection.METERED.prefetch(true))
        assertEquals(request, selected(WaveConnection.METERED))
        assertEquals(request, selected(WaveConnection.LIMITED))
        assertEquals(request, selected(WaveConnection.FAST))
        assertNull(selected(WaveConnection.OFFLINE))
        assertNull(selected(WaveConnection.METERED, owner.copy(userId = UserId(UUID.randomUUID().toString()))))
        cancelWaveArtwork()
        assertNull(selected(WaveConnection.METERED))
    }

    @Test fun firstFiveDistinctLeadArtistsRespectWaveOrderAndSkipMissingCredits() = runBlocking {
        val ids = listOf("a", "missing", "b", "c", "a", "d", "e", "f", "g")
        val artists = firstWaveArtists(ids) {
            when (it) {
                "missing" -> null
                "b" -> "a"
                else -> it
            }
        }
        assertEquals(listOf("a", "c", "d", "e", "f"), artists)
    }

    @Test fun waveBeforeWholeDiscographiesWithoutDuplicatingSharedImages() = runBlocking {
        val request = WaveArtworkRequest(owner, listOf("old", "first", "other", "first"))
        val seen = mutableListOf<String>()
        val extra = List(537) { "track$it" }
        prefetchWaveCovers(request, {
            assertEquals(listOf("old", "first", "other"), seen)
            listOf("first", "first:reissue") + extra
        }, { ids ->
            assertTrue(ids.size <= 200)
            rows(ids)
        }, {
            seen.add(it.track)
            if (it.track == "old") throw IOException()
            1
        })
        assertEquals(request.tracks.distinct() + extra, seen)
    }

    @Test fun clearingStopsTheCurrentSelectionAndDoesNotResumeItOnReconnect() = runBlocking {
        val request = WaveArtworkRequest(owner, listOf("1", "2"))
        val seen = mutableListOf<String>()
        repeat(2) {
            prefetchWaveCovers(request, { error("cancelled") }, { rows(it) }, {
                seen.add(it.track)
                cancelWaveArtwork()
                1
            })
        }
        val fresh = WaveArtworkRequest(owner, listOf("3", "4", "5"))
        prefetchWaveCovers(fresh, { error("budget exhausted") }, { rows(it) }, {
            seen.add(it.track)
            2
        }, budget = 4)
        assertEquals(listOf("1", "3", "4"), seen)
    }
}
