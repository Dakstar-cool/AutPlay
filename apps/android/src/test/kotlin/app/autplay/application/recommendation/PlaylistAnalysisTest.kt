package app.autplay.application.recommendation

import app.autplay.data.local.dao.PlaylistWaveMember
import app.autplay.data.local.entity.PlaylistEntity
import app.autplay.data.local.entity.WaveFit
import app.autplay.data.local.entity.WaveSuitabilityEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class PlaylistAnalysisTest {
    private val now = 1_000_000L
    private val scope = PlaylistAnalysis.Scope("profile", "owner", "device-a")
    private val index = PlaylistThemes.Index(emptyMap())
    private val refs = listOf("88888888-8888-4888-8888-888888888888", "77777777-7777-4777-8777-777777777777")
    private val playlist = PlaylistEntity("local", "remote", "Качалочка 💪", null, "PRIVATE", "MANUAL",
        null, null, "CLEAN", 1, 0, now, now, null, scope.profile, ownerNamed = true)
    private val signature = "3033ebb1f38bab51d7a1f84aa0804a6db6c82995f997106401d149e0b478f716"

    private fun response(
        user: String = scope.user, id: String = "remote", proof: String = signature,
        topics: String = """{"workout":0.74}""", until: String = (now + 10_000).toString(),
    ) = Json.parseToJsonElement("""{"remote":{"playlist_id":"$id","owner_user_id":"$user",
        "signature":"$proof","expires_ms":$until,"topics":$topics}}""").jsonObject

    private fun cached(
        row: PlaylistEntity = playlist, owner: PlaylistAnalysis.Scope = scope,
        source: JsonObject = response(),
    ) = row.copy(waveAnalysisJson = PlaylistAnalysis.snapshot(row, refs, now, owner, source))

    @Test fun twoInstallationsShareOnlyTheVerifiedWireResult() {
        val second = scope.copy(profile = "second", key = "device-b")
        val remote = playlist.copy(localPlaylistId = "other", serverProfileId = second.profile, ownerNamed = false)
        val firstCache = cached()
        val secondCache = cached(remote, second)
        val votes = mapOf("workout" to .74)
        assertEquals(votes, PlaylistAnalysis.topics(firstCache, refs, now, scope))
        assertEquals(votes, PlaylistAnalysis.topics(secondCache, refs.reversed() + refs.first(), now, second))
        assertTrue(PlaylistAnalysis.topics(remote.copy(waveAnalysisJson = firstCache.waveAnalysisJson),
            refs, now, second).isEmpty())
        assertTrue(PlaylistAnalysis.topics(firstCache, refs, now, scope.copy(key = "new-epoch")).isEmpty())
        assertTrue(PlaylistAnalysis.topics(firstCache, refs, now, scope.copy(user = "other")).isEmpty())
        assertNull(cached(source = response(user = "other")).waveAnalysisJson)
        assertNull(cached(source = response(id = "other")).waveAnalysisJson)
        assertNull(cached(source = Json.parseToJsonElement("""{"remote":{"topics":{"workout":0.74},
            "signature":"$signature","expires_ms":${now + 1000}}}""").jsonObject).waveAnalysisJson)
    }

    @Test fun staleOrIncompleteMembershipCannotAcceptEvenADelayedReply() {
        val saved = cached()
        for (tracks in listOf(emptyList(), refs.drop(1), refs + "extra", refs + listOf(null), listOf("other", refs[0]))) {
            assertNull(PlaylistAnalysis.snapshot(playlist, tracks, now, scope, response()))
            assertTrue(PlaylistAnalysis.topics(saved, tracks, now, scope).isEmpty())
        }
        for (changed in listOf(saved.copy(name = "Рок"), saved.copy(deletedAtMs = now),
            saved.copy(serverPlaylistId = null), saved.copy(serverPlaylistId = "other"),
            saved.copy(playlistType = "SMART"), saved.copy(serverProfileId = "other"))) {
            assertNull(cached(changed).waveAnalysisJson)
            assertTrue(PlaylistAnalysis.topics(changed, refs, now, scope).isEmpty())
        }
        assertFalse(PlaylistAnalysis.topics(saved, refs, now + 9999, scope).isEmpty())
        assertTrue(PlaylistAnalysis.topics(saved, refs, now + 10000, scope).isEmpty())
    }

    @Test fun malformedOrOutOfRangeVotesDoNotReplaceLocalMatching() {
        for (invalid in listOf(response(until = now.toString()), response(until = (now + 259_200_001).toString()),
            response(until = """"${now + 1}""""), response(topics = "null"), response(topics = "{}"),
            response(topics = """{"workout":"0.8"}"""), response(topics = """{"workout":0.86}"""),
            response(topics = """{"workout":0.7,"unknown":0.6}"""),
            response(topics = """{"workout":0.7,"rock":0.6,"pop":0.5,"jazz":0.3}"""))) {
            assertNull(cached(source = invalid).waveAnalysisJson)
        }
        val row = playlist.copy(name = "Рок")
        val direct = index.weights(row.name)
        assertEquals(1.0, direct.getValue("rock"), 0.0)
        for (raw in listOf(null, "broken", "x".repeat(1025), cached().waveAnalysisJson)) {
            val changed = row.copy(waveAnalysisJson = raw)
            assertEquals(direct, PlaylistAnalysis.weights(index, changed, refs, now, scope))
            assertTrue(PlaylistAnalysis.weights(index, changed.copy(ownerNamed = false), refs, now, scope).isEmpty())
        }
    }

    @Test fun onlyConfirmedMembershipOnTheRequestedPageCanSupplementLibraryTracks() {
        val saved = cached(playlist.copy(ownerNamed = false))
        val rows = refs.map { PlaylistWaveMember("local", it) } + PlaylistWaveMember("import", "extra")
        val answers = (refs + "extra").map { WaveSuitabilityEntity(scope.profile, it, "workout", WaveFit.STRONG) }
        fun verified(owner: PlaylistAnalysis.Scope?, members: List<String>, at: Long): PlaylistWaveWeights {
            val weights = PlaylistAnalysis.weights(index, saved, members, at, owner)
            return PlaylistWaveWeights.combine(mapOf("local" to weights), rows, answers, setOf("local"))
        }
        val current = verified(scope, refs, now)
        assertEquals(listOf("local"), current.confirmedPlaylists(refs))
        assertEquals(listOf("local"), current.confirmedPlaylists(refs.takeLast(1)))
        assertTrue(current.confirmedPlaylists(listOf("extra")).isEmpty())
        assertTrue(verified(null, refs, now).confirmedPlaylists(refs).isEmpty())
        assertTrue(verified(scope.copy(user = "other"), refs, now).confirmedPlaylists(refs).isEmpty())
        assertTrue(verified(scope, refs.drop(1), now).confirmedPlaylists(refs).isEmpty())
        assertTrue(verified(scope, refs, now + 10000).confirmedPlaylists(refs).isEmpty())
        assertTrue(PlaylistWaveWeights.combine(mapOf("local" to mapOf("workout" to 1.0)), rows, answers)
            .confirmedPlaylists(refs).isEmpty())
    }

    @Test fun readOnlyResultsNeverPromoteImportedTitlesAndManualAnswersWin() {
        val row = playlist.copy(name = "Рок", ownerNamed = false)
        val proof = PlaylistAnalysis.digest(row.name + "\n" + refs.sorted().joinToString("\n"))
        val saved = cached(row, source = response(proof = proof))
        val weights = PlaylistAnalysis.weights(index, saved, refs, now, scope)
        assertEquals(.74, weights.getValue("workout"), 0.0)
        assertFalse("rock" in weights)
        assertTrue(PlaylistAnalysis.weights(index, saved, refs, now, null).isEmpty())
        assertTrue(PlaylistAnalysis.weights(index, saved, refs, now + 10000, scope).isEmpty())
        assertEquals(1.0, PlaylistAnalysis.weights(index, saved.copy(ownerNamed = true), refs, now, null)
            .getValue("rock"), 0.0)
        val votes = listOf(WaveSuitabilityEntity("profile", refs[0], "workout", WaveFit.NO),
            WaveSuitabilityEntity("profile", refs[1], "workout", WaveFit.STRONG))
        val result = PlaylistWaveWeights.combine(mapOf("list" to weights), refs.map { PlaylistWaveMember("list", it) }, votes)
        assertTrue(result.rejects(refs[0], "workout"))
        assertEquals(mapOf(refs[1] to 1.25), result.forTheme("workout"))
    }
}
