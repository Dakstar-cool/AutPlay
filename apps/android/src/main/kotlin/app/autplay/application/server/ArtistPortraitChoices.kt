package app.autplay.application.server

internal data class ArtistPortraitTarget(val id: String, val musicbrainz: Boolean)

internal data class ArtistPortraitCover(val trackRefId: String, val sha256: String, val title: String)

internal data class ArtistPortraitAccess(val canEdit: Boolean, val locked: Boolean)

internal data class ArtistPortraitChoices(
    val items: List<ArtistPortraitCover>,
    val nextOffset: Int?,
    val locked: Boolean,
)
