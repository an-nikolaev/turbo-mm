package dev.mmalt

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal fun interface MentionPreview {
    suspend fun load(directory: Directory, rules: MentionKeys): List<MentionHit>
}

internal class RoomMentionPreview(database: ChatDatabase) : MentionPreview {
    private val dao = database.chatDao()

    override suspend fun load(directory: Directory, rules: MentionKeys): List<MentionHit> {
        if (directory.selfId.isBlank() || directory.channels.isEmpty()) return emptyList()
        val allowed = directory.channels.mapTo(hashSetOf()) { it.id }
        // Only direct mentions belong in the local preview, even when a keyword precedes the handle.
        val direct = if (!rules.hasKeywords) rules else MentionKeys(
            JSONObject().put("id", directory.selfId).put("username", rules.handle.drop(1)), directory.selfId)
        return dao.recentMentions(directory.selfId, direct.handle.lowercase()).mapNotNull { row ->
            currentCoroutineContext().ensureActive()
            if (row.post.channelId in allowed) direct.hit(row.post) else null
        }
    }
}
