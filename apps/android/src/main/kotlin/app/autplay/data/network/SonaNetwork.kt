package app.autplay.data.network

import app.autplay.BuildConfig
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

internal const val ANDROID_VERSION_HEADER = "X-AutPlay-Android-Version"
internal const val DIAGNOSTICS_PATH = "/api/v1/diagnostics/network"
internal val androidVersion = BuildConfig.VERSION_NAME.takeIf(sonaVersion::matches)

/** Never label embedded external links, guest rooms, arbitrary downloads, or update checks. */
internal fun Request.sonaStage(): SonaStage? {
    val path = url.encodedPath
    // Imported playlists can have arbitrary host and path prefixes before their canonical suffix.
    if (!path.startsWith("/api/v1/") || path == DIAGNOSTICS_PATH || path.startsWith("/api/v1/wave/guest/") ||
        "/playlist-shares/" in path || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    val endpoint = path.removePrefix("/api/v1/")
    fun family(prefix: String) = endpoint == prefix || endpoint.startsWith("$prefix/")
    return when {
        endpoint == "pairing/discovery" -> SonaStage.discovery
        endpoint == "portable-accounts/login-challenge" -> SonaStage.login
        endpoint == "portable-accounts/register-challenge" ||
            endpoint == "portable-accounts/claim-challenge" ||
            endpoint == "public-access/account-invitations/redeem" -> SonaStage.register
        endpoint == "portable-accounts/complete" -> SonaStage.complete
        endpoint == "account/sessions/rotate" || endpoint == "auth/refresh" -> SonaStage.refresh
        endpoint == "profile/capabilities" -> SonaStage.capabilities
        family("account/devices") || family("account/sessions") -> SonaStage.devices
        family("pairing") || family("account/device-pairings") ||
            family("social/admission-requests") || family("social/trusted-keys") -> SonaStage.pairing
        family("recovery") || family("account/recovery") || endpoint == "portable-accounts/rotation-challenge" -> SonaStage.recovery
        endpoint == "portable-accounts/records" -> SonaStage.sync
        endpoint == "portable-accounts/current" || endpoint == "portable-accounts/reauth-challenge" -> SonaStage.account
        family("deletion") -> SonaStage.other
        header("Authorization")?.startsWith("Bearer ") != true -> null
        family("account/resource-admissions") || family("stream") || family("media-source") || family("online-playback") -> SonaStage.stream
        family("account") || family("public-access") || family("auth") || endpoint == "profile/developer-mode" -> SonaStage.account
        family("sync") || family("sync-binding") || endpoint == "devices/bind" -> SonaStage.sync
        family("vault") -> SonaStage.vault
        family("music/internet/search") || family("music/discovery/search") || family("library/search") -> SonaStage.search
        family("wave") || family("wave-answers") || family("recommendations") || family("recommendation-packs") -> SonaStage.wave
        else -> SonaStage.other
    }
}

internal object SonaVersionHeader : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val version = androidVersion
        return chain.proceed(if (version == null || request.sonaStage() == null) request
            else request.newBuilder().header(ANDROID_VERSION_HEADER, version).build())
    }
}

internal fun networkFailure(error: IOException, offline: Boolean): SonaFailure = when {
    error is SSLException -> SonaFailure.tls
    offline -> SonaFailure.offline
    error is UnknownHostException -> SonaFailure.dns
    error is InterruptedIOException -> SonaFailure.timeout
    error is ConnectException || error is NoRouteToHostException -> SonaFailure.unreachable
    else -> SonaFailure.disconnect
}

/** Listen for the terminal call, including failures encountered after headers while reading the body. */
internal class SonaCallListener(
    private val stage: SonaStage,
    private val owner: String,
    private val relay: SonaNetworkRelay,
) : EventListener() {
    private var success = false

    override fun responseHeadersEnd(call: Call, response: Response) {
        success = response.isSuccessful
    }

    override fun callFailed(call: Call, ioe: IOException) {
        if (call.isCanceled() && ioe !is InterruptedIOException) return
        relay.failed(owner, stage, ioe)
    }

    override fun callEnd(call: Call) {
        if (success) relay.connected(owner, call.request().header("Authorization"))
    }
}
