package dev.mmalt

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.util.Size
import androidx.core.content.FileProvider
import androidx.core.graphics.scale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.sqrt

// Keep a single full-size decode/render in flight, including retries and fast picker changes.
private val photoSlot = Semaphore(1)
private val thumbnailSlots = Semaphore(2)
private val maxBytes = minOf(32L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 8).toInt()
private val maxPixels = minOf(8_000_000L, Runtime.getRuntime().maxMemory() / 32)
private const val CACHE_PATH = "photo-edits"
private val copyName = Regex("""photo-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}\.(?:jpg|png|gif|webp|heic|avif)""")

private suspend fun <T> photoWork(slots: Semaphore = photoSlot, block: suspend () -> T): T = withContext(Dispatchers.IO) {
    slots.withPermit {
        try {
            block()
        } catch (error: OutOfMemoryError) {
            throw IOException("Not enough memory for this image", error)
        }
    }
}

// A picker can return a pipe with an unknown size. Read it once and use the same bytes
// for type checks, orientation and rendering, without writing an unedited original to disk.
private suspend fun ContentResolver.photo(uri: Uri): PhotoInput {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    val source = openAssetFileDescriptor(uri, "r") ?: throw IOException("Photo unavailable")
    return source.use { asset ->
        val size = asset.length
        if (size > maxBytes) throw IOException("Photo too large")
        asset.createInputStream().use { stream ->
            var bytes = ByteArray(if (size > 0) size.toInt() else 65536)
            var count = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                if (count == bytes.size) {
                    val extra = stream.read()
                    if (extra < 0) break
                    if (count == maxBytes) throw IOException("Photo too large")
                    bytes = bytes.copyOf(minOf(count * 2, maxBytes))
                    bytes[count++] = extra.toByte()
                    continue
                }
                val read = stream.read(bytes, count, minOf(65536, bytes.size - count))
                if (read <= 0) break
                count += read
            }
            if (count == 0 || size > count) throw IOException("Incomplete photo")
            PhotoInput(bytes, count)
        }
    }
}

private class PhotoInput(val bytes: ByteArray, val length: Int) {
    private val options = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, length, this)
    }
    private val width = options.outWidth
    private val height = options.outHeight
    init {
        if (width !in 1..65536 || height !in 1..65536 || width.toLong() * height > 120_000_000)
            throw IOException("Invalid image dimensions")
    }
    val extension = when (options.outMimeType) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        "image/heif", "image/heic" -> "heic"
        "image/avif" -> "avif"
        else -> throw IOException("Unsupported image format")
    }

    // A document provider may serve different bytes on a subsequent open of the same URI.
    fun fingerprint(expectedHash: String?): String {
        val hash = MessageDigest.getInstance("SHA-256").apply { update(bytes, 0, length) }
            .digest().joinToString("") { "%02x".format(it) }
        if (expectedHash != null && expectedHash != hash) throw IOException("Photo changed after selection")
        return hash
    }

    // Android may present an animated PNG or a sequence as a single still image.
    // Inspect chunk boundaries rather than searching inside the compressed pixels.
    private var animated = false

    fun editable(): Boolean {
        if (animated) return false
        val header = ByteBuffer.wrap(bytes, 0, length)
        when (extension) {
            "gif" -> return false
            "png" -> {
                var offset = 8
                while (offset <= length - 12) {
                    when (header.getInt(offset + 4)) {
                        0x6163544c -> return false // acTL
                        0x49444154 -> return true  // IDAT
                    }
                    val size = header.getInt(offset)
                    if (size !in 0..(length - offset - 12)) return false
                    offset += 12 + size
                }
                return false
            }
            "webp" -> return length > 20 &&
                (header.getInt(12) != 0x56503858 || (bytes[20].toInt() and 2) == 0) // VP8X animation bit
            "heic", "avif" -> {
                if (Build.VERSION.SDK_INT < 28 || length < 16 || header.getInt(4) != 0x66747970) return false // ftyp
                val end = header.getInt(0)
                if (end !in 16..length) return false
                for (pos in 8..end - 4 step 4) {
                    if (pos != 12 && header.getInt(pos) in sequenceBrands) return false
                }
            }
        }
        return true
    }

    fun decode(edge: Int, editing: Boolean = false): Bitmap {
        if (editing && !editable()) throw IOException("Not a still photo")
        val scale = maxOf(1.0, maxOf(width, height).toDouble() / edge, sqrt(width.toDouble() * height / maxPixels))
        if (Build.VERSION.SDK_INT >= 28) {
            // ImageDecoder applies rotation and reflection before the editor sees the image.
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes, 0, length))) { decoder, info, _ ->
                animated = info.isAnimated
                if (editing && animated) throw IOException("Animated image")
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                if (scale > 1) decoder.setTargetSize(
                    (info.size.width / scale).toInt().coerceAtLeast(1), (info.size.height / scale).toInt().coerceAtLeast(1))
            }
        }
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (options.inSampleSize < scale) options.inSampleSize *= 2
        val raw = BitmapFactory.decodeByteArray(bytes, 0, length, options) ?: throw IOException("Bad photo")
        if (extension != "jpg") return raw
        val oriented = raw.orientJpeg { bytes.inputStream(0, length) }
        if (oriented !== raw) raw.recycle()
        return oriented
    }

    private companion object {
        val sequenceBrands = setOf(0x6d736631, 0x61766973, 0x68657663, 0x68657678) // msf1, avis, hevc, hevx
    }
}

