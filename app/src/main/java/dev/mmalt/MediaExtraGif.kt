@file:Suppress("DEPRECATION")

package dev.mmalt

import android.content.Context
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Movie
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.ImageView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.nio.ByteBuffer

internal class GifImage(val drawable: Drawable? = null, val movie: Movie? = null)
internal val LocalAnimatedEmoji = staticCompositionLocalOf { true }

internal fun decodeGif(bytes: ByteArray, maxEdge: Int = 1280): GifImage? {
    if (bytes.size < 10) return null
    if (Build.VERSION.SDK_INT >= 28) {
        val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        val result = ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
            val edge = maxOf(info.size.width, info.size.height)
            if (edge > maxEdge) decoder.setTargetSampleSize((edge + maxEdge - 1) / maxEdge)
        }
        return if (result is Animatable) GifImage(drawable = result) else null
    }
    // Android 8 lacks ImageDecoder. Movie cannot downsample, so bound the canvas first.
    fun dimension(offset: Int) = (bytes[offset].toInt() and 255) + ((bytes[offset + 1].toInt() and 255) shl 8)
    if (dimension(6) !in 1..maxEdge || dimension(8) !in 1..maxEdge) return null
    val legacy = Movie.decodeByteArray(bytes, 0, bytes.size) ?: return null
    return if (legacy.duration() > 0) GifImage(movie = legacy) else null
}

private class LegacyGifView(context: Context, val movie: Movie) : View(context) {
    private val start = SystemClock.uptimeMillis()
    var running = false
        set(value) {
            field = value
            if (value) invalidate()
        }

    init { setLayerType(LAYER_TYPE_SOFTWARE, null) }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val ratio = minOf(width.toFloat() / movie.width(), height.toFloat() / movie.height())
        movie.setTime(((SystemClock.uptimeMillis() - start) % movie.duration()).toInt())
        canvas.save()
        canvas.scale(ratio, ratio)
        movie.draw(canvas, (width / ratio - movie.width()) / 2, (height / ratio - movie.height()) / 2)
        canvas.restore()
        if (running) postInvalidateDelayed(32L)
    }
}

@Composable
internal fun PlayingGif(image: GifImage, modifier: Modifier, emoji: Boolean = false) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    val view = remember(image, context) {
        if (image.movie != null) LegacyGifView(context, image.movie)
        else ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageDrawable(image.drawable)
        }
    }
    val label = if (emoji) null else LocalStrings.current.image
    key(view) {
        AndroidView(factory = { view }, modifier = modifier.testTag(if (emoji) "animated-emoji" else "playing-gif"),
            update = { it.contentDescription = label })
    }
    DisposableEffect(lifecycle, view) {
        fun animate(enabled: Boolean) {
            if (view is LegacyGifView) view.running = enabled
            (image.drawable as? Animatable)?.let { if (enabled) it.start() else it.stop() }
        }
        val observer = LifecycleEventObserver { _, _ -> animate(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            animate(false)
        }
    }
}
