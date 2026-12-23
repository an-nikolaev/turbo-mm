package dev.mmalt

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import javax.net.ssl.SSLException
import kotlin.coroutines.resume

internal data class LoginMethods(
    val saml: Boolean = false,
    val email: Boolean = false,
    val username: Boolean = false,
    val ldap: Boolean = false,
    val other: Boolean = false,
    val openId: Boolean = false,
) {
    val password get() = email || username || ldap
}

internal enum class LoginIssue {
    Network, Tls, InvalidServer, Redirect, Unavailable, RateLimited, Credentials, MfaRequired, InvalidCode,
    EmailUnverified, Inactive,
}

internal sealed interface LoginResult<out T> {
    class Success<T>(val value: T) : LoginResult<T>
    data class Failure(val issue: LoginIssue) : LoginResult<Nothing>
}

internal interface LoginApi {
    suspend fun discover(origin: String): LoginResult<LoginMethods>
    suspend fun login(origin: String, loginId: String, password: String, code: String = ""): LoginResult<ServerSession>
}

internal object MattermostLoginApi : LoginApi by HttpLoginApi()

// These requests precede sign-in. Always use the explicitly selected server, never the global session.
internal class HttpLoginApi(
    private val client: (String) -> OkHttpClient = { Mattermost(it).client },
) : LoginApi {
    override suspend fun discover(origin: String): LoginResult<LoginMethods> {
        if (parseOrigin(origin) != origin) return LoginResult.Failure(LoginIssue.InvalidServer)
        val request = request("$origin/api/v4/config/client?format=old").build()
        return execute(origin, request) { response ->
            if (response.code == 401 || response.code == 403) return@execute LoginResult.Failure(LoginIssue.Unavailable)
            if (response.code != 200) return@execute LoginResult.Failure(LoginIssue.InvalidServer)
            val config = JSONObject(response.text())
            // The public client config already gates SAML and LDAP on the server's license.
            var recognized = false
            fun enabled(key: String): Boolean {
                val flag = when (val value = config.opt(key)) {
                    is Boolean -> value
                    is String -> value.toBooleanStrictOrNull()
                    else -> null
                }
                if (flag != null) recognized = true
                return flag == true
            }
            val methods = LoginMethods(
                saml = enabled("EnableSaml"),
                email = enabled("EnableSignInWithEmail"),
                username = enabled("EnableSignInWithUsername"),
                ldap = enabled("EnableLdap"),
                openId = enabled("EnableSignUpWithOpenId"),
                other = enabled("EnableSignUpWithGitLab") ||
                    enabled("EnableSignUpWithGoogle") || enabled("EnableSignUpWithOffice365") ||
                    enabled("EnableGuestMagicLink"),
            )
            if (recognized) LoginResult.Success(methods) else LoginResult.Failure(LoginIssue.InvalidServer)
        }
    }

    override suspend fun login(
        origin: String, loginId: String, password: String, code: String,
    ): LoginResult<ServerSession> {
        if (parseOrigin(origin) != origin) return LoginResult.Failure(LoginIssue.InvalidServer)
        if (loginId.isBlank() || password.isEmpty()) return LoginResult.Failure(LoginIssue.Credentials)
        val otp = code.trim()
        if (otp.isNotEmpty() && !otp.matches(Regex("[0-9]{6}"))) return LoginResult.Failure(LoginIssue.InvalidCode)
        val body = JSONObject().put("login_id", loginId.trim()).put("password", password)
        if (otp.isNotEmpty()) body.put("token", otp)
        val request = request("$origin/api/v4/users/login")
            .post(body.toString().toRequestBody("application/json".toMediaType()).oneShot()).build()
        return execute(origin, request) { response ->
            when (response.code) {
                200, 201 -> {
                    val token = response.headers("Token").singleOrNull()
                    if (token != null && token.matches(Regex("[A-Za-z0-9._~-]{20,256}")) &&
                        checkUserResponse(200, response.text()) == Verification.Accepted) {
                        LoginResult.Success(ServerSession(origin, token))
                    } else LoginResult.Failure(LoginIssue.InvalidServer)
                }
                400, 401, 403 -> LoginResult.Failure(when (JSONObject(response.text()).opt("id")) {
                    "mfa.validate_token.authenticate.app_error", "ent.mfa.validate_token.authenticate.app_error",
                    "api.user.check_user_mfa.bad_code.app_error" ->
                        if (otp.isEmpty()) LoginIssue.MfaRequired else LoginIssue.InvalidCode
                    "api.user.check_user_login_attempts.too_many.app_error",
                    "api.user.check_user_login_attempts.too_many_ldap.app_error" -> LoginIssue.RateLimited
                    "api.user.login.not_verified.app_error" -> LoginIssue.EmailUnverified
                    "api.user.login.inactive.app_error" -> LoginIssue.Inactive
                    else -> LoginIssue.Credentials
                })
                else -> LoginResult.Failure(LoginIssue.InvalidServer)
            }
        }
    }

    private fun request(url: String) = Request.Builder().url(url)
        .header("Accept", "application/json")
        .header("Cache-Control", "no-store")
        .header("User-Agent", "Turbo MM (Android)")

    private fun Response.text(): String {
        val source = body.source()
        if (source.request(1_048_577L)) throw JSONException("Oversized login response")
        return source.readUtf8()
    }

    private suspend fun <T> execute(
        origin: String, request: Request, parse: (Response) -> LoginResult<T>,
    ): LoginResult<T> = suspendCancellableCoroutine { pending ->
        val call = client(origin).newBuilder().retryOnConnectionFailure(false).build().newCall(request)
        pending.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                pending.resume(LoginResult.Failure(if (e is SSLException) LoginIssue.Tls else LoginIssue.Network))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    pending.resume(response.use {
                        when (it.code) {
                            in 300..399 -> LoginResult.Failure(LoginIssue.Redirect)
                            408 -> LoginResult.Failure(LoginIssue.Network)
                            429 -> LoginResult.Failure(LoginIssue.RateLimited)
                            in 500..599 -> LoginResult.Failure(LoginIssue.Unavailable)
                            else -> parse(it)
                        }
                    })
                } catch (e: IOException) {
                    onFailure(call, e)
                } catch (_: JSONException) {
                    pending.resume(LoginResult.Failure(LoginIssue.InvalidServer))
                }
            }
        })
    }
}
