package dev.mmalt

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.time.ZonedDateTime

private val searchId = Regex("[a-zA-Z0-9]{26}")
private const val SEARCH_PAGE_SIZE = 60
private const val MENTION_PAGE_SIZE = 25

// OkHttp reports a read timeout as SocketTimeoutException and a whole-call timeout as InterruptedIOException.
internal fun Throwable.isSearchTimeout(): Boolean = this is SocketTimeoutException ||
    this is InterruptedIOException && message == "timeout" ||
    this is ChatHttpException && (status == 408 || status == 504)

internal data class SearchPage(
    val posts: List<ChatPost>, val more: Boolean, val firstId: String?,
    val fileNames: Map<String, String> = emptyMap(),
    val deletedIds: Set<String> = emptySet(),
)

internal class MattermostSearch(private val token: String, private val execute: suspend (Request) -> String) {
    private suspend fun post(path: String, json: String) = execute(
        Request.Builder().url("$SERVER/api/v4/$path")
            .header("Authorization", "Bearer $token").header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .post(json.toRequestBody("application/json".toMediaType())).build())

    suspend fun page(query: String, number: Int, type: SearchFileType = SearchFileType.Messages,
        orSearch: Boolean = false, mentions: Boolean = orSearch): SearchPage {
        require(query.isNotBlank() && number >= 0)
        // One search across all teams and DMs. Keep search terms out of URLs and request logs.
        val pageSize = if (mentions && type == SearchFileType.Messages) MENTION_PAGE_SIZE else SEARCH_PAGE_SIZE
        val body = JSONObject().put("terms", query.trim()).put("is_or_search", orSearch)
            .put("include_deleted_channels", false).put("time_zone_offset", ZonedDateTime.now().offset.totalSeconds)
            .put("page", number).put("per_page", pageSize)
        val response = post(if (type == SearchFileType.Messages) "posts/search" else "files/search", body.toString())
        try {
            val result = JSONObject(response)
            if (type != SearchFileType.Messages) return files(result, type)
            val order = result.getJSONArray("order")
            val rows = result.getJSONObject("posts")
            val removed = mutableSetOf<String>()
            // Extra map entries can be thread parents. Only IDs in order are actual matches.
            val posts = buildList {
                for (index in 0 until order.length()) {
                    val id = order.getString(index)
                    val row = rows.getJSONObject(id)
                    val channel = row.getString("channel_id")
                    val root = row.optString("root_id")
                    if (!searchId.matches(id) || id != row.getString("id") || !searchId.matches(channel) ||
                        root.isNotEmpty() && !searchId.matches(root)) throw JSONException("Invalid search result")
                    if (row.optLong("delete_at") == 0L) add(row.toPost(id, channel)) else removed += id
                    if (root.isNotEmpty() && (rows.optJSONObject(root)?.optLong("delete_at") ?: 0L) > 0) removed += root
                }
            }
            return SearchPage(posts, order.length() >= pageSize,
                if (order.length() > 0) order.getString(0) else null, deletedIds = removed)
        } catch (_: JSONException) {
            // Android's parser includes the raw server response in some exception messages.
            throw JSONException("Invalid search response")
        }
    }

    private data class Hit(val post: String, val channel: String, val file: Attachment)

    // Resolve a whole page at once. The parent post supplies the real navigation target
    // (including root_id for a reply) and proves the file is still attached.
    private suspend fun files(result: JSONObject, type: SearchFileType): SearchPage {
        val files = result.getJSONObject("file_infos")
        val order = result.optJSONArray("order") ?: JSONArray(files.keys().asSequence().toList())
        val hits = buildList {
            for (index in 0 until order.length()) {
                val id = order.getString(index)
                val info = files.getJSONObject(id)
                val file = info.toAttachment() ?: continue
                val postId = info.optString("post_id")
                if (id != file.id || info.optLong("delete_at") > 0 || !searchId.matches(postId) ||
                    !type.accepts(file.name, info.optString("mime_type"))) continue
                add(Hit(postId, info.optString("channel_id"), file))
            }
        }
        val ids = hits.map { it.post }.distinct()
        val rows = if (ids.isEmpty()) JSONArray() else JSONArray(post("posts/ids", JSONArray(ids).toString()))
        val byId = buildMap {
            for (index in 0 until rows.length()) {
                val row = rows.getJSONObject(index)
                val id = row.getString("id")
                val channel = row.getString("channel_id")
                if (id !in ids || !searchId.matches(channel)) continue
                val post = row.toPost(id, channel)
                if (!post.deleted && post.caption != PostCaption.Disappearing && (!post.reply || post.rootId.isNotEmpty()))
                    put(id, post)
            }
        }
        val names = linkedMapOf<String, String>()
        for ((id, channel, file) in hits) {
            val post = byId[id] ?: continue
            if (channel.isNotEmpty() && channel != post.channelId) continue
            if (file.id in post.imageIds || post.files.any { it.id == file.id }) names.putIfAbsent(id, file.name)
        }
        return SearchPage(names.keys.mapNotNull { byId[it] }, order.length() >= SEARCH_PAGE_SIZE,
            if (order.length() > 0) order.getString(0) else null, names)
    }
}

