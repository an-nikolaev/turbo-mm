package dev.mmalt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class Attachment(val id: String, val name: String, val size: Long = -1L)

private val fileId = Regex("[a-zA-Z0-9]{26}")
private const val MAX_DOWNLOAD_REQUESTS = 256
private val unsafeName = Regex("[\\p{Cc}\\p{Cf}/\\\\\":*?<>|]")

// Untrusted names are display labels only. Never use them as local paths or URL components.
internal fun attachmentName(raw: String): String {
    val value = raw.replace(unsafeName, "_").trim().trimEnd('.')
    if (value.toByteArray().size <= 240) return value
    val extension = value.substringAfterLast('.', "").takeIf { it.length in 1..16 }?.let { ".$it" }.orEmpty()
    var end = 0
    var bytes = extension.toByteArray().size
    while (end < value.length) {
        val next = value.offsetByCodePoints(end, 1)
        bytes += value.substring(end, next).toByteArray().size
        if (bytes > 240) break
        end = next
    }
    return value.substring(0, end) + extension
}

internal fun Attachment.toJson(): JSONObject = JSONObject()
    .put("id", id).put("name", name).put("size", size)

internal fun JSONObject.toAttachment(): Attachment? {
    val id = (opt("id") as? String)?.takeIf(fileId::matches) ?: return null
    val name = attachmentName((opt("name") as? String).orEmpty())
    return Attachment(id, name, optLong("size", -1).coerceAtLeast(-1))
}

internal data class TransferProgress(val bytes: Long = 0, val total: Long = -1, val resumable: Boolean = false) {
    val fraction get() = if (total > 0) (bytes.toFloat() / total).coerceIn(0f, 1f) else null
}

