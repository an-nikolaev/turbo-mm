package dev.mmalt

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

internal enum class MainTab { Chats, Search, Mentions, Bookmarks, Profile }

@Composable
internal fun BottomTabs(selected: MainTab, directory: Directory, onSelect: (MainTab) -> Unit) {
    val ui = LocalStrings.current
    // The blue channel list is an independent preference. Tabs follow the main theme.
    val current = MaterialTheme.colorScheme
    val colors = if (current === Navy) (LocalThemePreferences.current?.appearance ?: Appearance())
        .colors(channelList = false, systemDark = isSystemInDarkTheme()) else current
    val dark = colors.background.luminance() < .5f
    val surface = if (dark) colors.background else Color.White
    val active = if (dark) Color(0xFF92AFFF) else colors.primary
    val marker = if (dark) Color(0xFF346EE5) else colors.primary
    val inactive = colors.onBackground.copy(alpha = .56f)
    val target = selected.ordinal.toFloat()
    val position = if (navigationAnimationsEnabled()) {
        animateFloatAsState(target, tween(100), label = "Selected tab")
    } else null
    MaterialTheme(colorScheme = colors) {
        Row(Modifier.fillMaxWidth().height(52.dp).testTag("bottom-tabs").selectableGroup()
            .background(surface).drawWithCache {
                val cell = size.width / MainTab.entries.size
                val inset = 4.dp.toPx()
                val outline = RoundedCornerShape(bottomStart = 4.dp, bottomEnd = 4.dp).createOutline(
                    Size((cell - 2 * inset).coerceAtLeast(0f), inset), layoutDirection, this,
                )
                onDrawBehind {
                    drawLine(colors.onBackground.copy(alpha = .12f), Offset.Zero, Offset(size.width, 0f), 2f)
                    // Only invalidate drawing while the indicator moves. Selection already follows the tap.
                    val start = (position?.value ?: target) * cell
                    val left = if (layoutDirection == LayoutDirection.Rtl) size.width - cell - start else start
                    translate(left = left + inset) { drawOutline(outline, marker) }
                }
            }) {
            for (tab in MainTab.entries) {
                val chosen = selected == tab
                val label = when (tab) {
                    MainTab.Chats -> ui.chats
                    MainTab.Search -> ui.searchMessages
                    MainTab.Mentions -> ui.peopleText("Mentions", "Упоминания")
                    MainTab.Bookmarks -> ui.bookmarks
                    MainTab.Profile -> ui.peopleText("My profile", "Мой профиль")
                }
                Box(Modifier.weight(1f).fillMaxHeight().testTag("tab-${tab.name.lowercase()}")
                    .selectable(chosen, role = Role.Tab) { onSelect(tab) }
                    .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
                    if (tab == MainTab.Profile && threadIdPattern.matches(directory.selfId)) {
                        ProfileTabAvatar(directory)
                    } else {
                        TabIcon(tab, if (chosen) active else inactive)
                    }
                    if (tab == MainTab.Profile) UpdateDot("profile-update-dot", Modifier.offset(x = 12.dp, y = (-11).dp))
                }
            }
        }
    }
}

@Composable
private fun ProfileTabAvatar(directory: Directory) {
    val id = directory.selfId
    val name = directory.names[id] ?: directory.username.ifBlank { LocalStrings.current.you }
    val people = LocalPeople.current
    val status = people?.slot(id)?.presence?.title(LocalStrings.current)
    // Keep a single tab action and announce presence without reading out initials or image labels.
    Box(Modifier.clearAndSetSemantics { if (status != null) stateDescription = status }) {
        if (people != null) PresenceAvatar(people, id, name, 26.dp, clickable = false)
        else AvatarPhoto(id, name, 26.dp)
    }
}

@Composable
private fun TabIcon(tab: MainTab, tint: Color) {
    Canvas(Modifier.size(26.dp)) {
        val u = size.width / 24f
        val stroke = Stroke(2 * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (tab) {
            MainTab.Chats -> drawPath(Path().apply {
                moveTo(4 * u, 9 * u)
                lineTo(12 * u, 2.5f * u)
                lineTo(20 * u, 9 * u)
                lineTo(20 * u, 21 * u)
                lineTo(14.5f * u, 21 * u)
                lineTo(14.5f * u, 14 * u)
                lineTo(9.5f * u, 14 * u)
                lineTo(9.5f * u, 21 * u)
                lineTo(4 * u, 21 * u)
                close()
            }, tint, style = stroke)
            MainTab.Search -> {
                drawCircle(tint, 7.5f * u, Offset(10.5f * u, 10.5f * u), style = stroke)
                drawLine(tint, Offset(16 * u, 16 * u), Offset(21 * u, 21 * u), stroke.width, StrokeCap.Round)
            }
            MainTab.Mentions -> {
                drawCircle(tint, 4 * u, Offset(12 * u, 12 * u), style = stroke)
                drawPath(Path().apply {
                    moveTo(16 * u, 8 * u)
                    lineTo(16 * u, 13 * u)
                    cubicTo(16 * u, 17 * u, 21 * u, 16.5f * u, 21 * u, 12 * u)
                    cubicTo(21 * u, 7 * u, 17 * u, 3 * u, 12 * u, 3 * u)
                    cubicTo(7 * u, 3 * u, 3 * u, 7 * u, 3 * u, 12 * u)
                    cubicTo(3 * u, 17 * u, 7 * u, 21 * u, 12 * u, 21 * u)
                    lineTo(16 * u, 21 * u)
                }, tint, style = stroke)
            }
            MainTab.Bookmarks -> drawPath(Path().apply {
                moveTo(5 * u, 21 * u)
                lineTo(5 * u, 5 * u)
                quadraticTo(5 * u, 3 * u, 7 * u, 3 * u)
                lineTo(17 * u, 3 * u)
                quadraticTo(19 * u, 3 * u, 19 * u, 5 * u)
                lineTo(19 * u, 21 * u)
                lineTo(12 * u, 16.5f * u)
                close()
            }, tint, style = stroke)
            MainTab.Profile -> {
                drawCircle(tint, 4 * u, Offset(12 * u, 7 * u), style = stroke)
                drawPath(Path().apply {
                    moveTo(4 * u, 21 * u)
                    cubicTo(4 * u, 12 * u, 20 * u, 12 * u, 20 * u, 21 * u)
                }, tint, style = stroke)
            }
        }
    }
}