internal enum class SearchIssue { Offline, Timeout, Unavailable, InvalidQuery, Server, DirectChoice }

internal data class MessageSearchState(
    val query: String = "",
    val posts: List<ChatPost> = emptyList(),
    val names: Map<String, String> = emptyMap(),
    val loading: Boolean = false,
    val nextPage: Int? = null,
    val issue: SearchIssue? = null,
    val fetchedAt: Long = 0L,
    val local: Boolean = false,
    val filters: SearchFilters = SearchFilters(),
    val fileNames: Map<String, String> = emptyMap(),
) {
    val canSubmit get() = query.isNotBlank() || filters.bookmarked ||
        local && (filters.type != SearchFileType.Messages || filters.scope != SearchScope.All)
}

/** Keep the results and scroll position for this login. Only executed queries persist. */
internal class MessageSearch(
    private val scope: CoroutineScope,
    private val api: MattermostSearch,
    private val expired: () -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val profiles: ChatSource? = null,
    private val localSearch: (suspend (String, LocalSearchSource) -> LocalMatches)? = null,
    private val history: FeatureCache? = null,
    private val bookmarks: BookmarkReader? = null,
    private val usernames: () -> Map<String, String> = { emptyMap() },
) {
    val supportsLocal get() = localSearch != null
    val supportsBookmarks get() = bookmarks != null
    private val searches = SearchHistory(scope, history, io)
    val saved = SavedSearches(scope, history, io)
    val recent = searches.recent
    private var targets = emptyMap<String, String>()
    private val changes = MutableStateFlow(MessageSearchState())
    val state = changes.asStateFlow()
    private var current: MessageSearchState
        get() = changes.value
        set(value) { changes.value = value }
    private var directory = Directory()
    private var allowed = emptySet<String>()
    private var request: Job? = null
    private var interrupted: Int? = null
    private var failedPage = 0
    private var firstId: String? = null
    var position = 0 to 0

    // Only the other mode for the current query. Never persist result sets in history.
    private data class SavedMode(
        val state: MessageSearchState, val position: Pair<Int, Int>, val firstId: String?, val failedPage: Int,
    )
    private var otherMode: SavedMode? = null

    // Same-login fallback for saved replies fetched outside the channel and thread caches.
    private val hiddenDuringRequest = mutableSetOf<String>()
    private var savedImages = emptyMap<String, List<Attachment>>()
    private var savedPosts = emptyList<ChatPost>()
        set(value) {
            field = value
            if (savedImages.isNotEmpty()) {
                val keep = value.mapTo(hashSetOf()) { it.id }
                savedImages = savedImages.filterKeys { it in keep }
            }
        }

    init {
        if (bookmarks != null) scope.launch {
            bookmarks.state.map { it.ids to it.removed }.distinctUntilChanged().collect { (ids, removed) ->
                fun keep(post: ChatPost) = post.id !in removed && (ids == null || post.id in ids)
                savedPosts = savedPosts.filter(::keep)
                updateResults { state ->
                    if (state.filters.bookmarked) state.restrict(::keep) else state
                }
            }
        }
    }

    private fun MessageSearchState.restrict(keep: (ChatPost) -> Boolean): MessageSearchState {
        val visible = posts.filter(keep)
        if (visible.size == posts.size) return this
        val ids = visible.mapTo(hashSetOf()) { it.id }
        val authors = visible.mapTo(hashSetOf()) { it.userId }
        return copy(posts = visible, names = names.filterKeys { it in authors }, fileNames = fileNames.filterKeys { it in ids })
    }

    private fun updateResults(change: (MessageSearchState) -> MessageSearchState) {
        current = change(current)
        otherMode = otherMode?.let { it.copy(state = change(it.state)) }
    }

    fun updateDirectory(value: Directory) {
        if (directory.selfId != value.selfId) {
            savedPosts = emptyList()
            clear()
            searches.select(value.selfId)
            saved.select(value.selfId)
        }
        directory = value
        val ids = value.channels.mapTo(hashSetOf()) { it.id }
        if (ids == allowed) return
        allowed = ids
        savedPosts = savedPosts.filter { it.channelId in allowed }
        updateResults { state -> state.restrict { it.channelId in allowed } }
    }

    fun hidePost(id: String) {
        if (current.loading) hiddenDuringRequest += id
        savedPosts = savedPosts.filterNot { it.id == id }
        updateResults { state -> state.restrict { it.id != id } }
    }

    fun updateText(channelId: String, postId: String, text: String, attachments: ChatPost? = null) {
        fun edit(post: ChatPost) = if (post.channelId == channelId && post.id == postId)
            post.applyEdit(text, attachments) else post
        savedPosts = savedPosts.map(::edit)
        updateResults { state ->
            val edited = state.copy(posts = state.posts.map(::edit))
            if (state.filters.scope != SearchScope.Links) edited
            else edited.restrict { it.id != postId || SearchScope.Links.accepts(it, null) }
        }
    }

    fun clear() {
        request?.cancel()
        hiddenDuringRequest.clear()
        interrupted = null
        otherMode = null
        failedPage = 0
        position = 0 to 0
        firstId = null
        targets = emptyMap()
        current = MessageSearchState()
    }

    fun clearHistory() = searches.clear()

    fun entry() = RecentSearch(current.query.trim(), current.local, targets, current.filters)

    fun replay(entry: RecentSearch) {
        if (entry.local && !supportsLocal || entry.filters.bookmarked && !supportsBookmarks ||
            entry !in recent.value && entry !in saved.state.value.entries) return
        clear()
        targets = entry.targets
        current = MessageSearchState(query = entry.query, local = entry.local, filters = entry.filters)
        submit()
    }

    fun edit(value: String, selection: Pair<String, String>? = null) {
        if (value == current.query && selection == null) return
        val next = MessageSearchState(query = value, local = current.local, filters = current.filters)
        val kept = (selection?.let { targets + it } ?: targets).usedIn(value)
        clear()
        targets = kept
        current = next
    }

    fun filter(filters: SearchFilters) {
        if (filters == current.filters || filters.bookmarked && !supportsBookmarks) return
        // Capture the previous search before resetting the StateFlow. Never silently send
        // the terms of an offline or bookmarked query to a server search endpoint.
        val refresh = current.fetchedAt != 0L && (current.local || filters.bookmarked)
        val next = MessageSearchState(query = current.query, local = current.local, filters = filters)
        val kept = targets
        clear()
        targets = kept
        current = next
        if (refresh) submit()
    }

    fun useLocal(local: Boolean) {
        if (current.local == local || local && !supportsLocal) return
        request?.cancel()
        interrupted = null
        val restore = otherMode
        otherMode = if (current.fetchedAt != 0L || current.issue != null)
            SavedMode(current.copy(loading = false), position, firstId, failedPage) else null
        position = restore?.position ?: (0 to 0)
        firstId = restore?.firstId
        failedPage = restore?.failedPage ?: 0
        current = restore?.state ?: MessageSearchState(query = current.query, local = local, filters = current.filters)
        // The first switch to Offline runs locally. Switching back never sends terms to the server.
        if (restore == null && local && current.canSubmit) submit()
    }

    fun pause() {
        request?.cancel()
        if (current.loading) {
            interrupted = failedPage
            current = current.copy(loading = false)
        }
    }

    fun resume() {
        interrupted?.let { load(it) }
    }

    fun submit() {
        if (current.loading || !current.canSubmit || directory.selfId.isBlank()) return
        val entry = entry()
        if (entry.needsDirectChoice()) {
            current = current.copy(issue = SearchIssue.DirectChoice)
            return
        }
        position = 0 to 0
        if (entry.query.isNotEmpty()) searches.record(entry)
        load(0)
    }

    fun more() {
        current.nextPage?.let { load(it) }
    }

    fun retry() {
        if (current.issue != null && current.issue != SearchIssue.DirectChoice) load(failedPage)
    }

    private fun load(number: Int) {
        if (current.loading || !current.canSubmit || directory.selfId.isBlank()) return
        val filters = current.filters
        val query = RecentSearch(current.query.trim(), current.local, targets, filters).requestTerms()
        request?.cancel()
        hiddenDuringRequest.clear()
        interrupted = null
        failedPage = number
        current = current.copy(loading = true, issue = null)
        val snapshot = directory
        request = scope.launch {
            try {
                val byChannel = if (filters.scope == SearchScope.All) emptyMap() else snapshot.channels.associateBy { it.id }
                if (current.local && localSearch != null) {
                    val marked = if (filters.bookmarked) bookmarks?.state?.value else null
                    val extra = if (marked == null) emptyList() else (marked.posts + savedPosts).distinctBy { it.id }
                    // An unavailable preference index must never broaden an offline search to all messages.
                    val ids = marked?.ids ?: extra.mapTo(hashSetOf()) { it.id }
                    val images = if (filters.bookmarked) savedImages else emptyMap()
                    val source = LocalSearchSource(snapshot, filters, ids, extra, images)
                    val result = withContext(io) { localSearch.invoke(query, source) }
                    currentCoroutineContext().ensureActive()
                    val latest = bookmarks?.state?.value
                    current = current.copy(posts = result.posts, names = result.names,
                        fileNames = imageLabels(result.posts, filters.type, query, images),
                        loading = false, fetchedAt = System.currentTimeMillis(), nextPage = null).restrict {
                        it.id !in hiddenDuringRequest && it.channelId in allowed && (!filters.bookmarked ||
                            it.id in (latest?.ids ?: ids) && it.id !in latest?.removed.orEmpty())
                    }
                    return@launch
                }
                val matcher = if (filters.bookmarked) LocalQuery(query, snapshot, usernames(), filters.type) else null
                var page = number
                while (true) {
                    failedPage = page
                    val result = if (matcher != null) {
                        val source = checkNotNull(bookmarks)
                        val batch = withContext(io) { source.searchPage(page) }
                        currentCoroutineContext().ensureActive()
                        val marked = source.state.value
                        val ids = marked.ids
                        val rows = batch.posts.filter { it.id !in hiddenDuringRequest && it.channelId in allowed && (ids == null || it.id in ids) &&
                            it.id !in marked.removed && it.caption != PostCaption.Disappearing }
                        savedImages = savedImages + batch.images
                        savedPosts = (rows + savedPosts).distinctBy { it.id }.take(300)
                        withContext(io) {
                            val matches = rows.filter { matcher.matches(it, snapshot.names[it.userId], batch.images[it.id].orEmpty()) }
                            SearchPage(matches, batch.more, batch.firstId, imageLabels(matches, filters.type, query, batch.images))
                        }
                    } else withContext(io) { api.page(query, page, filters.type) }
                    currentCoroutineContext().ensureActive()
                    val marked = if (filters.bookmarked) bookmarks?.state?.value else null
                    val ids = marked?.ids
                    val previous = if (page == 0) emptyList() else current.posts
                    val matches = result.posts.filter { filters.scope.accepts(it, byChannel[it.channelId]) }
                    val posts = (previous + matches).filter {
                        it.id !in hiddenDuringRequest && it.channelId in allowed && (ids == null || it.id in ids) &&
                            it.id !in marked?.removed.orEmpty()
                    }.distinctBy { it.id }
                    // Some search engines ignore page. Don't offer to fetch the same page forever.
                    val more = result.more && (page == 0 || firstId != result.firstId)
                    firstId = result.firstId
                    // Rare terms may have no hit on the first page of bookmarks. Skip empty pages,
                    // but bound network work per tap, especially for slow connections.
                    val skip = more && posts.size == previous.size && page - number < 2 && filters != SearchFilters()
                    val names = if (page == 0) result.fileNames else current.fileNames + result.fileNames
                    val visible = if (names.isEmpty()) emptySet() else posts.mapTo(hashSetOf()) { it.id }
                    current = current.copy(posts = posts, loading = skip, fetchedAt = System.currentTimeMillis(),
                        fileNames = names.filterKeys { it in visible },
                        nextPage = if (more) page + 1 else null)
                    if (!skip) break
                    page++
                }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                val issue = when {
                    error is java.time.format.DateTimeParseException -> SearchIssue.InvalidQuery
                    error is ChatHttpException && error.status == 401 -> { clear(); expired(); return@launch }
                    error is ChatHttpException && error.status == 400 -> SearchIssue.InvalidQuery
                    error is ChatHttpException && error.status in listOf(403, 404, 501) -> SearchIssue.Unavailable
                    error.isSearchTimeout() -> SearchIssue.Timeout
                    error is IOException && error !is ChatHttpException -> SearchIssue.Offline
                    else -> SearchIssue.Server
                }
                current = current.copy(loading = false, issue = issue)
                return@launch
            }
            if (profiles != null) resolveNames(current.posts, profiles)
        }
    }

    private fun imageLabels(posts: List<ChatPost>, type: SearchFileType, query: String,
        images: Map<String, List<Attachment>>): Map<String, String> = buildMap {
        if (images.isEmpty()) return@buildMap
        for (post in posts) {
            val files = images[post.id] ?: continue
            type.filename(post, query, files)?.let { put(post.id, it) }
        }
    }

    private suspend fun resolveNames(posts: List<ChatPost>, source: ChatSource) {
        val ids = posts.map { it.userId }.filter(searchId::matches).distinct() - directory.selfId -
            directory.names.keys - current.names.keys
        for (batch in ids.chunked(100)) {
            val names = try {
                withContext(io) { source.names(batch) }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (error is ChatHttpException && error.status == 401) { clear(); expired() }
                return
            }
            currentCoroutineContext().ensureActive()
            val visible = current.posts.mapTo(hashSetOf()) { it.userId }
            current = current.copy(names = current.names + names.filterKeys { it in visible })
        }
    }
}
