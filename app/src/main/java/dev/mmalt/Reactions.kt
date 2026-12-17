package dev.mmalt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

private val reactionName = Regex("[a-zA-Z0-9_+-]{1,128}")
private val reactionId = Regex("[a-zA-Z0-9]{26}")

internal fun validReactionKey(key: String) =
    reactionName.matches(key.substringBefore(':')) && reactionId.matches(key.substringAfter(':', ""))

internal fun JSONArray.reactionKeys(postId: String): List<String> = buildSet {
    for (i in 0 until length()) {
        val row = optJSONObject(i) ?: continue
        if (row.optString("post_id", postId) != postId || row.optLong("delete_at") != 0L) continue
        val name = row.optString("emoji_name")
        val user = row.optString("user_id")
        if (reactionName.matches(name) && reactionId.matches(user)) add("$name:$user")
    }
}.toList()

internal fun List<String>.changedReaction(key: String, add: Boolean): List<String> = when {
    !add -> this - key
    key in this -> this
    else -> this + key
}

internal class MattermostReactions(
    private val token: String,
    private val execute: suspend (Request) -> String,
) {
    suspend fun change(post: String, user: String, name: String, add: Boolean) {
        require(reactionId.matches(post) && reactionId.matches(user) && reactionName.matches(name))
        val request = Request.Builder()
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
        if (add) {
            val body = JSONObject().put("user_id", user).put("post_id", post).put("emoji_name", name)
            request.url("$SERVER/api/v4/reactions").post(body.toString().toRequestBody("application/json".toMediaType()))
        } else {
            request.url("$SERVER/api/v4/users/$user/posts/$post/reactions/$name").delete()
        }
        val result = JSONObject(execute(request.build()))
        val confirmed = if (add) result.optString("user_id") == user && result.optString("post_id") == post &&
            result.optString("emoji_name") == name else result.optString("status") == "OK"
        if (!confirmed) throw IOException("Reaction not confirmed")
    }
}

internal data class ReactionWrite(
    val add: Boolean, val pending: Boolean = true, val failed: Boolean = false, val restore: Boolean? = null,
)

// Usage is local to this login. Only confirmed additions count, never removals or failed taps.
internal class FrequentReactions(
    private val scope: CoroutineScope,
    private val cache: FeatureCache?,
    private val io: CoroutineDispatcher,
) {
    private val defaults = quickEmoji.map { it.name }
    private val ranked = MutableStateFlow(defaults)
    val names = ranked.asStateFlow()
    private val counts = linkedMapOf<String, Long>()
    private val writes = Mutex()
    private val key = "reactions:frequent"
    private val restored = scope.launch {
        if (cache == null) return@launch
        try {
            val data = withContext(io) { cache.read(key) } ?: return@launch
            val rows = JSONArray(data)
            for (i in 0 until minOf(rows.length(), 128)) {
                val pair = rows.optJSONArray(i) ?: continue
                val name = pair.optString(0)
                val count = pair.optLong(1)
                if (reactionName.matches(name) && count > 0) counts[name] = count
            }
            rank()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
        }
    }

    private fun rank() {
        // Most recent first on equal counts. Fill unused places with the starter set.
        val sorted = counts.keys.toList().asReversed().sortedByDescending { counts[it] }
        ranked.value = (sorted + defaults).distinct().take(6)
    }

    fun record(name: String) {
        scope.launch {
            restored.join()
            writes.withLock {
                counts[name] = (counts.remove(name) ?: 0L) + 1
                if (counts.size > 128) counts.remove(counts.minBy { it.value }.key)
                rank()
                if (cache == null) return@withLock
                try {
                    val data = JSONArray()
                    counts.forEach { (emoji, count) -> data.put(JSONArray().put(emoji).put(count)) }
                    withContext(io) { cache.write(key, data.toString()) }
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                }
            }
        }
    }
}

internal fun ChatPost.withReactions(writes: Map<String, ReactionWrite>): List<String> {
    var keys = reactions
    for ((key, write) in writes) {
        val target = if (write.failed) write.restore else write.add
        if (target != null) keys = keys.changedReaction(key, target)
    }
    return keys
}

// One reader per login. Updates are local until the channel or thread refresh includes them.
internal class ReactionReader(
    private val scope: CoroutineScope,
    private val api: MattermostReactions,
    private val expired: () -> Unit,
    private val cache: RoomChatCache? = null,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val changes = MutableStateFlow<Map<String, Map<String, ReactionWrite>>>(emptyMap())
    val state = changes.asStateFlow()
    val frequent = FrequentReactions(scope, cache, io)

    private fun publish(id: String, writes: Map<String, ReactionWrite>) {
        changes.value = if (writes.isEmpty()) changes.value - id else changes.value + (id to writes)
    }

    fun reconcile(post: ChatPost) {
        val writes = changes.value[post.id] ?: return
        val keep = writes.filter { (key, write) -> write.pending || write.failed || (key in post.reactions) != write.add }
        if (keep.size != writes.size) publish(post.id, keep)
    }

    fun dismissFailure(post: ChatPost) {
        val writes = changes.value[post.id] ?: return
        publish(post.id, buildMap {
            for ((key, write) in writes) {
                if (!write.failed) put(key, write)
                else if (write.restore != null) put(key, ReactionWrite(write.restore, pending = false))
            }
        })
    }

    fun toggle(post: ChatPost, self: String, name: String) {
        if (post.deleted || post.system || !reactionId.matches(post.id) || !reactionId.matches(self) ||
            !reactionName.matches(name)) return
        val key = "$name:$self"
        dismissFailure(post)
        val writes = changes.value[post.id].orEmpty()
        if (writes[key]?.pending == true) return
        val previous = writes[key]
        val add = key !in post.withReactions(writes)
        publish(post.id, writes + (key to ReactionWrite(add)))
        scope.launch {
            val result = try {
                withContext(io) { api.change(post.id, self, name, add) }
                ReactionWrite(add, pending = false)
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (error is CancellationException) throw error
                if (error is ChatHttpException && error.status == 401) expired()
                ReactionWrite(add, pending = false, failed = true, restore = previous?.add)
            }
            publish(post.id, changes.value[post.id].orEmpty() + (key to result))
            if (!result.failed && add) frequent.record(name)
            if (result.failed || cache == null) return@launch
            try {
                withContext(io) { cache.saveReaction(post.channelId, post.id, key, add) }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                // A local cache failure must not repeat a server-approved write.
            }
        }
    }
}
