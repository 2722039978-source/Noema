package dev.noema.web

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Validate the exact DNS answers supplied to OkHttp's socket route. A proxy would resolve separately. */
internal class PublicDns(private val resolver: Dns = Dns.SYSTEM) : Dns {
    override fun lookup(hostname: String): List<InetAddress> = resolver.lookup(hostname).also { addresses ->
        if (addresses.isEmpty() || addresses.any { !publicAddress(it) }) throw UnknownHostException("非公共地址")
    }
}

internal fun publicAddress(address: InetAddress): Boolean {
    val b = address.address.map { it.toInt() and 255 }
    if (b.size == 4) return when (b[0]) {
        0, 10, 127 -> false
        100 -> b[1] !in 64..127
        168 -> b != listOf(168, 63, 129, 16)
        169 -> b[1] != 254
        172 -> b[1] !in 16..31
        192 -> b[1] != 168 && !(b[1] == 0 && b[2] in setOf(0, 2)) && !(b[1] == 88 && b[2] == 99)
        198 -> b[1] !in 18..19 && !(b[1] == 51 && b[2] == 100)
        203 -> !(b[1] == 0 && b[2] == 113)
        else -> b[0] in 1..223
    }
    // Global unicast only. Exclude special allocations, IPv4 tunnelling and documentation.
    return b.size == 16 && b[0] in 0x20..0x3f &&
        !(b[0] == 0x20 && (b[1] == 2 || b[1] == 1 && (b[2] < 2 || b[2] == 13 && b[3] == 184))) &&
        !(b[0] == 0x3f && b[1] == 0xff)
}

internal fun publicUrl(raw: String): HttpUrl? {
    if (raw.length !in 1..4096 || raw.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
    val url = raw.toHttpUrlOrNull() ?: return null
    if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) return null
    val host = url.host.trimEnd('.')
    if (':' in host) {
        if ('%' in host || !runCatching { publicAddress(InetAddress.getByName(host)) }.getOrDefault(false)) return null
    } else if (host.all { it in '0'..'9' || it == '.' }) {
        val parts = host.split('.')
        if (parts.size != 4 || parts.any { it.toIntOrNull() !in 0..255 || it.toIntOrNull()?.toString() != it }) return null
        if (!publicAddress(InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray()))) return null
    } else if (!host.contains('.') || host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") ||
        host.endsWith(".internal")) return null
    return url
}

fun publicWebOrigin(raw: String): String? = publicUrl(raw)?.newBuilder()?.encodedPath("/")?.query(null)?.build()
    ?.toString()?.removeSuffix("/")

internal data class WebResponse(val mime: String, val body: String, val redirect: String? = null)
private const val MaxResponseBytes = 1024 * 1024

internal class PublicWebTransport {
    private val client = OkHttpClient.Builder().dns(PublicDns()).proxy(Proxy.NO_PROXY)
        .cookieJar(CookieJar.NO_COOKIES).followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(20, TimeUnit.SECONDS).connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS).build()

    suspend fun read(request: Request, current: () -> Boolean): WebResponse = suspendCancellableCoroutine { continuation ->
        require(publicUrl(request.url.toString()) == request.url)
        val sent = java.util.concurrent.atomic.AtomicBoolean()
        val call = client.newBuilder().addInterceptor { chain ->
            if (!current()) throw IOException("网页访问授权已失效")
            chain.proceed(chain.request())
        }.addNetworkInterceptor { chain ->
            if (!current() || !sent.compareAndSet(false, true)) throw IOException("网页访问授权已失效")
            chain.proceed(chain.request())
        }.build().newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { continuation.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        if (request.method == "GET" && it.code in setOf(301, 302, 303, 307, 308)) {
                            val next = it.header("Location") ?: throw IOException("网页重定向缺少目标")
                            return@use WebResponse("", "", next)
                        }
                        if (!it.isSuccessful) throw IOException("网页服务返回 HTTP " + it.code)
                        val body = it.body ?: throw IOException("网页响应为空")
                        if (body.contentLength() > MaxResponseBytes || body.source().request(MaxResponseBytes + 1L))
                            throw IOException("网页响应超过 1 MiB")
                        val type = body.contentType() ?: throw IOException("网页响应缺少类型")
                        WebResponse(type.type + "/" + type.subtype, body.source().readString(type.charset() ?: Charsets.UTF_8))
                    }
                    continuation.resume(result)
                } catch (e: Exception) { continuation.resumeWithException(e) }
            }
        })
    }
}

class WebClient {
    private val transport = PublicWebTransport()

    suspend fun fetch(url: String, current: () -> Boolean): String = withTimeoutOrNull(20_000L) {
        var target = requireNotNull(publicUrl(url)) { "需要公共 HTTPS 网页地址" }
        val origin = publicWebOrigin(url)
        repeat(4) {
            val response = transport.read(Request.Builder().url(target).header("Accept", "text/html, text/plain, text/markdown").build(), current)
            if (response.redirect == null) return@withTimeoutOrNull when (response.mime) {
                "text/html", "application/xhtml+xml" -> htmlMarkdown(response.body, target)
                "text/plain", "text/markdown" -> response.body
                else -> throw IOException("网页类型不支持")
            }
            val resolved = target.resolve(response.redirect) ?: throw IOException("网页重定向无效")
            if (publicWebOrigin(resolved.toString()) != origin) throw IOException("网页重定向跨域")
            target = resolved
        }
        throw IOException("网页重定向超过上限")
    } ?: throw IOException("网页读取超时")

    suspend fun search(config: SearchEndpoint, query: String, key: String?, current: () -> Boolean): List<SearchHit> {
        val request = config.request(query, key)
        val result = transport.read(request, current)
        require(result.mime == "application/json" || result.mime.endsWith("+json"))
        return config.decodeResults(result.body)
    }
}

