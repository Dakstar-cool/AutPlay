package app.autplay.playback

import app.autplay.BuildConfig
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Independently selectable from Stream connection timing. Only the side-by-side QA build opts in. */
internal val overlapPlaybackStartup: Boolean
    get() = BuildConfig.DEBUG && BuildConfig.OVERLAP_PLAYBACK_STARTUP

/** The economy loader may first ask for its factory on a Media3 worker thread. */
internal fun <T> startupResource(defer: Boolean, create: () -> T): Lazy<T> =
    if (defer) lazy(create) else lazyOf(create())

/**
 * Start only the local cover read concurrently, after queue eligibility has been checked.
 * Both operations belong to the resolution job and must finish before publication.
 */
internal suspend fun <T> preparePlaybackSource(
    overlap: Boolean,
    artwork: suspend () -> ByteArray?,
    resolve: suspend () -> T,
): Pair<ByteArray?, T> {
    if (!overlap) return artwork() to resolve()
    return coroutineScope {
        val cover = async { artwork() }
        val source = resolve()
        cover.await() to source
    }
}
