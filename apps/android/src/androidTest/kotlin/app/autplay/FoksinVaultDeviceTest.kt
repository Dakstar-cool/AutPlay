package app.autplay

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.PackageInfoCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.autplay.data.security.AndroidKeystoreCredentialStore
import app.autplay.data.security.SessionCredentialEnvelope
import app.autplay.data.security.SessionCredentialEnvelopeCodec
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.download.CollectionDownloadStore
import app.autplay.ui.AppLanguage
import app.autplay.ui.AutPlayTheme
import app.autplay.ui.CatalogDownloadAction
import app.autplay.work.CatalogDownloadWorker
import app.autplay.work.DeferredWorkKind
import app.autplay.work.DeferredWorkRequest
import app.autplay.work.DeferredWorkSubject
import app.autplay.work.uniqueName
import java.io.File
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Production Compose buttons, WorkManager, HTTP and result persistence. No real Vault or audio. */
class FoksinVaultDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager by lazy { WorkManager.getInstance(context) }
    private val batches by lazy { CollectionDownloadStore(context) }
    private val output by lazy { File(context.cacheDir, "foksin-vault.json") }
    private val rows = JSONArray()
    private val report = JSONObject().put("transport", "loopback MockWebServer")
        .put("audioTransferred", false).put("steps", rows)

    private data class Target(val kind: String, val title: String, val ids: IntRange, val uuid: String = randomId()) {
        val tag get() = "download-$kind-$uuid"
        val total get() = ids.count()
        val scope get() = if (kind == "artist") "full-discography" else kind
    }

    private fun readTargets(): List<Target> {
        val source = File(context.cacheDir, "foksin-input.json")
        check(source.isFile && source.length() in 1..16_384L)
        val data = JSONObject(source.readText())
        val album = data.getInt("albumTracks")
        val discography = data.getInt("discographyTracks")
        val inAlbum = data.optBoolean("trackInAlbum", true)
        check(album in 1..discography && discography <= 100_000 && (inAlbum || album < discography))
        val track = if (inAlbum) 1 else album + 1
        fun label(key: String) = data.getString(key).trim().also {
            check(it.isNotBlank() && it.length <= 500 && it.none { c -> c.isISOControl() })
        }
        report.put("trackInAlbum", inAlbum).put("albumTracks", album).put("discographyTracks", discography)
        return listOf(
            Target("recording", label("track"), track..track),
            Target("release", label("album"), 1..album),
            Target("artist", label("artist"), 1..discography),
        )
    }

    @Test
    fun vaultOnly(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("foksinVault") == "true")
        check(context.packageName == "app.autplay.qa.musicshare")
        check(instrumentation.context.packageName == context.packageName + ".test")
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        check(PackageInfoCompat.getLongVersionCode(info) == 56L && info.versionName == "1.1.7")
        val settings = applicationNonSecretSettingsStore(context)
        val initial = settings.settings.first()
        check(initial.activeServerProfileId == null && initial.activeUserId == null && initial.m5Binding == null)
        val targets = readTargets()
        save("starting")
        for (partial in listOf(false, true)) {
            val profile = ServerProfileId(randomId())
            val user = UserId(randomId())
            val device = DeviceId(randomId())
            val token = "qa-foksin-" + randomId()
            val credentials = AndroidKeystoreCredentialStore(context)
            val catalogue = Catalogue(token, targets)
            val prefix = "${profile.value}:${user.value}:"
            val sync = DeferredWorkRequest(DeferredWorkKind.SYNC, DeferredWorkSubject.Device(device), profile).uniqueName()
            val portrait = "autplay-artist-portrait-${profile.value}-${user.value}-${targets.last().uuid}"
            val (track, album, artist) = targets
            MockWebServer().use { server ->
                server.dispatcher = catalogue
                server.start(InetAddress.getByName("127.0.0.1"), 0)
                try {
                    credentials.write(profile, SessionCredentialEnvelopeCodec.encode(SessionCredentialEnvelope(token, null, 0)))
                    settings.update(NonSecretSettings(
                        activeServerProfileId = profile, activeUserId = user, deviceId = device,
                        serverBaseUrl = "http://127.0.0.1:${server.port}", appLanguage = AppLanguage.English.storedValue,
                    ))
                    ActivityScenario.launch(ComponentActivity::class.java).use { activity ->
                        activity.onActivity { host ->
                            host.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            host.setContent {
                                CompositionLocalProvider(LocalContext provides localizedAppContext(host, AppLanguage.English)) {
                                    AutPlayTheme {
                                        Surface {
                                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
                                                for (target in targets) {
                                                    Text(target.title, maxLines = 1, modifier = Modifier.padding(top = 12.dp))
                                                    CatalogDownloadAction(target.kind, target.uuid, target.title)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        suspend fun run(target: Target, missing: Int? = null) {
                            step(prefix, catalogue, target, missing, partial)
                            val intents = AutPlayRuntime.database(context).localAudioDao()
                                .observeDownloadIntentsForProfile(profile.value, 1).first()
                            check(intents.isEmpty()) { "Vault-only click scheduled a device download" }
                        }
                        if (!partial) {
                            run(track)
                            run(album)
                            run(artist)
                            run(artist)
                        } else {
                            // One missing recording shared by the album and the full discography.
                            run(album, album.ids.last)
                            run(artist, album.ids.last)
                            run(album)
                            run(artist)
                        }
                        check(catalogue.saved == artist.ids.toSet())
                        check(catalogue.operations.size == 4 && catalogue.rejected == 0)
                        check(catalogue.files == 0)
                    }
                } finally {
                    catalogue.current?.release?.countDown()
                    val work = targets.mapNotNull { target ->
                        batches.operation("$prefix${target.scope}:${target.uuid}:false")
                    }.flatMap { listOf(it, batches.phoneOperation(it)) }.map { CatalogDownloadWorker.workName(it, true) }
                    try {
                        for (name in work + listOf(sync, portrait)) {
                            manager.cancelUniqueWork(name).result.get(10, TimeUnit.SECONDS)
                        }
                    } finally {
                        settings.update(initial)
                        credentials.clear(profile)
                    }
                }
            }
        }
        report.put("noPhoneDownloads", true).put("profiles", 2)
        save("complete")
    }

    private fun save(phase: String) {
        output.writeText(report.put("phase", phase).toString())
    }

    private fun awaitNode(matcher: SemanticsMatcher, unmerged: Boolean = false) =
        compose.onNode(matcher, useUnmergedTree = unmerged).also {
            compose.waitUntil(25_000) {
                compose.onAllNodes(matcher, useUnmergedTree = unmerged).fetchSemanticsNodes().size == 1
            }
        }

    private suspend fun step(
        prefix: String, catalogue: Catalogue, target: Target, missing: Int?, partialProfile: Boolean,
    ) {
        val strings = localizedAppContext(context, AppLanguage.English)
        val key = "$prefix${target.scope}:${target.uuid}:false"
        val previous = batches.operation(key)
        val alreadySaved = target.ids.count { it in catalogue.saved }
        val step = Step(target, missing, alreadySaved)
        catalogue.current = step
        save("click-${target.kind}")
        val tag = hasTestTag(target.tag)
        try {
            awaitNode(tag and isEnabled()).performScrollTo().assertIsDisplayed().performClick()
            awaitNode(hasTestTag("download-target-vault-phone")).assertIsDisplayed()
            awaitNode(hasTestTag("download-target-vault")).assertIsDisplayed().performClick()
            compose.waitUntil(12_000) { batches.operation(key)?.let { it != previous } == true }
            val operation = checkNotNull(batches.operation(key))
            check(batches.vaultStage(operation) && !batches.phoneRequested(operation))
            save("progress-${target.kind}")
            if (alreadySaved < target.total) {
                val processed = strings.getString(R.string.download_catalog_processed, alreadySaved, target.total)
                awaitNode(tag and hasContentDescription(processed, substring = true))
                    .assertIsDisplayed().assertIsNotEnabled()
                step.release.countDown()
            }
            val name = CatalogDownloadWorker.workName(operation, true)
            val finished = withTimeout(35_000) {
                manager.getWorkInfosForUniqueWorkFlow(name).first { jobs ->
                    jobs.isNotEmpty() && jobs.all { it.state.isFinished }
                }
            }
            check(finished.single().state == WorkInfo.State.SUCCEEDED)
            check(operation == step.operation && step.finished && catalogue.rejected == 0)
            val result = checkNotNull(batches.result(operation))
            val unavailable = if (missing == null) 0 else 1
            val expected = target.total - unavailable
            check(result.vaultStage && result.saved == expected && result.unavailable == unavailable && result.refs.isEmpty())
            check(target.ids.all { id -> (id in catalogue.saved) == (id != missing) })
            check(!batches.phoneRequested(operation) && catalogue.files == 0)
            val phoneWork = CatalogDownloadWorker.workName(batches.phoneOperation(operation), true)
            check(manager.getWorkInfosForUniqueWorkFlow(phoneWork).first().isEmpty())
            val caption = strings.getString(
                if (missing == null) R.string.download_saved_count else R.string.download_partial,
                expected, target.total,
            )
            val settled = tag and hasContentDescription(caption, substring = true) and isEnabled()
            awaitNode(settled).performScrollTo().assertIsDisplayed()
            val icon = hasTestTag("download-saved-${target.uuid}")
            if (missing == null) {
                awaitNode(icon, unmerged = true).assertIsDisplayed()
                val done = strings.getString(R.string.catalog_download_vault_complete)
                compose.onNode(tag and hasContentDescription(done, substring = true)).assertIsDisplayed()
            } else {
                compose.onNode(icon, useUnmergedTree = true).assertDoesNotExist()
            }
            rows.put(JSONObject().put("case", if (partialProfile) "partial-retry" else "full")
                .put("kind", target.kind).put("title", target.title).put("entity", target.uuid)
                .put("operation", operation).put("request", JSONArray(step.trace)).put("vaultOnly", true)
                .put("progressObserved", alreadySaved < target.total).put("before", alreadySaved)
                .put("total", target.total).put("saved", result.saved).put("missing", result.unavailable)
                .put("newInFixture", expected - alreadySaved).put("uniqueInFixture", catalogue.saved.size)
                .put("phoneFiles", catalogue.files).put("caption", caption))
            save("checked-${target.kind}")
        } finally {
            step.release.countDown()
        }
    }

    private class Step(val target: Target, val missing: Int?, val before: Int) {
        val release = CountDownLatch(1)
        val trace = mutableListOf<String>()
        var operation: String? = null
        @Volatile var finished = false
    }

    /** Validate the wire request first. The requested entity determines the set of recording IDs. */
    private class Catalogue(private val token: String, targets: List<Target>) : Dispatcher() {
        private val index = targets.associateBy { it.kind to it.uuid }
        val saved = mutableSetOf<Int>()
        val operations = mutableSetOf<String>()
        @Volatile var current: Step? = null
        @Volatile var rejected = 0
        @Volatile var files = 0

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.requestUrl?.encodedPath ?: ""
            // A successful collection worker schedules separate portrait and sync work.
            if (!path.startsWith(API)) return MockResponse().setResponseCode(404)
            return try {
                check(request.getHeader("Authorization") == "Bearer $token")
                val route = path.removePrefix(API)
                if (route.endsWith("/files")) files++
                val step = checkNotNull(current)
                check(!step.finished)
                val target = step.target
                when (step.trace.size) {
                    0 -> {
                        check(request.method == "GET" && UUID.fromString(route).toString() == route)
                        check(operations.add(route))
                        step.operation = route
                        step.trace.add("status")
                        MockResponse().setResponseCode(404).setBody("""{"error":{"code":"catalog_download_missing"}}""")
                    }
                    1 -> {
                        check(request.method == "POST" && route == "preview")
                        val body = JSONObject(request.body.readUtf8())
                        check(body.getString("operation_id") == step.operation && body.get("alternatives") == false)
                        val key = body.getString("target_kind") to body.getString("entity_id")
                        check(index[key] == target)
                        step.trace.add("preview")
                        state(step, "discovery")
                    }
                    2 -> {
                        check(request.method == "POST" && route == "${step.operation}/advance")
                        step.trace.add("advance")
                        state(step, "preview")
                    }
                    3 -> {
                        check(request.method == "POST" && route == "${step.operation}/start")
                        step.trace.add("start")
                        if (step.before == target.total) finish(step) else state(step, "downloading")
                    }
                    4 -> {
                        check(request.method == "POST" && route == "${step.operation}/advance")
                        step.trace.add("advance")
                        check(step.release.await(18, TimeUnit.SECONDS))
                        finish(step)
                    }
                    else -> error("Unexpected extra operation")
                }
            } catch (_: Exception) {
                rejected++
                MockResponse().setResponseCode(400).setBody("""{"error":{"code":"invalid_fixture_request","retryable":false}}""")
            }
        }

        private fun finish(step: Step): MockResponse {
            saved.addAll(step.target.ids.filter { it != step.missing })
            val response = state(step, "complete")
            step.finished = true
            return response
        }

        private fun state(step: Step, phase: String): MockResponse {
            val total = step.target.total
            val inVault = step.target.ids.count { it in saved }
            val missing = if (phase == "complete" && step.missing != null) 1 else 0
            val left = total - inVault - missing
            val counts = JSONObject().put("vault", inVault).put("missing", missing).put("failed", 0)
                .put("pending", if (phase == "discovery") left else 0)
                .put("available", if (phase == "discovery") 0 else left).put("queued", 0)
            return MockResponse().setHeader("Content-Type", "application/json").setBody(
                JSONObject().put("operation_id", step.operation).put("phase", phase)
                    .put("total", total).put("counts", counts).toString(),
            )
        }
    }

    private companion object {
        const val API = "/api/v1/music/discovery/downloads/"
        fun randomId(): String = UUID.randomUUID().toString()
    }
}
