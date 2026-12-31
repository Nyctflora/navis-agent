package dev.navis.agent.update

import okhttp3.OkHttpClient
import okhttp3.Request
import okio.buffer
import okio.source
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** 下载时同时计数和计算摘要，超出清单大小立即终止，损坏的内容不会进入安装目录。 */
internal fun copyVerified(input: InputStream, output: OutputStream, release: Release, progress: (Int) -> Unit) {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(32 * 1024)
    var total = 0L
    while (true) {
        val bytes = input.read(buffer)
        if (bytes < 0) break
        total += bytes
        require(total <= release.size)
        digest.update(buffer, 0, bytes)
        output.write(buffer, 0, bytes)
        progress((total * 100 / release.size).toInt())
    }
    require(total == release.size && digest.digest().toHexString() == release.sha256)
}

internal class ReleaseUnavailable : IOException()

internal class ReleaseClient {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(2, TimeUnit.MINUTES)
        .followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            val url = chain.request().url
            require(url.isHttps && (url.host == "github.com" || url.host == "api.github.com" ||
                url.host.endsWith(".githubusercontent.com")))
            chain.proceed(chain.request())
        }.build()

    private fun <T> read(url: String, use: (InputStream) -> T): T {
        val request = Request.Builder().url(url).header("Cache-Control", "no-cache")
            .header("Accept", if ("/releases/assets/" in url) "application/octet-stream" else "application/json")
            .build()
        return client.newCall(request).execute().use { response ->
            if (response.code == 404) throw ReleaseUnavailable()
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            use(checkNotNull(response.body).byteStream())
        }
    }

    private fun metadata(url: String, limit: Long) = read(url) { stream ->
        val source = stream.source().buffer()
        require(!source.request(limit + 1))
        source.readUtf8()
    }

    private fun apiRelease() = Release.fromGitHub(metadata("${Project.API}/latest", 256 * 1024L))

    fun latest(checkActive: () -> Unit): Release = try {
        Release.parse(metadata(Project.LATEST, 16_384L))
    } catch (_: IOException) {
        checkActive()
        apiRelease()
    }

    fun download(release: Release, target: File, progress: (Int) -> Unit) {
        fun fetch(url: String) = read(url) { input ->
            target.outputStream().use { copyVerified(input, it, release, progress) }
        }
        try {
            fetch(release.url)
        } catch (error: IOException) {
            if (release.assetId != null) throw error
            progress(0)
            val backup = apiRelease()
            require(backup.version == release.version && backup.sha256 == release.sha256 && backup.size == release.size)
            progress(0)
            fetch(backup.url)
        }
    }

    fun cancel() = client.dispatcher.cancelAll()
}
