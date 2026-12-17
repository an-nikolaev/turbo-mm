package dev.mmalt

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.time.LocalDate

internal data class MentionHit(val post: ChatPost, val key: String, val preview: String, val start: Int)
internal data class MentionsState(
    val hits: List<MentionHit> = emptyList(),
    val names: Map<String, String> = emptyMap(),
    val sync: SyncState = SyncState(),
    val fetchedAt: Long = 0,
    val next: Int? = null,
    val handle: String = "",
    val hasKeywords: Boolean = false,
    val timedOut: Boolean = false,
    val localPreview: Boolean = false,
    val recentQuery: String? = null,
    val noServerMatches: Boolean = false,
)

// Follow the mobile client's userMentionKeys. Broadcast mentions and highlight-only
// words do not belong in this feed. Never treat arbitrary notification words as search operators.
internal class MentionKeys(profile: JSONObject, self: String) {
    val handle: String
    val terms: String
    val hasKeywords: Boolean
    private val handles: Set<String>
    private val words: Regex?

    init {
        require(self.isNotBlank() && profile.getString("id") == self)
        val username = profile.getString("username").trim()
        require(username.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}")))
        handle = "@$username"
        val props = profile.optJSONObject("notify_props")
        val keys = linkedSetOf(handle)
        props?.optString("mention_keys").orEmpty().split(',').forEach { value ->
            val key = value.trim()
            if (key.isNotBlank() && key.lowercase() !in setOf("@all", "@channel", "@here")) keys += key
        }
        val first = profile.optString("first_name").trim()
        val sensitive = if (props?.optBoolean("first_name") == true && first.isNotEmpty() && first !in keys) first else null
        if (sensitive != null) keys += sensitive
        val valid = keys.filter { it.length <= 128 && it.none { c -> c.isISOControl() || c == '"' || c == '\\' } }
        handles = valid.filter { it.startsWith('@') }.mapTo(hashSetOf()) { it.lowercase() }
        val patterns = valid.filterNot { it.startsWith('@') }.map {
            if (it == sensitive) Regex.escape(it) else "(?i:" + Regex.escape(it) + ")"
        }
        words = if (patterns.isEmpty()) null else Regex(
            """(?<![\p{L}\p{N}_@])(?:${patterns.joinToString("|")})(?![\p{L}\p{N}_@])""",
        )
        hasKeywords = valid.any { !it.equals(handle, true) }
        terms = valid.joinToString(" ") {
            if (it.startsWith('-') || it.any { c -> c.isWhitespace() || c == ':' }) "\"$it\"" else it
        }
    }

    // A server's full-text index may conflate @alex, alex, alex@example.org and @alex.smith.
    // Confirm the hit in visible Markdown, skipping code and link destinations.
    fun hit(post: ChatPost): MentionHit? {
        if (post.system || post.deleted || post.caption == PostCaption.Disappearing) return null
        fun spans(list: List<MarkdownSpan>, directOnly: Boolean): MentionHit? {
            var offset = 0
            for (span in list) {
                val word = if (!directOnly && !span.mention && !span.code && span.link == null &&
                    span.chatLink == null && span.customEmoji == null) words?.find(span.text) else null
                val key = when {
                    directOnly -> span.text.takeIf { span.mention && it.equals(handle, ignoreCase = true) }
                    span.mention && span.text.lowercase() in handles -> span.text
                    else -> word?.value
                }
                if (key != null) {
                    // Anchor the preview on this occurrence, even if the raw text contains the key in a URL first.
                    val body = list.joinToString("") { it.text }
                    val index = offset + (word?.range?.first ?: 0)
                    val from = (index - 45).coerceAtLeast(0)
                    val lead = if (from == 0) "" else "…"
                    val preview = body.substring(from, minOf(body.length, from + 512)).replace('\n', ' ')
                    return MentionHit(post, key, lead + preview, lead.length + index - from)
                }
                offset += span.text.length
            }
            return null
        }
        fun blocks(list: List<MarkdownBlock>, directOnly: Boolean): MentionHit? = list.firstNotNullOfOrNull { block ->
            when (block) {
                is MarkdownBlock.Body -> spans(block.spans, directOnly)
                is MarkdownBlock.Quote -> blocks(block.blocks, directOnly)
                is MarkdownBlock.Items -> block.items.firstNotNullOfOrNull { blocks(it, directOnly) }
                is MarkdownBlock.Grid -> block.rows.firstNotNullOfOrNull { row ->
                    row.firstNotNullOfOrNull { spans(it.spans, directOnly) }
                }
                else -> null
            }
        }
        val content = readMarkdown(post.text).blocks
        // A keyword at the start must not mask a later direct mention in the login-only filter.
        if (hasKeywords && post.text.contains(handle, ignoreCase = true)) {
            blocks(content, directOnly = true)?.let { return it }
        }
        return blocks(content, directOnly = false)
    }
}

