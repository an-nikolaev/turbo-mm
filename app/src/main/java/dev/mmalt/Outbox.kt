package dev.mmalt

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal enum class Delivery { Waiting, Sending, Rejected, Unconfirmed }

internal data class Outgoing(
    val id: String, val target: MessageTarget, val text: String, val files: List<Attachment>,
    val at: Long, val delivery: Delivery = Delivery.Waiting, val sequence: Long = at,
    val priority: MessagePriority? = null,
) {
    val key get() = "thread:${target.channelId}:outbox:$id"
    fun encode() = JSONObject().put("id", id).put("channel", target.channelId).put("root", target.rootId)
        .put("text", text).put("files", JSONArray(files.map { it.toJson() }))
        .put("priority", priority?.wire)
        .put("at", at).put("delivery", delivery.name).put("sequence", sequence).toString()

    companion object {
        fun decode(key: String, text: String): Outgoing? {
            val raw = JSONObject(text)
            val target = MessageTarget(raw.getString("channel"), raw.getString("root"))
            val files = raw.getJSONArray("files")
            val state = Delivery.entries.firstOrNull { it.name == raw.optString("delivery") } ?: return null
            val at = raw.getLong("at")
            val priority = if (raw.isNull("priority")) null else {
                if (target.rootId.isNotEmpty() || raw.getString("text").isSlashCommand()) return null
                MessagePriority.parse(raw.optString("priority")) ?: return null
            }
            val item = Outgoing(raw.getString("id"), target, raw.getString("text"), files.attachments(),
                at, if (state == Delivery.Sending) Delivery.Unconfirmed else state, raw.optLong("sequence", at), priority)
            return item.takeIf { it.key == key && it.files.size == files.length() &&
                threadIdPattern.matches(target.channelId) && (target.rootId.isEmpty() || threadIdPattern.matches(target.rootId)) &&
                (it.text.isNotBlank() || it.files.isNotEmpty()) && it.id.isNotBlank() }
        }
    }
}

internal interface OutboxStore {
    suspend fun queued(): List<Outgoing>
    suspend fun storeOutgoing(item: Outgoing, moveDraft: Boolean)
    suspend fun discard(item: Outgoing)
    suspend fun delivered(item: Outgoing, postId: String, owner: String) = discard(item)
}

