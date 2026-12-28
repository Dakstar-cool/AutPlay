package app.autplay.application.library

import androidx.room3.withWriteTransaction
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.application.playback.OrdinaryQueueReplacementGuard
import app.autplay.application.playback.PlaybackPersistenceRepository
import app.autplay.application.recommendation.eligibleRecordings
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.preferCollections
import app.autplay.data.security.BindingAuthorityWriteGate
import app.autplay.domain.LocalId

internal class LibraryCollectionWave(private val database: AutPlayDatabase) {
    suspend fun start(
        binding: ClientEventBinding?,
        replacement: OrdinaryQueueReplacementGuard,
        vaultAvailable: Boolean,
        stillActive: () -> Boolean,
    ): LocalId? = BindingAuthorityWriteGate.serialized {
        database.withWriteTransaction {
            if (!stillActive()) return@withWriteTransaction null
            val profile = binding?.serverProfileId?.value
            val scope = profile ?: "legacy-unscoped"
            val library = database.libraryDao()
            val candidates = library.collectionWaveCandidates(scope, vaultAvailable, limit = 200)
            val owner = binding?.userId?.value ?: database.portableAccountDao().scope(scope)?.accountId ?: scope
            val now = System.currentTimeMillis()
            val preferred = database.preferCollections(owner, scope, candidates.map { it.trackRefId })
            val tracks = database.eligibleRecordings(scope, preferred, now, wave = true)
            if (tracks.isEmpty() || !stillActive()) return@withWriteTransaction null
            val localTracks = candidates.asSequence().filter { it.localAudio }.map { it.trackRefId }.toSet()
            val first = tracks.firstOrNull { it in localTracks } ?: tracks.first()
            val playbackOrder = listOf(first) + tracks.filterNot { it == first }
            val snapshot = LocalId.random()
            PlaybackPersistenceRepository(database).activateQueue(
                snapshotId = snapshot,
                entries = playbackOrder.map { NewPlaybackQueueEntry(LocalId.random(), LocalId(it), "WAVE", "LOCAL_THEN_VAULT", automatic = true) },
                queueType = "LIBRARY",
                sourceContextId = "library-collection-wave",
                serverProfileId = profile,
                listeningContext = "GENERAL",
                nowMs = now,
                ordinaryReplacementGuard = replacement,
            )
            snapshot
        }
    }
}
