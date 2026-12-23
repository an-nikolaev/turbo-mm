package dev.mmalt

import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.SavedStateHandle
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class LoginFlowTest {
    @get:Rule val compose = createComposeRule()

    @Test fun passwordAndMfaSurviveAServerChallengeAndOnlyVerificationIsRetried() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val previous = SERVER
        val origin = "https://chat.example.invalid:8443/Org/chat"
        val name = "test-login-${UUID.randomUUID()}"
        val store = SessionStore(context, name)
        val posts = AtomicInteger()
        val checks = AtomicInteger()
        val token = "t".repeat(26)
        val api = HttpLoginApi { host ->
            Mattermost(host).client.newBuilder().addInterceptor { chain ->
                val request = chain.request()
                val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("test")
                val body = when (request.url.toString()) {
                    "$origin/api/v4/config/client?format=old" -> {
                        response.code(200)
                        """{"EnableSignInWithUsername":"true"}"""
                    }
                    "$origin/api/v4/users/login" -> {
                        posts.incrementAndGet()
                        val data = JSONObject(Buffer().apply { request.body!!.writeTo(this) }.readUtf8())
                        if (data.optString("login_id") == "test" && data.optString("password") == " example " &&
                            data.optString("token") == "012345") {
                            response.code(200).header("Token", token)
                            """{"id":"0123456789abcdefghijklmnop"}"""
                        } else {
                            response.code(401)
                            """{"id":"api.user.check_user_mfa.bad_code.app_error"}"""
                        }
                    }
                    else -> throw java.io.IOException("Unexpected endpoint")
                }
                response.body(body.toResponseBody()).build()
            }.build()
        }
        val chats = object : ChatFactory {
            override fun clear() { context.deleteDatabase(name) }
            override fun open(account: ServerSession, scope: CoroutineScope, expire: () -> Unit): ChatController {
                val db = ChatDatabase.open(context, name)
                val source = ChatApi(ChatHttp { _, _ -> error("No network in this test") })
                return ChatController(scope, source, RoomChatCache(db), expire, close = db::close)
            }
        }
        val login = compose.runOnIdle {
            LoginViewModel(SavedStateHandle(), store, {
                if (it.origin != origin || it.token != token) Verification.Expired
                else if (checks.incrementAndGet() == 1) Verification.Unavailable else Verification.Accepted
            }, chats, api = api)
        }
        fun await(phase: LoginPhase) = compose.waitUntil(10_000) { login.phase.value == phase }
        fun field(tag: String) = compose.onNodeWithTag(tag).performScrollTo()
        try {
            compose.setContent {
                LoginRoute(login, login.phase.collectAsState().value) { _, _ -> error("Unexpected browser sign-in") }
            }
            await(LoginPhase.SignedOut)
            field("server-address").performTextReplacement("Chat.example.invalid:8443/Org/chat/")
            field("server-continue").performClick()
            await(LoginPhase.Methods)
            field("login-id").performTextReplacement("test")
            field("login-password").performTextReplacement(" example ")
            field("login-submit").performClick()
            compose.waitUntil(10_000) { login.mfaRequired }
            field("login-code").performTextReplacement("012345")
            field("login-submit").performClick()
            await(LoginPhase.Offline)
            assertNull(store.load())
            compose.onNodeWithText(UiStrings.Russian.retry).performScrollTo().performClick()
            await(LoginPhase.SignedIn)
            assertEquals(2, posts.get())
            assertEquals(2, checks.get())
            assertEquals(origin, store.load()?.origin)
            assertEquals(token, store.load()?.token)
            compose.runOnIdle { login.signOut() }
            await(LoginPhase.SignedOut)
            assertNull(store.load())
        } finally {
            store.clear()
            chats.clear()
            useServer(previous)
        }
    }
}
