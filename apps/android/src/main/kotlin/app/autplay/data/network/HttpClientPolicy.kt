package app.autplay.data.network

import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.OkHttpClient
import java.time.Duration

/** Reuse the TLS connection to the same API after M5 rotation. No client holds credentials. */
internal object ServerHttpClients {
    val api = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(Duration.ofSeconds(45))
        .build()

    // Short-lived transports share only the API pool. Independent dispatchers prevent
    // background transfers from occupying the queue used to verify a profile at startup.
    val sync = api.newBuilder().dispatcher(Dispatcher()).callTimeout(Duration.ofSeconds(30)).build()
    val accountData = api.newBuilder().dispatcher(Dispatcher()).callTimeout(Duration.ofSeconds(20)).build()
    val profile = api.newBuilder().dispatcher(Dispatcher()).callTimeout(Duration.ofSeconds(30)).build()
    val capabilities = api.newBuilder().dispatcher(Dispatcher()).callTimeout(Duration.ofSeconds(20)).build()

    // Authentication must never queue behind streaming searches or cover requests.
    val rotation = api.newBuilder()
        .dispatcher(Dispatcher())
        .callTimeout(Duration.ofSeconds(20))
        .build()

    // Variant lookup and admission use the same API origin. Reuse its TLS session,
    // but keep the player's deadlines and work queue independent of artwork.
    val playbackAdmission = api.newBuilder()
        .dispatcher(Dispatcher())
        .retryOnConnectionFailure(true)
        .callTimeout(Duration.ofSeconds(5))
        .build()
}

/** Server requests never follow redirects, so credentials cannot cross the trusted origin. */
fun OkHttpClient.withAutPlayRedirectPolicy(): OkHttpClient =
    newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .apply {
            if (SonaVersionHeader !in this@withAutPlayRedirectPolicy.interceptors) {
                addInterceptor(SonaVersionHeader)
                val original = this@withAutPlayRedirectPolicy.eventListenerFactory
                eventListenerFactory { call ->
                    val listener = original.create(call)
                    if (listener === EventListener.NONE) SonaNetworkRelay.forCall(call) else listener
                }
            }
        }
        .build()
