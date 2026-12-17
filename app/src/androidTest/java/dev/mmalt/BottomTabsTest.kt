package dev.mmalt

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class BottomTabsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun navigationFollowsMainThemeAndAvatarSelectsProfile() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val people = PeopleReader(scope, AccountApi("fake") { error("Unexpected request") }, TypingSender(), {})
        val directory = Directory(selfId = "u".repeat(26), username = "user")
        val prefs = ThemePreferences().apply { update(Appearance(ThemeMode.Light)) }
        var selected by mutableStateOf(MainTab.Chats)
        var language by mutableStateOf(UiStrings.English)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalThemePreferences provides prefs, LocalPeople provides people,
                    LocalStrings provides language) {
                    MaterialTheme(colorScheme = Navy) {
                        Box(Modifier.safeDrawingPadding()) { BottomTabs(selected, directory) { selected = it } }
                    }
                }
            }
            val bar = compose.onNodeWithTag("bottom-tabs").assertHeightIsEqualTo(52.dp)
            fun background() = bar.captureToImage().toPixelMap()[2, 10].toArgb()
            assertEquals(Color.White.toArgb(), background())
            compose.runOnIdle {
                prefs.update(Appearance(ThemeMode.Dark))
                people.onEvent(PeopleEvent.Status(directory.selfId, Presence.Online))
            }
            assertEquals(Night.background.toArgb(), background())
            compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)).assertCountEquals(5)
            compose.onNodeWithTag("tab-chats").assertIsSelected()
            for (tab in MainTab.entries) {
                compose.onNodeWithTag("tab-${tab.name.lowercase()}").performClick().assertIsSelected()
                compose.runOnIdle { assertEquals(tab, selected) }
            }
            compose.onNodeWithTag("tab-chats").assertIsNotSelected()
            compose.onNodeWithTag("tab-profile").assert(hasStateDescription("Online"))
            compose.onNodeWithTag("profile-${directory.selfId}").assertDoesNotExist()
            compose.onNodeWithContentDescription("Mentions").assertIsDisplayed()
            compose.runOnIdle { assertNull(people.dialog); language = UiStrings.Russian }
            compose.onNodeWithContentDescription("Упоминания").assertIsDisplayed()
        } finally {
            scope.cancel()
        }
    }
}
