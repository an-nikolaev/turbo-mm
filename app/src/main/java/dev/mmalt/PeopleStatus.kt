package dev.mmalt

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun UiStrings.lastOnlineLabel(at: Long, now: Long, zone: ZoneId): String? {
    if (at <= 0L || now < at || now - at < 60_000L) return null
    val minutes = (now - at) / 60_000L
    val last = Instant.ofEpochMilli(at).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    fun relative(n: Long, en: String, one: String, few: String, many: String): String {
        val unit = when {
            n % 100 in 11L..14L -> many
            n % 10 == 1L -> one
            n % 10 in 2L..4L -> few
            else -> many
        }
        return peopleText("Last online $n $en${if (n == 1L) "" else "s"} ago", "Был в сети $n $unit назад")
    }
    if (minutes < 60) return relative(minutes, "minute", "минуту", "минуты", "минут")
    if (last.toLocalDate() == today) return relative(minutes / 60, "hour", "час", "часа", "часов")
    if (last.toLocalDate() == today.minusDays(1)) {
        val time = last.format(DateTimeFormatter.ofPattern("HH:mm", locale))
        return peopleText("Last online yesterday at $time", "Был в сети вчера в $time")
    }
    val date = last.format(DateTimeFormatter.ofPattern(peopleText("MMM d, yyyy 'at' HH:mm", "d MMMM yyyy 'в' HH:mm"), locale))
    return peopleText("Last online $date", "Был в сети $date")
}

@Composable
internal fun ProfileLastOnline(at: Long) {
    val media = LocalMedia.current ?: return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val ui = LocalStrings.current
    var label by remember(media, at, ui) { mutableStateOf<String?>(null) }
    LaunchedEffect(media, at, ui, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            label = null
            if (!media.allowsLastActiveTime()) return@repeatOnLifecycle
            // Update only the visible profile label, using the existing presence sample.
            while (true) {
                val now = System.currentTimeMillis()
                val zone = ZoneId.systemDefault()
                label = ui.lastOnlineLabel(at, now, zone)
                if (at <= 0L || at > now) break
                val elapsed = now - at
                val day = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
                val midnight = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                val step = if (elapsed < 3_600_000L) 60_000L else 3_600_000L
                delay(minOf(step - elapsed % step, midnight - now))
            }
        }
    }
    label?.let {
        Text(it, Modifier.testTag("profile-last-online"), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// Recheck on resume because the phone may have been asleep at the expiry instant.
@Composable
private fun currentStatus(status: UserStatus?): UserStatus? {
    val until = status?.until ?: return status
    var active by remember(until) { mutableStateOf(status.active(Instant.now())) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, until) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val remaining = until.toEpochMilli() - System.currentTimeMillis()
            active = remaining > 0
            if (active) {
                delay(remaining)
                active = false
            }
        }
    }
    return status.takeIf { active }
}

@Composable
internal fun StatusEmoji(name: String, size: Dp) = key(name) {
    val custom = LocalCustomEmoji.current[name]
    val glyph by produceState<String?>(null) {
        value = if (name.any { it.code > 127 }) name else withContext(Dispatchers.Default) { EmojiCatalog.label(name) }
    }
    EmojiGlyph(name, glyph.orEmpty(), custom, size)
}

@Composable
internal fun observedProfileSlot(id: String, active: Boolean = true, presence: Boolean = true): PresenceSlot? {
    val people = LocalPeople.current ?: return null
    if (!threadIdPattern.matches(id)) return null
    val slot = remember(people, id) { people.slot(id) }
    if (active) DisposableEffect(people, slot, presence) {
        people.observe(id, slot, custom = true, presence = presence)
        onDispose { people.release(slot, custom = true, presence = presence) }
    }
    return slot
}

@Composable
internal fun UserStatusIcon(id: String, muted: Boolean = false, post: Boolean = false) {
    val slot = observedProfileSlot(id) ?: return
    if (post && slot.bot) {
        BotBadge()
        return
    }
    val status = currentStatus(slot.custom) ?: return
    Box(Modifier.padding(start = 5.dp).widthIn(max = 26.dp).testTag("custom-status-$id")
        .then(if (muted) Modifier.alpha(.55f) else Modifier)
        .semantics { contentDescription = status.text.ifBlank { status.emoji } }) {
        StatusEmoji(status.emoji, 16.dp)
    }
}

@Composable
internal fun ProfileStatus(value: UserStatus?) {
    val status = currentStatus(value) ?: return
    val ui = LocalStrings.current
    Row(Modifier.testTag("profile-status"), horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.widthIn(max = 96.dp)) { StatusEmoji(status.emoji, 22.dp) }
        if (status.text.isNotEmpty()) Text(status.text, style = MaterialTheme.typography.bodyLarge)
    }
    status.until?.let { until ->
        val date = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", ui.locale).withZone(ZoneId.systemDefault()).format(until)
        Text(ui.peopleText("Until $date", "До $date"), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
