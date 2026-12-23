package dev.mmalt

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val RELEASE_REPOSITORY = "an-nikolaev/turbo-mm"
internal const val PROJECT_PAGE = "https://github.com/$RELEASE_REPOSITORY"
internal const val RELEASES_PAGE = "$PROJECT_PAGE/releases"
private const val RELEASE_API = "https://api.github.com/repos/$RELEASE_REPOSITORY/releases/latest"
private const val MAX_APK_BYTES = 80L * 1024 * 1024
private val stableVersion = Regex("""(?:0|[1-9][0-9]{0,5})(?:\.(?:0|[1-9][0-9]{0,5})){2}""")

internal data class PublicRelease(val version: String, val tag: String, val bytes: Long, val digest: String) : java.io.Serializable {
    val name get() = "turbo-mm-$version.apk"
    val url get() = "$RELEASES_PAGE/download/$tag/$name"

    fun newerThan(installed: String): Boolean {
        require(stableVersion.matches(installed))
        val left = version.split('.').map(String::toInt)
        val right = installed.split('.').map(String::toInt)
        val first = left.indices.firstOrNull { left[it] != right[it] } ?: return false
        return left[first] > right[first]
    }
}

internal fun parsePublicRelease(json: String): PublicRelease {
    val release = JSONObject(json)
    require(!release.getBoolean("prerelease") && !release.getBoolean("draft"))
    val tag = release.getString("tag_name")
    val version = tag.removePrefix("v")
    require(stableVersion.matches(version))
    val files = release.getJSONArray("assets")
    val apk = (0 until files.length()).map { files.getJSONObject(it) }
        .single { it.optString("name") == "turbo-mm-$version.apk" }
    val digest = apk.getString("digest")
    require(Regex("sha256:[a-f0-9]{64}").matches(digest))
    val parsed = PublicRelease(version, tag, apk.getLong("size"), digest.substringAfter(':'))
    require(parsed.bytes in 1..MAX_APK_BYTES && apk.getString("browser_download_url") == parsed.url)
    return parsed
}

internal fun ByteArray.releaseHash() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

internal fun copyRelease(input: InputStream, output: OutputStream, release: PublicRelease, progress: (Int) -> Unit) {
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(32 * 1024)
    var bytes = 0L
    var percent = -1
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        bytes += read
        require(bytes <= release.bytes)
        hash.update(buffer, 0, read)
        output.write(buffer, 0, read)
        val next = (100L * bytes / release.bytes).toInt()
        if (next != percent) progress(next)
        percent = next
    }
    require(bytes == release.bytes && hash.digest().releaseHash() == release.digest)
}

internal fun HttpUrl.isReleaseHost() = isHttps && port == 443 && username.isEmpty() && password.isEmpty() &&
    host in setOf("api.github.com", "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")

// A separate, cookie-free client. Never attach a Mattermost token, host or session to these requests.
internal object ReleaseCheck {
    private val http by lazy {
        OkHttpClient.Builder().followSslRedirects(false)
            .callTimeout(150, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                if (!chain.request().url.isReleaseHost()) throw IOException("Invalid release host")
                chain.proceed(chain.request())
            }.build()
    }

    private suspend fun <T> request(url: String, read: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = http.newCall(Request.Builder().url(url).header("User-Agent", "Turbo-MM-Android").build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val value = response.use(read)
                        continuation.resume(value)
                    } catch (e: Exception) {
                        continuation.resumeWithException(e)
                    }
                }
            })
        }

    suspend fun latest(): PublicRelease? = request(RELEASE_API) { response ->
        if (response.code == 404) return@request null
        if (!response.isSuccessful) throw IOException("Update check failed")
        val body = response.body.source()
        require(!body.request(512L * 1024))
        parsePublicRelease(body.readUtf8())
    }

    suspend fun download(release: PublicRelease, file: File, progress: (Int) -> Unit) {
        request(release.url) { response ->
            if (response.code != 200) throw IOException("Download failed")
            file.outputStream().use { copyRelease(response.body.byteStream(), it, release, progress) }
        }
    }
}
