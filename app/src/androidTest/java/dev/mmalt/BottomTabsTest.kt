package dev.mmalt

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class BottomTabsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun rtlMarkerStartsOnSelectedTabAndSnapsWhenAnimationsAreDisabledMidSwitch() {
        val prefs = ThemePreferences()
        val directory = Directory(selfId = "user")
        var selected by mutableStateOf(MainTab.Profile)
        compose.setContent {
            CompositionLocalProvider(LocalThemePreferences provides prefs, LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme(colorScheme = Day) {
                    Box(Modifier.safeDrawingPadding()) { BottomTabs(selected, directory) { selected = it } }
                }
            }
        }
        fun markerSlots(): List<Int> {
            val pixels = compose.onNodeWithTag("bottom-tabs").captureToImage().toPixelMap()
            return MainTab.entries.indices.filter { slot ->
                pixels[(2 * slot + 1) * pixels.width / (2 * MainTab.entries.size), 1].toArgb() == Day.primary.toArgb()
            }
        }
        assertEquals(listOf(0), markerSlots())
        compose.mainClock.autoAdvance = false
        try {
            // Drive the selection directly so a press ripple cannot tint the sampled pixels.
            compose.runOnIdle { selected = MainTab.Chats }
            compose.mainClock.advanceTimeBy(48)
            compose.onNodeWithTag("tab-chats").assertIsSelected()
            compose.runOnIdle { prefs.update(prefs.appearance.copy(navigationAnimations = false)) }
            compose.mainClock.advanceTimeByFrame()
            // Android draws asynchronously. Keep the Compose clock frozen at the first
            // frame after the preference change until that frame reaches the surface.
            compose.waitUntil(2000) { markerSlots() == listOf(MainTab.entries.lastIndex) }
            compose.runOnIdle { selected = MainTab.Search }
            compose.mainClock.advanceTimeByFrame()
            compose.waitUntil(2000) { markerSlots() == listOf(MainTab.entries.lastIndex - 1) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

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
