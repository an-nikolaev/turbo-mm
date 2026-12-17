package dev.mmalt

import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

internal class MattermostFollowing(
    private val token: String,
    private val execute: suspend (Request) -> String,
) {
    suspend fun change(team: String, root: String, enabled: Boolean) {
        require(threadIdPattern.matches(team) && threadIdPattern.matches(root))
        val request = Request.Builder()
            .url("$SERVER/api/v4/users/me/teams/$team/threads/$root/following")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .apply { if (enabled) put(ByteArray(0).toRequestBody()) else delete() }
            .build()
        if (JSONObject(execute(request)).optString("status") != "OK") throw IOException("Follow change not confirmed")
    }
}

internal data class ThreadFollow(val enabled: Boolean, val pending: Boolean = false, val failed: Boolean = false)