internal suspend fun canEditPhoto(context: Context, uri: Uri): Boolean = try {
    photoWork {
        val input = context.contentResolver.photo(uri)
        input.decode(32).recycle()
        input.editable()
    }
} catch (_: Exception) {
    currentCoroutineContext().ensureActive()
    false
}

internal suspend fun loadEditablePhoto(
    context: Context, uri: Uri, expectedHash: String? = null,
): Triple<Bitmap, Boolean, String> = photoWork {
    val input = context.contentResolver.photo(uri)
    val hash = input.fingerprint(expectedHash)
    val bitmap = input.decode(1600)
    Triple(bitmap, input.editable(), hash)
}

internal suspend fun loadPhotoPreview(context: Context, uri: Uri, maxSide: Int = 1600): Bitmap {
    require(maxSide > 0 && uri.scheme == ContentResolver.SCHEME_CONTENT)
    val resolver = context.contentResolver
    if (Build.VERSION.SDK_INT >= 29 && maxSide <= 320 && uri.externalDocument()) {
        // Ask the provider for the small version first, especially for cloud-backed media.
        try {
            return photoWork(thumbnailSlots) {
                val thumb = suspendCancellableCoroutine<Bitmap> { pending ->
                    val signal = CancellationSignal()
                    pending.invokeOnCancellation { signal.cancel() }
                    pending.resumeWith(runCatching { resolver.loadThumbnail(uri, Size(maxSide, maxSide), signal) })
                }
                val side = maxOf(thumb.width, thumb.height)
                val scaled = if (side <= maxSide) thumb else thumb.scale(
                    (thumb.width * maxSide / side).coerceAtLeast(1), (thumb.height * maxSide / side).coerceAtLeast(1), true)
                if (scaled !== thumb) thumb.recycle()
                if (scaled.config != Bitmap.Config.HARDWARE) return@photoWork scaled
                try {
                    scaled.copy(Bitmap.Config.ARGB_8888, false) ?: throw IOException("Cannot copy thumbnail")
                } finally { scaled.recycle() }
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
        }
    }
    return photoWork { resolver.photo(uri).decode(maxSide.coerceAtMost(1600)) }
}

private class PhotoOutput(private val context: Context) {
    var created: File? = null
        private set

    fun copyOriginal(input: PhotoInput) = save(input.extension) { it.write(input.bytes, 0, input.length) }

    fun save(extension: String, encode: (OutputStream) -> Unit): Uri {
        val directory = context.accountCache(CACHE_PATH)
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw IOException("No photo cache")
        val file = File(directory, "photo-${UUID.randomUUID()}.$extension")
        if (!file.createNewFile()) throw IOException("Cannot create photo")
        created = file
        file.outputStream().buffered().use(encode)
        if (file.length() !in 1L..maxBytes.toLong()) throw IOException("Invalid photo size")
        return FileProvider.getUriForFile(context, "${context.packageName}.attachments", file)
    }
}

private suspend fun Context.storePhoto(write: suspend PhotoOutput.() -> Uri): Uri {
    val output = PhotoOutput(this)
    try {
        return photoWork { output.write() }
    } catch (failure: Throwable) {
        // Also cover cancellation on the dispatcher handoff after a successful write.
        withContext(NonCancellable + Dispatchers.IO) { output.created?.delete() }
        throw failure
    }
}

internal suspend fun copyPastedPhoto(context: Context, source: Uri): Uri = context.storePhoto {
    val input = context.contentResolver.photo(source)
    input.decode(32).recycle()
    currentCoroutineContext().ensureActive()
    copyOriginal(input)
}

internal suspend fun exportPhoto(context: Context, uri: Uri, edits: PhotoEdits, expectedHash: String? = null): Uri {
    return context.storePhoto {
        val input = context.contentResolver.photo(uri)
        if (expectedHash != null) input.fingerprint(expectedHash)
        if (!edits.changed) {
            // Album members may never have been previewed. Validate their content too, then
            // hand the uploader the same bytes rather than reopening an external provider.
            input.decode(32).recycle()
            currentCoroutineContext().ensureActive()
            return@storePhoto if (uri.authority == "${context.packageName}.attachments") uri else copyOriginal(input)
        }
        val source = input.decode(4096, editing = true)
        val png = input.extension == "png" || input.extension != "jpg" && source.hasAlpha()
        val rendered = try {
            currentCoroutineContext().ensureActive()
            renderEditedPhoto(source, edits)
        } finally { source.recycle() }
        try {
            currentCoroutineContext().ensureActive()
            save(if (png) "png" else "jpg") {
                val format = if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                if (!rendered.compress(format, 94, it)) throw IOException("Photo encoding failed")
            }
        } finally { rendered.recycle() }
    }
}

internal fun Context.deleteEditedPhoto(uri: Uri) {
    val name = uri.lastPathSegment ?: return
    if (!copyName.matches(name)) return
    val file = File(accountCache(CACHE_PATH), name)
    if (uri == FileProvider.getUriForFile(this, "$packageName.attachments", file)) file.delete()
}

internal fun Context.trimEditedPhotos() {
    val cutoff = System.currentTimeMillis() - 86_400_000L
    accountCache(CACHE_PATH).listFiles()?.forEach { file ->
        if (copyName.matches(file.name) && file.isFile && file.lastModified() < cutoff) file.delete()
    }
}
