package dev.mmalt

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory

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
                    { Mattermost(it.origin).verify(it.token) }, PhoneChats(applicationContext),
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
                if (phase == LoginPhase.SignedIn && reader != null) {
                    LifecycleStartEffect(reader) {
                        BackgroundChecks.foreground(applicationContext, true)
                        reader.resume()
                        onStopOrDispose {
                            BackgroundChecks.foreground(applicationContext, false)
                            reader.pause()
                        }
                    }
                    val state by reader.state.collectAsStateWithLifecycle()
                    CompositionLocalProvider(LocalSharedContent provides shares, LocalNoticeTap provides notice,
                        LocalTodoTap provides todoTap) {
                        AppSupport(reader) {
                            ReaderScreen(reader, state) { shares.clearPending(); login.signOut() }
                        }
                    }
                } else {
                    LoginScreen(phase, ::openBrowser, login::retry, login::signOut, login::cancel, login.address)
                }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) login.reader?.trimMemory()
    }

    private fun openBrowser(address: String) {
        if (!login.begin(address)) return
        try {
            // A regular Custom Tab would require a global deep-link handler. Do not fall back to it.
            if (!CustomTabsClient.isAuthTabSupported(this, CHROME)) {
                login.browserResult(null, LoginPhase.BrowserUnavailable)
                return
            }
            val tab = AuthTabIntent.Builder().build()
            tab.intent.setPackage(CHROME)
            tab.launch(authTab, LOGIN_URL.toUri(), REDIRECT_SCHEME)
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
