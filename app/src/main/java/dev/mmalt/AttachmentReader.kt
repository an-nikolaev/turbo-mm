package dev.mmalt

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.LruCache
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.util.UUID

class AttachmentProvider : FileProvider()

internal const val MAX_ATTACHMENTS = 10

internal enum class TransferIssue { Denied, TooLarge, Failed, Metered }
private class MeteredTransfer : IOException()

internal data class PendingUpload(
    val key: Long,
    val target: MessageTarget,
    val uri: Uri,
    val name: String = "",
    val progress: TransferProgress = TransferProgress(),
    val issue: TransferIssue? = null,
    val confirmed: Attachment? = null,
    val editId: String? = null,
    private val precedingIds: Set<String> = emptySet(),
) {
    // A failed or paused upload keeps its place even when a preceding file is removed.
    fun insertionIndex(files: List<Attachment>) = files.count { it.id in precedingIds }

    fun afterCompletion(upload: PendingUpload, file: Attachment): PendingUpload =
        if (key > upload.key && target == upload.target && editId == upload.editId)
            copy(precedingIds = precedingIds + file.id)
        else this
}

internal fun List<Attachment>.withUpload(file: Attachment, upload: PendingUpload?): List<Attachment> =
    if (upload == null) this + file else toMutableList().apply { add(upload.insertionIndex(this), file) }

internal fun List<Attachment>.isReorderingOf(current: List<Attachment>) =
    size == current.size && this != current && distinctBy { it.id }.size == size && containsAll(current)

