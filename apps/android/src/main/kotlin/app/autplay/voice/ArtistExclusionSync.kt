package app.autplay.voice

import android.content.Context
import app.autplay.application.artist.ArtistExclusions
import app.autplay.application.artist.ExclusionArtist
import app.autplay.work.PortableAccountWork
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** After Room commits, dismissing the dialog must not cancel the outbox wakeup. */
internal suspend fun ArtistExclusions.saveAndSchedule(
    context: Context,
    profile: String?,
    artist: ExclusionArtist,
    excluded: Boolean,
    valid: () -> Boolean,
) {
    setExcluded(profile, artist, excluded, valid)
    val account = artist.account ?: return
    if (profile == null) return
    withContext(NonCancellable) {
        try {
            PortableAccountWork.enqueue(context, account, profile)
        } catch (_: Exception) {
            // The durable edit remains pending. The next normal foreground pass will retry.
        }
    }
}
