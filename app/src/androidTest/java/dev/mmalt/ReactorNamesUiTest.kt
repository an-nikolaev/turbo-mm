package dev.mmalt

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import okio.Buffer
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class ReactorNamesUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun changingTabsCancelsMissingNamesAndLoadsTheNewEmptyTab() {
        val me = "m".repeat(26)
        val first = "a".repeat(26)
        val second = "b".repeat(26)
        val calls = CopyOnWriteArrayList<String>()
        val cancelled = CompletableDeferred<Unit>()
        val api = AccountApi("test") { request ->
            val ids = JSONArray(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            assertEquals(1, ids.length())
            val id = ids.getString(0)
            calls += id
            if (id == first) try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
            """[{"id":"$second","username":"alice","first_name":"Alice"}]"""
        }
        compose.setContent {
            val scope = rememberCoroutineScope()
            val people = remember(scope) {
                PeopleReader(scope, api, TypingSender(), {}).apply { update(Directory(selfId = me), null) }
            }
            var tab by remember { mutableStateOf("heart") }
            MaterialTheme {
                CompositionLocalProvider(LocalPeople provides people, LocalReactionUser provides me) {
                    ReactorDialog(tab, listOf("heart:$first", "eyes:$second"),
                        mapOf("heart" to 1, "eyes" to 1), null, me, { tab = it }, {})
                }
            }
        }
        compose.waitUntil(5000) { calls.isNotEmpty() }
        compose.onNodeWithTag("reactor-$first").assertIsDisplayed()
        compose.onNodeWithTag("reactor-tab-eyes").performClick()
        compose.waitUntil(5000) {
            cancelled.isCompleted && compose.onAllNodesWithText("Alice").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("reactor-$first").assertDoesNotExist()
        compose.onNodeWithText("Alice").assertIsDisplayed()
        assertEquals(listOf(first, second), calls)
    }
}
