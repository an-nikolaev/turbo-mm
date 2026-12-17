package dev.mmalt

internal enum class SearchFileType {
    Messages, Files, Images, Video, Audio, Documents, Archives;

    fun accepts(name: String, mime: String = ""): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (this) {
            Messages, Files -> true
            Images -> mime.startsWith("image/") || ext in images
            Video -> mime.startsWith("video/") || ext in videos
            Audio -> mime.startsWith("audio/") || ext in audio
            Documents -> mime.startsWith("text/") || ext in documents
            Archives -> ext in archives
        }
    }

    fun matches(post: ChatPost): Boolean = when (this) {
        Messages -> true
        Files -> post.imageIds.isNotEmpty() || post.files.isNotEmpty() || post.otherFiles > 0
        else -> this == Images && post.imageIds.isNotEmpty() || post.files.any { accepts(it.name) }
    }

    fun filename(post: ChatPost, query: String, images: List<Attachment> = emptyList()): String? {
        if (post.files.isEmpty() && images.isEmpty()) return null
        val choices = post.files.filter { accepts(it.name) } +
            if (accepts("", "image/")) images.filter { it.id in post.imageIds } else emptyList()
        val words = query.split(' ').map { it.trim('"') }.filter { it.isNotBlank() && ':' !in it }
        val hit = choices.firstOrNull { file -> words.any { file.name.contains(it, true) } }
        return hit?.name ?: if (this == Messages) null else choices.firstOrNull { it.name.isNotBlank() }?.name
    }

    private companion object {
        val images = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "tif", "tiff", "svg", "heic", "heif", "avif")
        val videos = setOf("mp4", "mov", "webm", "avi", "mkv", "m4v", "3gp", "mpeg", "mpg")
        val audio = setOf("mp3", "wav", "m4a", "flac", "ogg", "aac", "opus", "oga")
        val documents = setOf("doc", "docx", "odt", "pdf", "rtf", "txt", "xls", "xlsx", "csv", "ods", "ppt", "pptx", "odp", "md")
        val archives = setOf("zip", "7z", "rar", "tar", "gz", "bz2", "xz", "tgz", "zst")
    }
}

internal data class SearchFilters(
    val bookmarked: Boolean = false,
    val type: SearchFileType = SearchFileType.Messages,
    val scope: SearchScope = SearchScope.All,
)

internal enum class SearchScope {
    All, Direct, Channels, Replies, TopLevel, Links;

    fun accepts(post: ChatPost, channel: ChatChannel?): Boolean = when (this) {
        All -> true
        Direct -> channel?.kind == ChannelKind.Direct || channel?.kind == ChannelKind.Group
        Channels -> channel?.kind == ChannelKind.Public || channel?.kind == ChannelKind.Private
        Replies -> post.reply || post.rootId.isNotEmpty()
        TopLevel -> !post.reply && post.rootId.isEmpty()
        Links -> post.text.contains("https://", true) || post.text.contains("http://", true)
    }
}

internal data class LocalSearchSource(
    val directory: Directory,
    val filters: SearchFilters = SearchFilters(),
    val bookmarkIds: Set<String> = emptySet(),
    val bookmarks: List<ChatPost> = emptyList(),
    val images: Map<String, List<Attachment>> = emptyMap(),
)
