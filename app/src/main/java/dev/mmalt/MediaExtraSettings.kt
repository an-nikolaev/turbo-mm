package dev.mmalt

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

internal val mediaLimits = listOf(16, 64, 128, 256)
internal enum class Preload { Always, Unmetered, Manual }
internal data class MediaPolicy(
    val limitMiB: Int = 64,
    val preload: Preload = Preload.Always,
    val confirmMetered: Boolean = false,
)
internal val UiStrings.mediaSettingsTitle get() = mediaLabel("Media and cache", "Медиа и кеш")

@Composable
internal fun MediaSettingsDialog(dismiss: () -> Unit) {
    val ui = LocalStrings.current
    val media = LocalMedia.current ?: return
    var policy by remember(media) { mutableStateOf<MediaPolicy?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(media) { policy = media.settings() }
    fun save(clear: Boolean) {
        val value = policy ?: return
        if (busy) return
        busy = true
        scope.launch {
            media.configure(value, clear)
            dismiss()
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text(ui.mediaSettingsTitle) },
        text = {
            val selected = policy
            if (selected == null || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            else Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(ui.mediaLabel("Load image previews", "Загрузка превью картинок"),
                    style = MaterialTheme.typography.titleSmall)
                Column(Modifier.selectableGroup()) {
                    for (option in Preload.entries) {
                        val label = when (option) {
                            Preload.Always -> ui.mediaLabel("Always", "Всегда")
                            Preload.Unmetered -> ui.mediaLabel("On unmetered networks", "В безлимитных сетях")
                            Preload.Manual -> ui.mediaLabel("On tap", "По нажатию")
                        }
                        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("preload-$option")
                            .selectable(selected.preload == option, role = Role.RadioButton,
                                onClick = { policy = selected.copy(preload = option) }),
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected.preload == option, onClick = null)
                            Text(label, Modifier.padding(start = 10.dp))
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("confirm-metered")
                    .toggleable(selected.confirmMetered, role = Role.Checkbox,
                        onValueChange = { policy = selected.copy(confirmMetered = it) }),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(selected.confirmMetered, onCheckedChange = null)
                    Text(ui.mediaLabel("Ask on metered networks for files of 10 MiB or more, or when size is unknown",
                        "В сетях с лимитом трафика спрашивать перед передачей файлов от 10 МиБ или неизвестного размера"),
                        Modifier.padding(start = 10.dp), style = MaterialTheme.typography.bodyMedium)
                }
                Text(ui.mediaLabel("Image cache on disk (MiB)", "Кеш картинок на диске (МиБ)"),
                    Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (size in mediaLimits) FilterChip(selected.limitMiB == size,
                        onClick = { policy = selected.copy(limitMiB = size) },
                        label = { Text(size.toString()) },
                        modifier = Modifier.testTag("cache-$size").weight(1f))
                }
                TextButton(onClick = { save(true) }, modifier = Modifier.testTag("clear-image-cache")) {
                    Text(ui.mediaLabel("Save and clear cached images and paused downloads",
                        "Сохранить и очистить кеш картинок и незавершённых загрузок"))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { save(false) }, enabled = !busy && policy != null, modifier = Modifier.testTag("media-save")) {
                Text(ui.save)
            }
        },
        dismissButton = { TextButton(onClick = dismiss, enabled = !busy) { Text(ui.cancel) } },
    )
}
