package dev.mmalt

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

internal class ChannelInfoReader(
    private val scope: CoroutineScope,
    private val http: ChatHttp,
    private val cache: FeatureCache,
    private val expired: () -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val showMembers: Boolean = false,
) {
    private val changes = MutableStateFlow(ChannelInfo())
    val state = changes.asStateFlow()
    private var request: Job? = null
    private val storage = Mutex()
    private var queued = false
    private var restored = false
    private var directoryHasBanner = false
    private var countRequest: Job? = null
    private val counts = linkedMapOf<String, Pair<Long, Int>>()
    private var countEnabled = false

    fun open(channelId: String, directory: Directory) {
        close()
        if (!threadIdPattern.matches(channelId)) return
        val channel = directory.channels.firstOrNull { it.id == channelId } ?: return
        countEnabled = showMembers && (channel.kind == ChannelKind.Public || channel.kind == ChannelKind.Private)
        directoryHasBanner = channelId in directory.banners
        changes.value = ChannelInfo(channelId, banner = directory.banners[channelId],
            memberCount = counts[channelId]?.second.takeIf { countEnabled })
        refresh()
    }

    fun directory(directory: Directory) {
        if (counts.isNotEmpty()) counts.keys.retainAll(directory.channels.mapTo(hashSetOf()) { it.id })
        val id = state.value.channelId ?: return
        if (directory.channels.none { it.id == id }) return close()
        directoryHasBanner = id in directory.banners
        if (directoryHasBanner) update(state.value.copy(banner = directory.banners[id]))
    }

    fun pause() {
        countRequest?.cancel()
        request?.cancel()
        request = null
        queued = false
    }

    fun close() {
        pause()
        restored = false
        changes.value = ChannelInfo()
    }

    fun refresh(channelId: String? = null) {
        val id = state.value.channelId ?: return
        if (channelId != null && channelId != id) return
        if (countEnabled && countRequest?.isActive != true &&
            (counts[id]?.first ?: Long.MIN_VALUE) <= System.nanoTime()) {
            countRequest = scope.launch {
                // A fast switch should not compete with loading the conversation.
                delay(900)
                val count = try {
                    withContext(io) {
                        val row = JSONObject(http.request("/channels/$id/stats", null))
                        row.optInt("member_count").takeIf { it > 0 && row.optString("channel_id") == id }
                    }
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (error is ChatHttpException && error.status == 401) denied(id, error)
                    null
                }
                if (count != null && state.value.channelId == id) {
                    counts[id] = System.nanoTime() + 300_000_000_000L to count
                    if (counts.size > 64) counts.remove(counts.keys.first())
                    changes.value = state.value.copy(memberCount = count)
                }
            }
        }
        if (request?.isActive == true) {
            queued = true
            return
        }
        request = scope.launch {
            if (!restored) restore(id)
            do {
                // Let timeline requests get the first network slots. Quick switches only read Room.
                delay(250)
                queued = false
                coroutineScope {
                    launch { loadBookmarks(id) }
                    if (!directoryHasBanner) launch { loadBanner(id) }
                }
            } while (queued)
        }
    }

    private suspend fun restore(id: String) {
        val saved = try {
            storage.withLock {
                withContext(io) { cache.read(key(id))?.let { parseCachedChannelInfo(id, it) } }
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
        restored = true
        val merged = state.value.copy(
            bookmarks = saved?.bookmarks.orEmpty(),
            banner = if (directoryHasBanner) state.value.banner else saved?.banner,
        )
        changes.value = merged
        if (merged.banner != saved?.banner) persist(merged)
    }

    private suspend fun loadBookmarks(id: String) {
        val bookmarks = try {
            withContext(io) {
                JSONArray(http.request("/channels/$id/bookmarks?bookmarks_since=0", null)).channelBookmarks(id)
            }
        } catch (error: ChatHttpException) {
            currentCoroutineContext().ensureActive()
            if (error.status == 404 || error.status == 501) emptyList() else return denied(id, error)
        } catch (_: IOException) {
            return
        } catch (_: JSONException) {
            return
        }
        update(state.value.copy(bookmarks = bookmarks))
    }

    private suspend fun loadBanner(id: String) {
        val banner = try {
            withContext(io) {
                val row = JSONObject(http.request("/channels/$id", null))
                if (row.getString("id") != id) throw JSONException("Unexpected channel")
                if (row.optLong("delete_at") != 0L) throw ChatHttpException(404)
                row.channelBanner()
            }
        } catch (error: ChatHttpException) {
            currentCoroutineContext().ensureActive()
            return denied(id, error)
        } catch (_: IOException) {
            return
        } catch (_: JSONException) {
            return
        }
        // A newer directory response may have arrived while this request was pending.
        if (!directoryHasBanner) update(state.value.copy(banner = banner))
    }

    private fun denied(id: String, error: ChatHttpException) {
        when (error.status) {
            401 -> { close(); expired() }
            403, 404 -> {
                counts.remove(id)
                close()
                persist(ChannelInfo(id))
            }
        }
    }

    private fun update(value: ChannelInfo) {
        if (state.value == value) return
        changes.value = value
        if (restored) persist(value)
    }

    private fun persist(value: ChannelInfo) {
        val id = value.channelId ?: return
        // Keep completed reads across navigation, and serialize writes from the two endpoints.
        scope.launch {
            try {
                storage.withLock {
                    withContext(io) {
                        if (value.banner == null && value.bookmarks.isEmpty()) cache.remove(key(id))
                        else cache.write(key(id), value.serialize())
                    }
                }
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
        }
    }

    private fun key(channelId: String) = "thread:$channelId:info"
}
