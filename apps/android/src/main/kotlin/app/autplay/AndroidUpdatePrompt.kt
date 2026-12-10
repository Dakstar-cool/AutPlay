package app.autplay

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.autplay.data.network.readCancellable
import app.autplay.ui.AutPlayDialog
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

private const val REPOSITORY = "Dakstar-cool/AutPlay"
private const val MAX_RELEASE_BYTES = 512L * 1024L
internal const val ANDROID_UPDATE_CHECK_INTERVAL_MS = 5 * 60 * 1000L
private const val DISMISSED_RELEASE = "dismissed_release"
private val stableVersion = Regex("""v?([0-9]{1,9})\.([0-9]{1,9})\.([0-9]{1,9})""")
private val installedVersionPattern = Regex("""v?([0-9]{1,9})\.([0-9]{1,9})\.([0-9]{1,9})(-[A-Za-z0-9.-]{1,40})?""")
private val sha256Digest = Regex("sha256:[0-9a-f]{64}")

private val releaseHeading = Regex("""^#{1,6}\s+(.+?)\s*#*$""")
private val releaseBullet = Regex("""^(?:[-*+]|\d{1,2}[.)])\s+(.+)$""")
private val releaseLink = Regex("""\[([^\]]+)\]\([^)]*\)""")
private const val MAX_HIGHLIGHTS = 3
private const val MAX_HIGHLIGHT_LENGTH = 110

internal data class AndroidRelease(
    val version: String,
    val apkUrl: String,
    val apkBytes: Long,
    val apkSha256: String,
    val highlights: List<String> = emptyList(),
)

private fun androidReleaseHighlights(notes: String): List<String> {
    fun section(vararg titles: String): List<String> = notes.lineSequence()
        .map(String::trim)
        .dropWhile { line -> releaseHeading.matchEntire(line)?.groupValues?.get(1)?.lowercase() !in titles }
        .drop(1)
        .takeWhile { !releaseHeading.matches(it) }
        .mapNotNull { releaseBullet.matchEntire(it)?.groupValues?.get(1) }
        .map { line -> releaseLink.replace(line, "$1").replace("**", "").replace("\u0060", "").trim() }
        .filter(String::isNotBlank)
        .map { line ->
            if (line.length <= MAX_HIGHLIGHT_LENGTH) line
            else {
                val prefix = line.take(MAX_HIGHLIGHT_LENGTH - 1)
                val space = prefix.lastIndexOf(' ')
                (if (space > MAX_HIGHLIGHT_LENGTH / 2) prefix.take(space) else prefix).trimEnd() + "…"
            }
        }
        .distinct()
        .take(MAX_HIGHLIGHTS)
        .toList()

    return section("что нового", "what's new", "what’s new").ifEmpty { section("android") }
}

