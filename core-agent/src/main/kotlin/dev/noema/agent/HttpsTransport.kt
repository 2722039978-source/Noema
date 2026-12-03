package dev.noema.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/** Shares network policy between the model and MCP transports. No origin data participates in proxy authentication. */
class HttpsTransport(base: OkHttpClient? = null) {
    private val configuredSelector = base?.proxySelector
    private val client = (base?.newBuilder() ?: OkHttpClient.Builder())
        .apply {
            interceptors().clear()
            networkInterceptors().clear()
        }
        .eventListener(EventListener.NONE)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    suspend fun newCall(request: Request, observer: EventListener = EventListener.NONE): Call =
        newCall(request, observer, null, modelReadTimeoutSeconds = null, allowLocalModel = false)

    internal suspend fun catalogCall(request: Request, profile: ModelProfile, networkInterceptor: Interceptor): Call =
        newCall(request, EventListener.NONE, networkInterceptor, modelReadTimeoutSeconds = null, allowLocalModel = profile.allowLocalLoopback)

    internal suspend fun modelCall(request: Request, profile: ModelProfile, effort: ReasoningEffort): Call =
        newCall(request, EventListener.NONE, null, if (effort.tier == EffortTier.Ultra) 360 else 120, profile.allowLocalLoopback)

    private suspend fun newCall(request: Request, observer: EventListener, networkInterceptor: Interceptor?, modelReadTimeoutSeconds: Long?, allowLocalModel: Boolean): Call = withContext(Dispatchers.IO) {
        val localModel = allowLocalModel &&
            request.url.toUri().isModelLoopback()
        require((request.url.isHttps || localModel) && request.body?.isOneShot() != false)
        val selector = configuredSelector ?: ProxySelector.getDefault()
        // Honor the OS preference, including explicit bypasses. Pin that route for the call so an
        // offered DIRECT fallback or an old pooled direct connection cannot bypass a chosen proxy.
        val route = if (localModel) Proxy.NO_PROXY else selector?.select(request.url.toUri())?.firstOrNull() ?: Proxy.NO_PROXY
        val routedClient = client.newBuilder().proxy(route).eventListener(observer)
        modelReadTimeoutSeconds?.let { routedClient.readTimeout(it, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS) }
        networkInterceptor?.let(routedClient::addNetworkInterceptor)
        routedClient.build().newCall(request)
    }
}

enum class HttpsConnectionFailure(val userMessage: String) {
    ProxyAuthentication("系统代理要求身份验证，请检查系统代理设置"),
    Tls("HTTPS 握手或证书校验失败，请检查目标域和系统代理证书"),
}

fun IOException.httpsConnectionFailure(): HttpsConnectionFailure? {
    for (failure in generateSequence<Throwable>(this) { it.cause }.take(8)) {
        if (failure is SSLException) return HttpsConnectionFailure.Tls
        if (failure is IOException && failure.message in proxyAuthenticationErrors) {
            return HttpsConnectionFailure.ProxyAuthentication
        }
    }
    return null
}

// OkHttp 4.12 reports CONNECT 407 and malformed proxy status as IOExceptions. SOCKS uses the platform socket.
private val proxyAuthenticationErrors = setOf(
    "Failed to authenticate with proxy",
    "Received HTTP_PROXY_AUTH (407) code while not using proxy",
    "SOCKS authentication failed",
    "SOCKS : authentication failed",
    "SOCKS : No acceptable methods",
)