// Only an explicit Send enters the queue. A persisted Sending may already have reached the server.
// Automatic retry is restricted to failures establishing a connection, before any body was sent.
internal class Outbox(
    private val scope: CoroutineScope, private val store: OutboxStore, private val sender: MessageSender,
    private val expired: () -> Unit, private val io: CoroutineDispatcher, private val sent: suspend (SentMessage) -> Unit,
) {
    private val changes = MutableStateFlow<List<Outgoing>>(emptyList())
    val items = changes.asStateFlow()
    private val lock = Mutex()
    private val recovery = Mutex()
    private var restored = false
    private var channels = emptySet<String>()
    private var active = false
    private var reconnect: Job? = null
    private var failures = 0
    private var worker: Job? = null
    private var inFlight: Job? = null
    private var current: Outgoing? = null
    private var self = ""
    private var checking: Job? = null
    private var checkAgain = false
    private val checkedAt = mutableMapOf<String, Long>()

    fun directory(ids: Set<String>, online: Boolean, selfId: String = self) {
        self = selfId
        channels = ids
        changes.value = items.value.filter { it.target.channelId in ids }
        if (current?.target?.channelId !in ids) inFlight?.cancel()
        if (online) {
            resetBackoff()
            active = true
            checkUploads()
        }
        start()
    }

    fun pause() {
        active = false
        resetBackoff()
        checking?.cancel()
    }

    private fun resetBackoff() {
        reconnect?.cancel()
        reconnect = null
        failures = 0
    }

    // Only for failures opening a connection. A live socket may otherwise leave the
    // queue waiting for the next directory reconciliation for several minutes.
    private fun waitForConnection() {
        if (!active) return
        active = false
        val wait = when (++failures) {
            1 -> 2_000L
            2 -> 6_000L
            3 -> 15_000L
            else -> return // Wait for a successful directory refresh.
        }
        reconnect = scope.launch {
            delay(wait)
            reconnect = null
            active = true
            if (items.value.any { it.delivery == Delivery.Waiting }) start()
        }
    }

    // A WS event and the HTTP response can arrive in either order. Remove from Room
    // before waking the next message and emit at most one sent event for this item.
    private suspend fun finish(item: Outgoing, postId: String) {
        lock.withLock {
            val latest = items.value.firstOrNull { it.id == item.id } ?: return
            if (latest != item.copy(delivery = latest.delivery)) return
            withContext(NonCancellable) {
                withContext(io) {
                    if (latest.files.size < 2) store.discard(latest)
                    else try {
                        store.delivered(latest, postId, self)
                    } catch (_: Exception) {
                        // A local order hint must never cause a confirmed post to be sent twice.
                        store.discard(latest)
                    }
                }
                changes.value = items.value - latest
                checkedAt.remove(item.id)
                if (current == latest) inFlight?.cancel()
            }
        }
        if (item.target.channelId in channels) sent(SentMessage(item.target, postId))
        start()
    }

    // Explicit retries of legacy drafts bypass the durable queue.
    suspend fun rememberRetry(target: MessageTarget, postId: String, ids: List<String>) {
        if (ids.size < 2 || store !is SentAlbumStore) return
        try {
            store.setSentAlbum(postId, SentAlbum(target.channelId, self, ids))
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
        }
    }

    fun confirm(receipt: DeliveryReceipt) {
        if (receipt.author != self || restored && items.value.isEmpty()) return
        scope.launch {
            try {
                val item = lock.withLock {
                    restore()
                    items.value.firstOrNull {
                        (it.delivery == Delivery.Sending || it.delivery == Delivery.Unconfirmed ||
                            receipt.pending == it.id) && receipt.matches(it, self)
                    }
                } ?: return@launch
                finish(item, receipt.postId)
            } catch (_: Exception) { currentCoroutineContext().ensureActive() }
        }
    }

    private suspend fun reconcile(item: Outgoing) = recovery.withLock {
        if (item !in items.value || item.files.isEmpty() || !threadIdPattern.matches(self)) return@withLock
        val receipt = try {
            withTimeoutOrNull(6_000) { withContext(io) { sender.lookup(item) } }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is ChatHttpException && e.status == 401) { expired(); throw e }
            null
        }
        if (receipt != null && receipt.matches(item, self)) finish(item, receipt.postId)
    }

    private fun checkUploads() {
        if (!active || !threadIdPattern.matches(self)) return
        if (checking?.isActive == true) {
            checkAgain = true
            return
        }
        checking = scope.launch {
            try {
                lock.withLock { restore() }
                do {
                    checkAgain = false
                    val candidates = items.value.filter { it.delivery == Delivery.Unconfirmed && it.files.isNotEmpty() }
                    checkedAt.keys.retainAll(candidates.mapTo(hashSetOf()) { it.id })
                    for (item in candidates) {
                        if (item !in items.value || !active) continue
                        val now = System.nanoTime()
                        val previous = checkedAt[item.id]
                        if (previous != null && now - previous < 60_000_000_000L) continue
                        reconcile(item)
                        if (item in items.value) checkedAt[item.id] = now
                    }
                } while (active && checkAgain)
            } catch (_: Exception) { currentCoroutineContext().ensureActive() }
        }
    }

    // Web draft comparison may start before the background worker has loaded Room.
    suspend fun pendingTargets() = lock.withLock {
        restore()
        items.value.mapTo(hashSetOf()) { it.target }
    }

    private suspend fun restore() {
        if (restored) return
        val saved = withContext(io) { store.queued() }
        changes.value = saved.filter { it.target.channelId in channels }.sortedBy { it.sequence }
        restored = true
    }

    private fun publish(item: Outgoing) {
        if (item.target.channelId !in channels) return
        val rows = items.value
        changes.value = if (rows.any { it.id == item.id }) rows.map { if (it.id == item.id) item else it } else rows + item
    }

    private suspend fun save(item: Outgoing, move: Boolean = false) {
        withContext(io) { store.storeOutgoing(item, move) }
        publish(item)
    }

    suspend fun enqueue(item: Outgoing) {
        lock.withLock {
            restore()
            check(item.target.channelId in channels)
            // The clock can go backwards, and Room rewrites the row on every state transition.
            // Keep the display time independent of the durable FIFO order.
            val last = items.value.lastOrNull()?.sequence
            val ordered = if (last != null && item.sequence <= last) item.copy(sequence = last + 1) else item
            save(ordered, move = true)
        }
        start()
    }

    fun change(item: Outgoing, retry: Boolean) {
        if (item.delivery == Delivery.Sending) return
        scope.launch {
            try {
                if (retry && item.delivery == Delivery.Unconfirmed && item in items.value) {
                    reconcile(item)
                }
                lock.withLock {
                    if (item !in items.value) return@launch
                    if (retry) save(item.copy(delivery = Delivery.Waiting)) else {
                        withContext(io) { store.discard(item) }
                        changes.value = items.value - item
                    }
                }
                start()
            } catch (e: Exception) { currentCoroutineContext().ensureActive() }
        }
    }

    private fun start() {
        if (worker?.isActive == true || channels.isEmpty()) return
        worker = scope.launch {
            try {
                lock.withLock { restore() }
                while (active) {
                    val next = lock.withLock {
                        if (!active) return@launch
                        // A missing receipt for uploaded media must not hold later sends hostage.
                        // Preserve the ambiguous item for read-only reconciliation or an explicit decision.
                        val first = items.value.asSequence()
                            .filterNot { it.delivery == Delivery.Unconfirmed && it.files.isNotEmpty() }
                            .distinctBy { it.target }.firstOrNull { it.delivery == Delivery.Waiting }
                            ?: return@launch
                        // Stop offering Discard as soon as we take the item, before suspending on Room.
                        val sending = first.copy(delivery = Delivery.Sending)
                        publish(sending)
                        try {
                            withContext(io) { store.storeOutgoing(sending, false) }
                        } catch (e: Exception) {
                            if (sending in items.value) publish(first)
                            throw e
                        }
                        if (!active && sending in items.value) save(first)
                        sending
                    }
                    if (next !in items.value) continue
                    current = next
                    val attempt = async(io) {
                        try {
                            Result.success(sender.send(next.target, next.text, next.id, next.files.map { it.id }, next.priority))
                        } catch (e: Exception) {
                            currentCoroutineContext().ensureActive()
                            Result.failure(e)
                        }
                    }
                    inFlight = attempt
                    val result = try { attempt.await() } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        continue
                    } finally { inFlight = null; current = null }
                    if (next !in items.value) continue
                    val error = result.exceptionOrNull()
                    if (error == null) {
                        resetBackoff()
                        finish(next, result.getOrThrow())
                    } else {
                        val status = (error as? ChatHttpException)?.status
                        if (status == 401) { expired(); return@launch }
                        val state = when {
                            error is UnknownHostException || error is ConnectException || error is NoRouteToHostException ->
                                Delivery.Waiting
                            status in listOf(400, 403, 404, 413, 422, 429) -> Delivery.Rejected
                            else -> Delivery.Unconfirmed
                        }
                        // A directory refresh while we persist the failure may already restore connectivity.
                        if (state == Delivery.Waiting) waitForConnection() else resetBackoff()
                        lock.withLock { if (next in items.value) save(next.copy(delivery = state)) }
                        if (state == Delivery.Unconfirmed && next.files.isNotEmpty()) checkUploads()
                    }
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                changes.value = items.value.map {
                    if (it.delivery == Delivery.Sending) it.copy(delivery = Delivery.Unconfirmed) else it
                }
            }
        }
    }
}
