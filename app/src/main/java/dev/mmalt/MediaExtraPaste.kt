package dev.mmalt

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.view.KeyEvent
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext

internal fun Context.clipHasImage(): Boolean = try {
    getSystemService(ClipboardManager::class.java)?.primaryClipDescription?.hasMimeType("image/*") == true
} catch (_: RuntimeException) {
    false
}

internal fun ClipData.imageUris(): List<Uri> {
    if (!description.hasMimeType("image/*") || itemCount !in 1..MAX_ATTACHMENTS) return emptyList()
    return (0 until itemCount).mapNotNull { getItemAt(it).uri }.distinct().takeIf { all ->
        all.all { it.externalDocument() }
    }.orEmpty()
}

// Read the clipboard only for an explicit Paste or Ctrl+V. Never coerce a URI to text.
internal fun Context.pasteImage(
    target: MessageTarget, reader: AttachmentReader, composer: MessageComposer, ui: UiStrings,
) = pasteImage(ui) { reader.add(target, it, composer) }

internal fun Context.pasteImage(ui: UiStrings, add: (List<Uri>) -> Boolean) {
    val files = try {
        getSystemService(ClipboardManager::class.java)?.primaryClip?.imageUris().orEmpty()
    } catch (_: RuntimeException) {
        emptyList()
    }
    if (files.isEmpty() || !add(files)) {
        Toast.makeText(this, ui.mediaLabel("Could not paste image", "Не удалось вставить изображение"),
            Toast.LENGTH_SHORT).show()
    }
}

@Composable
internal fun Modifier.acceptMedia(target: MessageTarget, composer: MessageComposer): Modifier {
    val reader = LocalAttachments.current ?: return this
    val context = LocalContext.current
    val ui = LocalStrings.current
    return onPreviewKeyEvent {
        val event = it.nativeKeyEvent
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_V &&
            event.isCtrlPressed && context.clipHasImage()) {
            if (event.repeatCount == 0) context.pasteImage(target, reader, composer, ui)
            true
        } else false
    }
}
