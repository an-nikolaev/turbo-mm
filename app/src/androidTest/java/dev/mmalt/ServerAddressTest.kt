package dev.mmalt

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ServerAddressTest {
    @get:Rule val compose = createComposeRule()

    private var origin by mutableStateOf("https://chat.example.org")
    private var methods by mutableStateOf<LoginMethods?>(null)
    private var phase by mutableStateOf(LoginPhase.SignedOut)
    private var issue by mutableStateOf<LoginIssue?>(null)
    private var mfa by mutableStateOf(false)
    private val calls = mutableListOf<String>()
    private val submissions = mutableListOf<List<String>>()

    @Composable
    private fun Screen() {
        LoginScreen(
            phase = phase, initialAddress = origin, methods = methods, issue = issue, mfaRequired = mfa,
            onDiscover = { calls.add("check $it") },
            onSignIn = { server, method -> calls.add("${method.name.lowercase()} $server") },
            onRetry = { calls.add("retry") }, onSignOut = { error("Unexpected logout") },
            onPassword = { server, user, password, code -> submissions.add(listOf(server, user, password, code)) },
            onCancel = {
                mfa = false
                issue = null
                if (phase != LoginPhase.Methods) phase = LoginPhase.Cancelled
            },
            onChangeServer = {
                methods = null
                phase = LoginPhase.SignedOut
            },
        )
    }

    private fun fill(tag: String, value: String) =
        compose.onNodeWithTag(tag).performScrollTo().also { it.performTextReplacement(value) }

    private fun click(tag: String) = compose.onNodeWithTag(tag).performScrollTo().performClick()

    @Test fun explicitlyChecksOnlyValidOriginsAndExplainsAddressErrors() {
        origin = ""
        compose.setContent { Screen() }
        val next = compose.onNodeWithTag("server-continue")
        val input = compose.onNodeWithTag("server-address")
        next.assertIsNotEnabled()
        compose.onNodeWithTag("address-error").assertDoesNotExist()
        input.performTextReplacement("http://chat.example.org")
        next.assertIsNotEnabled()
        compose.onNodeWithTag("address-error").assertTextContains(UiStrings.Russian.addressHint(AddressIssue.Insecure))
        input.performTextReplacement("chat.example.org/../chat")
        next.assertIsNotEnabled()
        compose.onNodeWithTag("address-error").assertTextContains(UiStrings.Russian.addressHint(AddressIssue.ExtraPath))
        input.performTextReplacement("Chat.example.org:8443/Org/chat/")
        compose.onNodeWithTag("server-sign-in").assertDoesNotExist()
        compose.onNodeWithTag("login-password").assertDoesNotExist()
        compose.runOnIdle { assertTrue(calls.isEmpty()) }
        next.assertIsEnabled().performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("check https://chat.example.org:8443/Org/chat"), calls) }
    }

    @Test fun openIdOnlyAndCombinedMethodsRouteToTheSelectedBrowserProvider() {
        phase = LoginPhase.Methods
        origin = "https://chat.example.org/company/chat"
        methods = LoginMethods(openId = true)
        compose.setContent { Screen() }
        compose.onNodeWithTag("server-sign-in").assertDoesNotExist()
        compose.onNodeWithTag("login-password").assertDoesNotExist()
        compose.onNodeWithTag("login-unsupported").assertDoesNotExist()
        click("server-openid")
        compose.runOnIdle { methods = LoginMethods(openId = true, saml = true, username = true) }
        click("server-sign-in")
        fill("login-id", "me")
        fill("login-password", "example")
        click("server-openid")
        compose.onNodeWithTag("login-submit").assertIsNotEnabled()
        compose.runOnIdle {
            assertTrue(submissions.isEmpty())
            assertEquals(listOf("openid $origin", "saml $origin", "openid $origin"), calls)
        }
    }

    @Test fun samlOnlyShowsNormalizedServerAndNoPasswordField() {
        methods = LoginMethods(saml = true)
        phase = LoginPhase.Methods
        compose.setContent { Screen() }
        compose.onNodeWithText(origin).assertExists()
        compose.onNodeWithTag("login-password").assertDoesNotExist()
        click("server-sign-in")
        compose.runOnIdle {
            assertEquals(listOf("saml $origin"), calls)
            phase = LoginPhase.BrowserUnavailable
        }
        compose.onNodeWithText(UiStrings.Russian.browserUnavailable).assertExists()
        click("change-server")
        compose.onNodeWithTag("server-address").assertTextContains(origin)
    }

    @Test fun unavailableSettingsAllowSamlFallbackButNeverOfferCredentials() {
        phase = LoginPhase.DiscoveryFailed
        issue = LoginIssue.Tls
        compose.setContent { CompositionLocalProvider(LocalStrings provides UiStrings.English) { Screen() } }
        compose.onNodeWithTag("server-sign-in").assertDoesNotExist()
        compose.onNodeWithTag("login-password").assertDoesNotExist()
        compose.onNodeWithText(UiStrings.English.loginError(LoginIssue.Tls)).assertExists()
        compose.runOnIdle { issue = LoginIssue.Unavailable }
        compose.onNodeWithTag("login-password").assertDoesNotExist()
        click("server-sign-in")
        compose.runOnIdle { phase = LoginPhase.Cancelled }
        compose.onNodeWithText("Retry").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("saml $origin", "retry"), calls) }
    }

    @Test fun unsupportedMethodsOfferOnlyAChangeOfServer() {
        phase = LoginPhase.Methods
        methods = LoginMethods(other = true)
        compose.setContent { Screen() }
        compose.onNodeWithTag("login-unsupported").assertExists()
        compose.onNodeWithTag("login-password").assertDoesNotExist()
        compose.onNodeWithTag("server-sign-in").assertDoesNotExist()
        click("change-server")
        compose.onNodeWithTag("server-address").assertTextContains(origin)
    }

    @Test fun maskedCredentialsAndOneTimeCodeStayWithTheConfirmedServer() {
        phase = LoginPhase.Methods
        methods = LoginMethods(username = true)
        compose.setContent { Screen() }
        compose.onNodeWithTag("server-sign-in").assertDoesNotExist()
        compose.onNodeWithTag("login-code").assertDoesNotExist()
        val hidden = SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)
        val send = compose.onNodeWithTag("login-submit")
        fill("login-id", " user ")
        send.assertIsNotEnabled()
        fill("login-password", " example ").assert(hidden).performImeAction()
        compose.runOnIdle {
            assertEquals(listOf(origin, "user", " example ", ""), submissions.single())
            phase = LoginPhase.Submitting
        }
        send.assertIsNotEnabled()
        compose.onNodeWithTag("login-password").assertIsNotEnabled()
        compose.runOnIdle {
            phase = LoginPhase.Methods
            issue = LoginIssue.MfaRequired
            mfa = true
        }
        fill("login-code", "12X456").assert(hidden)
        send.assertIsNotEnabled()
        fill("login-code", "12345")
        send.assertIsNotEnabled()
        fill("login-code", "012 345")
        send.assertIsEnabled().performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(origin, "user", " example ", "012345"), submissions.last())
            issue = LoginIssue.InvalidCode
        }
        send.assertIsNotEnabled()
        compose.onNodeWithText(UiStrings.Russian.loginError(LoginIssue.InvalidCode)).assertExists()
        fill("login-code", "987654")
        click("login-cancel")
        compose.onNodeWithTag("login-code").assertDoesNotExist()
        send.assertIsNotEnabled()
        compose.runOnIdle { assertEquals(2, submissions.size) }
    }

    @Test fun cancelAndBrowserSwitchDiscardTypedPassword() {
        phase = LoginPhase.Methods
        methods = LoginMethods(email = true, saml = true)
        compose.setContent { Screen() }
        fill("login-id", "user@example.org")
        fill("login-password", "example")
        click("server-sign-in")
        val send = compose.onNodeWithTag("login-submit")
        send.assertIsNotEnabled()
        fill("login-password", "example")
        compose.runOnIdle { phase = LoginPhase.Submitting }
        click("login-cancel")
        send.assertIsNotEnabled()
        fill("login-password", "example")
        send.assertIsEnabled()
        compose.runOnIdle { origin = "https://another.example.org" }
        fill("login-id", "user@example.org")
        send.assertIsNotEnabled()
    }

    @Test fun editingAccountDuringMfaResetsTheChallengeAndPassword() {
        phase = LoginPhase.Methods
        methods = LoginMethods(username = true)
        compose.setContent { Screen() }
        fill("login-id", "first")
        fill("login-password", "example")
        click("login-submit")
        compose.runOnIdle { mfa = true }
        fill("login-code", "012345")
        fill("login-id", " first ")
        compose.onNodeWithTag("login-submit").assertIsEnabled()
        fill("login-id", "second")
        compose.onNodeWithTag("login-code").assertDoesNotExist()
        compose.onNodeWithTag("login-submit").assertIsNotEnabled()
        fill("login-password", "different")
        click("login-submit")
        compose.runOnIdle {
            assertEquals(listOf(origin, "second", "different", ""), submissions.last())
        }
    }

    @Test fun restoringAnMfaScreenStartsAFreshPasswordLogin() {
        phase = LoginPhase.Methods
        methods = LoginMethods(ldap = true)
        val restore = StateRestorationTester(compose)
        restore.setContent { Screen() }
        fill("login-id", "user")
        fill("login-password", "example")
        click("login-submit")
        compose.runOnIdle { mfa = true }
        fill("login-code", "012345")
        val send = compose.onNodeWithTag("login-submit")
        send.assertIsEnabled()
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("login-code").assertDoesNotExist()
        fill("login-id", "user")
        send.assertIsNotEnabled()
        fill("login-password", "example")
        send.assertIsEnabled().performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(origin, "user", "example", ""), submissions.last())
            mfa = true
        }
        send.assertIsNotEnabled()
        fill("login-code", "654321")
        send.assertIsEnabled().performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(origin, "user", "example", "654321"), submissions.last())
        }
    }
}
