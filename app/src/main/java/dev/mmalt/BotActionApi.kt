package dev.mmalt

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

internal class BotActionApi(
    private val token: String,
    private val execute: suspend (Request) -> String,
) : BotActionTransport {
    private val origin = SERVER
    private val active = ConcurrentHashMap.newKeySet<String>()

    override suspend fun submit(post: ChatPost, action: BotAction, option: String?): BotActionResult =
        perform(post, action, option).result

    override suspend fun perform(post: ChatPost, action: BotAction, option: String?): BotActionReceipt {
        if (!action.allows(option) || post.deleted || post.system ||
            !threadIdPattern.matches(post.id) || !threadIdPattern.matches(post.channelId) ||
            !threadIdPattern.matches(post.userId) || (post.rootId.isNotEmpty() && !threadIdPattern.matches(post.rootId))
        ) return BotActionReceipt(BotActionResult.Rejected)
        val cards = post.botCards()
        if (cards.flatMap { it.actions }.singleOrNull { it.id == action.id } != action ||
            !active.add(post.id)
        ) return BotActionReceipt(BotActionResult.Rejected)

        val path = "$origin/api/v4/posts/${post.id}"
        var submitting = false
        try {
            currentCoroutineContext().ensureActive()
            val raw = JSONObject(execute(request(path).build()))
            val source = raw.matchingAction(post, cards, action) ?: return BotActionReceipt(BotActionResult.Changed)
            val body = JSONObject().put("integration_format", "attachment").put("selected_option", option.orEmpty())
            if (!source.isNull("cookie")) {
                val cookie = source.opt("cookie") as? String ?: return BotActionReceipt(BotActionResult.Changed)
                if (cookie.length > 65_536 || cookie.any(Char::isISOControl)) return BotActionReceipt(BotActionResult.Changed)
                if (cookie.isNotEmpty()) body.put("cookie", cookie)
            }
            val send = request("$path/actions/${action.id}")
                .post(body.toString().toRequestBody("application/json".toMediaType()).oneShot()).build()
            currentCoroutineContext().ensureActive()
            submitting = true
            val response = JSONObject(execute(send))
            if (response.opt("status") != "OK") return BotActionReceipt(BotActionResult.Unconfirmed)
            return BotActionReceipt(
                BotActionResult.Success,
                (response.opt("trigger_id") as? String).orEmpty(),
                (response.opt("goto_location") as? String).orEmpty(),
            )
        } catch (e: ChatHttpException) {
            return BotActionReceipt(when (e.status) {
                401 -> BotActionResult.Expired
                403 -> BotActionResult.Rejected
                404, 410 -> BotActionResult.Changed
                // Even a 400 can mean the integration ran but its reply could not be decoded.
                else -> if (submitting) BotActionResult.Unconfirmed else BotActionResult.Rejected
            })
        } catch (_: IOException) {
            return BotActionReceipt(if (submitting) BotActionResult.Unconfirmed else BotActionResult.Offline)
        } catch (_: JSONException) {
            return BotActionReceipt(if (submitting) BotActionResult.Unconfirmed else BotActionResult.Changed)
        } finally {
            active.remove(post.id)
        }
    }

    private fun request(url: String) = Request.Builder().url(url)
        .header("Authorization", "Bearer $token")
        .header("Accept", "application/json")
        .header("Cache-Control", "no-store")
}

private fun JSONObject.matchingAction(post: ChatPost, cards: List<BotCard>, action: BotAction): JSONObject? {
    val root = if (isNull("root_id")) "" else opt("root_id")
    if (opt("id") != post.id || opt("channel_id") != post.channelId || opt("user_id") != post.userId ||
        root != post.rootId || (has("delete_at") && optLong("delete_at", -1) != 0L)
    ) return null
    // The same upload can move between images and documents when the GET omits metadata.
    val fileIds = post.files.mapTo(post.imageIds.toMutableSet()) { it.id }
    if (receiptFiles() != fileIds) return null
    val fresh = toPost(post.id, post.channelId)
    if (fresh.system || fresh.createdAt != post.createdAt || fresh.text != post.text ||
        fresh.webhook != post.webhook || fresh.authorOverride != post.authorOverride ||
        fresh.iconUrl != post.iconUrl || fresh.botCards() != cards
    ) return null

    // Scan beyond display limits too. Mattermost routes by action ID across the entire post.
    val attachments = optJSONObject("props")?.optJSONArray("attachments") ?: return null
    var found: JSONObject? = null
    for (i in 0 until attachments.length()) {
        val rows = attachments.optJSONObject(i)?.optJSONArray("actions") ?: continue
        for (j in 0 until rows.length()) {
            val row = rows.optJSONObject(j) ?: continue
            if (row.opt("id") != action.id) continue
            if (found != null) return null
            found = row
        }
    }
    val row = found ?: return null
    if (!row.isNull("data_source") && row.opt("data_source") != action.dataSource) return null
    if (action.options.isEmpty() && !row.isNull("options") && row.optJSONArray("options")?.length() != 0) return null
    return row
}
