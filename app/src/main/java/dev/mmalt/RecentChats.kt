package dev.mmalt

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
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

internal val LocalRecentChats = staticCompositionLocalOf<RecentChats?> { null }
internal data class Visit(val channel: String, val anchor: LinkAnchor? = null)

// Account-scoped history contains IDs and scroll offsets only. Server read positions
// are separate: viewing an old post shouldn't rewind a badge or acknowledge anything.
internal class RecentChats(
    private val scope: CoroutineScope,
    private val disk: FeatureCache?,
    private val io: CoroutineDispatcher,
) {
    private val lock = Mutex()
    private val items = MutableStateFlow(emptyList<Visit>())
    val visits = items.asStateFlow()
    private var owner = ""
    private var joined = emptySet<String>()
    private var revision = 0
    private var initialRead: Job? = null
    private val movedWhileLoading = mutableSetOf<String>()

    suspend fun awaitInitialRead() { initialRead?.join() }

    fun update(directory: Directory) {
        joined = directory.channels.mapTo(hashSetOf()) { it.id }
        if (directory.selfId == owner) {
            val keep = items.value.filter { it.channel in joined }
            if (keep.size != items.value.size) save(keep)
            return
        }
        revision++
        movedWhileLoading.clear()
        owner = directory.selfId
        items.value = emptyList()
        if (owner.isBlank()) return
        initialRead = serialized { cache, key, epoch ->
            val stored = withContext(io) { decode(cache.read(key) ?: "[]") }
            if (revision == epoch) {
                val opened = items.value.map { row ->
                    if (row.channel in movedWhileLoading) row
                    else stored.firstOrNull { it.channel == row.channel } ?: row
                }
                items.value = (opened + stored.filter { it.channel in joined })
                    .distinctBy { it.channel }.take(LIMIT)
            }
        }
    }

    fun opened(channel: String) {
        if (owner.isBlank() || channel !in joined) return
        val last = items.value.firstOrNull { it.channel == channel } ?: Visit(channel)
        save((listOf(last) + items.value.filterNot { it.channel == channel }).take(LIMIT))
    }

    fun anchor(id: String) = items.value.firstOrNull { it.channel == id }?.anchor

    fun rememberPlace(id: String, anchor: LinkAnchor) {
        if (anchor.source != id || anchor.key == null || id !in joined) return
        if (initialRead?.isActive == true) movedWhileLoading.add(id)
        val saved = anchor.takeUnless { it.index == 0 && it.pixels == 0 }
        save(items.value.map { if (it.channel == id) it.copy(anchor = saved) else it })
    }

    fun clear() {
        revision++
        items.value = emptyList()
        serialized { cache, key, _ -> withContext(io) { cache.remove(key) } }
    }

    private fun save(next: List<Visit>) {
        if (next == items.value) return
        items.value = next
        serialized { cache, key, _ ->
            val snapshot = items.value
            withContext(io) { cache.write(key, encode(snapshot)) }
        }
    }

    private fun serialized(block: suspend (FeatureCache, String, Int) -> Unit): Job? {
        val cache = disk ?: return null
        val key = "recent-chats:$owner"
        val epoch = revision
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                lock.withLock { if (revision == epoch) block(cache, key, epoch) }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
        }
    }

    private companion object {
        const val LIMIT = 16

        fun encode(rows: List<Visit>) = JSONArray().apply {
            for (row in rows) put(JSONObject().put("channel", row.channel).apply {
                row.anchor?.let { put("post", it.key).put("index", it.index).put("offset", it.pixels) }
            })
        }.toString()

        fun decode(json: String): List<Visit> = buildList {
            val data = JSONArray(json)
            for (i in 0 until minOf(data.length(), LIMIT)) {
                val row = data.optJSONObject(i) ?: continue
                val id = row.optString("channel").takeIf(threadIdPattern::matches) ?: continue
                val key = row.optString("post").takeIf(threadIdPattern::matches)
                val anchor = key?.let { LinkAnchor(id, it, row.optInt("index").coerceAtLeast(0),
                    row.optInt("offset").coerceIn(0, 32_768)) }
                add(Visit(id, anchor))
            }
        }
    }
}
