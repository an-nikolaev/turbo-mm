package dev.mmalt

import kotlinx.coroutines.flow.StateFlow

// Only an order hint. The post still owns visibility, file types and the current set of IDs.
internal data class SentAlbum(val channelId: String, val userId: String, val fileIds: List<String>) {
    fun valid(): Boolean = fileIds.size in 2..MAX_ATTACHMENTS && fileIds.distinct().size == fileIds.size &&
        fileIds.all(threadIdPattern::matches)

    fun matches(channelId: String, userId: String, visibleIds: Collection<String>): Boolean =
        this.channelId == channelId && this.userId == userId && fileIds.size in 2..MAX_ATTACHMENTS &&
            fileIds.size == visibleIds.size && fileIds.distinct().size == fileIds.size && visibleIds.containsAll(fileIds)
}

internal interface SentAlbumStore {
    val sentAlbums: StateFlow<Map<String, SentAlbum>>
    suspend fun setSentAlbum(postId: String, album: SentAlbum)
}

internal fun ChatPost.orderedImages(albums: Map<String, SentAlbum>): List<String> {
    if (imageIds.size < 2 || deleted || caption == PostCaption.Disappearing || otherFiles > files.size) return imageIds
    val album = albums[id] ?: return imageIds
    val visible = if (files.isEmpty()) imageIds else imageIds + files.map { it.id }
    if (!album.matches(channelId, userId, visible)) return imageIds
    return if (files.isEmpty()) album.fileIds else album.fileIds.filter { it in imageIds }
}
