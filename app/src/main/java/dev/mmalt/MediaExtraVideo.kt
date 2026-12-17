package dev.mmalt

import android.widget.MediaController
import android.widget.VideoView
import android.media.MediaPlayer
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException

private val videoExtensions = setOf("mp4", "m4v", "3gp", "mov", "webm", "mkv")
internal fun isVideo(name: String) = name.substringAfterLast('.', "").lowercase() in videoExtensions

// The player accepts a private local file only. Do not hand a playlist, remote address or
// server-provided path to a media component that could follow external links.
internal fun localVideo(file: File): Boolean {
    val header = ByteArray(12)
    try {
        file.inputStream().use { if (it.read(header) != header.size) return false }
    } catch (_: IOException) {
        return false
    }
    val iso = header.decodeToString(4, 8)
    return iso == "ftyp" || iso == "moov" || iso == "mdat" ||
        header[0] == 0x1a.toByte() && header[1] == 0x45.toByte() &&
        header[2] == 0xdf.toByte() && header[3] == 0xa3.toByte()
}

@Composable
internal fun VideoPlayer(file: File, openExternal: () -> Unit, dismiss: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val ui = LocalStrings.current
    Dialog(onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        var player by remember { mutableStateOf<VideoView?>(null) }
        var failed by remember { mutableStateOf(false) }
        var resumed by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
        var frame by remember { mutableStateOf(false) }
        var playing by remember { mutableStateOf(false) }
        // Capture the same value for the key and disposal. AndroidView's factory can
        // populate player between composition and the first effect being applied.
        val current = player
        DisposableEffect(lifecycle, current) {
            val observer = LifecycleEventObserver { _, event ->
                resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                if (event == Lifecycle.Event.ON_PAUSE) current?.pause()
            }
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                current?.setOnInfoListener(null)
                current?.setOnErrorListener(null)
                current?.stopPlayback()
            }
        }
        LaunchedEffect(current, resumed, failed) {
            if (current == null || !resumed || playing || failed) return@LaunchedEffect
            // VideoView remembers the play request even before a surface/decoder is ready.
            // A prepared callback by itself does not mean that the video is actually playing.
            current.start()
            val started = SystemClock.uptimeMillis()
            while (!playing && !failed) {
                delay(80)
                if (frame && current.currentPosition > 0) playing = true
                else if (SystemClock.uptimeMillis() - started >= 10_000L) failed = true
            }
        }
        Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()
            .testTag(if (playing && !failed) "video-ready" else "video-window"), contentAlignment = Alignment.Center) {
            if (failed) {
                Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(ui.mediaLabel("Could not play this video.", "Не удалось воспроизвести видео."),
                        Modifier.padding(bottom = 16.dp), color = Color.White)
                    Button(onClick = openExternal, modifier = Modifier.testTag("video-external")) {
                        Text(ui.mediaLabel("Open with…", "Открыть с помощью…"))
                    }
                }
            } else {
                AndroidView(factory = { context ->
                    VideoView(context).apply {
                        player = this
                        setMediaController(MediaController(context))
                        setOnInfoListener { _, info, _ ->
                            if (info == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) frame = true
                            false
                        }
                        setOnErrorListener { _, _, _ ->
                            failed = true
                            true
                        }
                        setVideoPath(file.absolutePath)
                    }
                }, modifier = Modifier.fillMaxWidth().testTag("video-player"))
                if (!frame) CircularProgressIndicator(color = Color.White)
            }
            TextButton(onClick = dismiss, modifier = Modifier.align(Alignment.TopEnd)
                .background(Color.Black.copy(alpha = .65f))) { Text(ui.close, color = Color.White) }
        }
    }
}
