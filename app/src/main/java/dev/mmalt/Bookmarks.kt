package dev.mmalt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

private const val FLAGGED = "flagged_post"
private val bookmarkId = Regex("[a-zA-Z0-9]{26}")

internal data class BookmarkPage(
    val posts: List<ChatPost>, val more: Boolean, val firstId: String? = null,
    val images: Map<String, List<Attachment>> = emptyMap(),
)

internal class MattermostBookmarks(
    private val token: String,
    private val execute: suspend (Request) -> String,
) {
    private fun request(path: String) = Request.Builder().url("$SERVER/api/v4/users/me/$path")
        .header("Authorization", "Bearer $token").header("Accept", "application/json")
        .header("Cache-Control", "no-store")

    suspend fun ids(user: String): Set<String> {
        val entries = try {
            JSONArray(execute(request("preferences/$FLAGGED").build()))
        } catch (e: ChatHttpException) {
            // Mattermost returns 404 for a category with no preferences, including the very first save.
            if (e.status == 404) return emptySet()
            throw e
        }
        return buildSet {
            for (i in 0 until entries.length()) {
                val pref = entries.getJSONObject(i)
                if (pref.optString("user_id", user) != user || pref.optString("category") != FLAGGED) continue
                pref.optString("name").takeIf(bookmarkId::matches)?.let(::add)
            }
        }
    }

    suspend fun page(number: Int, includeImageNames: Boolean = false): BookmarkPage {
        val path = "posts/flagged?page=$number&per_page=$POSTS_PER_PAGE"
        val data = JSONObject(execute(request(path).build()))
        val order = data.getJSONArray("order")
        val posts = data.getJSONObject("posts")
        val images = mutableMapOf<String, List<Attachment>>()
        // The map may also include an unflagged parent of a saved reply.
        val rows = List(order.length()) { index ->
            val id = order.getString(index)
            val post = posts.getJSONObject(id)
            val channel = post.getString("channel_id")
            if (!bookmarkId.matches(id) || id != post.getString("id") || !bookmarkId.matches(channel)) {
                throw JSONException("Invalid bookmark")
            }
            val row = post.toPost(id, channel)
            // Timeline records store only image IDs. Preserve validated names for file searches.
            if (includeImageNames && row.imageIds.isNotEmpty()) {
                val metadata = post.optJSONObject("metadata")?.optJSONArray("files")
                if (metadata != null) images[id] = (0 until metadata.length()).mapNotNull {
                    metadata.optJSONObject(it)?.toAttachment()?.takeIf { image -> image.id in row.imageIds }
                }
            }
            row
        }
        return BookmarkPage(rows.filterNot { it.deleted }, order.length() >= POSTS_PER_PAGE, rows.firstOrNull()?.id, images)
    }

    suspend fun change(user: String, post: String, save: Boolean) {
        require(bookmarkId.matches(user) && bookmarkId.matches(post))
        val pref = JSONObject().put("user_id", user).put("category", FLAGGED).put("name", post).put("value", "true")
        val body = JSONArray().put(pref).toString().toRequestBody("application/json".toMediaType())
        val call = if (save) request("preferences").put(body) else request("preferences/delete").post(body)
        if (JSONObject(execute(call.build())).optString("status") != "OK") throw IOException("Bookmark not confirmed")
    }
}

internal data class BookmarkState(
    val ids: Set<String>? = null,
    val checking: Boolean = false,
    val pending: Set<String> = emptySet(),
    val posts: List<ChatPost> = emptyList(),
    val next: Int? = null,
    val sync: SyncState = SyncState(),
    val fetchedAt: Long = 0L,
    // A write can succeed before the preference index is available. Keep the known
    // removals until a successful refresh so stale pages cannot reintroduce them.
    val removed: Set<String> = emptySet(),
)