internal class AttachmentReader(
    private val scope: CoroutineScope,
    context: Context,
    client: OkHttpClient,
    token: String,
    private val expired: () -> Unit,
) {
    private val app = context.applicationContext
    private val api = AttachmentApi(client, token)
    private val uploads = MutableStateFlow<List<PendingUpload>>(emptyList())
    val pending = uploads.asStateFlow()
    private val jobs = mutableMapOf<Long, Job>()
    private val order = Semaphore(1)
    private val decoders = Semaphore(2)
    private val thumbnails = UploadThumbnails()
    private var lastKey = 0L
    // A previous process may have died with an external viewer open.
    private val prepared = scope.async(Dispatchers.IO) {
        directory(app).deleteRecursively()
        app.trimEditedPhotos()
        AttachmentPart.trim(partials(app))
    }

    private fun checkTraffic(size: Long, allowed: Boolean) {
        if (allowed || size in 0 until 10L * 1024 * 1024) return
        if (app.getSharedPreferences("media", Context.MODE_PRIVATE).getBoolean("confirmMetered", false) &&
            app.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered != false) {
            throw MeteredTransfer()
        }
    }

    fun forget(channelId: String) {
        uploads.value.filter { it.target.channelId == channelId }.forEach { remove(it.key) }
    }

    fun retain(channelIds: Set<String>) {
        uploads.value.filter { it.target.channelId !in channelIds }.forEach { remove(it.key) }
    }

    fun remove(key: Long) {
        val item = uploads.value.firstOrNull { it.key == key }
        jobs.remove(key)?.cancel()
        thumbnails.remove("pending-$key")?.cancel()
        uploads.update { rows -> rows.filterNot { it.key == key } }
        if (item != null) scope.launch(Dispatchers.IO) { app.deleteEditedPhoto(item.uri) }
    }

    fun thumbnail(id: String) = thumbnails.get(id)

    // Decode independently of the serial upload queue. Never persist a picker URI in a draft.
    private fun thumbnail(item: PendingUpload) {
        thumbnails.put("pending-${item.key}", scope.async(Dispatchers.IO) {
            decoders.withPermit {
                try {
                    currentCoroutineContext().ensureActive()
                    val resolver = app.contentResolver
                    val (name, size) = describe(item.uri)
                    currentCoroutineContext().ensureActive()
                    if (!SearchFileType.Images.accepts(name, resolver.getType(item.uri).orEmpty())) return@withPermit null
                    checkTraffic(size, item.issue == TransferIssue.Metered)
                    currentCoroutineContext().ensureActive()
                    resolver.uploadPreview(item.uri)
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    null // A missing preview must never block the actual upload.
                }
            }
        })
    }

    private fun change(key: Long, update: (PendingUpload) -> PendingUpload) {
        uploads.update { rows -> rows.map { if (it.key == key) update(it) else it } }
    }

    fun add(target: MessageTarget, selected: List<Uri>, composer: MessageComposer): Boolean {
        val draft = composer.open(target).value
        if (draft.locked) return false
        return enqueue(target, selected, draft.files, null) { upload(it, composer) }
    }

    fun addToEdit(id: String, selected: List<Uri>, editor: PostEditor): Boolean {
        val edit = editor.state.value?.takeIf { it.post.id == id && it.canAttach } ?: return false
        val target = MessageTarget(edit.post.channelId, edit.post.rootId)
        return enqueue(target, selected, edit.files, id) { uploadEdit(it, editor) }
    }

    private fun enqueue(
        target: MessageTarget, selected: List<Uri>, files: List<Attachment>, editId: String?, start: (Long) -> Unit,
    ): Boolean {
        if (!scope.isActive) return false
        val pending = uploads.value.filter { it.target == target && it.editId == editId }
        val uris = selected.distinct().filterNot { uri ->
            pending.any { it.uri == uri }
        }
        if (uris.any { it.scheme != ContentResolver.SCHEME_CONTENT } ||
            files.size + pending.size + uris.size > MAX_ATTACHMENTS) return false
        val preceding = files.map { it.id }.toSet()
        val items = uris.map { uri ->
            PendingUpload(++lastKey, target, uri, editId = editId, precedingIds = preceding)
        }
        uploads.update { it + items }
        items.forEach { thumbnail(it); start(it.key) }
        return true
    }

    fun upload(key: Long, composer: MessageComposer) {
        val item = uploads.value.firstOrNull { it.key == key && it.editId == null } ?: return
        transfer(item) { file, ready ->
            composer.attach(item.target, file, ready) || file.id in composer.open(item.target).value.fileIds
        }
    }

    fun uploadEdit(key: Long, editor: PostEditor) {
        val item = uploads.value.firstOrNull { it.key == key } ?: return
        val id = item.editId ?: return
        transfer(item) { file, ready -> editor.attach(id, file, ready) }
    }

    private fun transfer(item: PendingUpload, attach: (Attachment, PendingUpload) -> Boolean) {
        val key = item.key
        if (jobs[key]?.isActive == true) return
        if (item.issue == TransferIssue.Metered) thumbnail(item)
        change(key) { it.copy(issue = null, progress = TransferProgress()) }
        jobs[key] = scope.launch(start = CoroutineStart.LAZY) {
            try {
                // Preserve picker order, and reserve a transfer slot for viewing existing attachments.
                order.withPermit {
                    // Retry only the draft update when the server already acknowledged the upload.
                    val result = item.confirmed ?: send(item).also { file -> change(key) { it.copy(confirmed = file) } }
                    currentCoroutineContext().ensureActive()
                    val ready = uploads.value.firstOrNull { it.key == key } ?: return@withPermit
                    if (!attach(result, ready)) throw IOException("Draft unavailable")
                    thumbnails.attached(key, result.id)
                    // Keep the private copy through retries and the local thumbnail decode.
                    val preview = thumbnails.get(result.id)
                    scope.launch(Dispatchers.IO) {
                        preview?.join()
                        app.deleteEditedPhoto(item.uri)
                    }
                    uploads.update { rows ->
                        rows.mapNotNull { if (it.key == key) null else it.afterCompletion(ready, result) }
                    }
                }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                val issue = issue(error)
                change(key) { it.copy(issue = issue) }
            } finally {
                jobs.remove(key)
            }
        }
        jobs[key]?.start()
    }

    private suspend fun send(item: PendingUpload): Attachment {
        val (name, size) = withContext(Dispatchers.IO) { describe(item.uri) }
        change(item.key) { it.copy(name = name, progress = TransferProgress(total = size)) }
        withContext(Dispatchers.IO) { checkTraffic(size, item.issue == TransferIssue.Metered) }
        return api.upload(item.target.channelId, name, size, {
            app.contentResolver.openInputStream(item.uri) ?: throw IOException("No document")
        }) { progress -> change(item.key) { it.copy(progress = progress) } }
    }

    private fun describe(uri: Uri): Pair<String, Long> {
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = app.contentResolver.query(uri, columns, null, null, null)
        return cursor?.use {
            if (!it.moveToFirst()) return@use null
            val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = it.getColumnIndex(OpenableColumns.SIZE)
            val name = if (nameIndex < 0) null else it.getString(nameIndex)
            val size = if (sizeIndex < 0 || it.isNull(sizeIndex)) -1L else it.getLong(sizeIndex)
            attachmentName(name.orEmpty()).ifBlank { "file" } to size.coerceAtLeast(-1)
        } ?: ("file" to -1L)
    }

    fun issue(error: Exception): TransferIssue {
        if (error is MeteredTransfer) return TransferIssue.Metered
        return when ((error as? ChatHttpException)?.status) {
            401 -> {
                if (scope.isActive) expired()
                TransferIssue.Denied
            }
            403, 404 -> TransferIssue.Denied
            413 -> TransferIssue.TooLarge
            else -> TransferIssue.Failed
        }
    }

    // The dialog owns this file. Only a fully verified download can reach an external app.
    suspend fun view(
        file: Attachment,
        progress: (TransferProgress) -> Unit,
        allowMetered: Boolean = false,
        display: suspend (Attachment, File) -> Unit,
    ) {
        prepared.await()
        val info = if (file.name.isBlank()) api.info(file.id) else file
        val name = attachmentName(info.name).ifBlank { "file" }
        val extension = name.substringAfterLast('.', "").takeIf { it.matches(Regex("[a-zA-Z0-9]{1,16}")) }
        val temp = File(directory(app), UUID.randomUUID().toString() + extension?.let { ".$it" }.orEmpty())
        try {
            withContext(Dispatchers.IO) {
                scope.coroutineContext.ensureActive()
                val parent = checkNotNull(temp.parentFile)
                if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) throw IOException("Cache unavailable")
                api.downloadTo(info, partials(app), temp, beforeRequest = {
                    scope.coroutineContext.ensureActive()
                    checkTraffic(info.size, allowMetered)
                }) {
                    scope.coroutineContext.ensureActive()
                    progress(it)
                }
            }
            scope.coroutineContext.ensureActive()
            display(info.copy(name = name), temp)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { temp.delete() }
        }
    }

    suspend fun save(temp: File, uri: Uri, progress: (TransferProgress) -> Unit) = withContext(Dispatchers.IO) {
        require(uri.externalDocument())
        scope.coroutineContext.ensureActive()
        temp.inputStream().use { input ->
            val stream = app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("No destination")
            stream.use { output ->
                copyAttachment(input, output, temp.length()) {
                    coroutineContext.ensureActive()
                    progress(it)
                }
            }
        }
    }

    @RequiresApi(29)
    suspend fun savePhotoToDownloads(
        temp: File, name: String, mime: String, progress: (TransferProgress) -> Unit,
    ) = withContext(Dispatchers.IO) {
        // The server can classify a photo as an image even when its name has no extension.
        val imageType = if (mime.startsWith("image/")) mime else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(temp.path, bounds)
            bounds.outMimeType?.takeIf { it.startsWith("image/") } ?: throw IOException("Unknown image format")
        }
        val resolver = app.contentResolver
        val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        // Insert a new row even for an existing name. MediaStore resolves name collisions.
        val uri = resolver.insert(downloads, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, attachmentName(name))
            put(MediaStore.MediaColumns.MIME_TYPE, imageType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: throw IOException("Downloads unavailable")
        var published = false
        try {
            save(temp, uri, progress)
            coroutineContext.ensureActive()
            scope.coroutineContext.ensureActive()
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(uri, values, null, null) != 1) throw IOException("Could not publish photo")
            published = true
        } finally {
            if (!published) runCatching { resolver.delete(uri, null, null) }
        }
    }

    companion object {
        private fun directory(context: Context) = context.accountCache("opened-attachments")
        private fun partials(context: Context) = context.accountCache("incomplete-attachments")
        fun clearPartials(context: Context) = AttachmentPart.trim(partials(context), clear = true)
        fun clear(context: Context) {
            val cleanup = AccountCleanup()
            cleanup.attempt { check(directory(context).deleteRecursively()) }
            cleanup.attempt { check(partials(context).deleteRecursively()) }
            cleanup.attempt { check(context.accountCache("photo-edits").deleteRecursively()) }
            cleanup.finish()
        }
    }
}

