package dev.mmalt

import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class MattermostTest {
    private val token = "abcdefghijklmnopqrstuvwxyz"
    private val server = "https%3A%2F%2Fchat.example.invalid"
    private val fields = "MMAUTHTOKEN=$token&MMCSRF=0123456789abcdefghijklmnop&srv=$server"
    private val callback = "mmauth://callback?$fields"
    private val user = """{"id":"0123456789abcdefghijklmnop","username":"test"}"""

    @Test
    fun acceptsDirectSamlResultWithOrWithoutTrailingSlashes() {
        assertEquals(token, sessionToken(callback))
        assertEquals(token, sessionToken("mmauth://callback/?${fields}%2F"))
        assertEquals(token, sessionToken(callback.replace(server, "https://CHAT.example.invalid:443/")))
        assertNull(sessionToken(callback.replace(server, "chat.example.invalid")))
    }

    @Test
    fun rejectsUnexpectedCallbackDestinations() {
        for (destination in listOf(
            "https://callback", "mmauth://callback.example", "mmauth://name@callback",
            "mmauth://callback:123", "mmauth://callback/other", "mmauth://callback/%2F",
        )) {
            assertNull(destination, sessionToken("$destination?$fields"))
        }
        assertNull(sessionToken("$callback#fragment"))
    }

    @Test
    fun requiresExactServerOrigin() {
        for (origin in listOf(
            "http://chat.example.invalid", "$server.example.org", "$server%40example.org",
            "$server%2Flogin", "$server%3Fquery", "",
        )) {
            assertNull(origin, sessionToken(callback.replace(server, origin)))
        }
        assertNull(sessionToken(callback.substringBefore("&srv=")))
    }

    @Test fun browserLoginsUseTheSelectedSiteAndOnlyAcceptItsDirectCallback() {
        val site = "https://chat.example.invalid/Org/mm"
        val redirect = "redirect_to=mmauth%3A%2F%2Fcallback"
        assertEquals("$site/login/sso/saml?action=mobile&$redirect", browserLoginUrl(site, BrowserLogin.Saml))
        assertEquals("$site/oauth/openid/mobile_login?$redirect", browserLoginUrl(site, BrowserLogin.OpenId))
        assertEquals(token, sessionToken("$callback%2FOrg%2Fmm%2F", site))
        for (suffix in listOf("", "/Org", "/Org/mm2", "/org/mm", "/Org/other/../mm", "/Org/mm%252F")) {
            assertNull(sessionToken("$callback$suffix", site))
        }
        assertThrows(IllegalArgumentException::class.java) { browserLoginUrl("http://example.org", BrowserLogin.OpenId) }
    }

    @Test fun nestedSiteScopesAuthenticatedRequestsAndSearchTimeouts() {
        val site = "https://chat.example.invalid:8443/Org/mm"
        val server = Mattermost(site)
        val client = server.client.newBuilder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("Synthetic").body("{}".toResponseBody()).build()
        }.build()
        fun request(url: String) = Request.Builder().url(url).header("Authorization", "Bearer fake")
            .post("{}".toRequestBody()).build()
        for (path in listOf("posts/search", "files/search", "websocket", "users/me")) {
            val request = request("$site/api/v4/$path")
            assertEquals(if (path.endsWith("/search")) 45_000 else 15_000, server.clientFor(request).callTimeoutMillis)
            client.newCall(request).execute().close()
        }
        for (path in listOf("/api/v4/users/me", "/Org/MM/api/v4/users/me", "/Org/mm2/api/v4/users/me",
            "/Org/mm/../api/v4/users/me", "/Org/mm/static/image.png")) {
            val other = request("https://chat.example.invalid:8443$path")
            assertThrows(IOException::class.java) { client.newCall(other).execute().close() }
        }
    }

    @Test fun accountApiRetainsSiteAndRejectsTraversal() = runBlocking {
        val old = SERVER
        val site = "https://chat.example.invalid/Org/mm"
        try {
            useServer(site)
            val api = AccountApi("fake") { it.url.toString() }
            assertEquals("$site/api/v4/users/me", api.get("/users/me"))
            assertEquals("$site/api/v4/users/ids", api.post("/users/ids", "[]"))
            val error = runCatching { api.get("/../../../users/me") }.exceptionOrNull()
            assertEquals(IllegalArgumentException::class.java, error?.javaClass)
        } finally {
            useServer(old)
        }
    }

    @Test fun acceptsOnlyHttpsOriginsAndRejectsCrossServerCallsBeforeNetworking() {
        assertEquals("https://chat.example.org", parseOrigin(" CHAT.example.org/ "))
        assertEquals("https://chat.example.org:8443", parseOrigin("https://chat.example.org:8443"))
        assertEquals("https://chat.example.org", parseOrigin("https://chat.example.org:443/"))
        assertEquals("https://chat.example.org:8443/Org/chat-2.0",
            parseOrigin(" HTTPS://CHAT.EXAMPLE.ORG:8443/Org/chat-2.0/ "))
        for (url in listOf("", "http://chat.example.org", "https://", "https:///chat.example.org", "chat.example.org?#",
            "user@chat.example.org", "chat.example.org/..", "https://chat.example.org//", "chat.example.org:65536",
            "https://chat.example.org\\evil", "chat.example.org:abc", "chat.example.org%2Fevil", "chat.example.org:",
            "chat.example.org/a/../b", "chat.example.org/a/./b", "chat.example.org/a//b", "chat.example.org/a//",
            "chat.example.org/a/%2e%2e", "chat.example.org/a%2Fb", "https://chat.example.org:/app")) {
            assertNull(url, parseOrigin(url))
        }
        val client = Mattermost("https://a.example.invalid").client
        val request = okhttp3.Request.Builder().url("https://b.example.invalid/api/v4/users/me").build()
        val failure = runCatching { client.newCall(request).execute().close() }.exceptionOrNull()
        assertEquals("Wrong session origin", failure?.message)
    }

    @Test fun addressHintsDistinguishProtocolsPathsAndInvalidHostsWithoutRelaxingValidation() {
        for (url in listOf("", "   ", "chat.example.org", "HTTPS://Chat.example.org:8443/", "[::1]:443")) {
            assertNull(url, addressIssue(url))
        }
        for (url in listOf("HTTP://chat.example.org/", "ftp://chat.example.org")) {
            assertEquals(url, AddressIssue.Insecure, addressIssue(url))
        }
        for (url in listOf("chat.example.org/../work", "https://chat.example.org:8443//login", "chat.example.org?q=1",
            "chat.example.org/#team", "chat.example.org/login?next=https://chat.example.org/")) {
            assertEquals(url, AddressIssue.ExtraPath, addressIssue(url))
        }
        for (url in listOf("https://", "https:///host", "user:password@chat.example.org", "chat.example.org:99999", "ch at.example.org")) {
            assertEquals(url, AddressIssue.Invalid, addressIssue(url))
        }
    }

    @Test
    fun rejectsDuplicateParametersEvenAfterDecoding() {
        for (extra in listOf("srv=$server", "MMCSRF=other", "MMAUTHTOKEN=$token", "%4DMAUTHTOKEN=$token")) {
            assertNull(sessionToken("$callback&$extra"))
        }
    }

    @Test
    fun rejectsMissingOrMalformedCredentials() {
        assertNull(sessionToken("mmauth://callback?MMAUTHTOKEN=$token&srv=$server"))
        assertNull(sessionToken("mmauth://callback?MMCSRF=csrf&srv=$server"))
        assertNull(sessionToken("mmauth://callback?MMAUTHTOKEN=$token&MMCSRF=%20&srv=$server"))
        for (value in listOf("", "a".repeat(19), "a".repeat(257), "$token%0D%0AX%3A1", "$token%26x", "%zz")) {
            assertNull(sessionToken(callback.replace(token, value)))
        }
    }

    @Test
    fun cancelledOrIncompleteFlowHasNoSession() {
        assertNull(sessionToken(""))
        assertNull(sessionToken("mmauth://callback"))
        assertNull(sessionToken("mmauth://callback?error=access_denied&srv=$server"))
    }

    @Test
    fun acceptsSuccessfulUserResponse() {
        assertEquals(Verification.Accepted, checkUserResponse(200, user))
    }

    @Test fun identityComesOnlyFromAVerifiedResponse() {
        val ids = mutableListOf<Pair<String, String>>()
        for ((status, body) in listOf(401 to user, 502 to user, 200 to "{}", 200 to """{"id":"invalid"}""",
            200 to user, 200 to """{"id":"0123456789abcdefghijklmnop","username":null}""")) {
            checkUserResponse(status, body) { id, username -> ids.add(id to username) }
        }
        val id = "0123456789abcdefghijklmnop"
        assertEquals(listOf(id to "test", id to ""), ids)
    }

    @Test
    fun onlyUnauthorizedExpiresTheSession() {
        assertEquals(Verification.Expired, checkUserResponse(401, ""))
        for (status in listOf(204, 302, 403, 429, 503)) {
            assertEquals("HTTP $status", Verification.Unavailable, checkUserResponse(status, user))
        }
    }

    @Test
    fun rejectsLoginPagesAndMissingOrInvalidUserIds() {
        for (body in listOf(
            "<html>Sign in</html>", "", "{", "{}", "[]", """{"id":null}""",
            """{"id":"short"}""", """{"id":"0123456789abcdefghijklmnoP"}""",
            """{"id":12345678901234567890123456}""", """{"id":"api.context.session_expired.app_error"}""",
        )) {
            assertEquals(body, Verification.Unavailable, checkUserResponse(200, body))
        }
    }
}