internal class AttachmentApi(client: OkHttpClient, private val token: String) {
    // A large transfer should keep moving on slow links without occupying all chat request slots.
    private val slots = Semaphore(2)
    private val origin = SERVER
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(0, TimeUnit.MILLISECONDS)
        .readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).build()

    private fun request(path: String) = Request.Builder().url("$origin/api/v4/files$path")
        .header("Authorization", "Bearer $token").header("Cache-Control", "no-store")

    private suspend fun <T> execute(request: Request, parse: (Response) -> T): T = slots.withPermit {
        suspendCancellableCoroutine { pending ->
            val call = http.newCall(request)
            pending.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = pending.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) {
                    val value = try {
                        response.use {
                            if (it.code != 200 && !(request.method == "POST" && it.code == 201)) {
                                throw ChatHttpException(it.code)
                            }
                            if (call.isCanceled()) throw IOException("Cancelled transfer")
                            parse(it)
                        }
                    } catch (e: Exception) {
                        pending.resumeWithException(e)
                        return
                    }
                    pending.resume(value)
                }
            })
        }
    }

    private fun metadata(response: Response): JSONObject {
        if (response.body.source().request(512L * 1024 + 1)) throw IOException("Oversized file metadata")
        return JSONObject(response.body.string())
    }

    suspend fun upload(
        channel: String, name: String, size: Long, open: () -> InputStream, progress: (TransferProgress) -> Unit,
    ): Attachment {
        require(fileId.matches(channel))
        val safeName = attachmentName(name).ifBlank { "file" }
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = size
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                try {
                    open().use { copyAttachment(it, sink.outputStream(), size, progress) }
                } catch (e: RuntimeException) {
                    // Content providers may revoke a grant or go away mid-upload.
                    throw IOException("Cannot read document", e)
                }
            }
        }
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("channel_id", channel)
            .addFormDataPart("files", safeName, body).build()
        return execute(request("").post(multipart.oneShot()).build()) { response ->
            val rows = metadata(response).getJSONArray("file_infos")
            if (rows.length() != 1) throw IOException("Unconfirmed upload")
            val file = rows.getJSONObject(0).toAttachment() ?: throw IOException("Invalid file ID")
            if (size >= 0 && file.size >= 0 && file.size != size) throw IOException("Incomplete upload")
            file.copy(name = file.name.ifBlank { safeName }, size = file.size.takeIf { it >= 0 } ?: size)
        }
    }

    suspend fun info(id: String): Attachment {
        require(fileId.matches(id))
        return execute(request("/$id/info").build()) {
            metadata(it).toAttachment()?.takeIf { item -> item.id == id }
                ?: throw IOException("Unexpected file metadata")
        }
    }

    suspend fun download(file: Attachment, output: () -> OutputStream, progress: (TransferProgress) -> Unit) {
        require(fileId.matches(file.id))
        execute(request("/${file.id}").build()) { response ->
            val length = response.body.contentLength()
            if (length >= 0 && file.size >= 0 && file.size != length) throw IOException("File size changed")
            output().use { copyAttachment(response.body.byteStream(), it, length.takeIf { n -> n >= 0 } ?: file.size, progress) }
        }
    }

    suspend fun downloadTo(
        file: Attachment, cache: File, target: File, beforeRequest: () -> Unit = {},
        progress: (TransferProgress) -> Unit,
    ) = withContext(Dispatchers.IO) {
        require(fileId.matches(file.id))
        val part = AttachmentPart(cache, origin, token, file)
        part.locked {
            var retried = false
            var lastStaleRange: String? = null
            // Limit even valid responses in case a proxy repeatedly sends tiny ranges.
            repeat(MAX_DOWNLOAD_REQUESTS) {
                val complete = try {
                    slots.withPermit {
                        currentCoroutineContext().ensureActive()
                        beforeRequest()
                        val call = http.newCall(part.request(request("/${file.id}")))
                        readPart(call, part, target, progress)
                    }
                } catch (e: StaleRangeConnection) {
                    currentCoroutineContext().ensureActive()
                    if (lastStaleRange == e.range) throw e.failure
                    lastStaleRange = e.range
                    false
                } catch (e: AttachmentPart.InterruptedRead) {
                    currentCoroutineContext().ensureActive()
                    if (retried || !part.canResume()) throw e.failure
                    retried = true
                    delay(350)
                    false
                }
                if (complete) return@locked
            }
            throw IOException("Too many partial responses")
        }
    }

    private class StaleRangeConnection(val range: String, val failure: IOException) : IOException(failure)

    // Cancel the socket at once but keep the file locked until the writer actually exits.
    private suspend fun readPart(
        call: Call, part: AttachmentPart, target: File, progress: (TransferProgress) -> Unit,
    ) = suspendCancellableCoroutine<Boolean> { pending ->
        pending.invokeOnCancellation { call.cancel() }
        try {
            val response = try {
                call.execute()
            } catch (e: IOException) {
                // Some proxies close the socket after each block without announcing it.
                // Retry a resumed GET once at this offset, only before receiving headers.
                val range = call.request().header("Range")
                if (range != null && (e is java.io.EOFException || e.cause is java.io.EOFException))
                    throw StaleRangeConnection(range, e)
                throw e
            }
            val done = response.use {
                if (call.isCanceled()) throw IOException("Cancelled transfer")
                part.receive(response, target) {
                    if (call.isCanceled()) throw IOException("Cancelled transfer")
                    progress(it)
                }
            }
            pending.resume(done)
        } catch (e: Exception) {
            pending.resumeWithException(e)
        }
    }
}

// Also used for exporting a downloaded file to a document provider. Keep memory bounded and
// throttle progress notifications independently of transfer speed.
internal fun copyAttachment(input: InputStream, output: OutputStream, size: Long, progress: (TransferProgress) -> Unit) {
    val buffer = ByteArray(64 * 1024)
    var count = 0L
    var tick = System.nanoTime()
    progress(TransferProgress(0, size))
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        count += read
        if (size >= 0 && count > size) throw IOException("Unexpected document size")
        output.write(buffer, 0, read)
        val now = System.nanoTime()
        if (now - tick >= 100_000_000L) {
            progress(TransferProgress(count, size))
            tick = now
        }
    }
    if (size >= 0 && count != size) throw IOException("Incomplete document")
    progress(TransferProgress(count, size))
}
