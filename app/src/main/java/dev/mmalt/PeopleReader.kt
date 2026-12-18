package dev.mmalt

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface PeopleDialog {
    data class Search(val initial: Person? = null) : PeopleDialog
    data class Profile(val user: String, val name: String) : PeopleDialog
}

internal class PresenceSlot {
    var presence by mutableStateOf<Presence?>(null)
    var typingInDirect by mutableStateOf(false)
    var observers = 0
    var revision = 0L
    var refreshed: Long? = null
    var retryAt: Long? = null
    var custom by mutableStateOf<UserStatus?>(null)
    private var botFlag by mutableStateOf<Boolean?>(null)
    var bot: Boolean
        get() = botFlag == true
        set(value) { botFlag = value }
    var customObservers = 0
    var customRevision = 0L
    var refreshProfileAt = Long.MIN_VALUE
    var retryProfileAt = Long.MIN_VALUE

    // user_updated supplies a status but can leave the author's bot flag unknown.
    fun needsProfile(time: Long) = customObservers > 0 && time >= retryProfileAt &&
        (botFlag == null || time >= refreshProfileAt)

    fun setStatus(status: UserStatus?, time: Long) {
        customRevision++
        custom = status
        refreshProfileAt = time + 300_000
    }
}

// All mutable state belongs to a single session on Main. A status event only recomposes its own avatars.
internal class PeopleReader(
    private val scope: CoroutineScope,
    api: AccountApi,
    private val sender: TypingSender,
    private val expire: () -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val remote = PeopleApi(api)
    var directory by mutableStateOf(Directory())
        private set
    var workspace by mutableStateOf<String?>(null)
        private set
    var dialog by mutableStateOf<PeopleDialog?>(null)
    var savingProfile by mutableStateOf(false)
        private set
    private val known = linkedMapOf<String, Person>()
    @Volatile private var handles = emptyMap<String, String>()
    private val slots = linkedMapOf<String, PresenceSlot>()
    private val changed = Channel<Unit>(Channel.CONFLATED)
    private val profilesChanged = Channel<Unit>(Channel.CONFLATED)
    private val typingJobs = mutableMapOf<String, Job>()
    private val directTyping = mutableMapOf<String, Job>()
    private var directPeers = emptyMap<String, String>()
    private var target: MessageTarget? = null
    var typists by mutableStateOf(emptyList<String>())
        private set

    fun update(directory: Directory, workspace: String?) {
        if (this.directory.selfId != directory.selfId) {
            clearTyping()
            known.clear()
            handles = emptyMap()
            dialog = null
            watch(null)
        }
        if (this.directory.channels !== directory.channels) {
            directPeers = directory.channels.asSequence().filter { it.kind == ChannelKind.Direct }
                .mapNotNull { channel -> channel.peerId?.let { channel.id to it } }.toMap()
            directTyping.keys.filterNot { it in directPeers.values }.forEach(::stopDirectTyping)
        }
        this.directory = directory
        this.workspace = workspace
    }

    fun team(channel: ChatChannel) = channel.teamId.takeIf { it.isNotBlank() } ?: workspace
    fun profile(id: String, name: String) {
        if (threadIdPattern.matches(id)) dialog = PeopleDialog.Profile(id, name)
    }

    private suspend fun <T> request(fetch: suspend PeopleApi.() -> T): T? = try {
        withContext(io) { remote.fetch() }
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        if (failure is ChatHttpException && failure.status == 401) expire()
        null
    }

    private fun remember(users: List<Person>) {
        for (person in users) {
            slots[person.id]?.bot = person.bot
            known.remove(person.id)
            known[person.id] = person
            if (known.size > 250) known.remove(known.keys.first())
        }
        handles = known.values.associate { it.username.lowercase() to it.id }
    }

    fun usernames(): Map<String, String> = handles
    fun name(id: String) = directory.names[id] ?: known[id]?.name
    fun cached(id: String) = known[id]

    suspend fun settings(id: String): ProfileSettings? {
        if (id != directory.selfId) return null
        return request { profileSettings(id) }?.takeIf { id == directory.selfId }
    }

    fun saveProfile(id: String, edit: ProfileChange, complete: (ProfileWrite) -> Unit) {
        if (savingProfile || id != directory.selfId || !threadIdPattern.matches(id)) return
        val slot = slot(id)
        val presenceRevision = slot.revision
        val customRevision = slot.customRevision
        savingProfile = true
        scope.launch {
            val result = try {
                val saved = withContext(io) {
                    when (edit) {
                        is ProfileChange.Fields -> remote.patchProfile(id, edit)
                        is ProfileChange.Custom -> { remote.customStatus(edit); null }
                        is ProfileChange.Availability -> { remote.availability(id, edit.value); null }
                    }
                }
                if (id != directory.selfId) return@launch
                when (edit) {
                    is ProfileChange.Fields -> remember(listOf(checkNotNull(saved).copy(customStatus = slot.custom)))
                    is ProfileChange.Custom -> if (slot.customRevision == customRevision)
                        onEvent(PeopleEvent.Profile(id, edit.value))
                    is ProfileChange.Availability -> if (slot.revision == presenceRevision)
                        onEvent(PeopleEvent.Status(id, edit.value))
                }
                ProfileWrite.Saved
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (id != directory.selfId) return@launch
                when {
                    error is ChatHttpException && error.status == 401 -> return@launch expire()
                    error is ChatHttpException && error.status == 403 -> ProfileWrite.Denied
                    error is ProfileConflict -> ProfileWrite.Conflict
                    else -> ProfileWrite.Failed
                }
            } finally {
                savingProfile = false
            }
            complete(result)
        }
    }

    fun recent(query: String, mentions: Boolean = false): List<Person> {
        val hits = known.values.filter { it.matches(query) }.asReversed()
        if (mentions) return hits.filter { it.suggestedFor(query) }.take(12)
        val chats = directory.channels.asSequence().mapNotNull { it.peerId }.mapNotNull { id ->
            known[id] ?: directory.names[id]?.let { Person(id, it) }
        }.filter { it.matches(query) }.take(20).toList()
        return (chats + hits).filter { it.id != directory.selfId }.distinctBy { it.id }.take(25)
    }

    suspend fun search(query: String, channel: ChatChannel? = null): List<Person>? {
        val team = channel?.let(::team)
        return request {
            if (channel == null) this.search(query) else mentions(query, channel, team)
        }?.also(::remember)
    }

    suspend fun load(id: String): Person? {
        val slot = slot(id)
        val revision = slot.customRevision
        val profile = request { profile(id) } ?: return null
        if (slot.customRevision == revision) slot.setStatus(profile.customStatus, now())
        return profile.copy(customStatus = slot.custom).also { remember(listOf(it)) }
    }

    suspend fun preload(ids: List<String>): Boolean {
        val missing = ids.filter { it !in known && threadIdPattern.matches(it) }.take(25).toSet()
        if (missing.isEmpty()) return true
        val owner = directory.selfId
        val users = request { profiles(missing) } ?: return false
        currentCoroutineContext().ensureActive()
        if (directory.selfId != owner) return false
        remember(users)
        return true
    }

    suspend fun conversation(peers: List<String>): String? {
        val self = directory.selfId
        if (self.isBlank()) return null
        if (peers.size == 1) {
            val peer = peers.first()
            val existing = directory.channels.firstOrNull {
                it.kind == ChannelKind.Direct && (it.peerId == peer || peer == self && it.generatedTitle == GeneratedTitle.Self)
            }
            if (existing != null) return existing.id
        }
        return request { conversation(self, peers) }
    }

    fun slot(id: String) = slots.getOrPut(id) {
        PresenceSlot().also { slot ->
            known[id]?.let {
                slot.custom = it.customStatus
                slot.bot = it.bot
            }
        }
    }
    fun observe(id: String, slot: PresenceSlot, custom: Boolean = false, presence: Boolean = true) {
        slots[id] = slot
        if (presence && ++slot.observers == 1) changed.trySend(Unit)
        if (custom && ++slot.customObservers == 1) profilesChanged.trySend(Unit)
    }

    fun release(slot: PresenceSlot, custom: Boolean = false, presence: Boolean = true) {
        if (presence) slot.observers--
        if (custom) slot.customObservers--
        if (slots.size > 256) {
            val iterator = slots.entries.iterator()
            while (slots.size > 192 && iterator.hasNext()) {
                val candidate = iterator.next().value
                if (candidate.observers == 0 && candidate.customObservers == 0) iterator.remove()
            }
        }
    }

    fun reconnected() {
        clearTyping()
        val time = now()
        // Don't duplicate the initial request on hello, or hammer REST on a flapping network.
        for (slot in slots.values) {
            slot.retryAt = null
            val at = slot.refreshed ?: continue
            if (time - at >= 10_000) {
                slot.revision++
                slot.refreshed = null
            }
        }
        changed.trySend(Unit)
    }

    // Wait for scrolling to settle and batch all visible IDs. Avoid a request per avatar or per post.
    suspend fun refreshWhileVisible() {
        while (currentCoroutineContext().isActive) {
            delay(220)
            changed.tryReceive()
            val time = now()
            val visible = slots.filterValues {
                it.observers > 0 && (it.retryAt?.let { retry -> time >= retry } != false) &&
                    (it.refreshed?.let { at -> time - at >= 30_000 } != false)
            }.entries.take(200).associate { it.key to it.value.revision }
            if (visible.isNotEmpty()) {
                val received = request { statuses(visible.keys) }
                for ((id, version) in visible) {
                    val slot = slots[id]?.takeIf { it.revision == version } ?: continue
                    // A WebSocket change received during this request takes priority.
                    if (received != null) {
                        slot.presence = received[id]
                        slot.refreshed = now()
                        slot.retryAt = null
                    } else {
                        slot.retryAt = now() + 60_000
                        if (slot.refreshed?.let { now() - it >= 90_000 } != false) slot.presence = null
                    }
                }
                delay(1_000)
            }
            val wait = slots.values.asSequence().filter { it.observers > 0 }.map {
                it.retryAt?.let { retry -> retry - now() } ?: it.refreshed?.let { at -> 30_000L - (now() - at) } ?: 10_000L
            }.minOrNull()
            if (wait == null) changed.receive()
            else withTimeoutOrNull(wait.coerceAtLeast(5_000)) { changed.receive() }
        }
    }

    // Presence responses don't include props.customStatus or is_bot. Only load
    // visible authors and DMs, never every participant avatar or the entire directory.
    suspend fun refreshProfiles() {
        while (currentCoroutineContext().isActive) {
            profilesChanged.tryReceive()
            delay(350)
            if (profilesChanged.tryReceive().isSuccess) continue
            val time = now()
            val visible = slots.filterValues { it.needsProfile(time) }
                .entries.take(25).associate { it.key to it.value.customRevision }
            if (visible.isNotEmpty()) {
                val profiles = request { profiles(visible.keys) }?.associateBy { it.id }
                for ((id, revision) in visible) {
                    val slot = slots[id] ?: continue
                    val profile = profiles?.get(id)
                    if (profile != null) {
                        slot.bot = profile.bot
                        // Preserve a fresh socket status received before or during the batch.
                        if (slot.customRevision == revision && time >= slot.refreshProfileAt)
                            slot.setStatus(profile.customStatus, now())
                    } else slot.retryProfileAt = now() + 60_000
                }
                delay(1_000)
                if (visible.size == 25) continue
            }
            withTimeoutOrNull(60_000) { profilesChanged.receive() }
        }
    }

    fun onEvent(event: PeopleEvent) {
        when (event) {
            is PeopleEvent.Profile -> {
                slots[event.user]?.setStatus(event.custom, now())
                known[event.user]?.let { known[event.user] = it.copy(customStatus = event.custom) }
            }
            is PeopleEvent.Status -> {
                val slot = slots[event.user] ?: return
                slot.revision++
                slot.presence = event.presence
                slot.retryAt = null
                slot.refreshed = now()
            }
            is PeopleEvent.Typing -> {
                if (event.user == directory.selfId) return
                if (event.target.rootId.isEmpty() && directPeers[event.target.channelId] == event.user) {
                    val slot = slots[event.user]
                    stopDirectTyping(event.user)
                    if (event.active && slot != null && slot.observers > 0) {
                        slot.typingInDirect = true
                        directTyping[event.user] = scope.launch {
                            delay(5_000)
                            directTyping.remove(event.user)
                            slot.typingInDirect = false
                        }
                    }
                }
                if (event.target != target) return
                typingJobs.remove(event.user)?.cancel()
                if (event.active && typingJobs.size < 8) {
                    typingJobs[event.user] = scope.launch {
                        delay(5_000)
                        typingJobs.remove(event.user)
                        typists = typingJobs.keys.toList()
                    }
                }
                typists = typingJobs.keys.toList()
            }
        }
    }

    private fun stopDirectTyping(user: String) {
        directTyping.remove(user)?.cancel()
        slots[user]?.typingInDirect = false
    }

    fun posted(channel: String, user: String, parent: String) {
        onEvent(PeopleEvent.Typing(user, MessageTarget(channel, parent), false))
    }

    fun clearTyping() {
        directTyping.keys.toList().forEach(::stopDirectTyping)
        typingJobs.values.forEach { it.cancel() }
        typingJobs.clear()
        typists = emptyList()
    }

    fun typing(to: MessageTarget) {
        if (target == to) sender.send(to)
    }

    fun watch(to: MessageTarget?) {
        if (to == target) return
        typingJobs.values.forEach { it.cancel() }
        typingJobs.clear()
        target = to
        typists = emptyList()
    }
}
