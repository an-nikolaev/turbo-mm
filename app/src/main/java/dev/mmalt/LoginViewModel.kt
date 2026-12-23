package dev.mmalt

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Some proxies block the public config endpoint. The browser can still handle SAML.
internal val LoginIssue.canTrySaml get() = this == LoginIssue.Unavailable || this == LoginIssue.InvalidServer

internal class AccountChange(val key: String?)

internal class LoginViewModel(
    private val state: SavedStateHandle,
    private var sessions: Sessions,
    private val verify: suspend (ServerSession) -> Verification,
    private var chats: ChatFactory,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val api: LoginApi = MattermostLoginApi,
    val accounts: AccountStore? = null,
) : ViewModel() {
    private val status = MutableStateFlow(LoginPhase.UpdatingStore)
    val phase = status.asStateFlow()
    var reader by mutableStateOf<ChatController?>(null)
        private set
    var accountKey by mutableStateOf(FIRST_ACCOUNT)
        private set
    var adding by mutableStateOf(false)
        private set
    var multiple by mutableStateOf(false)
        private set
    var accountRevision by mutableIntStateOf(0)
        private set
    var interruptedUpload by mutableStateOf<AccountChange?>(null)
        private set
    var draftSaveFailed by mutableStateOf(false)
        private set

    fun dismissDraftError() { draftSaveFailed = false }

    private var identity: Job? = null
    private var generation = 0L
    var methods by mutableStateOf<LoginMethods?>(null)
        private set
    var issue by mutableStateOf<LoginIssue?>(null)
        private set
    var mfaRequired by mutableStateOf(false)
        private set
    private var request: Job? = null
    private var check: Job? = null
    private var candidate: ServerSession? = null
    val address get() = state.get<String>(ORIGIN).orEmpty()
    private var pendingClear: LoginPhase? = null

    init {
        val add = state.get<String>(ADDING)
        if (accounts != null && add != null && add != FIRST_ACCOUNT && validAccountKey(add)) {
            bind(add)
            adding = true
        }
        if (state.get<Boolean>(PENDING) == true && parseOrigin(address) == address) {
            useServer(address)
            status.value = LoginPhase.OpeningBrowser
        } else {
            startCheck(restore = true)
        }
    }

    private fun bind(key: String) {
        val store = accounts ?: return
        accountKey = key
        sessions = store.session(key)
        chats = store.chats(key)
    }

    fun identify(directory: Directory) {
        val store = accounts ?: return
        if (status.value != LoginPhase.SignedIn || directory.selfId.isBlank() || directory.username.isBlank() ||
            identity?.isActive == true) return
        val key = accountKey
        identity = viewModelScope.launch(io) {
            // Failure to enrich a legacy label must not invalidate a working offline session.
            runCatching { store.rememberIdentity(key, directory.selfId, directory.username) }
        }
    }

    fun switchAccount(key: String) {
        if (key != accountKey && validAccountKey(key)) requestChange(key)
    }

    fun addAccount() = requestChange(null)

    private fun requestChange(key: String?) {
        if (status.value != LoginPhase.SignedIn) return
        if (reader?.features?.attachments?.pending?.value?.isNotEmpty() == true) {
            interruptedUpload = AccountChange(key)
        } else transition(key)
    }

    fun finishChange(change: AccountChange, confirmed: Boolean) {
        if (change !== interruptedUpload) return
        interruptedUpload = null
        if (confirmed && status.value == LoginPhase.SignedIn) transition(change.key)
    }

    fun returnToAccount() {
        if (adding && status.value in entryPhases + setOf(LoginPhase.Offline, LoginPhase.StorageError)) {
            transition(null, returning = true)
        }
    }

    private fun transition(key: String?, returning: Boolean = false) {
        val store = accounts ?: return
        status.value = LoginPhase.UpdatingStore
        interruptedUpload = null
        val epoch = generation
        val old = reader
        candidate = null
        clearMethods()
        state.remove<String>(ORIGIN)
        state.remove<Boolean>(PENDING)
        viewModelScope.launch {
            try {
                val saved = old?.features?.composer?.flushForSwitch() != false
                // Expiry wins over a voluntary switch, including while Room was writing.
                if (generation != epoch || reader !== old) return@launch
                if (!saved) {
                    draftSaveFailed = true
                    status.value = LoginPhase.SignedIn
                    return@launch
                }
                generation++
                reader = null
                old?.pause()
                old?.stop()
                identity?.join()
                if (key == null && !returning) {
                    val slot = store.newKey()
                    state[ADDING] = slot
                    adding = true
                    bind(slot)
                    status.value = LoginPhase.SignedOut
                } else {
                    withContext(io) { if (key != null) store.select(key) }
                    state.remove<String>(ADDING)
                    adding = false
                    startCheck(restore = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status.value = LoginPhase.StorageError
            }
        }
    }

    fun discover(input: String) {
        if (status.value !in entryPhases || methods != null) return
        val origin = parseOrigin(input) ?: return
        state[ORIGIN] = origin
        submit(LoginPhase.Discovering, { api.discover(origin) }) { result ->
            when (result) {
                is LoginResult.Success -> {
                    methods = result.value
                    status.value = LoginPhase.Methods
                }
                is LoginResult.Failure -> {
                    issue = result.issue
                    status.value = LoginPhase.DiscoveryFailed
                }
            }
        }
    }

    fun changeServer() {
        if (status.value !in entryPhases) return
        clearMethods()
        status.value = LoginPhase.SignedOut
    }

    private fun clearMethods() {
        methods = null
        issue = null
        mfaRequired = false
    }

    // Credentials belong only to this request. The screen supplies them again for MFA.
    fun password(origin: String, loginId: String, password: String, code: String) {
        if (status.value !in entryPhases || origin != address || methods?.password != true) return
        if (loginId.isBlank() || password.isEmpty() || mfaRequired && code.isBlank()) return
        val otp = if (mfaRequired) code.trim() else ""
        submit(LoginPhase.Submitting, { api.login(origin, loginId.trim(), password, otp) }) { result ->
            when (result) {
                is LoginResult.Success -> {
                    if (result.value.origin != origin) {
                        issue = LoginIssue.InvalidServer
                        status.value = LoginPhase.Methods
                        return@submit
                    }
                    mfaRequired = false
                    candidate = result.value
                    startCheck()
                }
                is LoginResult.Failure -> {
                    issue = result.issue
                    when (result.issue) {
                        LoginIssue.MfaRequired, LoginIssue.InvalidCode -> mfaRequired = true
                        LoginIssue.Credentials, LoginIssue.EmailUnverified, LoginIssue.Inactive -> mfaRequired = false
                        else -> Unit
                    }
                    status.value = LoginPhase.Methods
                }
            }
        }
    }

    private fun <T> submit(
        phase: LoginPhase,
        call: suspend () -> LoginResult<T>,
        complete: (LoginResult<T>) -> Unit,
    ) {
        issue = null
        status.value = phase
        request = viewModelScope.launch {
            val result = try {
                withContext(io) { call() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                LoginResult.Failure(LoginIssue.Unavailable)
            }
            ensureActive()
            request = null
            complete(result)
        }
    }

    fun begin(input: String = SERVER, method: BrowserLogin = BrowserLogin.Saml): Boolean {
        if (status.value !in entryPhases) return false
        val origin = parseOrigin(input) ?: return false
        if (method == BrowserLogin.OpenId && methods?.openId != true) return false
        if (methods != null) {
            if (origin != address || method == BrowserLogin.Saml && methods?.saml != true) return false
            issue = null
            mfaRequired = false
        } else if (issue != null && (origin != address || issue?.canTrySaml != true)) return false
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
        if (status.value in entryPhases && methods == null && issue != null) {
            discover(address)
            return
        }
        if (status.value !in setOf(LoginPhase.Offline, LoginPhase.StorageError)) return
        pendingClear?.let { endSession(it) } ?: startCheck()
    }

    private fun startCheck(restore: Boolean = false) {
        if (check?.isActive == true) return
        status.value = LoginPhase.UpdatingStore
        check = viewModelScope.launch {
            try {
                val fresh = candidate
                if (restore && accounts != null) {
                    val saved = withContext(io) { accounts.activeKey() }
                    if (adding && saved != accountKey) {
                        status.value = LoginPhase.SignedOut
                        return@launch
                    }
                    adding = false
                    state.remove<String>(ADDING)
                    bind(saved)
                }
                val account = fresh ?: withContext(io) { sessions.load() }
                if (account == null) {
                    // The selected slot can disappear between activeKey() and load().
                    if (!adding && accounts != null && withContext(io) { accounts.keys().isNotEmpty() }) {
                        endSession(LoginPhase.Expired, background = true)
                        return@launch
                    }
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
                            val selected = withContext(io) {
                                if (accounts == null) {
                                    chats.clear()
                                    sessions.save(account)
                                    accountKey
                                } else {
                                    if (accountKey !in accounts.keys()) chats.clear()
                                    accounts.add(account, accountKey)
                                }
                            }
                            bind(selected)
                            adding = false
                            state.remove<String>(ADDING)
                            candidate = null
                            clearMethods()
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
                val epoch = ++generation
                multiple = accounts != null && withContext(io) { accounts.keys().size > 1 }
                val opened = withContext(io) {
                    fun open() = chats.open(account, viewModelScope) {
                        viewModelScope.launch {
                            if (generation == epoch) endSession(LoginPhase.Expired)
                        }
                    }
                    if (accounts == null) open() else BackgroundExpiry.open(accounts, accountKey, account,
                        changed = { expired, many ->
                            if (generation == epoch) {
                                multiple = many
                                accountRevision++
                                if (expired) endSession(LoginPhase.Expired, background = true)
                            }
                        }, create = ::open)
                }
                if (generation != epoch) {
                    opened?.stop()
                    return@launch
                }
                if (opened == null) {
                    endSession(LoginPhase.Expired, background = true)
                    return@launch
                }
                reader = opened
                status.value = LoginPhase.SignedIn
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ensureActive()
                status.value = LoginPhase.StorageError
            }
        }
    }

    fun cancel() {
        when (status.value) {
            LoginPhase.Discovering, LoginPhase.Submitting -> {
                request?.cancel()
                request = null
                mfaRequired = false
                status.value = LoginPhase.Cancelled
            }
            LoginPhase.Methods -> {
                mfaRequired = false
                issue = null
            }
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

    private fun endSession(target: LoginPhase, background: Boolean = false) {
        if (pendingClear != null && status.value == LoginPhase.UpdatingStore) return
        pendingClear = target
        interruptedUpload = null
        draftSaveFailed = false
        generation++
        status.value = LoginPhase.UpdatingStore
        candidate = null
        clearMethods()
        val previous = reader
        val opening = check
        reader = null
        viewModelScope.launch {
            try {
                // A background 401 can win while the newly opened reader is returning from IO.
                // Let that check finish before opening the next account.
                opening?.join()
                previous?.stop()
                identity?.join()
                val next = withContext(io) {
                    if (background && accounts != null && (accountKey !in accounts.keys() || sessions.load() != null)) {
                        return@withContext accounts.activeKey().takeIf { it in accounts.keys() }
                    }
                    try {
                        sessions.clear()
                    } finally {
                        chats.clear()
                    }
                    accounts?.forget(accountKey)
                }
                pendingClear = null
                adding = false
                state.remove<String>(ADDING)
                state.remove<String>(ORIGIN)
                if (next == null) {
                    bind(FIRST_ACCOUNT)
                    status.value = target
                } else {
                    bind(next)
                    startCheck()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status.value = LoginPhase.StorageError
            }
        }
    }

    private companion object {
        val entryPhases = setOf(LoginPhase.SignedOut, LoginPhase.Cancelled, LoginPhase.BrowserUnavailable,
            LoginPhase.LoginFailed, LoginPhase.Expired, LoginPhase.Methods, LoginPhase.DiscoveryFailed)
        const val PENDING = "auth_tab_pending"
        const val ADDING = "adding_account"
        const val ORIGIN = "auth_tab_origin"
    }
}
