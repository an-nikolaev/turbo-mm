package dev.mmalt

import android.content.Context
import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val CHECK_INTERVAL = 6L * 60 * 60 * 1000
internal val LocalUpdates = staticCompositionLocalOf<UpdateMonitor?> { null }
internal val LocalDiagnostics = staticCompositionLocalOf<() -> ChatState?> { { null } }

// Foreground only. The reminder stores a version, never an installation URL.
internal class UpdateMonitor(private val prefs: SharedPreferences) {
    var enabled by mutableStateOf(prefs.getBoolean("enabled", false))
        private set
    var available by mutableStateOf(prefs.getString("new", null)
        ?.takeIf { it != BuildConfig.VERSION_NAME && prefs.getString("installed", null) == BuildConfig.VERSION_NAME })
        private set
    private val lock = Mutex()
    private var generation = 0

    fun enable(value: Boolean) {
        generation++
        enabled = value
        if (!value) available = null
        prefs.edit().apply {
            if (!value) clear()
            putBoolean("enabled", value)
        }.apply()
    }

    fun remaining(now: Long): Long {
        if (prefs.getString("installed", null) != BuildConfig.VERSION_NAME) return 0
        return (prefs.getLong("next", 0) - now).takeIf { it in 1..CHECK_INTERVAL } ?: 0
    }

    private fun record(found: PublicRelease?, now: Long) {
        available = found?.takeIf { it.newerThan(BuildConfig.VERSION_NAME) }?.version
        prefs.edit().putString("installed", BuildConfig.VERSION_NAME).putLong("next", now + CHECK_INTERVAL)
            .putString("new", available).apply()
    }

    fun checked(found: PublicRelease?) {
        if (enabled) {
            generation++
            record(found, System.currentTimeMillis())
        } else available = found?.takeIf { it.newerThan(BuildConfig.VERSION_NAME) }?.version
    }

    suspend fun checkDue(now: Long, check: suspend () -> PublicRelease?): String? = lock.withLock {
        if (!enabled || remaining(now) > 0) return@withLock null
        val attempt = generation
        val previous = available
        try {
            val found = withTimeout(20_000) { check() }
            currentCoroutineContext().ensureActive()
            if (enabled && generation == attempt) record(found, now)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (enabled && generation == attempt) {
                prefs.edit().putString("installed", BuildConfig.VERSION_NAME)
                    .putLong("next", now + 3_600_000L).putString("new", available).apply()
            }
        }
        available?.takeIf { it != previous && attempt == generation }
    }
}

@Composable
internal fun AppSupport(reader: ChatController, content: @Composable () -> Unit) {
    val app = LocalContext.current.applicationContext
    val monitor = remember(app) { UpdateMonitor(app.getSharedPreferences("updates", Context.MODE_PRIVATE)) }
    val ui by rememberUpdatedState(LocalStrings.current)
    val owner = LocalLifecycleOwner.current
    if (monitor.enabled) LaunchedEffect(owner, monitor) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(2_000)
            while (isActive) {
                monitor.checkDue(System.currentTimeMillis(), ReleaseCheck::latest)?.let { version ->
                    val hint = ui.channelText("Обновление в настройках", "Update in Settings")
                    Toast.makeText(app, "$hint · $version", Toast.LENGTH_LONG).show()
                }
                delay(monitor.remaining(System.currentTimeMillis()).coerceAtLeast(60_000L))
            }
        }
    }
    val diagnostics = remember(reader) { { reader.state.value } }
    CompositionLocalProvider(LocalUpdates provides monitor, LocalDiagnostics provides diagnostics, content = content)
}
