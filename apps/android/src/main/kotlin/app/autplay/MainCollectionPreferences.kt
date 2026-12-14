package app.autplay

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import app.autplay.application.artist.ArtistSummary
import app.autplay.application.portableaccount.PortableAccountDataCodec
import app.autplay.application.portableaccount.PortableAccountDataRepository
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.CollectionFavoriteState
import app.autplay.data.local.CollectionPreferenceEvent
import app.autplay.data.local.artistPreferenceTarget
import app.autplay.data.local.observeCollectionFavoriteState
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import app.autplay.ui.core.LibrarySection
import app.autplay.work.PortableAccountWork

internal class MainCollectionPreferences(
    private val context: Context,
    private val database: AutPlayDatabase,
    private val portable: PortableAccountDataRepository,
    val accountId: String?,
    private val profileId: String?,
    private val saved: CollectionFavoriteState,
) {
    val favorites: List<CollectionPreferenceEvent> get() = saved.favorites
    val owner: String get() = accountId ?: PortableAccountDataRepository.STANDALONE_PROFILE

    fun detail(section: LibrarySection, id: String): DetailTarget? {
        return when (section) {
            LibrarySection.Albums, LibrarySection.Artists -> {
                val artist = section == LibrarySection.Artists
                if (id.startsWith("mb:")) {
                    val kind = if (artist) DetailKind.CatalogArtistTracks else DetailKind.CatalogRelease
                    DetailTarget(kind, id.removePrefix("mb:"), favorites.firstOrNull { it.route == id }?.label)
                } else DetailTarget(if (artist) DetailKind.Artist else DetailKind.Release, id)
            }
            LibrarySection.Playlists -> DetailTarget(DetailKind.Playlist, id)
            else -> null
        }
    }

    fun target(
        detail: DetailTarget?,
        artist: ArtistSummary?,
        albumId: String?,
        releaseMbid: String?,
        artistMbid: String?,
        libraryArtistId: String?,
    ): Pair<String, String>? = when (detail?.kind) {
        DetailKind.Artist -> artist?.let {
            "artist" to (saved.artistKeysByRoute[detail.stableId]
                ?: favorites.firstOrNull { row -> row.kind == "artist" && row.route == detail.stableId }?.target
                ?: artistMbid?.let { id -> "mb:$id" } ?: artistPreferenceTarget(it))
        }
        DetailKind.Release -> albumId?.let { localId ->
            // Metadata can attach an MBID after a local like. Remove that original event by its own key.
            val savedAlbum = favorites.firstOrNull { it.kind == "album" && (it.target == localId || it.route == localId) }
            "album" to (savedAlbum?.target ?: releaseMbid?.let { id -> "mb:$id" } ?: localId)
        }
        DetailKind.CatalogRelease -> "album" to "mb:${detail.stableId}"
        DetailKind.CatalogArtistTracks -> {
            val id = "mb:${detail.stableId}"
            val favorite = favorites.firstOrNull { it.kind == "artist" &&
                (it.target == id || libraryArtistId != null && it.route == libraryArtistId) }
            "artist" to (favorite?.target ?: id)
        }
        else -> null
    }

    fun liked(preference: Pair<String, String>?): Boolean? =
        preference?.let { (kind, target) -> favorites.any { it.kind == kind && it.target == target } }

    suspend fun record(preference: Pair<String, String>, detail: DetailTarget?, label: String?, liked: Boolean,
        libraryArtistId: String? = null) {
        val (kind, target) = preference
        val event = CollectionPreferenceEvent(
            owner = owner,
            kind = kind,
            target = target,
            liked = liked,
            route = when (detail?.kind) {
                DetailKind.CatalogRelease, DetailKind.CatalogArtistTracks -> target
                else -> detail?.stableId
            },
            label = label ?: detail?.label ?: favorites.firstOrNull { it.kind == kind && it.target == target }?.label,
        )
        if (kind == "artist" && accountId != null) {
            val route = if (detail?.kind == DetailKind.Artist) detail.stableId else libraryArtistId
            val alias = if (target.startsWith("mb:")) PortableAccountDataCodec.artistAlias(profileId, route) else null
            portable.setArtistPreference(accountId, event, System.currentTimeMillis(), listOfNotNull(alias))
            if (profileId != null) PortableAccountWork.enqueue(context, accountId, profileId)
        } else {
            database.collectionPreferences().record(event)
        }
    }
}

@Composable
internal fun rememberCollectionPreferences(context: Context, accountId: String?, profileId: String?): MainCollectionPreferences {
    val database = remember(context) { AutPlayRuntime.database(context) }
    val portable = remember(database) { PortableAccountDataRepository(database) }
    val owner = accountId ?: PortableAccountDataRepository.STANDALONE_PROFILE
    val favorites = key(database, owner, profileId) {
        remember { database.observeCollectionFavoriteState(owner, profileId) }.collectAsState(initial = CollectionFavoriteState()).value
    }
    return remember(context, database, portable, accountId, profileId, favorites) {
        MainCollectionPreferences(context, database, portable, accountId, profileId, favorites)
    }
}
