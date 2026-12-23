package dev.mmalt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException

class LoginApiTest {
    private val origin = "https://chat.example.invalid:8443"
    private val user = """{"id":"0123456789abcdefghijklmnop"}"""
    private val token = "t".repeat(26)
    private val requests = mutableListOf<Request>()
    private val client = Mattermost(origin).client

    // Intercept before networking but exercise the real pinned client, callbacks and parsers.
    private fun api(respond: (Request) -> Response) = HttpLoginApi {
        client.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            respond(request)
        }.build()
    }

    private fun Request.reply(status: Int, json: String, vararg tokens: String) =
        Response.Builder().request(this).protocol(Protocol.HTTP_1_1).code(status).message("test")
            .body(json.toResponseBody()).apply {
                for (value in tokens) addHeader("token", value)
                if (status == 307) header("Location", "https://other.example.invalid/")
            }.build()

    @Test fun discoveryUsesOnlyPublicSignInSwitchesAtTheSelectedOrigin() = runBlocking {
        val cases = mapOf(
            """{"EnableSaml":"true","EnableSignInWithEmail":"false"}""" to LoginMethods(saml = true),
            """{"EnableSignInWithEmail":true,"EnableSignInWithUsername":"true","EnableSaml":true}""" to
                LoginMethods(email = true, username = true, saml = true),
            """{"EnableLdap":"true"}""" to LoginMethods(ldap = true),
            """{"EnableSignUpWithOpenId":"true","EnableSignUpWithEmail":"true"}""" to LoginMethods(openId = true),
            """{"EnableSignUpWithOpenId":true,"EnableSaml":"true"}""" to LoginMethods(openId = true, saml = true),
            """{"EnableSignUpWithOpenId":false,"EnableSignUpWithGoogle":"true"}""" to LoginMethods(other = true),
            """{"EnableSignInWithEmail":"false","EnableSaml":false}""" to LoginMethods(),
        )
        for ((json, expected) in cases) {
            val result = api { it.reply(200, json) }.discover(origin) as LoginResult.Success
            assertEquals(expected, result.value)
        }
        assertEquals(cases.size, requests.size)
        for (request in requests) {
            assertEquals("GET", request.method)
            assertEquals("$origin/api/v4/config/client?format=old", request.url.toString())
            assertNull(request.body)
            assertNull(request.header("Authorization"))
            assertNull(request.header("Cookie"))
        }
    }

    @Test fun discoveryRejectsCaptivePagesUnrelatedJsonAndMalformedFlags() = runBlocking {
        for (body in listOf("<html>login</html>", "{", "{}", """{"EnableSignUpWithEmail":"true"}""",
            """{"EnableSaml":1}""", """{"EnableSignInWithEmail":"yes"}""", " ".repeat(1_048_577))) {
            assertEquals(LoginResult.Failure(LoginIssue.InvalidServer), api { it.reply(200, body) }.discover(origin))
        }
        for (status in listOf(401, 403)) {
            assertEquals(LoginResult.Failure(LoginIssue.Unavailable), api { it.reply(status, "{}") }.discover(origin))
        }
    }

    @Test fun discoveryAndPasswordUseTheSameNestedSite() = runBlocking {
        val site = "$origin/Org/chat"
        val api = HttpLoginApi { selected ->
            Mattermost(selected).client.newBuilder().addInterceptor { chain ->
                val request = chain.request()
                requests.add(request)
                if (request.method == "GET") request.reply(200, """{"EnableSignUpWithOpenId":true,"EnableLdap":true}""")
                else request.reply(200, user, token)
            }.build()
        }
        val methods = api.discover(site) as LoginResult.Success
        assertEquals(LoginMethods(ldap = true, openId = true), methods.value)
        val login = api.login(site, "test", "example") as LoginResult.Success
        assertEquals(site, login.value.origin)
        assertEquals(listOf("$site/api/v4/config/client?format=old", "$site/api/v4/users/login"),
            requests.map { it.url.toString() })
    }

    @Test fun passwordAndOptionalMfaUseOneShotJsonAndReturnOnlyASessionCandidate() = runBlocking {
        val login = "Name@example.invalid"
        val password = " pass&\n\"пароль "
        for ((code, status) in listOf("" to 200, "012345" to 201)) {
            val api = api { it.reply(status, user, token) }
            val result = api.login(origin, " $login ", password, code) as LoginResult.Success
            assertEquals(origin, result.value.origin)
            assertEquals(token, result.value.token)
            assertFalse(result.toString().contains(token))
            val request = requests.last()
            assertEquals("POST", request.method)
            assertEquals("$origin/api/v4/users/login", request.url.toString())
            assertNull(request.header("Authorization"))
            assertNull(request.header("Cookie"))
            assertEquals("no-store", request.header("Cache-Control"))
            assertTrue(request.header("User-Agent")!!.contains("Android"))
            val body = request.body!!
            assertTrue(body.isOneShot())
            val buffer = Buffer()
            body.writeTo(buffer)
            val payload = JSONObject(buffer.readUtf8())
            assertEquals(login, payload.getString("login_id"))
            assertEquals(password, payload.getString("password"))
            if (code.isEmpty()) assertFalse(payload.has("token")) else assertEquals(code, payload.getString("token"))
        }
        assertEquals(2, requests.size)
    }

    @Test fun mfaChallengesAndRateLimitsAreDistinctFromBadCredentials() = runBlocking {
        for (id in listOf("mfa.validate_token.authenticate.app_error", "ent.mfa.validate_token.authenticate.app_error",
            "api.user.check_user_mfa.bad_code.app_error")) {
            val api = api { it.reply(401, """{"id":"$id"}""") }
            assertEquals(LoginResult.Failure(LoginIssue.MfaRequired), api.login(origin, "test", "pass"))
            assertEquals(LoginResult.Failure(LoginIssue.InvalidCode), api.login(origin, "test", "pass", "012345"))
        }
        val denied = api { it.reply(401, """{"id":"api.user.login.invalid_credentials_email_username"}""") }
        assertEquals(LoginResult.Failure(LoginIssue.Credentials), denied.login(origin, "test", "pass"))
        val limited = api { it.reply(401, """{"id":"api.user.check_user_login_attempts.too_many.app_error"}""") }
        assertEquals(LoginResult.Failure(LoginIssue.RateLimited), limited.login(origin, "test", "pass"))
    }

    @Test fun accountRestrictionsAreNotReportedAsAWrongPassword() = runBlocking {
        for ((id, issue) in mapOf(
            "api.user.login.not_verified.app_error" to LoginIssue.EmailUnverified,
            "api.user.login.inactive.app_error" to LoginIssue.Inactive,
        )) {
            val api = api { it.reply(401, """{"id":"$id","message":"internal server detail"}""") }
            assertEquals(LoginResult.Failure(issue), api.login(origin, "test", "pass"))
        }
    }

    @Test fun successRequiresOneValidTokenHeaderAndAUserResponse() = runBlocking {
        for (response in listOf<(Request) -> Response>(
            { it.reply(200, user) }, { it.reply(200, user, "short") }, { it.reply(200, user, token, token) },
            { it.reply(200, "<html>sign in</html>", token) }, { it.reply(201, """{"id":"error"}""", token) },
        )) {
            assertEquals(LoginResult.Failure(LoginIssue.InvalidServer), api(response).login(origin, "test", "pass"))
        }
    }

    @Test fun badOriginsAndInvalidFieldsAreRejectedBeforeAnyNetworkCall() = runBlocking {
        val api = HttpLoginApi { error("must not create a client") }
        for (address in listOf("http://chat.example.org", "$origin/../path", "https://user@chat.example.org")) {
            assertEquals(LoginResult.Failure(LoginIssue.InvalidServer), api.discover(address))
            assertEquals(LoginResult.Failure(LoginIssue.InvalidServer), api.login(address, "test", "pass"))
        }
        assertEquals(LoginResult.Failure(LoginIssue.Credentials), api.login(origin, " ", "pass"))
        assertEquals(LoginResult.Failure(LoginIssue.Credentials), api.login(origin, "test", ""))
        assertEquals(LoginResult.Failure(LoginIssue.InvalidCode), api.login(origin, "test", "pass", "12345x"))
    }

    @Test fun errorsNeverFollowRedirectsOrReplayPasswords() = runBlocking {
        val cases = mapOf(307 to LoginIssue.Redirect, 408 to LoginIssue.Network, 429 to LoginIssue.RateLimited,
            503 to LoginIssue.Unavailable, 404 to LoginIssue.InvalidServer)
        for ((status, issue) in cases) {
            val api = api { it.reply(status, user, token) }
            assertEquals(LoginResult.Failure(issue), api.discover(origin))
            assertEquals(LoginResult.Failure(issue), api.login(origin, "test", "pass"))
        }
        assertEquals(LoginResult.Failure(LoginIssue.Tls), api { throw SSLHandshakeException("test") }.discover(origin))
        assertEquals(LoginResult.Failure(LoginIssue.Network), api { throw IOException() }.login(origin, "test", "pass"))
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertEquals(cases.size * 2 + 2, requests.size)
    }

    @Test fun cancellationStopsTheUnderlyingLoginCall() = runBlocking {
        val started = CompletableDeferred<Call>()
        val release = CountDownLatch(1)
        val api = HttpLoginApi {
            client.newBuilder().addInterceptor { chain ->
                started.complete(chain.call())
                release.await(5, TimeUnit.SECONDS)
                chain.request().reply(200, user, token)
            }.build()
        }
        val job = launch { api.login(origin, "test", "pass") }
        try {
            val call = withTimeout(5_000) { started.await() }
            job.cancelAndJoin()
            assertTrue(call.isCanceled())
        } finally {
            release.countDown()
        }
    }
}