internal class UploadThumbnails : LruCache<String, Deferred<Bitmap?>>(MAX_ATTACHMENTS) {
    override fun entryRemoved(evicted: Boolean, key: String, oldValue: Deferred<Bitmap?>, newValue: Deferred<Bitmap?>?) {
        // Eviction and a metered retry retire the old decode. Explicit removal also powers the handoff below.
        if (evicted || newValue != null && newValue !== oldValue) oldValue.cancel()
    }

    fun attached(key: Long, id: String) {
        remove("pending-$key")?.let { put(id, it) }
    }
}

private suspend fun ContentResolver.uploadPreview(uri: Uri): Bitmap? {
    if (Build.VERSION.SDK_INT >= 28) {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(this, uri)) { decoder, info, _ ->
            val edge = maxOf(info.size.width, info.size.height)
            require(edge in 1..65536)
            decoder.setTargetSampleSize((edge + 191) / 192)
        }
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    if (options.outWidth !in 1..65536 || options.outHeight !in 1..65536) return null
    options.inJustDecodeBounds = false
    options.inSampleSize = MediaSize.Avatar.sample(options.outWidth, options.outHeight)
    currentCoroutineContext().ensureActive()
    val bitmap = openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
    return if (options.outMimeType == "image/jpeg") bitmap.orientJpeg { openInputStream(uri) } else bitmap
}
