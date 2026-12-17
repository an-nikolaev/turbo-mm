package dev.mmalt

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ServerAddressTest {
    @get:Rule val compose = createComposeRule()

    @Test fun requiresAnOriginAndNormalizesItBeforeOpeningTheBrowser() {
        val calls = mutableListOf<String>()
        compose.setContent {
            LoginScreen(LoginPhase.SignedOut, { calls.add(it) }, {}, {}, {})
        }
        val signIn = compose.onNodeWithTag("server-sign-in")
        val input = compose.onNodeWithTag("server-address")
        signIn.assertIsNotEnabled()
        input.performTextReplacement("http://chat.example.org")
        signIn.assertIsNotEnabled()
        input.performTextReplacement("Chat.example.org:8443/")
        signIn.assertIsEnabled().performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("https://chat.example.org:8443"), calls) }
    }
}