internal fun androidUpdateFromLatestRelease(document: JsonObject, installedVersion: String): AndroidRelease? {
    require(
        (document["draft"] as? JsonPrimitive)?.booleanOrNull == false &&
            (document["prerelease"] as? JsonPrimitive)?.booleanOrNull == false,
    )
    val tag = requireNotNull((document["tag_name"] as? JsonPrimitive)?.contentOrNull)
    val latest = requireNotNull(stableVersion.matchEntire(tag))
    val installed = requireNotNull(installedVersionPattern.matchEntire(installedVersion))
    val comparison = (1..3).firstNotNullOfOrNull { index ->
        latest.groupValues[index].toInt().compareTo(installed.groupValues[index].toInt()).takeIf { it != 0 }
    } ?: 0
    if (comparison < 0 || (comparison == 0 && installed.groupValues[4].isEmpty())) return null
    val version = tag.removePrefix("v")
    val name = "autplay-$version-production.apk"
    val expectedUrl = "https://github.com/$REPOSITORY/releases/download/$tag/$name"
    val installer = requireNotNull(
        (document["assets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.singleOrNull { asset ->
            (asset["name"] as? JsonPrimitive)?.contentOrNull == name &&
                (asset["state"] as? JsonPrimitive)?.contentOrNull == "uploaded" &&
                (asset["browser_download_url"] as? JsonPrimitive)?.contentOrNull == expectedUrl
        },
    )
    val bytes = requireNotNull((installer["size"] as? JsonPrimitive)?.longOrNull)
    val digest = requireNotNull((installer["digest"] as? JsonPrimitive)?.contentOrNull)
    require(bytes in 1..MAX_UPDATE_APK_BYTES && sha256Digest.matches(digest))
    val notes = (document["body"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull.orEmpty()
    return AndroidRelease(version, expectedUrl, bytes, digest.removePrefix("sha256:"), androidReleaseHighlights(notes))
}

internal class AndroidUpdateChecks(private val elapsedRealtime: () -> Long) {
    private val mutex = Mutex()
    private var lastAttemptAt: Long? = null
    private var lastResult: Result<AndroidRelease?> = Result.success(null)

    suspend fun check(force: Boolean, fetch: suspend () -> AndroidRelease?): Result<AndroidRelease?> = mutex.withLock {
        val lastAttempt = lastAttemptAt
        if (!force && lastAttempt != null && elapsedRealtime() - lastAttempt < ANDROID_UPDATE_CHECK_INTERVAL_MS) {
            return@withLock lastResult
        }
        lastResult = try {
            Result.success(fetch())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
        lastAttemptAt = elapsedRealtime()
        lastResult
    }
}

private object GithubAndroidUpdate {
    private val checks = AndroidUpdateChecks(SystemClock::elapsedRealtime)
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
    suspend fun check(context: Context, force: Boolean = false): Result<AndroidRelease?> =
        checks.check(force) {
            @Suppress("DEPRECATION")
            val installed = requireNotNull(context.packageManager.getPackageInfo(context.packageName, 0).versionName)
            val request = Request.Builder().url("https://api.github.com/repos/$REPOSITORY/releases/latest")
                .header("Accept", "application/vnd.github+json").build()
            client.newCall(request).readCancellable { response ->
                check(response.isSuccessful)
                val body = response.peekBody(MAX_RELEASE_BYTES + 1L).bytes()
                check(body.size <= MAX_RELEASE_BYTES)
                val document = requireNotNull(Json.parseToJsonElement(body.decodeToString()) as? JsonObject)
                androidUpdateFromLatestRelease(document, installed)
            }
        }
}

internal typealias CheckForAndroidUpdate = suspend () -> Result<Boolean>
internal val LocalCheckForAndroidUpdate = staticCompositionLocalOf<CheckForAndroidUpdate?> { null }

private fun AndroidRelease.dismissalKey(): String = "${LocalDate.now()}/$version"

@Composable
internal fun rememberAndroidUpdatePrompt(): CheckForAndroidUpdate? {
    val context = LocalContext.current
    if (showInstalledReleaseNotes(context)) return null
    if (context.packageName != "app.autplay" || context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) return null
    val appContext = context.applicationContext
    val prefs = remember(appContext) { appContext.getSharedPreferences("android-update-check", Context.MODE_PRIVATE) }
    val lifecycleOwner = LocalLifecycleOwner.current
    var release by remember { mutableStateOf<AndroidRelease?>(null) }
    var downloading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var permissionOffer by remember { mutableStateOf<AndroidRelease?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(lifecycleOwner, appContext) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (release == null) {
                val available = GithubAndroidUpdate.check(appContext).getOrNull()
                if (release == null && available != null &&
                    prefs.getString(DISMISSED_RELEASE, null) != available.dismissalKey()
                ) {
                    release = available
                    error = null
                }
            }
        }
    }
    fun dismiss() {
        if (downloading) return
        val current = release ?: return
        prefs.edit { putString(DISMISSED_RELEASE, current.dismissalKey()) }
        release = null
    }
    fun install(available: AndroidRelease) {
        if (downloading) return
        downloading = true
        error = null
        scope.launch {
            try {
                val file = AndroidUpdateInstaller.download(context.applicationContext, available)
                context.startActivity(AndroidUpdateInstaller.installationIntent(context, file))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = R.string.android_update_failed
            } finally {
                downloading = false
            }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val pending = permissionOffer
        permissionOffer = null
        if (pending != null) {
            if (context.packageManager.canRequestPackageInstalls()) install(pending)
            else error = R.string.android_update_permission
        }
    }
    AndroidUpdateOfferDialog(
        offer = release,
        onDismiss = ::dismiss,
        downloading = downloading,
        status = if (downloading) stringResource(R.string.android_update_in_progress) else error?.let { stringResource(it) },
        onDownload = {
            val available = release
            if (available != null) {
                if (context.packageManager.canRequestPackageInstalls()) {
                    install(available)
                } else {
                    try {
                        permissionOffer = available
                        permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri()))
                    } catch (_: android.content.ActivityNotFoundException) {
                        permissionOffer = null
                        error = R.string.android_update_permission
                    }
                }
            }
        },
    )
    return remember<CheckForAndroidUpdate>(appContext) {
        {
            GithubAndroidUpdate.check(appContext, force = true).map { available ->
                if (available != null) {
                    release = available
                    error = null
                }
                available != null
            }
        }
    }
}

/** The installed APK owns its release notes, including on the first offline launch after an update. */
@Composable
private fun showInstalledReleaseNotes(context: Context): Boolean {
    val prefs = remember(context) { context.getSharedPreferences("android-update-check", Context.MODE_PRIVATE) }
    val version = BuildConfig.VERSION_NAME
    val key = "last_acknowledged_version"
    val previous = remember(prefs) { prefs.getString(key, null) }
    var pending by remember(prefs, version) {
        mutableStateOf(version == "1.1.6" && when (previous) {
            version -> false
            null -> {
                // Older releases stored no last-opened version. Android retains firstInstallTime on upgrade.
                @Suppress("DEPRECATION")
                val info = context.packageManager.getPackageInfo(context.packageName, 0)
                info.firstInstallTime < info.lastUpdateTime
            }
            else -> true
        })
    }
    if (!pending) {
        LaunchedEffect(prefs, version) {
            if (prefs.getString(key, null) != version) prefs.edit { putString(key, version) }
        }
        return false
    }
    fun acknowledge() {
        prefs.edit { putString(key, version) }
        pending = false
    }
    AutPlayDialog(
        onDismissRequest = ::acknowledge,
        title = { Text(stringResource(R.string.installed_update_title, version)) },
        text = { Text(stringResource(R.string.installed_update_116_notes, app.autplay.ui.MinCoverRings, app.autplay.ui.MaxCoverRings)) },
        confirmButton = { TextButton(onClick = ::acknowledge) { Text(stringResource(android.R.string.ok)) } },
    )
    return true
}

@Composable
internal fun AndroidUpdateOfferDialog(
    offer: AndroidRelease?,
    onDismiss: () -> Unit,
    downloading: Boolean = false,
    status: String? = null,
    onDownload: (String) -> Unit,
) {
    if (offer == null) return
    AutPlayDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.android_update_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(status ?: stringResource(R.string.android_update_message, offer.version))
                if (offer.highlights.isNotEmpty()) {
                    Text(stringResource(R.string.android_update_highlights))
                    for (line in offer.highlights) Text("• $line")
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !downloading, onClick = { onDownload(offer.apkUrl) }) {
                Text(stringResource(R.string.android_update_download))
            }
        },
        dismissButton = {
            TextButton(enabled = !downloading, onClick = onDismiss) { Text(stringResource(R.string.android_update_stay)) }
        },
    )
}
