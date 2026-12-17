package dev.mmalt

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal data class ScheduledPost(
    val id: String,
    val target: MessageTarget,
    val message: String,
    val at: Long,
    val fileIds: List<String>,
    val error: String,
    // The server validates the original draft on PUT. Keep create_at, priority, props and files in memory.
    val original: String,
) {
    val editable get() = error.isEmpty() && JSONObject(original).optString("repeat_type").isEmpty()
}

internal class ScheduledApi(private val token: String, private val execute: suspend (Request) -> String) {
    private val id = Regex("[a-zA-Z0-9]{26}")
    private fun request(path: String) = Request.Builder().url("$SERVER/api/v4/posts/$path")
        .header("Authorization", "Bearer $token").header("Accept", "application/json")
        .header("Cache-Control", "no-store")

    private fun parse(row: JSONObject, self: String): ScheduledPost {
        val files = row.optJSONArray("file_ids") ?: JSONArray()
        val entry = ScheduledPost(row.getString("id"), MessageTarget(row.getString("channel_id"), row.optString("root_id")),
            row.getString("message"), row.getLong("scheduled_at"), List(files.length()) { files.getString(it) },
            row.optString("error_code"), row.toString())
        if (row.optString("user_id") != self || !id.matches(entry.id) || !id.matches(entry.target.channelId) ||
            entry.target.rootId.let { it.isNotEmpty() && !id.matches(it) } || !entry.fileIds.all(id::matches) ||
            row.optLong("delete_at") != 0L || entry.at <= 0
        ) throw IOException("Invalid scheduled post")
        return entry
    }

    suspend fun list(self: String, team: String, directs: Boolean): List<ScheduledPost> {
        require(id.matches(team) && id.matches(self))
        val response = JSONObject(execute(request("scheduled/team/$team?includeDirectChannels=$directs").build()))
        return buildList {
            fun read(key: String) {
                // Older Go encoders can return null for an empty slice. Missing keys still mean
                // the response is incomplete, so leave the previous list intact in that case.
                if (response.has(key) && response.isNull(key)) return
                val rows = response.getJSONArray(key)
                for (i in 0 until rows.length()) add(parse(rows.getJSONObject(i), self))
            }
            read(team)
            if (directs) read("directChannels")
        }
    }

    suspend fun create(self: String, target: MessageTarget, draft: MessageDraft, pending: String, at: Long): ScheduledPost {
        require(draft.priority == null)
        require(id.matches(self) && id.matches(pending) && id.matches(target.channelId) &&
            (target.rootId.isEmpty() || id.matches(target.rootId)) && draft.fileIds.all(id::matches))
        require(draft.text.isNotBlank() || draft.files.isNotEmpty())
        // Mattermost's ScheduledPost.PreSave preserves a supplied ID. An ambiguous result can be
        // reconciled by ID without submitting the message a second time.
        val body = JSONObject().put("id", pending).put("channel_id", target.channelId)
            .put("message", draft.text).put("scheduled_at", at)
        if (target.rootId.isNotEmpty()) body.put("root_id", target.rootId)
        if (draft.files.isNotEmpty()) body.put("file_ids", JSONArray(draft.fileIds))
        return write(self, target, pending, request("schedule").post(body.payload()), body)
    }

    suspend fun update(self: String, post: ScheduledPost, message: String, at: Long): ScheduledPost {
        require(post.editable && id.matches(post.id) && (message.isNotBlank() || post.fileIds.isNotEmpty()))
        val body = JSONObject(post.original).put("message", message).put("scheduled_at", at)
        return write(self, post.target, post.id, request("schedule/${post.id}").put(body.payload()), body)
    }

    suspend fun remove(self: String, post: ScheduledPost) {
        require(id.matches(post.id))
        write(self, post.target, post.id, request("schedule/${post.id}").delete(), null)
    }

    private fun JSONObject.payload() = toString().toRequestBody("application/json".toMediaType())

    private suspend fun write(
        self: String, target: MessageTarget, expectedId: String, req: Request.Builder, body: JSONObject?,
    ): ScheduledPost {
        val saved = parse(JSONObject(execute(req.build())), self)
        if (saved.id != expectedId || saved.target != target) throw IOException("Unconfirmed scheduled post")
        if (body != null) {
            val files = body.optJSONArray("file_ids") ?: JSONArray()
            if (saved.at != body.getLong("scheduled_at") || saved.message != body.getString("message") ||
                saved.fileIds != List(files.length()) { files.getString(it) } || saved.error.isNotEmpty()
            ) throw IOException("Unconfirmed scheduled changes")
        }
        return saved
    }
}
