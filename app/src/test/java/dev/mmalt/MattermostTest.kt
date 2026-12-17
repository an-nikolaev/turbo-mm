package dev.mmalt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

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

    @Test fun acceptsOnlyHttpsOriginsAndRejectsCrossServerCallsBeforeNetworking() {
        assertEquals("https://chat.example.org", parseOrigin(" CHAT.example.org/ "))
        assertEquals("https://chat.example.org:8443", parseOrigin("https://chat.example.org:8443"))
        assertEquals("https://chat.example.org", parseOrigin("https://chat.example.org:443/"))
        for (url in listOf("", "http://chat.example.org", "https://", "https:///chat.example.org", "chat.example.org?#",
            "user@chat.example.org", "chat.example.org/..", "https://chat.example.org//", "chat.example.org:65536",
            "https://chat.example.org\\evil", "chat.example.org:abc", "chat.example.org%2Fevil", "chat.example.org:")) {
            assertNull(url, parseOrigin(url))
        }
        val client = Mattermost("https://a.example.invalid").client
        val request = okhttp3.Request.Builder().url("https://b.example.invalid/api/v4/users/me").build()
        val failure = runCatching { client.newCall(request).execute().close() }.exceptionOrNull()
        assertEquals("Wrong session origin", failure?.message)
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