/** Keep a compact index for menus. Fetch post bodies in pages only while the list is open. */
internal class BookmarkReader(
    private val scope: CoroutineScope,
    private val api: MattermostBookmarks,
    private val expired: () -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val cache: FeatureCache? = null,
) {
    private val changes = MutableStateFlow(BookmarkState())
    val state = changes.asStateFlow()
    private var current: BookmarkState
        get() = changes.value
        set(value) { changes.value = value }
    private val notices = MutableSharedFlow<Notice>(extraBufferCapacity = 4)
    val feedback = notices.asSharedFlow()
    private var user = ""
    private var allowed = emptySet<String>()
    private var index: Job? = null
    private var page: Job? = null
    private var visible = false
    private var reloadOnShow = false
    private var paused = false
    private var refreshQueued = false
    private val hiddenDuringPage = mutableSetOf<String>()
    private val writes = Mutex()

    fun updateDirectory(directory: Directory) {
        val switched = user != directory.selfId
        val channels = directory.channels.mapTo(hashSetOf()) { it.id }
        if (!switched && allowed == channels) return
        allowed = channels
        if (switched) {
            index?.cancel()
            page?.cancel()
            user = directory.selfId
            current = BookmarkState()
            reloadOnShow = false
            refreshQueued = false
            if (!paused) refresh()
        } else {
            current = current.copy(posts = current.posts.filter { it.channelId in allowed })
            if (visible && !paused) load(0) else reloadOnShow = true
        }
    }

    fun pause() {
        paused = true
        index?.cancel()
        page?.cancel()
        current = current.copy(checking = false, sync = current.sync.copy(refreshing = false))
    }

    fun show() {
        visible = true
        // A tab switch or a trip to a saved message must not discard subsequent pages.
        if (!paused && (current.fetchedAt == 0L || reloadOnShow)) load(0)
    }

    fun hide() {
        visible = false
        page?.cancel()
        current = current.copy(sync = current.sync.copy(refreshing = false))
    }

    fun refresh() {
        paused = false
        val owner = user
        if (!bookmarkId.matches(owner)) return
        if (current.pending.isNotEmpty() || index?.isActive == true) {
            refreshQueued = true
            return
        }
        refreshQueued = false
        current = current.copy(checking = true)
        index = scope.launch {
            if (current.ids == null && cache != null) {
                val saved = try {
                    withContext(io) { cache.read("bookmarks:$owner")?.split(',')?.filter(bookmarkId::matches)?.toSet() }
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    null
                }
                current = current.copy(ids = saved)
            }
            try {
                val ids = withContext(io) { api.ids(owner) }
                if (current.ids != ids) {
                    if (!visible) reloadOnShow = true
                    current = current.copy(ids = ids, posts = current.posts.filter { it.id in ids }, removed = emptySet())
                    rememberIds()
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (e is ChatHttpException && e.status == 401) expired()
            }
            current = current.copy(checking = false)
            index = null
            if (refreshQueued && !paused) refresh()
        }
        if (visible) load(0)
    }

    fun more() {
        if (visible && !paused && !current.sync.refreshing) current.next?.let(::load)
    }

    // Search pages must not replace the user-visible bookmark list or change its cursor.
    suspend fun searchPage(number: Int) = api.page(number, includeImageNames = true)

    private fun load(number: Int) {
        if (user.isEmpty()) return
        if (current.pending.isNotEmpty()) {
            refreshQueued = true
            return
        }
        page?.cancel()
        hiddenDuringPage.clear()
        current = current.copy(sync = SyncState(refreshing = true))
        page = scope.launch {
            try {
                val result = withContext(io) { api.page(number) }
                val previous = if (number == 0) emptyList() else current.posts
                val rows = (previous + result.posts.filter {
                    it.channelId in allowed && it.id !in current.removed && it.id !in hiddenDuringPage
                })
                    .distinctBy { it.id }
                if (number == 0) reloadOnShow = false
                current = current.copy(posts = rows, next = if (result.more) number + 1 else null,
                    sync = SyncState(), fetchedAt = System.currentTimeMillis())
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (e is ChatHttpException && e.status == 401) {
                    expired()
                    return@launch
                }
                val issue = if (e is IOException && e !is ChatHttpException) SyncIssue.Offline else SyncIssue.Server
                current = current.copy(sync = SyncState(issue = issue))
            }
        }
    }

    fun hidePost(id: String) {
        if (page?.isActive == true) hiddenDuringPage.add(id)
        current = current.copy(posts = current.posts.filterNot { it.id == id })
    }

    fun updateText(channelId: String, postId: String, text: String) {
        if (current.posts.none { it.id == postId && it.channelId == channelId }) return
        current = current.copy(posts = current.posts.map {
            if (it.id == postId && it.channelId == channelId) it.copy(text = text, edited = true, linkPreview = null) else it
        })
    }

    fun change(post: ChatPost, save: Boolean) {
        val owner = user
        val id = post.id
        if (!bookmarkId.matches(owner) || !bookmarkId.matches(id) || post.deleted || post.channelId !in allowed ||
            id in current.pending) return
        // A slow GET started before this write must not undo a confirmed preference change.
        if (current.checking || current.sync.refreshing || current.next != null) refreshQueued = true
        index?.cancel()
        page?.cancel()
        current = current.copy(pending = current.pending + id, checking = false, sync = current.sync.copy(refreshing = false))
        scope.launch {
            try {
                withContext(io) { api.change(owner, id, save) }
                if (owner != user) return@launch
                // The next page uses an offset. A confirmed change can move a post across its boundary.
                if (current.next != null) reloadOnShow = true
                val ids = current.ids?.let { if (save) it + id else it - id }
                val removed = if (save || ids != null) current.removed - id else current.removed + id
                val rows = current.posts.filterNot { it.id == id }
                current = current.copy(ids = ids, removed = removed, posts = if (save && post.channelId in allowed) {
                    (rows + post).sortedByDescending { it.createdAt }
                } else rows)
                rememberIds()
                notices.tryEmit(if (save) Notice.BookmarkAdded else Notice.BookmarkRemoved)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (owner != user) return@launch
                if (e is ChatHttpException && e.status == 401) expired()
                else notices.tryEmit(Notice.BookmarkFailed)
            } finally {
                if (owner == user) {
                    current = current.copy(pending = current.pending - id)
                    if (refreshQueued && current.pending.isEmpty() && !paused) refresh()
                }
            }
        }
    }

    private fun rememberIds() {
        val store = cache ?: return
        val owner = user
        scope.launch {
            writes.withLock {
                if (owner != user) return@withLock
                val ids = current.ids ?: return@withLock
                try {
                    withContext(io) { store.write("bookmarks:$owner", ids.joinToString(",")) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Optional local index. The server already acknowledged the change.
                }
            }
        }
    }
}
