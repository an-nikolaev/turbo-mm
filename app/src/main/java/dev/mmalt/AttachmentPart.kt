package dev.mmalt

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import okhttp3.Response
import okio.ByteString.Companion.encodeUtf8
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

private const val MAX_PARTIAL_BYTES = 256L * 1024 * 1024
private const val PART_LIFETIME = 24L * 60 * 60 * 1000
private val strongTag = Regex("\"[!#-~]*\"")

private fun httpDate(header: String?): Long? = try {
    header?.let { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond() }
} catch (_: DateTimeParseException) { null }

// If-Range requires a strong validator. Only accept Last-Modified when an ETag is absent
// and the server's own Date is at least a minute later.
private fun Response.validator(): String? {
    header("ETag")?.let { return it.takeIf { tag -> tag.length <= 512 && strongTag.matches(tag) } }
    val modified = header("Last-Modified") ?: return null
    val time = httpDate(modified) ?: return null
    val date = httpDate(header("Date")) ?: return null
    return modified.takeIf { date - time >= 60 }
}

// Files stay outside the FileProvider directory until the entire response is verified.
internal class AttachmentPart(cache: File, origin: String, token: String, private val file: Attachment) {
    private val key = "$origin\n$token\n${file.id}".encodeUtf8().sha256().hex()
    private val entry = File(cache, key)
    private val data = File(entry, "part")
    private val stamp = File(entry, "stamp")
    private var offset = 0L
    private var expected = -1L
    private var validator: String? = null

    suspend fun locked(block: suspend () -> Unit) = locks[Math.floorMod(key.hashCode(), locks.size)].withLock {
        val cache = checkNotNull(entry.parentFile)
        synchronized(active) {
            trim(cache)
            active.add(entry)
        }
        try {
            block()
        } finally {
            synchronized(active) {
                active.remove(entry)
                trim(cache)
            }
        }
    }

    fun request(builder: Request.Builder): Request {
        builder.header("Accept-Encoding", "identity")
        val size = data.length()
        val saved = if (size > 0 && stamp.length() in 1L..600L) {
            try { stamp.readLines() } catch (_: IOException) { null }
        } else null
        val total = saved?.getOrNull(0)?.toLongOrNull() ?: -1
        val tag = saved?.getOrNull(1)
        if (size in 1 until total && (file.size < 0 || file.size == total) &&
            tag != null && (strongTag.matches(tag) || httpDate(tag) != null)) {
            expected = total
            validator = tag
            offset = size
            builder.header("Range", "bytes=$offset-").header("If-Range", tag)
        } else {
            entry.deleteRecursively()
        }
        return builder.build()
    }

    fun receive(response: Response, target: File, progress: (TransferProgress) -> Unit) {
        val length = response.body.contentLength()
        when (response.code) {
            200 -> {
                // A Range-ignoring service or a changed entity sent a whole new body.
                if (response.header("Content-Range") != null) reject()
                entry.deleteRecursively()
                offset = 0
                expected = if (file.size >= 0) file.size else length
                validator = if (response.header("Accept-Ranges").equals("none", true)) null else response.validator()
            }
            206 -> {
                val range = "bytes $offset-${expected - 1}/$expected"
                if (offset <= 0 || data.length() != offset || response.header("Content-Range") != range ||
                    response.validator() != validator) reject()
            }
            else -> {
                if (response.code in listOf(401, 403, 404, 410, 416)) entry.deleteRecursively()
                throw ChatHttpException(response.code)
            }
        }
        if (response.header("Content-Encoding")?.equals("identity", true) == false ||
            (length >= 0 && expected >= 0 && length != expected - offset)) reject()
        if (!entry.isDirectory && !entry.mkdirs()) throw IOException("Cache unavailable")
        if (expected - offset > entry.usableSpace) throw IOException("Not enough space")
        val resumable = expected > 0 && validator != null
        if (offset == 0L && stamp.exists() && !stamp.delete()) throw IOException("Cannot reset download")
        FileOutputStream(data, offset > 0).use { output ->
            if (output.channel.size() != offset) reject()
            if (offset == 0L && resumable) stamp.writeText("$expected\n$validator")
            val remaining = if (expected >= 0) expected - offset else -1
            copyAttachment(response.body.byteStream(), output, remaining) {
                if (expected < 0 && entry.usableSpace < 8L * 1024 * 1024) throw IOException("Not enough space")
                val received = offset + it.bytes
                progress(TransferProgress(received, expected, resumable && received < MAX_PARTIAL_BYTES))
            }
        }
        if (expected >= 0 && data.length() != expected) reject()
        if (!data.renameTo(target)) throw IOException("Cannot finish download")
        entry.deleteRecursively()
    }

    private fun reject(): Nothing {
        entry.deleteRecursively()
        throw IOException("File changed or invalid range")
    }

    companion object {
        private val locks = Array(16) { Mutex() }
        private val active = mutableSetOf<File>()

        fun trim(cache: File, clear: Boolean = false) = synchronized(active) {
            var available = MAX_PARTIAL_BYTES
            val now = System.currentTimeMillis()
            val files = cache.listFiles().orEmpty().filterNot { it in active }
                .sortedByDescending { File(it, "part").lastModified() }
            for ((index, folder) in files.withIndex()) {
                val part = File(folder, "part")
                val size = part.length()
                if (clear || index >= 8 || size !in 1..available || now - part.lastModified() !in 0..PART_LIFETIME ||
                    !File(folder, "stamp").isFile) folder.deleteRecursively()
                else available -= size
            }
        }
    }
}
