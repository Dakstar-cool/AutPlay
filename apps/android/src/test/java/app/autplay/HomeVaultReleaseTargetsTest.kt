package app.autplay

import app.autplay.application.library.CoreReleaseSummary
import app.autplay.application.library.editionTargetId
import java.time.LocalDate
import app.autplay.data.local.dao.HomeVaultReleaseRow
import app.autplay.ui.HomeReleaseStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeVaultReleaseTargetsTest {
    private val mbid = "02000000-0000-4000-8000-000000000001"
    private val edition = HomeVaultReleaseRow(mbid, "edition", null)
    private val metadata = HomeVaultReleaseRow(mbid, null, """{
        "revision":1,"state":"READY","fields":{"album":"North","mb_release_id":"$mbid"},
        "album_group_v1":{"schema_version":1,"provider":"MUSICBRAINZ","release_id":"$mbid",
            "key":"musicbrainz:release:$mbid","title":"North","album_artist":"Amber Ridge",
            "release_date":"2026-12-24","disc_number":1,"track_number":1,
            "evidence":{"source":"MUSICBRAINZ","source_id":"musicbrainz:release:$mbid",
                "locked":false,"normalization_version":"v1","observed_at":"2026-12-24T10:00:00Z"}}
    }""")

    @Test fun onlyConfirmedVaultEditionsCanOpenEvenWhenTheLibraryClaimsOwnership() {
        val card = CoreReleaseSummary("local", "North", "Amber Ridge", "2026-12", ownedTrackCount = 1, mbid = mbid)
        val duplicate = card.copy(stableId = "catalog", catalogueOnly = true, fromSubscription = true)
        val newer = card.copy(stableId = "pending", releaseDateText = "2026-12-29", mbid = "elsewhere")
        val recent = listOf(newer, duplicate, card, card.copy(mbid = null))
        val hidden = deliveredHomeReleases(recent, listOf(duplicate), emptyMap(), listOf(card), emptyList())
        assertTrue(hidden.cards.isEmpty() && hidden.lastRelease == null)
        val targets = verifiedVaultTargets(listOf(edition.copy(trackRef = "vault-track")))
        val result = deliveredHomeReleases(recent, emptyList(), targets, listOf(card), emptyList())
        val visible = result.cards.single()
        assertEquals(editionTargetId("edition"), visible.stableId)
        assertEquals("vault-track", visible.artworkTrackId)
        assertEquals("2026-12", visible.releaseDateText)
        assertTrue(!visible.catalogueOnly && visible.fromSubscription)
    }

    @Test fun noVaultMatchesPreserveTheCatalogueStatusEvenBeforeTheFirstArtistArrives() {
        val missing = CoreReleaseSummary("pending", "North", "Amber Ridge", "2026-12", mbid = mbid, catalogueOnly = true)
        for (candidates in listOf(emptyList(), listOf(missing))) {
            for (status in HomeReleaseStatus.entries) {
                val result = deliveredHomeReleases(candidates, candidates, emptyMap(), emptyList(), emptyList(), status)
                assertEquals(if (status == HomeReleaseStatus.Ready) HomeReleaseStatus.Empty else status, result.status)
                assertTrue(result.cards.isEmpty() && result.lastRelease == null)
            }
        }
    }

    @Test fun latestPlayableFallbackSkipsUnavailableNewerReleases() {
        val card = CoreReleaseSummary(mbid, "North", "Amber Ridge", "2026-11", mbid = mbid, catalogueOnly = true)
        val newer = card.copy(stableId = "pending", releaseDateText = "2026-12-01", mbid = "elsewhere")
        val latest = newer.copy(stableId = "latest", releaseDateText = "2026-12-29")
        val feed = releaseFeedOn(listOf(latest, newer, card), LocalDate.parse("2026-12-29"), 6)
        val result = deliveredHomeReleases(feed.editions, feed.previous,
            verifiedVaultTargets(listOf(edition)), emptyList(), emptyList(), HomeReleaseStatus.Updating)
        assertTrue(result.cards.isEmpty())
        assertEquals(HomeReleaseStatus.Ready, result.status)
        assertEquals("2026-11", result.lastRelease?.releaseDateText)
        assertEquals(editionTargetId("edition"), result.lastRelease?.stableId)
    }

    @Test fun exactEditionWinsOnceAndAmbiguousCopiesStayInTheCatalogue() {
        val rows = listOf(metadata, edition, edition)
        assertEquals(mapOf(mbid to editionTargetId("edition")), vaultReleaseTargets(rows))
        val conflict = rows + edition.copy(editionId = "another")
        assertTrue(vaultReleaseTargets(conflict).isEmpty())
        assertTrue(vaultReleaseTargets(conflict.reversed()).isEmpty())
    }

    @Test fun onlyCoherentMusicBrainzEvidenceCanSubstituteForAnEditionProjection() {
        val document = requireNotNull(metadata.metadata)
        val invalid = listOf(
            metadata.copy(metadata = "broken"),
            metadata.copy(mbid = "different"),
            metadata.copy(metadata = document.replace("\"album\":\"North\"", "\"album\":null")),
            metadata.copy(metadata = document.replace("\"schema_version\":1", "\"schema_version\":2")),
            metadata.copy(metadata = document.replace("musicbrainz:release:", "other:release:")),
        )
        assertTrue(vaultReleaseTargets(invalid).isEmpty())
        assertEquals(mapOf(mbid to "metadata-album:musicbrainz:release:$mbid"), vaultReleaseTargets(invalid + metadata))
    }
}
