package app.autplay.application.recommendation

import androidx.room3.withReadTransaction
import androidx.room3.withWriteTransaction
import app.autplay.BuildConfig
import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.WaveFit
import app.autplay.data.local.entity.WaveQuestionDisplayEntity
import app.autplay.data.local.entity.WaveQuestionEntity
import app.autplay.data.local.entity.WaveSuitabilityEntity
import app.autplay.data.security.BindingAuthorityWriteGate
import app.autplay.playback.PlaybackUiState
import java.util.UUID
import kotlin.random.Random

internal data class AudibleWaveTrack(val profile: String, val snapshot: String, val entry: String, val ref: String) {
    companion object {
        fun from(profile: String, player: PlaybackUiState): AudibleWaveTrack? {
            if (!player.isPlaying || !player.isPrepared || player.ended || player.unavailableReason != null ||
                player.listenExcludedFromTaste || player.sessionExcludedFromTaste) return null
            return AudibleWaveTrack(profile, player.queueSnapshotId ?: return null,
                player.queueEntryId ?: return null, player.localUserTrackRefId ?: return null)
        }
    }
}

// Compare the entire stored row in save(), even when the reference now points to another recording.
internal data class WavePrompt(val slot: WaveQuestionEntity, private val storedAnswer: WaveSuitabilityEntity?) {
    val answer = storedAnswer?.takeIf { it.recordingKey == slot.recordingKey }

    override fun toString() = "WavePrompt(<redacted>)"
}

internal object WaveQuestions {
    // Only QA builds exchange answers with Sona. Local questions and choices work in all builds.
    val pilot = BuildConfig.DEBUG && BuildConfig.APPLICATION_ID in setOf("app.autplay.qa", "app.autplay.qa.musicshare")
    private const val VERSION = "playlist-indirect-v1"

    internal fun displayed(slot: WaveQuestionEntity): WaveQuestionDisplayEntity? {
        if (slot.shownAtMs == null || slot.entry == null || slot.position == null || slot.position !in 8..10) return null
        return WaveQuestionDisplayEntity(slot.profile, slot.refId ?: return null, slot.recordingKey ?: return null)
    }

    // Ask only about a weak playlist association without a matching tag.
    // Sample the finished queue, so no track, version, artist or play order is changed.
    internal fun plan(
        previous: WaveQuestionEntity?, profile: String, snapshot: String, theme: String,
        entries: List<NewPlaybackQueueEntry>, keys: Map<String, String>, uncertain: Set<String>,
        random: Random = Random.Default, lastShown: WaveQuestionDisplayEntity? = previous?.let(::displayed),
    ): WaveQuestionEntity? {
        if (entries.size < 10 || previous?.snapshot == snapshot || previous != null && previous.profile != profile) return null
        if (lastShown != null && lastShown.profile != profile) return null
        val counts = entries.mapNotNull { keys[it.trackRefId.value] }.groupingBy { it }.eachCount()
        val candidates = (7..9).filter { index ->
            val entry = entries[index]
            val ref = entry.trackRefId.value
            val key = keys[ref] ?: return@filter false
            entry.sourceOrigin in setOf("WAVE", "RECOMMENDED") && ref in uncertain &&
                counts[key] == 1 && lastShown?.recordingKey != key
        }
        if (candidates.isEmpty()) return null
        val count = (previous?.eligibleQueues ?: 0L) + 1
        val index = if (count % 2L == 0L) candidates.random(random) else null
        val selected = index?.let { entries[it] }
        val ref = selected?.trackRefId?.value
        return WaveQuestionEntity(profile, snapshot, count, previous?.shownCount ?: 0L,
            previous?.answeredCount ?: 0L, selected?.queueEntryId?.value,
            ref, ref?.let(keys::get), theme, index?.plus(1))
    }

