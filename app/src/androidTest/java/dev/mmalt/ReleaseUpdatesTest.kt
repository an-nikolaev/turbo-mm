package dev.mmalt

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ReleaseUpdatesTest {
    @get:Rule val compose = createComposeRule()

    @Test fun explicitCheckHandlesEmptyRepositoryThenOffersNewerApk() {
        var calls = 0
        compose.setContent {
            CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                ReleaseUpdates {
                    when (++calls) {
                        1 -> null
                        2 -> error("No connection")
                        else -> PublicRelease("1.0.0", "v1.0.0", 10, "1".repeat(64))
                    }
                }
            }
        }
        compose.runOnIdle { assertEquals(0, calls) }
        val check = compose.onNodeWithTag("release-check")
        check.performClick()
        compose.onNodeWithText("No public releases found").assertIsDisplayed()
        check.performClick()
        compose.onNodeWithText("Could not check for updates").assertIsDisplayed()
        check.performClick()
        compose.onNodeWithTag("release-download").assertIsDisplayed()
        assertEquals(3, calls)
    }
}
