package dev.mmalt

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal data class PostPreview(val post: ChatPost, val author: String?)
internal fun interface PostPreviews {
    fun watch(id: String): Flow<PostPreview?>
}

internal val LocalPostPreviews = staticCompositionLocalOf<PostPreviews?> { null }
internal val LocalPreviewsVisible = compositionLocalOf { true }

// Main-thread state scoped to one signed-in reader. A preview never opens a channel,
// writes to Room, updates a receipt or starts the thread reader.
internal class PostPreviewReader(
    private val scope: CoroutineScope,
    private val source: ChatSource,
    private val io: CoroutineDispatcher,
    private val expired: () -> Unit,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) : PostPreviews {
    private class Slot {
        val result = MutableStateFlow<Saved?>(null)
        var watchers = 0
        var job: Job? = null
    }

    private data class Saved(val value: PostPreview?, val until: Long, val failed: Boolean = false)

    private val slots = mutableMapOf<String, Slot>()
    private val recent = LinkedHashMap<String, Saved>(64, 0.75f, true)
    private val rejected = mutableSetOf<String>()
    private val reads = Semaphore(2)
    private var directory = Directory()
    private var allowed = emptySet<String>()
    private var page = emptyMap<String, ChatPost>()
    private var pageUntil = 0L
    var generation = 0L
        private set

    fun updateDirectory(value: Directory) {
        val previous = directory
        directory = value
        val channels = value.channels.mapTo(hashSetOf()) { it.id }
        val changed = channels != allowed
        allowed = channels
        if (previous.selfId != value.selfId) {
            recent.clear()
            rejected.clear()
        }
        if (previous.selfId != value.selfId || changed) clear()
    }

    // Only seed with an actual REST response. A persisted timeline may predate
    // removal from a private channel or deletion of an individual message.
    fun seed(posts: List<ChatPost>, started: Long) {
        if (generation != started) return
        page = posts.take(POSTS_PER_PAGE).associateBy { it.id }
        pageUntil = now() + FRESH_MS
        for (post in page.values) {
            if (!permitted(post)) {
                if (post.id in slots || post.id in recent) invalidate(post.id, deleted = true)
                continue
            }
            if (post.id in recent || post.id in slots) {
                val known = directory.names[post.userId] ?:
                    recent[post.id]?.value?.takeIf { it.post.userId == post.userId }?.author
                save(post.id, PostPreview(post, known))
            }
        }
    }

    override fun watch(id: String): Flow<PostPreview?> = observe(id).map { it?.value }

    private fun observe(id: String, immediate: Boolean = false): Flow<Saved?> = flow {
        val slot = slots.getOrPut(id) { Slot() }
        if (++slot.watchers == 1) start(id, slot, immediate)
        try {
            emitAll(slot.result)
        } finally {
            if (--slot.watchers == 0) {
                slots.remove(id)
                slot.job?.cancel()
            }
        }
    }

    fun cached(id: String): PostPreview? = recent[id]?.takeIf { it.until > now() }?.value

    // On explicit navigation, never resurrect an invalidated post from stale Room data.
    fun needsValidation(id: String) = id in slots || id in recent || id in page || id in rejected

    // A tap on a still-loading card joins the same request. A transient failure can
    // be retried immediately, but an authoritative denial never falls back to Room.
    suspend fun open(id: String): ChatPost? {
        val owner = directory.selfId
        if (owner.isEmpty() || allowed.isEmpty()) return null
        if (recent[id]?.failed == true) invalidate(id, deleted = false)
        val result = observe(id, immediate = true).first { it != null } ?: return null
        if (result.failed) throw java.io.IOException("Message unavailable")
        return cached(id)?.post?.takeIf { owner == directory.selfId && permitted(it) }
    }

    private fun permitted(post: ChatPost) = !post.deleted && post.caption != PostCaption.Disappearing &&
        post.channelId in allowed && directory.selfId.isNotEmpty()

    private fun save(id: String, value: PostPreview?, ttl: Long = FRESH_MS, failed: Boolean = false) {
        val saved = Saved(value, now() + ttl, failed)
        if (value != null) rejected.remove(id)
        recent[id] = saved
        if (recent.size > 64) recent.keys.firstOrNull { it !in slots }?.let { recent.remove(it) }
        slots[id]?.result?.value = saved.takeIf { ttl > 0 }
    }

    fun invalidate(id: String, deleted: Boolean) {
        generation++
        if (deleted && needsValidation(id)) rejected.add(id)
        if (id in page) page = page - id
        save(id, null, if (deleted) FRESH_MS else 0)
        slots[id]?.let { start(id, it) }
    }

    fun clear() {
        generation++
        page = emptyMap()
        // Retain only the IDs needing validation. A reconnect must not turn
        // a known deletion into an ordinary, offline Room hit.
        recent.entries.forEach { it.setValue(Saved(null, now())) }
        slots.toMap().forEach { (id, slot) ->
            slot.result.value = null
            start(id, slot)
        }
    }

    private fun start(id: String, slot: Slot, immediate: Boolean = false) {
        slot.job?.cancel()
        if (directory.selfId.isEmpty() || allowed.isEmpty()) {
            slot.result.value = Saved(null, now())
            return
        }
        slot.result.value = recent[id]?.takeIf { it.until > now() }
        slot.job = scope.launch {
            // Fast flings and prefetch should not start HTTP requests.
            if (!immediate && id !in page) delay(140)
            while (isActive) {
                val saved = recent[id]
                val remaining = (saved?.until ?: now()) - now()
                if (remaining > 0) {
                    slot.result.value = saved
                    delay(remaining)
                    continue
                }
                slot.result.value = null
                reads.withPermit { load(id) }
            }
        }
    }

    private suspend fun load(id: String) {
        val seeded = page[id]?.takeIf { pageUntil > now() }
        val before = recent[id]
        val post = try {
            seeded ?: withContext(io) { source.post(id) }
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            when ((failure as? ChatHttpException)?.status) {
                401 -> { save(id, null); expired() }
                403, 404 -> invalidate(id, deleted = true)
                else -> if (recent[id] === before) save(id, null, 15_000, failed = true)
            }
            return
        }
        currentCoroutineContext().ensureActive()
        if (post.id != id || !permitted(post)) {
            invalidate(id, deleted = true)
            return
        }
        // A newer channel response can arrive while the individual GET is in flight.
        if (recent[id] !== before) return
        val known = directory.names[post.userId]
        val preview = PostPreview(post, known)
        save(id, preview)
        if (known != null || post.userId.isEmpty() || post.userId == directory.selfId ||
            post.authorOverride.isNotEmpty() || post.webhook) return
        try {
            val author = withContext(io) { source.names(listOf(post.userId))[post.userId] }
            if (author != null && recent[id]?.value === preview) save(id, preview.copy(author = author))
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            // Failure of this optional lookup does not revoke access to the post.
            if (failure is ChatHttpException && failure.status == 401) {
                save(id, null)
                expired()
            }
        }
    }

    private companion object {
        const val FRESH_MS = 120_000L
    }
}
