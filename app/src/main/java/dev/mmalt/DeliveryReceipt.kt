package dev.mmalt

import org.json.JSONObject

// A post ID alone, an equal caption, or a timestamp cannot identify a lost response.
// A pending ID is client-generated. File IDs refer to the uploads, not the filenames.
internal data class DeliveryReceipt(
    val postId: String, val author: String, val target: MessageTarget, val pending: String, val files: Set<String>,
    val caption: String?,
) {
    fun matches(item: Outgoing, self: String): Boolean {
        if (author != self || target != item.target || !threadIdPattern.matches(self)) return false
        if (pending.isNotBlank() && pending != item.id) return false
        if (item.files.isEmpty()) return pending == item.id && files.isEmpty()
        if (pending.isBlank() && caption != item.text) return false
        return files.size == item.files.size && item.files.mapTo(mutableSetOf()) { it.id } == files
    }
}

internal fun JSONObject.receiptFiles(): Set<String>? {
    val ids = optJSONArray("file_ids")
    val metadata = optJSONObject("metadata")
    val rows = when {
        ids != null && ids.length() > 0 -> ids
        !isNull("file_ids") && ids == null -> return null
        (metadata?.optInt("redacted_file_count") ?: 0) > 0 -> return null
        else -> metadata?.optJSONArray("files") ?: return emptySet()
    }
    if (rows.length() > MAX_ATTACHMENTS) return null
    val found = mutableSetOf<String>()
    for (i in 0 until rows.length()) {
        val id = if (rows === ids) rows.opt(i) as? String else rows.optJSONObject(i)?.opt("id") as? String
        if (id == null || !threadIdPattern.matches(id) || !found.add(id)) return null
    }
    return found
}

internal fun JSONObject.receipt(): DeliveryReceipt? {
    val post = optString("id")
    val author = optString("user_id")
    val channel = optString("channel_id")
    val root = if (isNull("root_id")) "" else optString("root_id")
    if (optLong("delete_at") > 0 || optString("type") == "burn_on_read" ||
        !threadIdPattern.matches(post) || !threadIdPattern.matches(author) ||
        !threadIdPattern.matches(channel) || root.isNotEmpty() && !threadIdPattern.matches(root)) return null
    val pending = opt("pending_post_id") as? String ?: ""
    val files = receiptFiles() ?: return null
    if (pending.isBlank() && files.isEmpty()) return null
    return DeliveryReceipt(post, author, MessageTarget(channel, root), pending, files, opt("message") as? String)
}
