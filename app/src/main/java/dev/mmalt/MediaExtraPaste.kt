package dev.mmalt

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputContentInfo
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import kotlinx.coroutines.*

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

// TextFieldValue uses the legacy Compose connection. Advertise images only on the message
// field; keep the existing connection for text, cursor movement, composing spans and IME actions.
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun PhotoInput(
    enabled: Boolean, remaining: Int, showPreview: (List<Uri>) -> Boolean, field: @Composable (Modifier) -> Unit,
) {
    val context = LocalContext.current
    val ui = LocalStrings.current
    val scope = rememberCoroutineScope()
    val preview by rememberUpdatedState(showPreview)
    val available = enabled && remaining > 0
    var copying by remember { mutableStateOf(false) }
    val interceptor = remember(context, scope, available) {
        PlatformTextInputInterceptor { request, next ->
            val input = currentCoroutineContext()
            next.startInputMethod { info ->
                val base = request.createInputConnection(info)
                if (!available) return@startInputMethod base
                info.contentMimeTypes = arrayOf("image/*")
                object : InputConnectionWrapper(base, false) {
                    override fun commitContent(content: InputContentInfo, flags: Int, opts: Bundle?): Boolean {
                        if (!input.isActive || !scope.isActive || copying || !content.description.hasMimeType("image/*") ||
                            !content.contentUri.externalDocument()) return false
                        val grant = flags and InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION != 0
                        if (grant) try {
                            content.requestPermission()
                        } catch (_: RuntimeException) {
                            return false
                        }
                        copying = true
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            var copy: Uri? = null
                            try {
                                // The keyboard may revoke access as soon as our input connection closes.
                                val uri = copyPastedPhoto(context.applicationContext, content.contentUri)
                                copy = uri
                                if (preview(listOf(uri))) copy = null else throw IllegalStateException()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                Toast.makeText(context, ui.mediaLabel("Could not paste image",
                                    "Не удалось вставить изображение"), Toast.LENGTH_SHORT).show()
                            } finally {
                                if (grant) runCatching { content.releasePermission() }
                                copying = false
                                copy?.let { withContext(NonCancellable + Dispatchers.IO) { context.deleteEditedPhoto(it) } }
                            }
                        }
                        return true
                    }
                }
            }
        }
    }
    val paste = Modifier.onPreviewKeyEvent {
        val event = it.nativeKeyEvent
        if (available && event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_V &&
            event.isCtrlPressed && context.clipHasImage()) {
            if (event.repeatCount == 0) context.pasteImage(ui, preview)
            true
        } else false
    }
    InterceptPlatformTextInput(interceptor) { field(paste) }
}
