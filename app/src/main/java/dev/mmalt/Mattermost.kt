package dev.mmalt

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// One signed-in account. The transport separately pins every client to its own session.
@Volatile private var currentOrigin = "https://chat.example.invalid".toHttpUrl()
internal val SERVER get() = currentOrigin.toString().removeSuffix("/")
internal val serverOrigin get() = currentOrigin
internal const val REDIRECT_SCHEME = "mmauth"
internal val LOGIN_URL get() = "$SERVER/login/sso/saml?action=mobile&redirect_to=$REDIRECT_SCHEME%3A%2F%2Fcallback"

internal fun parseOrigin(input: String): String? {
    val text = input.trim()
    if (text.isEmpty() || text.any { it.isWhitespace() || it.isISOControl() || it in "@?#%\\" }) return null
    val absolute = if (text.startsWith("https://", true)) text else "https://$text"
    val authority = absolute.substring(8).removeSuffix("/")
    if (authority.isEmpty() || '/' in authority || authority.endsWith(':')) return null
    val url = absolute.toHttpUrlOrNull() ?: return null
    if (!url.isHttps || url.encodedPath != "/" || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    return url.toString().removeSuffix("/")
}

internal fun useServer(origin: String) {
    require(parseOrigin(origin) == origin)
    currentOrigin = origin.toHttpUrl()
}

internal fun HttpUrl.belongsTo(origin: HttpUrl): Boolean =
    scheme == origin.scheme && host == origin.host && port == origin.port && username.isEmpty() && password.isEmpty()

// Only parse the result delivered to the initiating Auth Tab, never an incoming VIEW intent.
// The direct SAML callback contains credentials. Keep the URI out of logs and saved state.
internal fun sessionToken(callback: String, origin: String = SERVER): String? {
    val uri = try {
        URI(callback)
    } catch (_: URISyntaxException) {
        return null
    }
    if (uri.scheme != REDIRECT_SCHEME || uri.rawAuthority != "callback" ||
        uri.rawPath !in listOf("", "/") || uri.rawFragment != null
    ) return null

    fun decode(value: String) = URLDecoder.decode(value, "UTF-8")
    val fields = mutableMapOf<String, String>()
    for (part in uri.rawQuery?.split('&') ?: return null) {
        val name = decode(part.substringBefore('='))
        if (fields.put(name, decode(part.substringAfter('=', ""))) != null) return null
    }
    val source = fields["srv"] ?: return null
    if (!source.startsWith("https://", true) || parseOrigin(source) != origin || fields["MMCSRF"].isNullOrBlank()) return null
    return fields["MMAUTHTOKEN"]?.takeIf { it.matches(Regex("[A-Za-z0-9._~-]{20,256}")) }
}

internal enum class Verification { Accepted, Expired, Unavailable }

// Only the outbox may retry a post. In particular a 408 or 503 must not replay the body inside OkHttp.
internal fun RequestBody.oneShot() = object : RequestBody() {
    override fun contentType() = this@oneShot.contentType()
    override fun contentLength() = this@oneShot.contentLength()
    override fun writeTo(sink: BufferedSink) = this@oneShot.writeTo(sink)
    override fun isOneShot() = true
}

internal class Mattermost(origin: String) {
    private val pinned = origin.toHttpUrl()
    internal val client by lazy {
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                if (!request.url.belongsTo(pinned)) throw IOException("Wrong session origin")
                chain.proceed(request)
            }
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    // Global search can take longer than a timeline refresh. Share origin checks, dispatcher and connections.
    private val searchClient by lazy {
        client.newBuilder()
            .readTimeout(40, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    internal fun clientFor(request: Request): OkHttpClient = when (request.url.encodedPath) {
        "/api/v4/posts/search", "/api/v4/files/search" -> if (request.method == "POST") searchClient else client
        else -> client
    }

    suspend fun verify(token: String): Verification = try {
        checkUserResponse(200, authenticated(token).request("/users/me", null))
    } catch (e: ChatHttpException) {
        checkUserResponse(e.status, "")
    } catch (_: IOException) {
        Verification.Unavailable
    }

    fun receipts(token: String): ReadReceipts = MattermostReceipts(token, ::execute)
    fun api(token: String) = AccountApi(token, ::execute)
    fun botActions(token: String) = BotActionApi(token, ::execute)
    fun botForms(token: String) = BotFormApi(token, ::execute)
    fun sender(token: String) = MattermostSender(token, ::execute)
    fun reactions(token: String) = MattermostReactions(token, ::execute)
    fun unread(token: String) = MattermostUnread(token, ::execute)
    fun bookmarks(token: String) = MattermostBookmarks(token, ::execute)
    fun following(token: String) = MattermostFollowing(token, ::execute)
    fun edits(token: String) = MattermostEdits(token, ::execute)
    fun search(token: String) = MattermostSearch(token, ::execute)
    fun scheduled(token: String) = ScheduledApi(token, ::execute)

    fun authenticated(token: String) = ChatHttp { path, body ->
        require(path.startsWith('/') && (body == null || path in setOf("/users/ids", "/posts/search", "/posts/ids")))
        val request = Request.Builder()
            .url("$SERVER/api/v4$path")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .apply {
                if (body != null) post(body.toRequestBody("application/json".toMediaType()))
            }
            .build()
        execute(request)
    }

    private suspend fun execute(request: Request): String = suspendCancellableCoroutine { pending ->
        val call = clientFor(request).newCall(request)
        pending.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                pending.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    pending.resume(response.use {
                        val created = it.code == 201 && (request.method == "POST" ||
                            request.url.encodedPath.startsWith("/api/v4/posts/schedule/"))
                        if (it.code != 200 && !created && it.code != 204) {
                            throw ChatHttpException(it.code)
                        }
                        it.body.string()
                    })
                } catch (e: IOException) {
                    pending.resumeWithException(e)
                }
            }
        })
    }
}

internal fun interface ChatHttp {
    suspend fun request(path: String, body: String?): String
}

internal class AccountApi(private val token: String, private val execute: suspend (Request) -> String) {
    private fun String.jsonBody() = toRequestBody("application/json".toMediaType())

    private suspend fun call(method: String, path: String, body: RequestBody? = null): String {
        require(path.startsWith('/') && !path.startsWith("//"))
        val request = Request.Builder().url("$SERVER/api/v4$path")
            .header("Authorization", "Bearer $token").header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .method(method, body)
            .build()
        require(request.url.encodedPath.startsWith("/api/v4/"))
        return execute(request)
    }

    suspend fun get(path: String) = call("GET", path)
    suspend fun post(path: String, body: String) = call("POST", path, body.jsonBody())
    suspend fun postOnce(path: String, body: String) = call("POST", path, body.jsonBody().oneShot())
    suspend fun put(path: String, body: String) = call("PUT", path, body.jsonBody())
    suspend fun patch(path: String, body: String) = call("PATCH", path, body.jsonBody())
    suspend fun delete(path: String) = call("DELETE", path)
    suspend fun deleteOnce(path: String) = call("DELETE", path, "".toRequestBody().oneShot())
}

internal class ChatHttpException(val status: Int) : IOException("HTTP $status")

internal fun checkUserResponse(status: Int, body: String): Verification {
    if (status == 401) return Verification.Expired
    if (status != 200) return Verification.Unavailable
    // A captive network can return HTTP 200 and a login page instead of a Mattermost user.
    val id = try {
        JSONObject(body).opt("id") as? String
    } catch (_: JSONException) {
        null
    }
    return if (id != null && id.matches(Regex("[a-z0-9]{26}"))) {
        Verification.Accepted
    } else {
        Verification.Unavailable
    }
}
