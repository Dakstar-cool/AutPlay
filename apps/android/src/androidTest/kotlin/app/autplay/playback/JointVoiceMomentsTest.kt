package app.autplay.playback

import android.Manifest
import android.content.pm.PackageManager
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.room3.useWriterConnection
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.application.library.MomentRepository
import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.recommendation.PersonalWaveQueue
import app.autplay.application.voice.VoiceParser
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.LocalId
import app.autplay.voice.VoiceActions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Final text reaches the production dispatcher. No recognizer, audio input or hardware key is used. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class JointVoiceMomentsTest {
    @Test fun textOpensVaultMomentsAndStalePauseCannotFollowTheRecording(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName == "app.autplay.qa.cold119")
        val settings = applicationNonSecretSettingsStore(context)
        suspend fun checkVoiceOff() {
            assertFalse(settings.playerControls.first().voiceEnabled)
            assertEquals(PackageManager.PERMISSION_DENIED, context.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
        }
        checkVoiceOff()
        withJointVault { f ->
            val db = f.database
            val queue = db.queueDao()
            val binding = f.binding()
            val profile = binding.serverProfileId.value
            val ref = f.tracks.first()
            val moments = MomentRepository(db, profile)
            val name = "Быстрый круг"
            val source = loadMomentSource(context, profile, ref, null, 0, null)
            assertEquals(SelectedAudioSource.VAULT_STREAM, source.source.source)
            assertEquals("vault:${f.audioIds.first()}", source.version)
            val first = MomentClip(source.version, 2_000, 18_000)
            val second = MomentClip(source.version, 22_000, 33_000)
            val id = moments.createWithMoment(name, MomentMode.SETS, 3, ref, first)
            try {
                moments.save(id, ref, second)
                val actions = VoiceActions(context, f.owner, PersonalWaveQueue(db), null) { emptySet() }
                suspend fun capture(): VoiceTarget {
                    val active = checkNotNull(queue.activeSnapshotOnce())
                    val state = PlaybackRuntimeState.state.value
                    assertEquals(profile, active.serverProfileId)
                    assertEquals(active.queueSnapshotId, state.queueSnapshotId)
                    assertEquals(active.currentEntryId, state.queueEntryId)
                    assertEquals(ref, state.localUserTrackRefId)
                    return VoiceTarget(binding, ActiveQueueContext.Loaded(active.queueSnapshotId,
                        active.currentEntryId, active.queueType, active.sourceContextId), ref, PlaybackRuntimeState.selection.get())
                }
                suspend fun send(text: String, captured: VoiceTarget? = null): String {
                    val target = captured ?: capture()
                    val intent = checkNotNull(VoiceParser.parse(text))
                    return withContext(Dispatchers.Main) {
                        actions.execute(target, intent, { true }) { _, _ -> error("Expected one exact playlist match") }
                    }
                }
                val answer = send("Включи плейлист $name")
                val active = checkNotNull(queue.activeSnapshotOnce())
                assertEquals(answer, "moments:$id", active.sourceContextId)
                assertEquals("PLAYLIST", active.queueType)
                assertEquals("MOMENT", active.listeningContext)
                val entries = queue.entries(active.queueSnapshotId, 3)
                assertEquals(listOf(first.encode(), second.encode()), entries.map { it.moment })
                assertTrue(entries.all { it.localUserTrackRefId == ref })
                val (a, b) = entries.map { it.queueEntryId }
                assertNotEquals(a, b)

                suspend fun playing(entry: String, length: Long, after: Long = 0L) {
                    f.await("Vault moment $length advancing") {
                        val state = PlaybackRuntimeState.state.value
                        state.queueSnapshotId == active.queueSnapshotId && state.queueEntryId == entry &&
                            state.localUserTrackRefId == ref && state.isPlaying && state.playWhenReady &&
                            queue.activeSnapshotOnce()?.currentEntryId == entry && f.main {
                                checkNotNull(f.controller).run {
                                    currentMediaItem?.mediaId == entry && isPlaying && duration == length &&
                                        currentPosition in (after + 1) until length && playerError == null
                                }
                            }
                    }
                }
                playing(a, 16_000)
                assertEquals(context.getString(R.string.voice_action_paused), send("Пауза"))
                f.await("first clip paused") { f.main { f.controller?.playWhenReady == false } }
                f.owner.dispatch(PlaybackCommand.SeekTo(5_000, LocalId(a)))
                f.await("relative seek inside first clip") {
                    f.main {
                        checkNotNull(f.controller).run {
                            currentMediaItem?.mediaId == a && duration == 16_000L && !playWhenReady &&
                                playbackState == Player.STATE_READY && currentPosition in 4_900L..5_100L
                        }
                    }
                }
                assertEquals(context.getString(R.string.voice_action_resumed), send("Продолжи"))
                playing(a, 16_000, after = 5_000)
                val old = capture()
                send("Следующий")
                playing(b, 11_000)
                val position = f.main { checkNotNull(f.controller).currentPosition }
                assertEquals(context.getString(R.string.voice_action_profile_queue_changed), send("Пауза", old))
                playing(b, 11_000, after = position)
                checkVoiceOff()
                f.main { checkNotNull(f.controller).seekToPreviousMediaItem() }
                playing(a, 16_000)
                assertEquals(entries.map { it.moment }, queue.entries(active.queueSnapshotId, 3).map { it.moment })
                assertEquals(MomentMode.SETS.name, moments.dao.playlist(profile, id)?.mode)
            } finally {
                queue.activeSnapshotOnce()?.takeIf { it.sourceContextId == "moments:$id" }?.let {
                    f.rememberSnapshot(LocalId(it.queueSnapshotId))
                }
                db.useWriterConnection { writer ->
                    for (sql in listOf("DELETE FROM moment_entry WHERE profile=? AND playlistId=?",
                        "DELETE FROM moment_playlist WHERE profile=? AND id=?")) {
                        writer.usePrepared(sql) { it.bindText(1, profile); it.bindText(2, id); it.step() }
                    }
                }
            }
        }
        checkVoiceOff()
    }
}
