package dev.mmalt

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val shares by viewModels<SharedContentInbox>()
    private val notice = mutableStateOf<String?>(null)
    private val todoTap = mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        notice.value = BackgroundChecks.tap(intent)
        todoTap.value = TodoReminders.tap(intent)
        shares.receive(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("notice", notice.value)
        outState.putString("todoTap", todoTap.value)
    }

    private val login by viewModels<LoginViewModel> {
        viewModelFactory {
            initializer {
                LoginViewModel(
                    createSavedStateHandle(), SessionStore(applicationContext),
                    { Mattermost(it.origin).verify(it.token, it::identify) }, PhoneChats(applicationContext),
                    accounts = AccountStore(applicationContext),
                )
            }
        }
    }

    private val authTab = AuthTabIntent.registerActivityResultLauncher(this) { result ->
        when (result.resultCode) {
            AuthTabIntent.RESULT_OK -> login.browserResult(result.resultUri?.toString())
            AuthTabIntent.RESULT_CANCELED -> login.browserResult(null, LoginPhase.Cancelled)
            else -> login.browserResult(null)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        notice.value = if (savedInstanceState == null) BackgroundChecks.tap(intent) else savedInstanceState.getString("notice")
        todoTap.value = if (savedInstanceState == null) TodoReminders.tap(intent) else savedInstanceState.getString("todoTap")
        if (savedInstanceState == null) shares.receive(intent)
        enableEdgeToEdge()
        val themes = ThemePreferences(getSharedPreferences("appearance", MODE_PRIVATE))
        setContent {
            AppLanguageProvider(themes) {
                val phase by login.phase.collectAsStateWithLifecycle()
                val reader = login.reader
                if (phase == LoginPhase.SignedIn && reader != null) key(login.accountKey) {
                    val account = remember { applicationContext.forAccount(login.accountKey) }
                    val destination = rememberSaveable { mutableStateOf<String?>(null) }
                    val reminder = rememberSaveable { mutableStateOf<String?>(null) }
                    val editors = remember(reader) { mutableIntStateOf(0) }
                    val tap = notice.value
                    val todo = todoTap.value
                    LaunchedEffect(tap, todo, reader) {
                        if (login.draftSaveFailed || tap == null && todo == null) return@LaunchedEffect
                        var target: String?
                        do {
                            snapshotFlow { editors.intValue }.first { it == 0 }
                            target = withContext(Dispatchers.IO) { notificationAccount(account, tap, todo) }
                        } while (editors.intValue > 0)
                        if (reader !== login.reader || tap != notice.value || todo != todoTap.value) return@LaunchedEffect
                        if (target != null && target != account.accountKey) {
                            login.switchAccount(target)
                        } else {
                            notice.value = null
                            todoTap.value = null
                            if (target != null) {
                                destination.value = tap
                                reminder.value = todo
                            }
                        }
                    }
                    LifecycleStartEffect(reader) {
                        BackgroundChecks.foreground(account, true)
                        reader.resume()
                        onStopOrDispose {
                            BackgroundChecks.foreground(account, false)
                            reader.pause()
                        }
                    }
                    val state by reader.state.collectAsStateWithLifecycle()
                    LaunchedEffect(reader, state.directory.selfId, state.directory.username) {
                        if (reader === login.reader) login.identify(state.directory)
                    }
                    val inbox = if (shares.account == null && editors.intValue > 0) null else shareForAccount(login, shares)
                    ConfirmAccountChange(login) {
                        notice.value = null
                        todoTap.value = null
                        if (shares.account != null && shares.account != login.accountKey) shares.clearPending()
                    }
                    CompositionLocalProvider(LocalSharedContent provides inbox, LocalNoticeTap provides destination,
                        LocalNoticeEditors provides editors,
                        LocalTodoTap provides reminder, LocalAccountContext provides account, LocalAccounts provides login) {
                        AppSupport(reader) {
                            ReaderScreen(reader, state) { shares.clearPending(); login.signOut() }
                        }
                    }
                } else {
                    LoginRoute(login, phase, ::openBrowser)
                }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) login.reader?.trimMemory()
    }

    private fun openBrowser(address: String, method: BrowserLogin) {
        if (!login.begin(address, method)) return
        try {
            // A regular Custom Tab would require a global deep-link handler. Do not fall back to it.
            // Resolve a generic scheme without exposing the server URL to other apps.
            val web = Intent(Intent.ACTION_VIEW, "https://".toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
            val preferred = packageManager.resolveActivity(web, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName
            val browser = authBrowser(preferred, CHROME) { CustomTabsClient.isAuthTabSupported(this, it) }
            if (browser == null) {
                login.browserResult(null, LoginPhase.BrowserUnavailable)
                return
            }
            val tab = AuthTabIntent.Builder().build()
            tab.intent.setPackage(browser)
            tab.launch(authTab, browserLoginUrl(login.address, method).toUri(), REDIRECT_SCHEME)
        } catch (_: ActivityNotFoundException) {
            login.browserResult(null, LoginPhase.BrowserUnavailable)
        } catch (_: SecurityException) {
            login.browserResult(null, LoginPhase.BrowserUnavailable)
        }
    }

    private companion object {
        const val CHROME = "com.android.chrome"
    }
}

// Never pick the first app advertising a Custom Tabs service. Only the system's
// chosen browser and the original Chrome fallback may receive the sign-in URL.
internal fun authBrowser(preferred: String?, fallback: String, supports: (String) -> Boolean): String? =
    listOfNotNull(preferred?.takeUnless { it.isBlank() || it == "android" }, fallback)
        .distinct().firstOrNull(supports)

@Composable
internal fun LoginRoute(login: LoginViewModel, phase: LoginPhase, openBrowser: (String, BrowserLogin) -> Unit) {
    LoginScreen(
        phase, openBrowser, login::retry, login::signOut, login::cancel, login.address,
        methods = login.methods, issue = login.issue, mfaRequired = login.mfaRequired,
        onDiscover = login::discover, onPassword = login::password, onChangeServer = login::changeServer,
        onReturn = if (login.adding) login::returnToAccount else null,
    )
}
