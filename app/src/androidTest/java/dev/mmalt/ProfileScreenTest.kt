package dev.mmalt

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class ProfileScreenTest {
    @get:Rule val compose = createComposeRule()
    private val id = "m".repeat(26)
    private val directory = Directory(selfId = id, username = "tester")

    @Test fun profileReusesCachedIdentityTracksStatusAndConfirmsChanges() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val calls = CopyOnWriteArrayList<String>()
        val people = PeopleReader(scope, AccountApi("test") { request ->
            calls += "${request.method} ${request.url.encodedPath.removePrefix("/api/v4")}"
            if (request.method == "GET") """{"id":"$id","username":"tester","first_name":"Alex"}"""
            else """{"status":"OK"}"""
        }, TypingSender(), {})
        var visible by mutableStateOf(true)
        try {
            compose.runOnIdle { people.update(directory, null) }
            compose.setContent {
                CompositionLocalProvider(LocalPeople provides people, LocalStrings provides UiStrings.English) {
                    if (visible) ProfileScreen(directory) { error("Unexpected sign-out") }
                }
            }
            compose.waitUntil(5000) { compose.onAllNodesWithTag("edit-status").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Alex").assertIsDisplayed()
            compose.runOnIdle { visible = false }
            compose.waitForIdle()
            compose.runOnIdle {
                people.onEvent(PeopleEvent.Status(id, Presence.Away))
                visible = true
            }
            compose.onNodeWithTag("edit-availability").assertTextContains("Away")
            compose.onNodeWithTag("edit-status").performClick()
            compose.onNodeWithTag("status-text").performTextInput("Lunch")
            assertEquals(listOf("GET /users/$id"), calls.toList())
            compose.onNodeWithTag("profile-confirm").performClick()
            compose.waitUntil(5000) { compose.onAllNodesWithTag("profile-confirm").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("edit-status").assertTextContains("Lunch")
            assertEquals(listOf("GET /users/$id", "PUT /users/me/status/custom"), calls.toList())
        } finally {
            scope.cancel()
        }
    }

    @Test fun settingsAndSignOutRemainAccessibleWithoutProfileService() {
        var signedOut = false
        compose.setContent {
            CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                ProfileScreen(directory) { signedOut = true }
            }
        }
        compose.onNodeWithText("@tester").assertIsDisplayed()
        compose.onNodeWithTag("settings").performScrollTo().performClick()
        compose.onNodeWithTag("show-unread-counts").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("feedback").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("sign-out").performScrollTo().performClick()
        compose.onNodeWithTag("confirm-sign-out").assertIsDisplayed()
        compose.runOnIdle { assertFalse(signedOut) }
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("settings-back").performClick()
        compose.onNodeWithTag("profile-screen").assertIsDisplayed()
        compose.runOnIdle { assertFalse(signedOut) }
    }
}
