package dev.mmalt

import androidx.room.Embedded
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield
import org.json.JSONException

internal data class SearchRow(val cursor: Long, val ordinal: Long, @Embedded val post: ChatPost)
internal data class LocalMatches(val posts: List<ChatPost>, val names: Map<String, String>)

internal class LocalQuery(query: String, private val directory: Directory, usernames: Map<String, String> = emptyMap(),
    private val type: SearchFileType = SearchFileType.Messages) {
    private val filters = Regex("\"[^\"]+\"|\\S+").findAll(query).map { it.value }.toList()
    private val channel = filters.firstOrNull { it.startsWith("in:", true) }?.drop(3)?.trimStart('~')
    private val author = filters.firstOrNull { it.startsWith("from:", true) }?.drop(5)?.trimStart('@')
    private val authorId = author?.let {
        when {
            it.equals("me", true) || it.equals(directory.username, true) -> directory.selfId
            threadIdPattern.matches(it) -> it
            else -> usernames[it.lowercase()]
        }
    }
    private fun date(prefix: String): Long? {
        val value = filters.firstOrNull { it.startsWith(prefix, true) }?.substringAfter(':') ?: return null
        val date = java.time.LocalDate.parse(value)
        return date.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    }
    private val before = date("before:")
    private val after = date("after:")
    private val terms = filters.filterNot {
        it.substringBefore(':').lowercase() in setOf("in", "from", "before", "after") && ':' in it
    }.map { it.trim('"') }
    val allowed = directory.channels.filter {
        when {
            channel == null -> true
            channel.isBlank() -> false
            threadIdPattern.matches(channel) -> it.id == channel
            channel.startsWith('@') -> it.peerId != null && (it.peerId == usernames[channel.drop(1).lowercase()] ||
                directory.names[it.peerId].equals(channel, true))
            else -> it.id == channel || it.slug.equals(channel, true) || it.title.equals(channel, true)
        }
    }.mapTo(mutableSetOf()) { it.id }

    fun matches(post: ChatPost, name: String?, images: List<Attachment> = emptyList()): Boolean {
        if (post.deleted || post.caption == PostCaption.Disappearing || post.channelId !in allowed || !type.matches(post)) return false
        if (before != null && post.createdAt >= before || after != null && post.createdAt < after) return false
        if (authorId != null && post.userId != authorId) return false
        if (authorId == null && author != null && (author.isBlank() ||
            !name?.removePrefix("@").equals(author, true) && !post.authorOverride.equals(author, true))) return false
        // Decode at most once, and only for a term not already found in the message or filename.
        var cards: String? = null
        for (term in terms) {
            if (post.text.contains(term, true) || post.files.any { type.accepts(it.name) && it.name.contains(term, true) }) continue
            if (images.isNotEmpty() && type.accepts("", "image/") &&
                images.any { it.id in post.imageIds && it.name.contains(term, true) }) continue
            if (!post.hasBotCards) return false
            if (cards == null) cards = post.botCardText()
            if (!cards.contains(term, true)) return false
        }
        return true
    }
}

// Queries run only after Search. Never hold a Room transaction while parsing or matching text.
internal suspend fun searchCache(dao: ChatDao, cache: FeatureCache, query: String, source: LocalSearchSource,
    usernames: Map<String, String>): LocalMatches {
    val filter = LocalQuery(query, source.directory, usernames, source.filters.type)
    val channels = source.directory.channels.associateBy { it.id }
    if (source.filters.bookmarked && source.bookmarkIds.isEmpty()) return LocalMatches(emptyList(), emptyMap())
    val names = dao.profileNames().associateTo(mutableMapOf()) { it.id to it.name }
    val matches = linkedMapOf<String, ChatPost>()
    val hidden = hashSetOf<String>()
    fun collect(post: ChatPost) {
        if (post.deleted || post.caption == PostCaption.Disappearing) {
            hidden += post.id
            matches.remove(post.id)
            return
        }
        if (source.filters.bookmarked && post.id !in source.bookmarkIds) return
        if (!source.filters.scope.accepts(post, channels[post.channelId])) return
        if (post.id in hidden || !filter.matches(post, names[post.userId] ?: source.directory.names[post.userId],
                source.images[post.id].orEmpty())) return
        // A channel and a thread can be refreshed independently after a schema upgrade.
        val previous = matches[post.id]
        if (previous == null || previous.caption == PostCaption.Attachment && !previous.hasBotCards && post.hasBotCards)
            matches[post.id] = post
        if (matches.size > 600) matches.values.sortedByDescending { it.createdAt }.drop(300).forEach { matches.remove(it.id) }
    }
    // Bookmarks can contain replies and older messages never loaded into the local timelines.
    // Still process all tombstones below so they win over separately cached bodies.
    if (source.filters.bookmarked) source.bookmarks.forEach(::collect)
    var after = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val batch = dao.searchBatch(after)
        if (batch.isEmpty()) break
        for (row in batch) collect(row.post)
        after = batch.last().cursor
        yield()
    }
    for (key in dao.threadKeys()) {
        val channel = key.substringAfter(':').substringBefore(':')
        val root = key.substringAfterLast(':')
        if (channel !in filter.allowed || root in hidden || !threadIdPattern.matches(root)) continue
        val data = cache.read(key) ?: continue
        val page = try { parseCachedThread(data, setOf(channel), root) } catch (_: JSONException) { continue }
        names.putAll(page.names)
        for (entry in page.rows) {
            collect(entry.post)
            if (root in hidden) break
        }
        yield()
    }
    val posts = matches.values.sortedByDescending { it.createdAt }.take(300)
    val authors = posts.mapTo(hashSetOf()) { it.userId }
    return LocalMatches(posts, names.filterKeys { it in authors })
}
