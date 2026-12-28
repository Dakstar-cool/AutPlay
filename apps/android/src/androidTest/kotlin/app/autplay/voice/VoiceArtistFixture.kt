package app.autplay.voice

import app.autplay.application.artist.ArtistExclusions
import app.autplay.application.artist.ExclusionArtist
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.ArtistCreditNameProjectionEntity
import app.autplay.data.local.entity.ArtistCreditProjectionEntity
import app.autplay.data.local.entity.ArtistProjectionEntity
import app.autplay.data.local.entity.CatalogArtistCreditLinkEntity
import app.autplay.data.local.entity.CatalogArtistCreditLinkOwnerEntity
import app.autplay.domain.LocalId

/** Only the guest is blocked. The lead artist and unrelated recordings remain playable. */
internal suspend fun AutPlayDatabase.excludeGuest(profile: String, ref: String): ExclusionArtist {
    fun id() = LocalId.random().value
    val recording = requireNotNull(libraryDao().trackRef(ref)?.serverRecordingId)
    val catalog = catalogProjectionDao()
    val credit = id()
    val scope = id()
    val lead = id()
    val guest = id()
    catalog.upsertArtists(listOf(lead, guest).map {
        ArtistProjectionEntity(id(), profile, it, it, null, null, null, null, "CONFIRMED", 1, 1)
    })
    catalog.upsertArtistCredits(listOf(ArtistCreditProjectionEntity(id(), profile, credit, "Duet", 1, 1)))
    catalog.upsertArtistCreditNames(listOf(
        ArtistCreditNameProjectionEntity(id(), profile, credit, lead, 0, "Lead", "", "PRIMARY"),
        ArtistCreditNameProjectionEntity(id(), profile, credit, guest, 1, "Guest", "", "PERFORMER"),
    ))
    catalog.upsertArtistCreditLinks(listOf(CatalogArtistCreditLinkEntity(
        id(), profile, "RECORDING", recording, credit, scope, 1, 1, true, 1, 1, 1)))
    catalog.upsertArtistCreditLinkOwners(listOf(CatalogArtistCreditLinkOwnerEntity(
        id(), profile, "RECORDING", recording, scope, recording)))
    val exclusions = ArtistExclusions(this)
    val choice = exclusions.artists(profile, ref).single { it.id == guest }
    exclusions.setExcluded(profile, choice, true)
    return choice
}
