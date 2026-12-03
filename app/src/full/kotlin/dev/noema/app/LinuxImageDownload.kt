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
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.TimeUnit

internal class ImageDownloadFailure(@param:androidx.annotation.StringRes val label: Int, val http: Int? = null) : IOException()

internal const val LinuxImageReleaseTag = "v0.1.6"
private const val LinuxReleaseRepository = "2722039978-source/Noema"
internal const val LinuxImageUrl =
    "https://github.com/$LinuxReleaseRepository/releases/download/$LinuxImageReleaseTag/noema-alpine-aarch64.tar.gz"
internal fun validLinuxImageTag(value: String) = value.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))
private fun imageAssetUrl(tag: String) = "https://github.com/$LinuxReleaseRepository/releases/download/$tag/noema-alpine-aarch64.tar.gz"
private val imageHttp = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
    .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).callTimeout(10, TimeUnit.MINUTES).build()

internal suspend fun LinuxEnvironment.downloadImage(progress: (Int) -> Unit = {}): LinuxInstalledImage {
    progress(0)
    val tag = settings.value.imageReleaseTag
    require(validLinuxImageTag(tag))
    val url = imageAssetUrl(tag)
    val release = imageRequest("https://api.github.com/repos/$LinuxReleaseRepository/releases/tags/$tag".toHttpUrl(), setOf("api.github.com")) { response ->
        val text = runInterruptible(Dispatchers.IO) {
            response.body?.byteStream()?.readLinuxBytes(256 * 1024)?.decodeToString(throwOnInvalidSequence = true)
                ?: throw ImageDownloadFailure(R.string.runtime_manifest_empty)
        }
        Json.parseToJsonElement(text) as? JsonObject ?: throw ImageDownloadFailure(R.string.runtime_manifest_invalid)
    }
    val asset = (release["assets"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().singleOrNull {
        it.string("name") == "noema-alpine-aarch64.tar.gz" && it.string("browser_download_url") == url &&
            it.string("state") == "uploaded"
    } ?: throw ImageDownloadFailure(R.string.runtime_asset_missing)
    val digest = asset.string("digest")?.removePrefix("sha256:")?.takeIf { Regex("[a-f0-9]{64}").matches(it) }
        ?: throw ImageDownloadFailure(R.string.runtime_sha_missing)
    val size = (asset["size"] as? JsonPrimitive)?.longOrNull?.takeIf { it in 1..(2L * 1024 * 1024 * 1024) }
        ?: throw ImageDownloadFailure(R.string.runtime_size_invalid)
    progress(1)
    val directory = imageDownloadDirectory
    if (!directory.isDirectory && !directory.mkdirs()) throw ImageDownloadFailure(R.string.runtime_dir_missing)
    val part = File(directory, "$digest.part")
    directory.listFiles()?.filter { it.name.matches(Regex("[a-f0-9]{64}[.]part")) && it != part }?.forEach { it.delete() }
    if (part.length() > size && !part.delete()) throw ImageDownloadFailure(R.string.runtime_reset_failed)
    val requested = part.length()
    if (requested < size) imageRequest(url.toHttpUrl(), setOf("github.com", "release-assets.githubusercontent.com",
        "objects.githubusercontent.com", "github-releases.githubusercontent.com"), requested) { response ->
        val append = imageResponseOffset(response.code, response.header("Content-Range"), requested, size)
        val body = response.body ?: throw ImageDownloadFailure(R.string.runtime_body_missing)
        if (body.contentLength() != -1L && body.contentLength() != size - append) throw ImageDownloadFailure(R.string.runtime_length_mismatch)
        val job = currentCoroutineContext()
        runInterruptible(Dispatchers.IO) {
            var received = append
            body.byteStream().use { input -> FileOutputStream(part, append > 0).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    job.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (received + n > size) throw ImageDownloadFailure(R.string.runtime_over_limit)
                    output.write(buffer, 0, n)
                    received += n
                }
                output.fd.sync()
            } }
            if (received != size) throw ImageDownloadFailure(R.string.runtime_interrupted)
        }
    }
    val job = currentCoroutineContext()
    val sha = runInterruptible(Dispatchers.IO) {
        val md = MessageDigest.getInstance("SHA-256")
        part.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                job.ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }
    if (sha != digest) {
        part.delete()
        throw ImageDownloadFailure(R.string.runtime_hash_mismatch)
    }
    return part.inputStream().use { vm.installImage(it, digest) }.also { part.delete(); progress(2) }
}

internal fun imageResponseOffset(status: Int, range: String?, requested: Long, size: Long): Long {
    if (status == 200 && range == null) return 0L
    val end = size - 1
    if (status == 206 && requested in 0 until size && range == "bytes $requested-$end/$size") return requested
    throw ImageDownloadFailure(R.string.runtime_bad_range)
}

private suspend fun <T> imageRequest(url: HttpUrl, allowed: Set<String>, offset: Long = 0, consume: suspend (Response) -> T): T = coroutineScope {
    var current = url
    repeat(5) {
        if (!current.isHttps || current.port != 443 || current.host !in allowed ||
            current.username.isNotEmpty() || current.password.isNotEmpty()
        ) throw ImageDownloadFailure(R.string.runtime_domain_denied)
        val call = imageHttp.newCall(Request.Builder().url(current).header("Accept-Encoding", "identity").apply {
            if (offset > 0) header("Range", "bytes=$offset-")
        }.build())
        val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            val response = runInterruptible(Dispatchers.IO) { call.execute() }
            val redirect = response.use {
                if (it.isSuccessful) return@coroutineScope consume(it)
                if (it.code !in setOf(301, 302, 303, 307, 308)) throw ImageDownloadFailure(R.string.runtime_http_failure, it.code)
                it.header("Location")?.let(current::resolve)
            }
            current = redirect ?: throw ImageDownloadFailure(R.string.runtime_no_redirect)
        } finally {
            cancellation.cancel()
        }
    }
    throw ImageDownloadFailure(R.string.runtime_redirect_limit)
}
