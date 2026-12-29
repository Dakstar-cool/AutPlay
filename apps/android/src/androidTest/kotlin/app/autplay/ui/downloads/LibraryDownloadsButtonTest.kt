package app.autplay.ui.downloads

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.DownloadService
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import app.autplay.R
import app.autplay.application.download.DownloadIntentRepository
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.DownloadIntentEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.settings.NonSecretSettings
import app.autplay.download.CollectionDownloadStore
import app.autplay.download.PendingBatch
import app.autplay.ui.AutPlayAdaptiveShell
import app.autplay.ui.AutPlayTheme
import app.autplay.ui.UiDestination
import app.autplay.ui.rememberAutPlayNavigationState
import app.autplay.ui.settings.SettingsProductScreen
import app.autplay.work.CatalogDownloadProgress
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class LibraryDownloadsButtonTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun oneButtonKeepsItsLabelTargetAndBoundsAtDoubleFontScale() {
        val status = mutableStateOf<DownloadStatus?>(null)
        val artistCount = mutableStateOf(0)
        val visits = mutableListOf<UiDestination>()
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp))) {
                AutPlayTheme(interfaceAnimationsEnabled = false) {
                    CompositionLocalProvider(
                        LocalDensity provides Density(LocalDensity.current.density, 2f),
                        LocalLibraryDownloadStatus provides status.value,
                    ) {
                        AutPlayAdaptiveShell(UiDestination.Library, { visits += it }, canNavigateBack = true,
                            activeArtistDownloadCount = artistCount.value) { _, _, _ -> }
                    }
                }
            }
        }
        val button = compose.onNodeWithTag("library-downloads")
        val initial = button.getUnclippedBoundsInRoot()
        val transitions = listOf(null, DownloadStatus.Requested, DownloadStatus.Queued, DownloadStatus.Running,
            DownloadStatus.Paused, DownloadStatus.Failed, null)
        for (next in transitions) {
            compose.runOnIdle {
                status.value = next
                artistCount.value = if (next == DownloadStatus.Running || next == DownloadStatus.Paused) 2 else 0
            }
            compose.onAllNodesWithContentDescription(context.getString(R.string.nav_downloads)).assertCountEquals(1)
            compose.onNodeWithTag("active-artist-downloads").assertDoesNotExist()
            button.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            button.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
            assertEquals(initial, button.getUnclippedBoundsInRoot())
            assertEquals(next?.let { context.getString(it.label) },
                button.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
            button.performClick()
        }
        compose.runOnIdle { assertEquals(transitions.map { UiDestination.Downloads }, visits) }
    }

    @Test fun libraryAndSettingsOpenTheSameQueueAndBackRestoresTheSource() {
        val album = PendingBatch("album-id", "release", "An album", false)
        val progress = CatalogDownloadProgress("downloading", 8, 6, 2, 0)
        val worker = WorkInfo(id = UUID.randomUUID(), state = WorkInfo.State.RUNNING,
            tags = emptySet(), progress = progress.asData())
        val batch = mutableStateOf(batchDownload(album, listOf(worker)))
        val preparing = mutableStateOf(emptySet<String>())
        compose.setContent {
            AutPlayTheme {
                val navigation = rememberAutPlayNavigationState(UiDestination.Library)
                CompositionLocalProvider(LocalLibraryDownloadStatus provides batch.value?.status,
                    LocalPreparingDownloads provides preparing.value) {
                    AutPlayAdaptiveShell(navigation.current, navigation::navigate,
                        canNavigateBack = navigation.canNavigateBack, onNavigateBack = { navigation.navigateBack() }
                    ) { destination, padding, _ ->
                        when (destination) {
                            UiDestination.Settings -> Column(Modifier.padding(padding).verticalScroll(rememberScrollState())) {
                                SettingsProductScreen(NonSecretSettings(), {}, {}, {}, {}, {}, {},
                                    onNavigate = navigation::navigate, page = destination)
                            }
                            UiDestination.Downloads -> DownloadsScreen(emptyList(), null, false,
                                DownloadsUiActions(), padding, batches = listOfNotNull(batch.value))
                            else -> Unit
                        }
                    }
                }
            }
        }
        val button = compose.onNodeWithTag("library-downloads")
        val back = compose.onNodeWithContentDescription(context.getString(R.string.action_back))
        val queue = compose.onNodeWithTag("downloads-list")
        button.performClick()
        button.assertDoesNotExist()
        queue.assertIsDisplayed()
        compose.onNodeWithText("An album").assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.download_catalog_processed, 2, 8)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.downloads_empty)).assertDoesNotExist()
        back.performClick()
        button.assertIsDisplayed()
        compose.runOnIdle { batch.value = null }
        compose.onNodeWithTag("open-profile-settings").performClick()
        val settings = compose.onNodeWithTag("settings-row-downloads")
        settings.performScrollTo().performClick()
        queue.assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.downloads_empty)).assertIsDisplayed()
        compose.runOnIdle { preparing.value = setOf("track") }
        compose.onNodeWithText(context.getString(R.string.library_download_preparing)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.downloads_empty)).assertDoesNotExist()
        compose.runOnIdle { preparing.value = emptySet() }
        back.performClick()
        settings.performScrollTo().assertIsDisplayed()
        back.performClick()
        button.assertIsDisplayed()
    }

    @UnstableApi
    @Test fun retryUpdatesTheOlderRoomRowAndTheButtonFollowsIt() = runBlocking {
        val name = "retry-${UUID.randomUUID()}.db"
        val db = AutPlayDatabase.open(context, name)
        val commands = mutableListOf<String?>()
        val recorder = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun startService(service: Intent): ComponentName? {
                commands += service.action
                return service.component
            }
        }
        try {
            val repo = DownloadIntentRepository(recorder, db)
            val profile = UUID.randomUUID().toString()
            val ref = UUID.randomUUID().toString()
            db.libraryDao().upsertTrackRef(UserTrackRefEntity(ref, null, null, null, "UNRESOLVED",
                "Track", "Artist", null, 120_000, null, "LOCAL_ONLY", null, 0, 1, 1, null, profile))
            fun failure(time: Long) = DownloadIntentEntity("job-$time", ref, UUID.randomUUID().toString(),
                "transfer-$time", "USER_DOWNLOAD", "DIRECT_ORIGINAL", "VAULT_ONLY", "FAILED",
                null, time, time, null, profile)
            db.localAudioDao().upsertDownloadIntent(failure(1))
            db.localAudioDao().upsertDownloadIntent(failure(2))
            val rows = repo.observePresentation(profile)
            assertEquals("job-2", rows.first().currentDownloadsByTrack().getValue(ref).stableId)
            repo.retry("job-1", profile, 3)
            assertEquals(listOf(DownloadService.ACTION_ADD_DOWNLOAD), commands)
            val history = rows.first()
            assertEquals(listOf("job-2", "job-1"), history.map { it.stableId })
            val selected = history.currentDownloadsByTrack().getValue(ref)
            assertEquals(3L, selected.updatedAtMs)
            assertEquals("transfer-1", selected.transferId)
            assertEquals(DownloadStatus.Requested, libraryDownloadStatus(listOf(selected), emptySet(), emptyList(), emptyList()))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun offlinePhoneRetrySurvivesReopeningWithoutLosingThePreviousRefs() = runBlocking {
        val prefsName = "phone-retry-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(prefsName, mode)
        }
        try {
            val store = CollectionDownloadStore(isolated)
            val refs = setOf("ref")
            store.begin("p:u:library_track:ref:false", "vault", refs, 0, vaultStage = true)
            store.setPhoneRequested("vault", true)
            store.finish("vault", refs, 1, 0, vaultStage = true)
            val phone = store.phoneOperation("vault")
            store.finish(phone, refs, 0, 0)
            val none = emptyList<PendingBatch>()
            assertEquals(none, store.pendingBatches("p", "u").first())
            store.setPhoneRequested("vault", false)
            store.setPhoneRequested("vault", true)
            val restored = CollectionDownloadStore(isolated)
            assertEquals(refs, restored.result(phone)?.refs)
            assertEquals(none, restored.pendingBatches("other", "u").first())
            assertEquals(none, restored.pendingBatches("p", "other").first())
            val target = restored.pendingBatches("p", "u").first().single()
            assertEquals(PendingBatch(phone, "library_track", null, true, "ref"), target)
            val waiting = WorkInfo(id = UUID.randomUUID(), state = WorkInfo.State.ENQUEUED, tags = emptySet())
            assertEquals(DownloadStatus.Queued, batchDownload(target, listOf(waiting))?.status)
            restored.finish(phone, refs, 0, 0)
            assertEquals(none, restored.pendingBatches("p", "u").first())
            restored.setPhoneRequested("vault", true)
            assertEquals(target, restored.pendingBatches("p", "u").first().single())
            restored.setPhoneRequested("vault", false)
            assertEquals(none, restored.pendingBatches("p", "u").first())
        } finally {
            context.deleteSharedPreferences(prefsName)
        }
    }

    @Test fun albumQueueDistinguishesDelayedWorkerFailureAndCompletion() {
        val album = PendingBatch("op", "library_release", "Local album", false)
        fun work(state: WorkInfo.State) = WorkInfo(id = UUID.randomUUID(), state = state, tags = emptySet())
        assertEquals(DownloadStatus.Queued, batchDownload(album, listOf(work(WorkInfo.State.SUCCEEDED),
            work(WorkInfo.State.ENQUEUED)))?.status)
        assertEquals(DownloadStatus.Failed, batchDownload(album, listOf(work(WorkInfo.State.FAILED)))?.status)
        assertNull(batchDownload(album, listOf(work(WorkInfo.State.SUCCEEDED))))
        assertNull(batchDownload(album, listOf(work(WorkInfo.State.CANCELLED))))
    }
}