    /** Called once inside the transaction that activates a new tagged personal queue. */
    suspend fun schedule(
        db: AutPlayDatabase, profile: String, snapshot: String, theme: String,
        entries: List<NewPlaybackQueueEntry>, weights: PlaylistWaveWeights,
    ) {
        if (entries.size < 10 || theme !in MueWheel.axes && theme !in MueWheel.branches) return
        val ids = entries.map { it.trackRefId.value }
        val uncertain = ids.subList(7, 10).filterTo(mutableSetOf()) { ref ->
            val weight = weights.byTrack[ref]?.get(theme) ?: return@filterTo false
            weight > 0 && weight < 1 && !weights.answered(ref, theme)
        }
        if (uncertain.isEmpty()) return
        for (row in db.trackMetadataDao().waveMetadata(profile, uncertain.toList())) {
            val card = WheelCard.read(row) ?: continue
            if (theme in HomeWheelRanking.mixTags(card)) uncertain.remove(row.metadata.localUserTrackRefId)
        }
        if (uncertain.isEmpty()) return
        val dao = db.libraryDao()
        val marker = dao.waveQuestionDisplay(profile)
        val refs = if (marker == null || marker.refId in ids) ids else ids + marker.refId
        val keys = dao.questionTracks(profile, refs).associate { it.localUserTrackRefId to it.waveRecordingKey() }
        val lastShown = marker?.takeIf { keys[it.refId] == it.recordingKey }
        if (marker != null && lastShown == null) dao.clearWaveQuestionDisplay(profile)
        plan(dao.waveQuestion(profile), profile, snapshot, theme, entries, keys, uncertain, lastShown = lastShown)?.let {
            dao.setWaveQuestion(it)
        }
    }

    internal fun matches(slot: WaveQuestionEntity, track: AudibleWaveTrack, position: Long, theme: String?, key: String) =
        !slot.dismissed && slot.profile == track.profile && slot.snapshot == track.snapshot &&
            slot.entry == track.entry && slot.refId == track.ref && slot.theme == theme &&
            slot.recordingKey == key && position in 7L..9L && slot.position == position.toInt() + 1

    suspend fun current(db: AutPlayDatabase, track: AudibleWaveTrack): WavePrompt? =
        db.withReadTransaction { readPrompt(db, track) }

    private suspend fun readPrompt(db: AutPlayDatabase, track: AudibleWaveTrack): WavePrompt? {
        val dao = db.libraryDao()
        val slot = dao.waveQuestion(track.profile) ?: return null
        if (slot.snapshot != track.snapshot || slot.entry != track.entry || slot.dismissed) return null
        val snapshot = db.queueDao().activeSnapshotForEntry(track.entry) ?: return null
        if (snapshot.queueSnapshotId != track.snapshot || snapshot.currentEntryId != track.entry ||
            (snapshot.serverProfileId ?: "legacy-unscoped") != track.profile ||
            snapshot.sessionExcludedFromTaste || snapshot.activeListenExcludedFromTaste) return null
        val entry = db.queueDao().entry(track.entry) ?: return null
        if (entry.localUserTrackRefId != track.ref || entry.sourceOrigin !in setOf("WAVE", "RECOMMENDED")) return null
        val item = dao.questionTracks(track.profile, listOf(track.ref)).singleOrNull() ?: return null
        val key = item.waveRecordingKey()
        if (!matches(slot, track, entry.position, PersonalWaveSession.genreOf(snapshot.sourceContextId), key)) return null
        // A reply may have reached another reference since scheduling. Never edit it through this slot.
        if (dao.hasOtherWaveAnswer(track.profile, track.ref, slot.theme, key)) return null
        return promptForSlot(slot, dao.waveAnswer(track.profile, track.ref, slot.theme))
    }

