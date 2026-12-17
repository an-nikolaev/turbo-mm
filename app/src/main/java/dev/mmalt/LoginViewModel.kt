package dev.mmalt

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class LoginViewModel(
    private val state: SavedStateHandle,
    private val sessions: Sessions,
    private val verify: suspend (ServerSession) -> Verification,
    private val chats: ChatFactory,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val status = MutableStateFlow(LoginPhase.UpdatingStore)
    val phase = status.asStateFlow()
    var reader: ChatController? = null
        private set
    private var check: Job? = null
    private var candidate: ServerSession? = null
    val address get() = state.get<String>(ORIGIN).orEmpty()
    private var pendingClear: LoginPhase? = null

    init {
        if (state.get<Boolean>(PENDING) == true && parseOrigin(address) == address) {
            useServer(address)
            status.value = LoginPhase.OpeningBrowser
        } else {
            startCheck()
        }
    }

    fun begin(input: String = SERVER): Boolean {
        if (status.value !in setOf(LoginPhase.SignedOut, LoginPhase.Cancelled, LoginPhase.BrowserUnavailable,
                LoginPhase.LoginFailed, LoginPhase.Expired)) return false
        val origin = parseOrigin(input) ?: return false
        state[ORIGIN] = origin
        useServer(origin)
        state[PENDING] = true
        status.value = LoginPhase.OpeningBrowser
        return true
    }

    fun browserResult(callback: String?, failure: LoginPhase = LoginPhase.LoginFailed) {
        if (status.value != LoginPhase.OpeningBrowser) return
        state[PENDING] = false
        val origin = address
        candidate = callback?.let { sessionToken(it, origin) }?.let { ServerSession(origin, it) }
        if (candidate == null) {
            status.value = failure
        } else {
            startCheck()
        }
    }

    fun retry() {
        if (status.value !in setOf(LoginPhase.Offline, LoginPhase.StorageError)) return
        pendingClear?.let { endSession(it) } ?: startCheck()
    }

    private fun startCheck() {
        if (check?.isActive == true) return
        status.value = LoginPhase.UpdatingStore
        check = viewModelScope.launch {
            try {
                val fresh = candidate
                val account = fresh ?: withContext(io) { sessions.load() }
                if (account == null) {
                    withContext(io) { chats.clear() }
                    status.value = LoginPhase.SignedOut
                    return@launch
                }
                useServer(account.origin)
                // Already-verified sessions open the local data immediately. The first directory
                // refresh checks /users/me in parallel with /channels, including after a cold start.
                if (fresh != null) {
                    status.value = LoginPhase.Checking
                    when (withContext(io) { verify(account) }) {
                        Verification.Accepted -> {
                            status.value = LoginPhase.UpdatingStore
                            withContext(io) {
                                chats.clear()
                                sessions.save(account)
                            }
                            candidate = null
                            state.remove<String>(ORIGIN)
                        }
                        Verification.Expired -> {
                            endSession(LoginPhase.Expired)
                            return@launch
                        }
                        Verification.Unavailable -> {
                            status.value = LoginPhase.Offline
                            return@launch
                        }
                    }
                }
                reader = withContext(io) {
                    chats.open(account, viewModelScope) { endSession(LoginPhase.Expired) }
                }
                status.value = LoginPhase.SignedIn
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status.value = LoginPhase.StorageError
            }
        }
    }

    fun cancel() {
        when (status.value) {
            LoginPhase.OpeningBrowser -> browserResult(null, LoginPhase.Cancelled)
            LoginPhase.Checking -> {
                check?.cancel()
                candidate = null
                status.value = LoginPhase.Cancelled
            }
            else -> Unit
        }
    }

    fun signOut() {
        if (status.value in setOf(LoginPhase.SignedIn, LoginPhase.StorageError, LoginPhase.Offline)) {
            endSession(LoginPhase.SignedOut)
        }
    }

    private fun endSession(target: LoginPhase) {
        if (pendingClear != null && status.value == LoginPhase.UpdatingStore) return
        pendingClear = target
        status.value = LoginPhase.UpdatingStore
        candidate = null
        val previous = reader
        reader = null
        viewModelScope.launch {
            try {
                previous?.stop()
                withContext(io) {
                    try {
                        sessions.clear()
                    } finally {
                        chats.clear()
                    }
                }
                pendingClear = null
                state.remove<String>(ORIGIN)
                status.value = target
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status.value = LoginPhase.StorageError
            }
        }
    }

    private companion object {
        const val PENDING = "auth_tab_pending"
        const val ORIGIN = "auth_tab_origin"
    }
}
