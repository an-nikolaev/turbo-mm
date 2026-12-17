package dev.mmalt

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun BotResponseHost(reader: BotActionReader?, directory: Directory, active: String?) {
    if (reader == null) return
    val current by reader.prompt.collectAsStateWithLifecycle()
    val prompt = current ?: return
    val channel = directory.channels.firstOrNull { it.id == prompt.target.channel && it.id == active }
    if (channel == null) {
        LaunchedEffect(prompt) { if (reader.prompt.value === prompt) reader.dismiss() }
        return
    }
    val form = prompt.form
    if (form != null) {
        key(form.trigger) {
            BotFormDialog(form, prompt.target.action.name, prompt.busy, prompt.feedback,
                { reader.sendForm(prompt, channel.teamId, it) }, reader::dismiss)
        }
        return
    }
    val url = prompt.location?.let(::safeUrl) ?: return
    val ui = LocalStrings.current
    val follow = LocalChatLink.current
    val open = rememberExternalLink()
    AlertDialog(onDismissRequest = reader::dismiss, title = {
        Text(ui.channelText("Открыть ссылку бота?", "Open bot link?"))
    }, text = {
        Text("${url.host}\n\n$url", maxLines = 8, overflow = TextOverflow.Ellipsis)
    }, confirmButton = {
        TextButton(onClick = {
            if (reader.prompt.value !== prompt) return@TextButton
            reader.dismiss()
            url.chatLink()?.let(follow) ?: open(url.toString())
        }) { Text(ui.channelText("Открыть", "Open")) }
    }, dismissButton = {
        TextButton(onClick = reader::dismiss) { Text(ui.cancel) }
    })
}
