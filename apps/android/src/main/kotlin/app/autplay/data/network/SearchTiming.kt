package app.autplay.data.network

import app.autplay.BuildConfig
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy

/** Opt-in device measurements. Only fixed stage names leave the listener, never request data. */
internal object SearchTiming {
    @Volatile private var sink: ((String) -> Unit)? = null

    fun observe(observer: ((String) -> Unit)?) {
        check(BuildConfig.DEBUG && BuildConfig.APPLICATION_ID == "app.autplay.qa")
        sink = observer
    }

    val enabled: Boolean get() = sink != null

    fun mark(stage: String) { sink?.invoke(stage) }

    fun measured(client: OkHttpClient, rotation: Boolean = false, warming: Boolean = false): OkHttpClient {
        val record = sink ?: return client
        val prefix = when {
            warming -> "warm_"
            rotation -> "rotate_"
            else -> "http_"
        }
        return client.newBuilder().eventListener(object : EventListener() {
            private fun stage(name: String) = record(prefix + name)
            override fun callStart(call: Call) = stage("call")
            override fun dnsStart(call: Call, domainName: String) = stage("dns")
            override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) = stage("resolved")
            override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) = stage("connect")
            override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy,
                protocol: Protocol?, ioe: IOException) = stage("failed")
            override fun secureConnectStart(call: Call) = stage("tls")
            override fun secureConnectEnd(call: Call, handshake: Handshake?) = stage("secure")
            override fun connectionAcquired(call: Call, connection: Connection) = stage("acquired")
            override fun requestBodyEnd(call: Call, byteCount: Long) = stage("sent")
            override fun responseHeadersEnd(call: Call, response: okhttp3.Response) = stage("headers")
        }).build()
    }
}
