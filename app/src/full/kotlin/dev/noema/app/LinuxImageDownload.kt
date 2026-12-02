package dev.noema.app

import dev.noema.linux.LinuxInstalledImage
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

internal const val LinuxImageReleaseTag = "v0.1.6"
private const val LinuxReleaseRepository = "2722039978-source/Noema"
internal const val LinuxImageUrl =
    "https://github.com/$LinuxReleaseRepository/releases/download/$LinuxImageReleaseTag/noema-alpine-aarch64.tar.gz"
private const val LinuxReleaseApi = "https://api.github.com/repos/$LinuxReleaseRepository/releases/tags/$LinuxImageReleaseTag"
private val imageHttp = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
    .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).callTimeout(10, TimeUnit.MINUTES).build()

internal suspend fun LinuxEnvironment.downloadImage(): LinuxInstalledImage {
    val release = imageRequest(LinuxReleaseApi.toHttpUrl(), setOf("api.github.com")) { response ->
        val text = runInterruptible(Dispatchers.IO) {
            response.body?.byteStream()?.readLinuxBytes(256 * 1024)?.decodeToString(throwOnInvalidSequence = true)
                ?: throw IOException("GitHub 版本清单为空")
        }
        Json.parseToJsonElement(text) as? JsonObject ?: throw IOException("GitHub 版本清单格式无效")
    }
    val asset = (release["assets"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().singleOrNull {
        it.string("name") == "noema-alpine-aarch64.tar.gz" && it.string("browser_download_url") == LinuxImageUrl &&
            it.string("state") == "uploaded"
    } ?: throw IOException("当前版本尚无已上传的 Alpine 镜像")
    val digest = asset.string("digest")?.removePrefix("sha256:")?.takeIf { Regex("[a-f0-9]{64}").matches(it) }
        ?: throw IOException("GitHub 版本未提供镜像 SHA-256")
    val size = (asset["size"] as? JsonPrimitive)?.longOrNull?.takeIf { it in 1..(2L * 1024 * 1024 * 1024) }
        ?: throw IOException("镜像文件大小无效")
    return imageRequest(LinuxImageUrl.toHttpUrl(), setOf("github.com", "release-assets.githubusercontent.com",
        "objects.githubusercontent.com", "github-releases.githubusercontent.com")) { response ->
        val body = response.body ?: throw IOException("镜像下载体为空")
        if (body.contentLength() != -1L && body.contentLength() != size) throw IOException("镜像大小与版本记录不符")
        body.byteStream().use { vm.installImage(it, digest) }
    }
}

private suspend fun <T> imageRequest(url: HttpUrl, allowed: Set<String>, consume: suspend (Response) -> T): T = coroutineScope {
    var current = url
    repeat(5) {
        if (!current.isHttps || current.port != 443 || current.host !in allowed ||
            current.username.isNotEmpty() || current.password.isNotEmpty()
        ) throw IOException("镜像下载目标域不受信任")
        val call = imageHttp.newCall(Request.Builder().url(current).header("Accept-Encoding", "identity").build())
        val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            val response = runInterruptible(Dispatchers.IO) { call.execute() }
            val redirect = response.use {
                if (it.isSuccessful) return@coroutineScope consume(it)
                if (it.code !in setOf(301, 302, 303, 307, 308)) throw IOException("GitHub 镜像请求失败 HTTP ${it.code}")
                it.header("Location")?.let(current::resolve)
            }
            current = redirect ?: throw IOException("GitHub 镜像重定向缺少目标")
        } finally {
            cancellation.cancel()
        }
    }
    throw IOException("GitHub 镜像重定向超过上限")
}
