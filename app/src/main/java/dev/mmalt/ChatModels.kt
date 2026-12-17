package dev.mmalt

internal enum class ChannelKind { Public, Private, Direct, Group }
internal enum class GeneratedTitle { Self, Direct, Group }
internal enum class PostCaption { Disappearing, Attachment, Empty }

internal data class ChatChannel(
    val id: String,
    val kind: ChannelKind,
    val title: String,
    val updatedAt: Long,
    val peerId: String? = null,
    val teamName: String = "",
    val teamId: String = "",
    val totalCount: Long = 0,
    val totalRootCount: Long = 0,
    val teamSlug: String = "",
    val slug: String = "",
    val generatedTitle: GeneratedTitle? = null,
)

internal fun ChatChannel.displayTitle(ui: UiStrings): String = when (generatedTitle) {
    GeneratedTitle.Self -> ui.selfChat
    GeneratedTitle.Direct -> "${ui.directChat} · ${(peerId ?: id).take(6)}"
    GeneratedTitle.Group -> "${ui.groupChat} · ${id.take(6)}"
    null -> title
}

internal data class ChatPost(
    val id: String,
    val channelId: String,
    val userId: String,
    val text: String,
    val createdAt: Long,
    val edited: Boolean = false,
    val reply: Boolean = false,
    val deleted: Boolean = false,
    val system: Boolean = false,
    val authorOverride: String = "",
    val rootId: String = "",
    val replyCount: Int = 0,
    val imageIds: List<String> = emptyList(),
    // Each value is a validated emoji_name:user_id pair. Neither field permits commas.
    val reactions: List<String> = emptyList(),
    val following: Boolean? = null,
    val caption: PostCaption? = null,
    val otherFiles: Int = 0,
    val files: List<Attachment> = emptyList(),
    val participantIds: List<String> = emptyList(),
    val participantCount: Int = 0,
    val linkPreview: String? = null,
    val cardsJson: String? = null,
    @androidx.room.ColumnInfo(defaultValue = "0") val webhook: Boolean = false,
    val iconUrl: String? = null,
    @androidx.room.ColumnInfo(defaultValue = "0") val membership: Boolean = false,
    val priority: MessagePriority? = null,
)

// List previews and search show the card text. The timeline renders the cards separately.
internal fun ChatPost.displayText(ui: UiStrings): String {
    val message = messageText(ui)
    if (!hasBotCards) return message
    val cards = botCardText()
    if (cards.isEmpty() || cards == message) return message.ifEmpty { ui.attachment }
    return if (message.isEmpty()) cards else "$message\n$cards"
}

// User-authored text is never used as a translation key, even if it matches a caption exactly.
internal fun ChatPost.messageText(ui: UiStrings): String = when {
    deleted -> ""
    caption == PostCaption.Disappearing -> ui.disappearing
    otherFiles > 0 -> listOf(text, "${ui.attachments} · $otherFiles").filterNot(String::isBlank).joinToString("\n")
    text.isNotEmpty() -> text
    hasBotCards -> ""
    caption == PostCaption.Attachment -> ui.attachment
    caption == PostCaption.Empty -> ui.noText
    else -> text
}

internal data class Directory(
    val channels: List<ChatChannel> = emptyList(),
    val selfId: String = "",
    val fetchedAt: Long = 0,
    val names: Map<String, String> = emptyMap(),
    val username: String = "",
    val banners: Map<String, ChannelBanner?> = emptyMap(),
)

// Newest first. The cursor is the oldest loaded post ID, or null at the end of history.
internal data class Timeline(
    val posts: List<ChatPost> = emptyList(),
    val fetchedAt: Long = 0,
    val before: String? = null,
    val names: Map<String, String> = emptyMap(),
)

internal data class PostPage(
    val posts: List<ChatPost>, val before: String?, val receipts: List<DeliveryReceipt> = emptyList(),
)
internal const val POSTS_PER_PAGE = 50

internal interface ChatSource {
    suspend fun directory(): Directory
    suspend fun posts(channelId: String, before: String?): PostPage
    suspend fun names(userIds: List<String>): Map<String, String>
    suspend fun around(channelId: String, root: ChatPost): List<ChatPost> = listOf(root)
    suspend fun unread(channelId: String, after: String?): List<ChatPost> = emptyList()
    suspend fun post(id: String): ChatPost = throw ChatHttpException(404)
}

internal interface FeatureCache {
    suspend fun draftKeys(): List<String> = emptyList()
    suspend fun read(key: String): String?
    suspend fun write(key: String, data: String)
    suspend fun remove(key: String)
}

internal interface ChatCache {
    suspend fun cachedPost(id: String): ChatPost? = null
    suspend fun updateText(channelId: String, postId: String, text: String) {}
    suspend fun positions(): List<ReadPosition> = emptyList()
    suspend fun savePosition(position: ReadPosition) {}
    suspend fun forgetPosition(channelId: String) {}
    suspend fun directory(): Directory
    suspend fun timeline(channelId: String): Timeline
    suspend fun smallTimeline(channelId: String, limit: Int): Timeline? =
        timeline(channelId).takeIf { it.posts.size <= limit }
    suspend fun replaceDirectory(directory: Directory)
    suspend fun savePage(channelId: String, page: PostPage, before: String?, fetchedAt: Long)
    suspend fun revalidatePage(channelId: String, page: PostPage, before: String)
    suspend fun saveNames(names: Map<String, String>)
    suspend fun removeChannel(channelId: String)
}

internal enum class SyncIssue { Offline, Server, Storage, NoAccess, Missing }

internal data class SyncState(
    val refreshing: Boolean = false,
    val issue: SyncIssue? = null,
)

internal data class ChatState(
    val directory: Directory = Directory(),
    val selected: ChatChannel? = null,
    val timeline: Timeline = Timeline(),
    val directorySync: SyncState = SyncState(refreshing = true),
    val timelineSync: SyncState = SyncState(),
    val historySync: SyncState = SyncState(),
    val loadingOlder: Boolean = false,
    val olderFailed: Boolean = false,
    val connected: Boolean = false,
    val focusPost: String? = null,
    val contextView: Boolean = false,
    val unreadStart: ChatBadge? = null,
    val unreadWindow: Timeline? = null,
    val locatingUnread: Boolean = false,
    val unreadIssue: Boolean = false,
    val readFailed: Boolean = false,
    val readRevision: Long = 0,
    val pendingReads: Map<String, ChatBadge> = emptyMap(),
    val failedReads: Set<String> = emptySet(),
    val positions: Map<String, ReadPosition> = emptyMap(),
    val openingPosition: ReadPosition? = null,
) {
    val displayed: Timeline get() = unreadWindow ?: timeline
}
