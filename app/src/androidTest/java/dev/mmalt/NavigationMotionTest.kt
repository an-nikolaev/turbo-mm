package dev.mmalt

import android.animation.ValueAnimator
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class NavigationMotionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun tabMotionTracksTheSelectedSideEvenDuringAQuickReversal() {
        assumeTrue(ValueAnimator.areAnimatorsEnabled())
        val motion = ReaderMotion()
        var tab by mutableStateOf(MainTab.Chats)
        var direction by mutableStateOf(LayoutDirection.Ltr)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                Box(with(motion) { Modifier.size(200.dp).animatePage(ReaderPage.Tab(tab)) },
                    contentAlignment = Alignment.Center) {
                    Box(Modifier.size(8.dp).testTag("marker"))
                }
            }
        }
        fun x() = compose.onNodeWithTag("marker").fetchSemanticsNode().boundsInRoot.center.x
        val rest = x()
        val clock = compose.mainClock
        clock.autoAdvance = false
        try {
            compose.runOnIdle { tab = MainTab.Profile }
            clock.advanceTimeBy(48)
            assertTrue(x() > rest)
            compose.runOnIdle { tab = MainTab.Search }
            clock.advanceTimeBy(48)
            assertTrue(x() < rest)
            clock.advanceTimeBy(150)
            assertEquals(rest, x(), 1f)
            compose.runOnIdle {
                direction = LayoutDirection.Rtl
                tab = MainTab.Bookmarks
            }
            clock.advanceTimeBy(48)
            assertTrue(x() < rest)
        } finally { clock.autoAdvance = true }
    }

    @Test fun rapidNavigationReversesWithoutWaitingAndDisablingSnapsToRest() {
        assumeTrue(ValueAnimator.areAnimatorsEnabled())
        val motion = ReaderMotion()
        val prefs = ThemePreferences()
        val home = ReaderPage.Tab(MainTab.Chats)
        val room = ReaderPage.Chat("room")
        var page by mutableStateOf<ReaderPage>(home)
        compose.setContent {
            CompositionLocalProvider(LocalThemePreferences provides prefs, LocalLayoutDirection provides LayoutDirection.Ltr) {
                Box(with(motion) { Modifier.size(200.dp).animatePage(page) }, contentAlignment = Alignment.Center) {
                    Box(Modifier.size(8.dp).testTag("center"))
                }
            }
        }
        fun x() = compose.onNodeWithTag("center").fetchSemanticsNode().boundsInRoot.center.x
        val rest = x()
        val clock = compose.mainClock
        clock.autoAdvance = false
        try {
            fun go(next: ReaderPage) {
                compose.runOnIdle { page = next }
                clock.advanceTimeBy(48)
            }
            go(room)
            val start = x()
            assertTrue(start > rest)
            clock.advanceTimeBy(32)
            assertTrue(x() < start && x() > rest)
            go(ReaderPage.Thread("root"))
            assertTrue(x() > rest)
            compose.runOnIdle { motion.returningTo(room) }
            go(room)
            assertTrue(x() < rest)
            clock.advanceTimeBy(160)
            assertEquals(rest, x(), 1f)
            go(home)
            assertTrue(x() < rest)
            compose.runOnIdle { prefs.update(prefs.appearance.copy(navigationAnimations = false)) }
            clock.advanceTimeByFrame()
            assertEquals(rest, x(), 1f)
            go(ReaderPage.Section(HomeShortcut.Threads))
            assertEquals(rest, x(), 1f)
            compose.runOnIdle { prefs.update(prefs.appearance.copy(navigationAnimations = true)) }
            clock.advanceTimeByFrame()
            assertEquals(rest, x(), 1f)
        } finally {
            clock.autoAdvance = true
        }
    }
}
