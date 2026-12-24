package dev.mmalt

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

@Composable
internal fun navigationAnimationsEnabled(): Boolean {
    val durationScale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    return LocalThemePreferences.current?.appearance?.navigationAnimations != false &&
        durationScale?.scaleFactor != 0f && ValueAnimator.areAnimatorsEnabled()
}

// Only the visible destination identifies a transition. New pages of history, focus
// changes within a chat and refreshes of the hidden directory must not restart it.
internal sealed interface ReaderPage {
    data class Tab(val tab: MainTab) : ReaderPage
    data class Section(val shortcut: HomeShortcut) : ReaderPage
    data class Chat(val id: String) : ReaderPage
    data class Thread(val root: String) : ReaderPage
}

internal enum class PageTransition(val millis: Int, val shiftDp: Int, val fade: Float) {
    Forward(160, 56, .42f), Back(130, -40, .35f), Tab(100, 14, .30f),
}

internal class ReaderMotion {
    private var shown: ReaderPage? = null
    private var returningTo: ReaderPage? = null

    // A permalink can return to a different chat or thread at the same depth.
    fun returningTo(page: ReaderPage) {
        returningTo = page.takeUnless { it == shown }
    }

    private fun transition(page: ReaderPage): PageTransition? = when {
        shown == null || shown == page -> null
        shown is ReaderPage.Tab && page is ReaderPage.Tab -> PageTransition.Tab
        page == returningTo || page is ReaderPage.Tab -> PageTransition.Back
        page is ReaderPage.Section && shown !is ReaderPage.Tab -> PageTransition.Back
        else -> PageTransition.Forward
    }

    @Composable
    fun Modifier.animatePage(page: ReaderPage): Modifier {
        val enabled = navigationAnimationsEnabled()
        val previous = remember(this@ReaderMotion, page) { shown }
        val move = remember(this@ReaderMotion, page, enabled) { if (enabled) transition(page) else null }
        SideEffect {
            shown = page
            returningTo = null
        }
        if (move == null) return this

        // Animate only the incoming layer. The old screen stops handling input and
        // read receipts immediately. A subsequent tap cancels the old animation.
        var running by remember(this@ReaderMotion, page, move) { mutableStateOf(true) }
        if (!running) return this
        val remaining = remember(this@ReaderMotion, page, move) { Animatable(1f) }
        LaunchedEffect(remaining) {
            remaining.animateTo(0f, tween(move.millis))
            running = false
        }
        val appearance = LocalThemePreferences.current?.appearance ?: Appearance()
        val dark = isSystemInDarkTheme()
        val from = appearance.colors((previous as? ReaderPage.Tab)?.tab == MainTab.Chats, dark).background
        val to = appearance.colors((page as? ReaderPage.Tab)?.tab == MainTab.Chats, dark).background
        // Enter from the selected tab's side, including a leftward jump over several tabs.
        val earlier = previous is ReaderPage.Tab && page is ReaderPage.Tab && page.tab < previous.tab
        val sign = if ((LocalLayoutDirection.current == LayoutDirection.Rtl) != earlier) -1 else 1
        return drawBehind { drawRect(lerp(to, from, remaining.value)) }.graphicsLayer {
            val fraction = remaining.value
            translationX = sign * move.shiftDp.dp.toPx() * fraction
            alpha = 1f - move.fade * fraction
        }
    }
}