    internal fun promptForSlot(slot: WaveQuestionEntity, answer: WaveSuitabilityEntity?): WavePrompt? {
        if (slot.dismissed || slot.recordingKey == null) return null
        if (answer != null) {
            // A pre-31 answer belongs to this reference. Never reinterpret it as a different recording.
            if (answer.profile != slot.profile || answer.refId != slot.refId || answer.theme != slot.theme ||
                answer.recordingKey == null) return null
            if (answer.recordingKey == slot.recordingKey &&
                (slot.shownAtMs == null || answer.shownAtMs != slot.shownAtMs)) return null
        }
        return WavePrompt(slot, answer)
    }

    suspend fun show(db: AutPlayDatabase, track: AudibleWaveTrack, stillPlaying: () -> Boolean): WavePrompt? = BindingAuthorityWriteGate.serialized {
        db.withWriteTransaction {
            val prompt = readPrompt(db, track) ?: return@withWriteTransaction null
            if (!stillPlaying()) return@withWriteTransaction null
            if (prompt.slot.shownAtMs != null) return@withWriteTransaction prompt
            val slot = prompt.slot.copy(shownAtMs = System.currentTimeMillis(), shownCount = prompt.slot.shownCount + 1)
            db.libraryDao().setWaveQuestion(slot)
            db.libraryDao().setWaveQuestionDisplay(requireNotNull(displayed(slot)))
            prompt.copy(slot = slot)
        }
    }

    internal fun change(
        prompt: WavePrompt, choice: WaveFit?, now: Long, eventId: String,
    ): WavePrompt {
        val slot = prompt.slot
        require(slot.shownAtMs != null && !slot.dismissed)
        if (choice == prompt.answer?.choice) return prompt
        val answer = choice?.let {
            WaveSuitabilityEntity(slot.profile, requireNotNull(slot.refId), slot.theme, it, slot.recordingKey,
                eventId, now, slot.shownAtMs, VERSION, slot.position)
        }
        val delta = when {
            answer == null -> -1
            prompt.answer == null -> 1
            else -> 0
        }
        return WavePrompt(slot.copy(answeredCount = slot.answeredCount + delta), answer)
    }

    /** Compare the displayed event with the current row. A QA outbox update shares this transaction. */
    suspend fun save(
        db: AutPlayDatabase, track: AudibleWaveTrack, expected: WavePrompt, choice: WaveFit?,
        dismiss: Boolean = false, stillPlaying: () -> Boolean, queue: WaveAnswerQueue? = null,
    ): WavePrompt? = BindingAuthorityWriteGate.serialized {
        val active = if (!dismiss && pilot && expected.slot.recordingKey?.startsWith("s:") == true) {
            queue?.activeForSave(db)
        } else null
        db.withWriteTransaction {
            val prompt = readPrompt(db, track) ?: return@withWriteTransaction null
            if (prompt != expected || !stillPlaying()) return@withWriteTransaction null
            val dao = db.libraryDao()
            if (dismiss) {
                dao.setWaveQuestion(prompt.slot.copy(dismissed = true))
                return@withWriteTransaction null
            }
            val now = System.currentTimeMillis()
            val eventId = UUID.randomUUID().toString()
            val updated = change(prompt, choice, now, eventId)
            if (updated != prompt) {
                val recorded = active != null &&
                    requireNotNull(queue).recordInTransaction(active, prompt, updated, eventId, now)
                val recording = prompt.slot.recordingKey
                if (!recorded && pilot && recording != null && recording.startsWith("s:") &&
                    db.waveAnswerQueueDao().containsTarget(track.profile, recording.removePrefix("s:"), prompt.slot.theme)
                ) {
                    // A retryable credential or projection failure must leave both sides untouched.
                    error("WAVE_ANSWER_QUEUE_UNAVAILABLE")
                }
                if (updated.answer != null) dao.setWaveSuitability(updated.answer)
                else if (prompt.answer != null) dao.clearWaveSuitability(track.profile, track.ref, prompt.slot.theme)
                dao.setWaveQuestion(updated.slot)
            }
            updated
        }
    }
}