// Per login, independent of the user's search query, recent searches and local/online mode.
internal class MentionsReader(
    private val scope: CoroutineScope,
    private val api: AccountApi,
    private val expired: () -> Unit,
    private val search: MattermostSearch,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val profileKeys: (String) -> MentionKeys? = { null },
    private val preview: MentionPreview? = null,
) {
    private val changes = MutableStateFlow(MentionsState())
    val state = changes.asStateFlow()
    private var current: MentionsState
        get() = changes.value
        set(value) { changes.value = value }
    var position = 0 to 0
    private var directory = Directory()
    private var allowed = emptySet<String>()
    private var keys: MentionKeys? = null
    private var request: Job? = null
    private var local: Job? = null
    private var firstId: String? = null
    private var firstPage = emptyList<String>()
    private val hidden = mutableSetOf<String>()
    private val edits = mutableMapOf<String, Pair<String, ChatPost?>>()

    fun updateDirectory(directory: Directory) {
        if (this.directory.selfId != directory.selfId) {
            request?.cancel()
            local?.cancel()
            keys = null
            firstId = null
            firstPage = emptyList()
            hidden.clear()
            edits.clear()
            position = 0 to 0
            current = MentionsState()
        }
        this.directory = directory
        if (current.hits.isEmpty() && !current.sync.refreshing && local?.isActive != true) return
        allowed = directory.channels.mapTo(hashSetOf()) { it.id }
        current = current.copy(hits = current.hits.filter { it.post.channelId in allowed })
    }

    fun hidePost(id: String) {
        if (current.sync.refreshing || local?.isActive == true) hidden += id
        current = current.copy(hits = current.hits.filterNot { it.post.id == id || it.post.rootId == id })
    }

    fun updateText(channel: String, id: String, text: String, attachments: ChatPost? = null) {
        if (current.sync.refreshing || local?.isActive == true) edits[id] = text to (attachments ?: edits[id]?.second)
        current = current.copy(hits = current.hits.mapNotNull { hit ->
            val post = hit.post
            if (post.id == id && post.channelId == channel) keys?.hit(post.applyEdit(text, attachments))
            else hit
        })
    }

    fun show() {
        if (current.fetchedAt == 0L && current.hits.isEmpty()) load(0, reuseProfile = true)
    }

    fun refresh() = load(0)
    fun more() { current.next?.let(::load) }

    // Both reads race deletions, edits and channel membership changes. Check again on the UI dispatcher.
    private fun visible(hits: List<MentionHit>, rules: MentionKeys) = hits.mapNotNull { hit ->
        val post = hit.post
        if (post.channelId !in allowed || post.id in hidden || post.rootId in hidden) return@mapNotNull null
        val (text, attachments) = edits[post.id] ?: return@mapNotNull hit
        rules.hit(post.applyEdit(text, attachments))
    }

    private fun showRecent(snapshot: Directory) {
        val source = preview ?: return
        val username = snapshot.username.ifBlank { profileKeys(snapshot.selfId)?.handle?.removePrefix("@").orEmpty() }
        if (username.isBlank()) return
        local = scope.launch {
            try {
                val (rules, hits) = withContext(io) {
                    val handle = MentionKeys(JSONObject().put("id", snapshot.selfId).put("username", username), snapshot.selfId)
                    handle to source.load(snapshot, handle)
                }
                currentCoroutineContext().ensureActive()
                if (current.fetchedAt != 0L || current.hits.isNotEmpty()) return@launch
                val rows = visible(hits, rules)
                if (rows.isNotEmpty()) {
                    keys = rules
                    current = current.copy(hits = rows, handle = rules.handle, localPreview = true)
                }
            } catch (_: Exception) {
                // A missing cache must not fail the independent server search.
                currentCoroutineContext().ensureActive()
            }
        }
    }

    private fun load(page: Int, reuseProfile: Boolean = false) {
        val self = directory.selfId
        if (current.sync.refreshing || self.isBlank()) return
        request?.cancel()
        local?.cancel()
        hidden.clear()
        edits.clear()
        allowed = directory.channels.mapTo(hashSetOf()) { it.id }
        val previous = keys
        current = current.copy(sync = SyncState(refreshing = true), timedOut = false, noServerMatches = false)
        if (current.fetchedAt == 0L && current.hits.isEmpty()) showRecent(directory)
        request = scope.launch {
            try {
                val rules = withContext(io) {
                    when {
                        page > 0 -> checkNotNull(previous)
                        reuseProfile -> profileKeys(self) ?: MentionKeys(JSONObject(api.get("/users/me")), self)
                        else -> MentionKeys(JSONObject(api.get("/users/me")), self)
                    }
                }
                suspend fun fetch(recent: String?) = withContext(io) {
                    val result = search.page(recent ?: rules.terms, page,
                        orSearch = recent == null && rules.hasKeywords, mentions = true)
                    val matches = result.posts.mapNotNull(rules::hit)
                    result to if (recent == null) matches else matches.filter { it.key.equals(rules.handle, true) }
                }
                var recent = current.recentQuery.takeIf { page > 0 }
                val started = System.nanoTime()
                var (result, hits) = fetch(recent)
                fun reconcile(batch: SearchPage, candidates: List<MentionHit>) {
                    batch.deletedIds.forEach(::hidePost)
                    val matchingIds = candidates.mapTo(hashSetOf()) { it.post.id }
                    val rejected = batch.posts.mapNotNullTo(hashSetOf<String>()) { it.id.takeUnless(matchingIds::contains) }
                    if (rejected.isNotEmpty()) current = current.copy(hits = current.hits.filterNot { it.post.id in rejected })
                }
                reconcile(result, hits)
                if (page == 0 && visible(hits, rules).isEmpty()) {
                    // A database search can report an empty HTTP 200 even when its SQL timed out.
                    // Try the complete handle with a bounded date range, without broad keyword ORs.
                    local?.join()
                    reconcile(result, hits)
                    if (current.hits.isNotEmpty() || System.nanoTime() - started >= 8_000_000_000L) {
                        val query = "${rules.handle} after:${LocalDate.now().minusDays(30)}"
                        val (subset, matches) = fetch(query)
                        reconcile(subset, matches)
                        if (visible(matches, rules).isNotEmpty()) {
                            result = subset
                            hits = matches
                            recent = query
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                local?.cancel()
                val fresh = visible(hits, rules)
                if (fresh.isEmpty() && current.hits.isNotEmpty() && (page == 0 || current.localPreview)) {
                    // A page of partial-name matches is not the end. Start a new cursor for this query,
                    // even if the prior search had already advanced several pages.
                    val more = result.more && (page == 0 || result.firstId != firstId)
                    firstId = result.firstId
                    firstPage = emptyList()
                    keys = rules
                    current = current.copy(sync = SyncState(), noServerMatches = !more, recentQuery = recent,
                        handle = rules.handle, next = if (more) page + 1 else null)
                    return@launch
                }
                // Replacing page zero must not throw away the user's scroll anchor on older pages.
                // Keep the old cursor only if the server still reports the same first page.
                val ids = result.posts.map { it.id }
                val unchanged = page == 0 && result.more && firstPage.isNotEmpty() &&
                    previous?.terms == rules.terms && current.recentQuery == recent && ids == firstPage
                val rows = when {
                    page > 0 && !current.localPreview -> current.hits + fresh
                    unchanged -> fresh + current.hits.filterNot { it.post.id in firstPage }
                    else -> fresh
                }.distinctBy { it.post.id }
                val next = when {
                    unchanged -> current.next
                    result.more && (page == 0 || result.firstId != firstId) -> page + 1
                    else -> null
                }
                if (page == 0) firstPage = ids
                keys = rules
                if (!unchanged) firstId = result.firstId
                current = MentionsState(rows, current.names, fetchedAt = System.currentTimeMillis(),
                    next = next, handle = rules.handle, hasKeywords = rules.hasKeywords, recentQuery = recent)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val issue = when {
                    e is ChatHttpException && e.status == 401 -> { local?.cancel(); expired(); return@launch }
                    e is ChatHttpException && e.status == 403 -> SyncIssue.NoAccess
                    e.isSearchTimeout() -> SyncIssue.Server
                    e is IOException && e !is ChatHttpException -> SyncIssue.Offline
                    else -> SyncIssue.Server
                }
                current = current.copy(sync = SyncState(issue = issue), timedOut = e.isSearchTimeout())
                return@launch
            }
            val missing = current.hits.map { it.post.userId }.filter(threadIdPattern::matches).distinct() -
                self - directory.names.keys - current.names.keys
            for (batch in missing.chunked(25)) {
                val names = try {
                    withContext(io) { PeopleApi(api).profiles(batch.toSet()).associate { it.id to it.name } }
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (e is ChatHttpException && e.status == 401) expired()
                    return@launch
                }
                currentCoroutineContext().ensureActive()
                current = current.copy(names = current.names + names)
            }
        }
    }
}
