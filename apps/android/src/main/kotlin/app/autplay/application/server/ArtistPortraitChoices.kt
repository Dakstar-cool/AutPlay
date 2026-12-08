package app.autplay.application.server

internal data class ArtistPortraitTarget(val id: String, val musicbrainz: Boolean)

internal data class ArtistPortraitCover(val trackRefId: String, val sha256: String, val title: String)

internal data class ArtistPortraitChoices(
    val items: List<ArtistPortraitCover>,
    val selectedSha256: String?,
    val nextOffset: Int?,
)
