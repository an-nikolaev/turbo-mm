package dev.mmalt

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.util.LruCache
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.ByteString.Companion.encodeUtf8
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val MIB = 1024 * 1024

internal enum class MediaSize(val maxBytes: Int, private val edge: Int) {
    Avatar(MIB, 192), Preview(3 * MIB, 1024), Original(12 * MIB, 2560), Emoji(MIB, 128);

    fun path(id: String): String = when (this) {
        Avatar -> "/users/$id/image"
        Preview -> "/files/$id/preview"
        Original -> "/files/$id"
        Emoji -> "/emoji/$id/image"
    }

    fun sample(width: Int, height: Int): Int {
        var scale = 1
        while (maxOf(width, height) > edge * scale) scale *= 2
        return scale
    }
}

// Scoped to a single login. Only trusted Mattermost IDs or hashes become file names.
internal class ChatMedia(
    context: Context,
    client: OkHttpClient,
    private val token: String,
    private val expired: () -> Unit,
) {
    private val app = context.applicationContext
    private val directory: File by lazy { Companion.directory(app) }
    private val preferences by lazy { app.getSharedPreferences("media", Context.MODE_PRIVATE) }
    private val policy by lazy {
        MutableStateFlow(MediaPolicy(
            preferences.getInt("cache", 64).takeIf { it in mediaLimits } ?: 64,
            Preload.entries.firstOrNull { it.name == preferences.getString("preload", null) } ?: Preload.Always,
            preferences.getBoolean("confirmMetered", false),
        ))
    }
    private val revisions = MutableStateFlow(0)
    val revision = revisions.asStateFlow()
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    private val origin = serverOrigin
    private val iconConfig = Mutex()
    private var iconPolicy: WebhookPolicy? = null
    private var checkPolicyAfter = Long.MIN_VALUE
    private val failedIcons = LruCache<String, Long>(128)
    private fun bitmapCache(bytes: Int) = object : LruCache<String, Bitmap>(bytes) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    // Full photos would evict the whole strip of previews and avatars on every swipe.
    private val memory = bitmapCache(16 * MIB)
    private val gallery = bitmapCache((Runtime.getRuntime().maxMemory() / 8).coerceAtMost(32L * MIB).toInt())
    private val animated = LruCache<String, Boolean>(1024)
    val emojiAnimations = Semaphore(8)
    private fun cache(size: MediaSize) = if (size == MediaSize.Original) gallery else memory
    fun trimMemory() {
        gallery.trimToSize(6 * MIB)
        memory.trimToSize(8 * MIB)
    }

    private fun evictImages() {
        gallery.evictAll()
        memory.evictAll()
        animated.evictAll()
        failedIcons.evictAll()
    }
    private val transfers = Semaphore(2) // Keep the other host slots available for chat requests.
    private val cardReads = Semaphore(2) // Bound full-file buffers without queuing offline reads behind slow requests.
    private val active = mutableSetOf<Call>()
    private val locks = Array(64) { Mutex() }
    @Volatile private var closed = false

    fun close() {
        closed = true
        synchronized(active) { active.toList() }.forEach { it.cancel() }
        evictImages()
    }

    fun cached(id: String, size: MediaSize): Bitmap? = if (closed) null else cache(size).get("$size-$id")
    fun animatedEmoji(id: String) = !closed && animated.get(id) == true

    suspend fun settings(): MediaPolicy = withContext(Dispatchers.IO) { policy.value }

    internal suspend fun canWarmChats(): Boolean = withContext(Dispatchers.IO) {
        if (closed || policy.value.preload == Preload.Manual) return@withContext false
        val network = app.getSystemService(ConnectivityManager::class.java) ?: return@withContext false
        val capabilities = network.getNetworkCapabilities(network.activeNetwork) ?: return@withContext false
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
            !network.isActiveNetworkMetered &&
            network.restrictBackgroundStatus != ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED &&
            app.getSystemService(PowerManager::class.java)?.isPowerSaveMode == false
    }

    suspend fun configure(value: MediaPolicy, clear: Boolean = false): Unit = withContext(Dispatchers.IO) {
        require(value.limitMiB in mediaLimits)
        synchronized(diskLock) {
            if (closed) return@synchronized
            preferences.edit().putInt("cache", value.limitMiB).putString("preload", value.preload.name)
                .putBoolean("confirmMetered", value.confirmMetered).apply()
            policy.value = value
            if (clear) {
                evictImages()
                directory.deleteRecursively()
                AttachmentReader.clearPartials(app)
            } else trim(value.limitMiB)
            revisions.value = revisions.value + 1
        }
    }

    private fun autoLoad(): Boolean = when (policy.value.preload) {
        Preload.Always -> true
        Preload.Unmetered -> app.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == false
        Preload.Manual -> false
    }

    private var postPriority = false
    private var lastActiveTime = false

    suspend fun supportsPriority(): Boolean = withContext(Dispatchers.IO) {
        webhookPolicy()
        postPriority
    }

    suspend fun allowsLastActiveTime(): Boolean = withContext(Dispatchers.IO) {
        webhookPolicy() != null && lastActiveTime
    }

    // The composer, profiles, webhook avatars and image proxy share a short-lived client-config lookup.
    private suspend fun webhookPolicy(): WebhookPolicy? = iconConfig.withLock {
        val time = System.nanoTime() / 1_000_000
        if (time >= checkPolicyAfter) {
            iconPolicy = try {
                val data = transfers.withPermit { request("/config/client?format=old", 256 * 1024, "application/json") }
                data?.decodeToString()?.let {
                    val config = org.json.JSONObject(it)
                    postPriority = config.optBoolean("PostPriority", false)
                    lastActiveTime = config.optBoolean("EnableLastActiveTime")
                    WebhookPolicy.parse(it)
                }
            } catch (_: org.json.JSONException) {
                null
            } catch (_: IOException) {
                null
            }
            checkPolicyAfter = time + if (iconPolicy != null) 300_000 else 60_000
        }
        iconPolicy
    }

    fun cachedIcon(url: String): Bitmap? = if (closed) null else memory.get("Webhook-$url")

    suspend fun webhookIcon(url: String): Bitmap? {
        if (closed || url.length !in 1..4096) return null
        cachedIcon(url)?.let { return it }
        return withContext(Dispatchers.IO) {
            val key = "Webhook-" + url.encodeUtf8().sha256().hex()
            locks[Math.floorMod(key.hashCode(), locks.size)].withLock {
                if (closed) return@withLock null
                cachedIcon(url)?.let { return@withLock it }
                val time = System.nanoTime() / 1_000_000
                if ((failedIcons.get(key) ?: Long.MIN_VALUE) > time) return@withLock null
                val file = File(directory, key)
                val size = MediaSize.Avatar
                val saved = try {
                    if (file.length() in 1..size.maxBytes.toLong()) decode(file.readBytes(), size) else null
                } catch (_: IOException) { null }
                val stale = System.currentTimeMillis() - file.lastModified() > 86_400_000L
                // Fresh cache entries were admitted by the server policy when downloaded.
                // Offline reads must not wait for a client-config timeout.
                val config = if ((saved == null || stale) && autoLoad()) webhookPolicy() else null
                val target = config?.request(url, origin)
                val bitmap = if (config == null) saved else if (target == null) null
                else try {
                    val request = Request.Builder().url(target.url).header("Accept", "image/*").apply {
                        if (target.authenticated) header("Authorization", "Bearer $token")
                    }.build()
                    val bytes = transfers.withPermit { fetch(request, size.maxBytes) }
                    bytes?.let { decode(it, size) }?.also {
                        currentCoroutineContext().ensureActive()
                        try { save(file, bytes) } catch (_: IOException) { /* Memory cache still works. */ }
                    }
                } catch (_: ChatHttpException) {
                    // A refused icon must not end the session.
                    null
                } catch (_: IOException) {
                    saved
                }
                if (closed) return@withLock null
                if (bitmap != null) memory.put("Webhook-$url", bitmap)
                else if (config != null) failedIcons.put(key, time + 60_000)
                bitmap
            }
        }
    }

    fun cachedCard(url: String, size: MediaSize): Bitmap? =
        if (closed) null else cache(size).get("Card-$size-$url")

    // A card preview is downsampled from the same source as the gallery. Share
    // its encoded bytes and transfer lock, but keep the two bitmap budgets separate.
    suspend fun cardImage(url: String, size: MediaSize, automatic: Boolean): Bitmap? {
        if (closed || url.length !in 1..4096) return null
        cachedCard(url, size)?.let { return it }
        return withContext(Dispatchers.IO) {
            val key = "Card-" + url.encodeUtf8().sha256().hex()
            locks[Math.floorMod(key.hashCode(), locks.size)].withLock {
                if (closed) return@withLock null
                cachedCard(url, size)?.let { return@withLock it }
                val file = File(directory, key)
                val saved = try {
                    if (file.length() in 1..MediaSize.Original.maxBytes.toLong()) {
                        cardReads.withPermit { decode(file.readBytes(), size) }
                    } else null
                } catch (_: IOException) { null }
                val now = System.nanoTime() / 1_000_000
                val failureKey = "$key-$size"
                val stale = System.currentTimeMillis() - file.lastModified() > 86_400_000L
                val useCache = saved != null && !stale || automatic && (
                    !autoLoad() || (failedIcons.get(failureKey) ?: Long.MIN_VALUE) > now)
                val bitmap = if (useCache) saved else {
                    val target = WebhookPolicy(false, false).cardRequest(url, origin)
                        ?: webhookPolicy()?.cardRequest(url, origin)
                    if (target == null) return@withLock saved
                    val request = Request.Builder().url(target.url).header("Accept", "image/*").apply {
                        if (target.authenticated) header("Authorization", "Bearer $token")
                    }.build()
                    try {
                        transfers.withPermit {
                            val bytes = fetch(request, size.maxBytes) ?: return@withPermit null
                            val decoded = decode(bytes, size) ?: return@withPermit null
                            currentCoroutineContext().ensureActive()
                            try { save(file, bytes) } catch (_: IOException) { /* Memory cache still works. */ }
                            decoded
                        }
                    } catch (_: ChatHttpException) {
                        // An expired image URL is not evidence of an expired account.
                        null
                    } catch (_: IOException) { saved }
                }
                if (closed) return@withLock null
                if (bitmap != null) cache(size).put("Card-$size-$url", bitmap)
                else if (!useCache) failedIcons.put(failureKey, now + 60_000)
                bitmap
            }
        }
    }

    suspend fun load(id: String, size: MediaSize, automatic: Boolean = false): Bitmap? {
        if (closed || !validId.matches(id)) return null
        val key = "$size-$id"
        return withContext(Dispatchers.IO) {
            locks[Math.floorMod(key.hashCode(), locks.size)].withLock {
                cached(id, size)?.let { return@withLock it }
                if (closed) return@withLock null
                // Consecutive bot messages each show the same avatar. Check inside
                // the transfer lock so a missing avatar costs one request per minute.
                if (size == MediaSize.Avatar &&
                    (failedIcons.get(key) ?: Long.MIN_VALUE) > System.nanoTime() / 1_000_000) return@withLock null
                val file = File(directory, key)
                val saved = try {
                    if (file.length() in 1..size.maxBytes.toLong()) decodeImage(id, file.readBytes(), size) else null
                } catch (_: IOException) {
                    null
                }
                val stale = size == MediaSize.Avatar && System.currentTimeMillis() - file.lastModified() > 86_400_000L
                val bitmap = if (saved != null && !stale) saved else try {
                    if (automatic && size == MediaSize.Preview && !autoLoad()) return@withLock null
                    val bytes = transfers.withPermit {
                        val first = request(size.path(id), size.maxBytes)
                        if (first == null && size == MediaSize.Preview) {
                            request("/files/$id/thumbnail", size.maxBytes)
                        } else first
                    } ?: return@withLock null
                    val decoded = decodeImage(id, bytes, size) ?: return@withLock null
                    currentCoroutineContext().ensureActive()
                    try {
                        save(file, bytes)
                    } catch (_: IOException) {
                        // A full cache partition must not suppress an already decoded picture.
                    }
                    decoded
                } catch (error: ChatHttpException) {
                    if (size == MediaSize.Avatar && (error.status == 404 || error.status == 403))
                        failedIcons.put(key, System.nanoTime() / 1_000_000 + 60_000)
                    if (error.status == 401) withContext(Dispatchers.Main.immediate) {
                        if (!closed) expired()
                    }
                    return@withLock null
                } catch (_: IOException) {
                    saved ?: return@withLock null
                }
                if (closed) return@withLock null
                cache(size).put(key, bitmap)
                bitmap
            }
        }
    }

    // Avatar thumbnails and profile photos come from the same endpoint. The disk
    // cache holds the original bytes, even when the list bitmap was downsampled.
    suspend fun fullAvatar(id: String): Bitmap? = withContext(Dispatchers.IO) {
        if (closed || !validId.matches(id)) return@withContext null
        val file = File(directory, "${MediaSize.Avatar}-$id")
        try {
            if (file.length() !in 1..MediaSize.Avatar.maxBytes.toLong()) return@withContext null
            val bytes = file.readBytes()
            currentCoroutineContext().ensureActive()
            decode(bytes, MediaSize.Original).takeUnless { closed }
        } catch (_: IOException) {
            null
        }
    }

    private fun save(file: File, bytes: ByteArray) {
        synchronized(diskLock) {
            if (closed || (!directory.isDirectory && !directory.mkdirs())) return
            val temp = File(directory, "writing.tmp")
            try {
                temp.writeBytes(bytes)
                if (!temp.renameTo(file)) return
            } finally {
                temp.delete()
            }
            trim(policy.value.limitMiB)
        }
    }

    private fun trim(limitMiB: Int) {
        val files = directory.listFiles() ?: return
        var total = files.sumOf { it.length() }
        val limit = limitMiB.toLong() * MIB
        if (total <= limit && files.size <= 512) return
        var count = files.size
        for (old in files.sortedBy { it.lastModified() }) {
            if (total <= limit * 15 / 16 && count <= 480) break
            val length = old.length()
            if (old.delete()) {
                total -= length
                count--
            }
        }
    }

    private fun decodeImage(id: String, bytes: ByteArray, size: MediaSize): Bitmap? {
        val bitmap = decode(bytes, size) ?: return null
        if (size == MediaSize.Emoji) animated.put(id, bytes.size >= 6 && bytes.decodeToString(0, 4) == "GIF8")
        return bitmap
    }

    // Only animate files already downloaded. Never keep decoded GIF frames in the bitmap LRU.
    suspend fun animation(id: String, size: MediaSize = MediaSize.Original): GifImage? = withContext(Dispatchers.IO) {
        if (closed || !validId.matches(id)) return@withContext null
        val file = File(directory, "$size-$id")
        try {
            if (file.length() !in 10..size.maxBytes.toLong()) return@withContext null
            file.inputStream().use { stream ->
                val header = ByteArray(6)
                if (stream.read(header) != 6 || !header.decodeToString().startsWith("GIF8")) return@withContext null
            }
            val bytes = file.readBytes()
            currentCoroutineContext().ensureActive()
            decodeGif(bytes, if (size == MediaSize.Emoji) 128 else 1280).takeUnless { closed }
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private suspend fun request(path: String, limit: Int, accept: String = "image/*") =
        fetch(Request.Builder().url("${origin.siteUrl}/api/v4$path")
            .header("Authorization", "Bearer $token").header("Accept", accept).build(), limit)

    private suspend fun fetch(request: Request, limit: Int): ByteArray? {
        require(request.url.belongsTo(origin))
        val call = client.newCall(request)
        synchronized(active) {
            if (closed) throw IOException()
            active.add(call)
        }
        try {
            return suspendCancellableCoroutine { pending ->
                pending.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) = pending.resumeWithException(e)

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val data = response.use {
                                if (it.code == 400) return@use null // No generated preview.
                                if (it.code != 200) throw ChatHttpException(it.code)
                                val body = it.body
                                if (body.contentLength() > limit || body.source().request(limit + 1L)) null
                                else body.source().readByteArray()
                            }
                            pending.resume(data)
                        } catch (e: IOException) {
                            pending.resumeWithException(e)
                        }
                    }
                })
            }
        } finally {
            synchronized(active) { active.remove(call) }
        }
    }

    companion object {
        private val validId = Regex("[A-Za-z0-9]{26}")
        private val diskLock = Any()
        private fun directory(context: Context) = context.accountCache("chat-media")

        fun clear(context: Context) {
            synchronized(diskLock) { check(directory(context).deleteRecursively()) }
        }

        private fun decode(bytes: ByteArray, size: MediaSize): Bitmap? {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            if (options.outWidth !in 1..65536 || options.outHeight !in 1..65536) return null
            options.inJustDecodeBounds = false
            options.inSampleSize = size.sample(options.outWidth, options.outHeight)
            val photo = (size == MediaSize.Original || size == MediaSize.Preview) && options.outMimeType != "image/gif"
            if (photo && Build.VERSION.SDK_INT >= 28) {
                // ImageDecoder applies the source's orientation itself, including mirrored images.
                try {
                    return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, _, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        decoder.setTargetSampleSize(options.inSampleSize)
                    }
                } catch (_: IOException) {
                    // BitmapFactory can still show some incomplete images.
                }
            }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
            return if (photo && options.outMimeType == "image/jpeg") bitmap.orientJpeg { bytes.inputStream() } else bitmap
        }
    }
}

// BitmapFactory returns raw pixels. Only apply this to its freshly sampled JPEGs.
internal fun Bitmap.orientJpeg(open: () -> InputStream?): Bitmap {
    val orientation = try {
        open()?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
    } catch (_: IOException) {
        return this
    } catch (_: RuntimeException) {
        return this
    }
    val matrix = Matrix().apply {
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { setRotate(90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { setRotate(-90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(-90f)
            else -> return this@orientJpeg
        }
    }
    return Bitmap.createBitmap(this, 0, 0, width, height, matrix, false)
}
