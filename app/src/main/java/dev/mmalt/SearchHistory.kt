package dev.mmalt

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val HISTORY_SIZE = 12
internal const val MAX_SAVED_SEARCHES = 24
private val terms = Regex("\"[^\"]*\"?|\\S+")
private val quoted = Regex("\"[^\"]*\"")
private val directFilter = Regex("(?:^|\\s)-?(?:in|channel):\\s*~*@[^\\s,]+(?=\\s|$)", RegexOption.IGNORE_CASE)

// Keep readable handles in the field. A selected channel is unambiguous even when several
// workspaces use the same slug. A selected user can be matched offline after a restart.
internal data class RecentSearch(val query: String, val local: Boolean, val targets: Map<String, String>,
    val filters: SearchFilters = SearchFilters()) {
    // Mattermost can create a conversation as a side effect of resolving in:@name.
    // Suggestions resolve existing DMs to their channel IDs before this check.
    fun needsDirectChoice() = !local && !filters.bookmarked && '@' in query &&
        directFilter.containsMatchIn(quoted.replace(requestTerms(), " "))

    fun requestTerms(): String = if (targets.isEmpty()) query else terms.replace(query) { match ->
        val token = match.value
        val id = targets[token]
        when {
            id == null -> token
            token.startsWith("in:", true) -> "in:$id"
            (local || filters.bookmarked) && token.startsWith("from:", true) -> "from:$id"
            else -> token
        }
    }
}

internal fun Map<String, String>.usedIn(query: String): Map<String, String> {
    if (isEmpty()) return this
    val tokens = terms.findAll(query).mapTo(hashSetOf()) { it.value }
    return filterKeys { it in tokens }
}

private fun List<RecentSearch>.unique() = distinctBy { Triple(it.query, it.local, it.filters) }.take(HISTORY_SIZE)

private fun encodeHistory(items: List<RecentSearch>) = JSONArray().apply {
    for (item in items) put(JSONObject().put("query", item.query).put("local", item.local)
        .put("bookmarked", item.filters.bookmarked).put("type", item.filters.type.name)
        .put("scope", item.filters.scope.name)
        .put("targets", JSONObject(item.targets)))
}.toString()

private fun decodeHistory(json: String, limit: Int = HISTORY_SIZE): List<RecentSearch> {
    val rows = JSONArray(json)
    return buildList {
        for (index in 0 until minOf(rows.length(), limit)) {
            val row = rows.optJSONObject(index) ?: continue
            val query = (row.opt("query") as? String)?.takeIf { it.isNotBlank() } ?: continue
            val local = row.opt("local") as? Boolean ?: continue
            val ids = row.optJSONObject("targets") ?: continue
            val targets = ids.keys().asSequence().associateWith { ids.optString(it) }
            val type = SearchFileType.entries.find { it.name == row.optString("type", "Messages") } ?: continue
            val scope = SearchScope.entries.find { it.name == row.optString("scope", "All") } ?: continue
            val filters = SearchFilters(row.optBoolean("bookmarked"), type, scope)
            if (targets.values.all(threadIdPattern::matches)) add(RecentSearch(query, local, targets.usedIn(query), filters))
        }
    }
}

internal class SearchHistory(
    private val scope: CoroutineScope,
    private val cache: FeatureCache?,
    private val io: CoroutineDispatcher,
) {
    private val items = MutableStateFlow(emptyList<RecentSearch>())
    val recent = items.asStateFlow()
    private val lock = Mutex()
    private var generation = 0
    private var key = ""

    fun select(self: String) {
        generation++
        items.value = emptyList()
        key = "search-history:$self"
        if (self.isNotBlank()) serialized { disk, id, version ->
            val saved = withContext(io) { disk.read(id)?.let { decodeHistory(it) }.orEmpty() }
            if (generation == version) items.value = (items.value + saved).unique()
        }
    }

    fun record(entry: RecentSearch) {
        items.value = (listOf(entry) + items.value).unique()
        serialized { disk, id, _ ->
            val snapshot = items.value
            withContext(io) { disk.write(id, encodeHistory(snapshot)) }
        }
    }

    fun clear() {
        generation++
        items.value = emptyList()
        serialized(always = true) { disk, id, _ -> withContext(io) { disk.remove(id) } }
    }

    // Serialize restore/write/remove in caller order. A slow restore must not resurrect a
    // cleared list. Local storage failures leave the in-memory history usable.
    private fun serialized(always: Boolean = false, action: suspend (FeatureCache, String, Int) -> Unit) {
        val disk = cache ?: return
        val owner = key
        val version = generation
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                lock.withLock { if (always || generation == version) action(disk, owner, version) }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
        }
    }
}

// Pins survive clearing recents. Serialize reads and writes across rapid account switches.
internal class SavedSearches(
    private val scope: CoroutineScope,
    private val cache: FeatureCache?,
    private val io: CoroutineDispatcher,
) {
    data class State(val entries: List<RecentSearch> = emptyList(), val ready: Boolean = false, val failed: Boolean = false)
    private val changes = MutableStateFlow(State())
    val state = changes.asStateFlow()
    private val lock = Mutex()
    private var key = ""
    private var generation = 0L

    fun select(self: String) {
        val version = ++generation
        key = "saved-searches:$self"
        changes.value = State()
        if (self.isBlank()) return
        val id = key
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            lock.withLock {
                try {
                    val rows = withContext(io) {
                        cache?.read(id)?.let { decodeHistory(it, MAX_SAVED_SEARCHES) }.orEmpty()
                    }
                    if (version == generation) changes.value = State(rows.distinct(), ready = true)
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (version == generation) changes.value = State(failed = true)
                }
            }
        }
    }

    fun toggle(entry: RecentSearch) {
        val old = changes.value
        if (!old.ready || entry.query.isBlank()) return
        val next = when {
            entry in old.entries -> old.entries - entry
            old.entries.size >= MAX_SAVED_SEARCHES -> return
            else -> listOf(entry) + old.entries
        }
        val id = key
        val version = generation
        changes.value = State(next)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            lock.withLock {
                try {
                    withContext(io) {
                        if (next.isEmpty()) cache?.remove(id) else {
                            val payload = encodeHistory(next)
                            // Room drops oversized rows. Reject before touching the previous list.
                            require(payload.toByteArray().size <= 4 * 1024 * 1024)
                            cache?.write(id, payload)
                        }
                    }
                    if (version == generation) changes.value = State(next, ready = true)
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (version == generation) changes.value = old.copy(failed = true)
                }
            }
        }
    }
}
