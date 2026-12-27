package app.autplay.data.network

import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.time.Duration

/** Reuse the TLS connection to the same API after M5 rotation. No client holds credentials. */
internal object ServerHttpClients {
    val api = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(Duration.ofSeconds(45))
        .build()

    // Authentication must never queue behind streaming searches or cover requests.
    val rotation = api.newBuilder()
        .dispatcher(Dispatcher())
        .callTimeout(Duration.ofSeconds(20))
        .build()
}

/** Server requests never follow redirects, so credentials cannot cross the trusted origin. */
fun OkHttpClient.withAutPlayRedirectPolicy(): OkHttpClient =
    newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
