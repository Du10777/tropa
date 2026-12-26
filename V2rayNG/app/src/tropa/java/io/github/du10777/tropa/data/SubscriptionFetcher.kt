package io.github.du10777.tropa.data

import com.v2ray.ang.AngApplication
import com.v2ray.ang.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/** A downloaded subscription: [finalUrl] is the address after redirects (one-time links redirect). */
class FetchResult(
    val finalUrl: String,
    val body: String,
    /** Response headers with lower-cased names. */
    val headers: Map<String, String>,
)

/**
 * Downloads subscriptions for Tropa. Unlike the upstream updater it sends the device headers
 * (X-HWID and friends, for panels that limit devices) and keeps the final address after redirects
 * and the response headers (title, traffic and expiry info, announce, support and report addresses).
 */
object SubscriptionFetcher {
    private const val MAX_BODY_BYTES = 8L * 1024 * 1024

    /** Panels pick the response format by User-Agent, so the v2rayNG token is kept. */
    val userAgent: String
        get() = "Tropa/${BuildConfig.VERSION_NAME} v2rayNG/${BuildConfig.UPSTREAM_VERSION_NAME}"

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /** Through the core's internal proxy (a SOCKS inbound that also takes HTTP proxy requests), null while the VPN is off. */
    private fun tunnelClient(): OkHttpClient? {
        val proxy = LocalProxy.internal() ?: return null
        return client.newBuilder()
            .proxy(java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", proxy.port)))
            .proxyAuthenticator { _, response ->
                if (response.request.header("Proxy-Authorization") != null) null
                else response.request.newBuilder().header("Proxy-Authorization", okhttp3.Credentials.basic(proxy.user, proxy.pass)).build()
            }
            .build()
    }

    @Throws(IOException::class)
    fun fetch(url: String, viaTunnel: Boolean = false): FetchResult {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("X-HWID", DeviceInfo.hwid(AngApplication.application))
            .header("X-Device-OS", DeviceInfo.OS)
            .header("X-Ver-OS", DeviceInfo.osVersion)
            .header("X-Device-Model", DeviceInfo.model)
            .build()
        val tunnel = if (viaTunnel) tunnelClient() else null
        val call = try {
            (tunnel ?: client).newCall(request).execute()
        } catch (e: java.net.ConnectException) {
            // Nobody listens on the internal proxy (the VPN is off, the bypass flag outlived it): directly.
            if (tunnel == null) throw e
            client.newCall(request).execute()
        }
        call.use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val headers = response.headers.names().associate { name ->
                name.lowercase(Locale.ROOT) to response.headers[name].orEmpty()
            }
            return FetchResult(
                finalUrl = response.request.url.toString(),
                body = response.peekBody(MAX_BODY_BYTES).string(),
                headers = headers,
            )
        }
    }
}
