package app.autplay

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.autplay.ui.AutPlayDialog
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
private val stableVersion = Regex("""v?([0-9]{1,9})\.([0-9]{1,9})\.([0-9]{1,9})""")
private val installedVersionPattern = Regex("""v?([0-9]{1,9})\.([0-9]{1,9})\.([0-9]{1,9})(-[A-Za-z0-9.-]{1,40})?""")
private val sha256Digest = Regex("sha256:[0-9a-f]{64}")

internal data class AndroidRelease(val version: String, val apkUrl: String, val apkBytes: Long, val apkSha256: String)

internal fun androidUpdateFromLatestRelease(document: JsonObject, installedVersion: String): AndroidRelease? {
    if ((document["draft"] as? JsonPrimitive)?.booleanOrNull != false ||
        (document["prerelease"] as? JsonPrimitive)?.booleanOrNull != false) return null
    val tag = (document["tag_name"] as? JsonPrimitive)?.contentOrNull ?: return null
    val latest = stableVersion.matchEntire(tag) ?: return null
    val installed = installedVersionPattern.matchEntire(installedVersion) ?: return null
    val comparison = (1..3).firstNotNullOfOrNull { index ->
        latest.groupValues[index].toInt().compareTo(installed.groupValues[index].toInt()).takeIf { it != 0 }
    } ?: 0
    if (comparison < 0 || (comparison == 0 && installed.groupValues[4].isEmpty())) return null
    val version = tag.removePrefix("v")
    val name = "autplay-$version-production.apk"
    val expectedUrl = "https://github.com/$REPOSITORY/releases/download/$tag/$name"
    val installer = (document["assets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.singleOrNull { asset ->
        (asset["name"] as? JsonPrimitive)?.contentOrNull == name &&
            (asset["state"] as? JsonPrimitive)?.contentOrNull == "uploaded" &&
            (asset["browser_download_url"] as? JsonPrimitive)?.contentOrNull == expectedUrl
    } ?: return null
    val bytes = (installer["size"] as? JsonPrimitive)?.longOrNull ?: return null
    val digest = (installer["digest"] as? JsonPrimitive)?.contentOrNull ?: return null
    if (bytes !in 1..MAX_UPDATE_APK_BYTES || !sha256Digest.matches(digest)) return null
    return AndroidRelease(version, expectedUrl, bytes, digest.removePrefix("sha256:"))
}

private object DailyAndroidUpdate {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
    private var offer: AndroidRelease? = null

    // The synchronous commit result determines whether this check has been recorded.
    @SuppressLint("UseKtx")
    suspend fun check(context: Context): AndroidRelease? = scope.async {
        mutex.withLock {
            val today = LocalDate.now().toString()
            val prefs = context.getSharedPreferences("android-update-check", Context.MODE_PRIVATE)
            if (prefs.getString("last_check_day", null) == today) return@withLock offer

            offer = null
            if (!prefs.edit().putString("last_check_day", today).commit()) return@withLock null
            @Suppress("DEPRECATION")
            val installed = context.packageManager.getPackageInfo(context.packageName, 0).versionName
                ?: return@withLock null
            val request = Request.Builder().url("https://api.github.com/repos/$REPOSITORY/releases/latest")
                .header("Accept", "application/vnd.github+json").build()
            offer = runCatching {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val body = response.peekBody(MAX_RELEASE_BYTES + 1L).bytes()
                    if (body.size > MAX_RELEASE_BYTES) return@use null
                    val document = Json.parseToJsonElement(body.decodeToString()) as? JsonObject ?: return@use null
                    androidUpdateFromLatestRelease(document, installed)
                }
            }.getOrNull()
            offer
        }
    }.await()

    suspend fun dismiss(version: String) = mutex.withLock {
        if (offer?.version == version) offer = null
    }
}

@Composable
internal fun AndroidUpdatePrompt() {
    val context = LocalContext.current
    if (context.packageName != "app.autplay" || context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) return
    val lifecycleOwner = LocalLifecycleOwner.current
    var release by remember { mutableStateOf<AndroidRelease?>(null) }
    var downloading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var permissionOffer by remember { mutableStateOf<AndroidRelease?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(lifecycleOwner, context.applicationContext) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            release = DailyAndroidUpdate.check(context.applicationContext)
        }
    }
    fun dismiss() {
        if (downloading) return
        val current = release ?: return
        release = null
        scope.launch { DailyAndroidUpdate.dismiss(current.version) }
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
        text = { Text(status ?: stringResource(R.string.android_update_message, offer.version)) },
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
