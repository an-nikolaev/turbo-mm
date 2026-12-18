package dev.mmalt

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.PersistableBundle
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

internal enum class CheckResult { Baseline, Updated, Quiet, Foreground, Blocked, Session, Network, Server, Incomplete, Failed }

internal data class CheckDiagnostics(
    val result: CheckResult?, val attemptedAt: Long, val successfulAt: Long, val scheduled: Boolean,
)

internal fun ServerSession.backgroundOwner() =
    MessageDigest.getInstance("SHA-256").digest((origin + "\n" + token).toByteArray())
        .joinToString("") { "%02x".format(it) }

internal object BackgroundChecks {
    const val CHANNEL = "direct_mentions"
    private const val PERIODIC = 15001
    private const val INITIAL = 15002
    private const val MANUAL = "manual"
    private const val GENERATION = "generation"
    private const val NOTICE = 15003
    private const val TAP = "dev.mmalt.OPEN_NEW_MESSAGE"
    private const val KEY = "one_time"
    private const val TARGET = "destination"
    private val serial = Mutex()
    @Volatile private var foreground = false

    internal fun prefs(context: Context) = context.getSharedPreferences("background-checks", Context.MODE_PRIVATE)
    internal fun strings(context: Context): UiStrings {
        val language = context.getSharedPreferences("appearance", Context.MODE_PRIVATE).getString("language", null)
        return (AppLanguage.entries.find { it.name == language } ?: AppLanguage.System)
            .resolve(context.resources.configuration.locales[0])
    }

    fun enabled(context: Context) = prefs(context).contains(GENERATION)

    fun options(context: Context): NotificationOptions = with(prefs(context)) {
        runCatching {
            NotificationOptions(getBoolean("direct", true), getBoolean("mentions", true),
                getBoolean("quiet", false), getInt("start", 1320), getInt("end", 480),
                getInt("interval", 15).takeIf { it in backgroundIntervals } ?: 15)
        }.getOrDefault(NotificationOptions())
    }

    private fun SharedPreferences.Editor.withOptions(value: NotificationOptions) =
        putBoolean("direct", value.direct).putBoolean("mentions", value.mentions)
            .putBoolean("quiet", value.quiet).putInt("start", value.start).putInt("end", value.end)
            .putInt("interval", value.intervalMinutes)

    private fun job(context: Context, id: Int, generation: String) =
        JobInfo.Builder(id, ComponentName(context, UnreadJobService::class.java))
            .setExtras(PersistableBundle().apply { putString(GENERATION, generation) })
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)

    private fun schedule(context: Context, jobs: JobScheduler, generation: String, value: NotificationOptions): Boolean {
        val periodic = job(context, PERIODIC, generation).setPeriodic(value.intervalMinutes * 60_000L).build()
        return jobs.schedule(periodic) == JobScheduler.RESULT_SUCCESS
    }

    @Synchronized
    fun update(context: Context, value: NotificationOptions): Boolean {
        val store = prefs(context)
        val generation = store.getString(GENERATION, null) ?: return false
        val old = options(context)
        if (old == value) return true
        if (old.intervalMinutes != value.intervalMinutes) {
            // Replace only the periodic job. Keep the current snapshot and any pending first or manual check.
            val jobs = context.getSystemService(JobScheduler::class.java) ?: return false
            if (!runCatching { schedule(context, jobs, generation, value) }.getOrDefault(false)) {
                runCatching { jobs.getPendingJob(PERIODIC) != null || schedule(context, jobs, generation, old) }
                return false
            }
        }
        val edit = store.edit().withOptions(value)
        if (value != old.copy(intervalMinutes = value.intervalMinutes)) {
            edit.remove(KEY).remove(TARGET)
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTICE)
        }
        edit.apply()
        return true
    }

    fun diagnostics(context: Context): CheckDiagnostics = with(prefs(context)) {
        val scheduled = runCatching {
            val job = context.getSystemService(JobScheduler::class.java)?.getPendingJob(PERIODIC)
            job != null && contains(GENERATION) && job.extras.getString(GENERATION) == getString(GENERATION, null) &&
                job.intervalMillis == options(context).intervalMinutes * 60_000L
        }.getOrDefault(false)
        CheckDiagnostics(CheckResult.entries.find { it.name == getString("result", null) },
            getLong("attempt", 0), getLong("last", 0), scheduled)
    }

    @Synchronized
    fun checkNow(context: Context): Boolean {
        val generation = prefs(context).getString(GENERATION, null) ?: return false
        val jobs = context.getSystemService(JobScheduler::class.java) ?: return false
        if (!allowed(context)) return false
        return runCatching {
            val job = JobInfo.Builder(INITIAL, ComponentName(context, UnreadJobService::class.java))
                .setExtras(PersistableBundle().apply { putString(GENERATION, generation); putBoolean(MANUAL, true) })
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setMinimumLatency(0).build()
            jobs.schedule(job) == JobScheduler.RESULT_SUCCESS
        }.getOrDefault(false)
    }

    fun allowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    @Synchronized
    fun enable(context: Context): Boolean {
        val jobs = context.getSystemService(JobScheduler::class.java) ?: return false
        val notifications = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!allowed(context)) return false
        val generation = UUID.randomUUID().toString()
        val value = options(context)
        try {
            val name = strings(context).channelText("Личные сообщения и упоминания", "Direct messages and mentions")
            notifications.createNotificationChannel(NotificationChannel(CHANNEL, name, NotificationManager.IMPORTANCE_DEFAULT))
            if (!allowed(context)) return false
            prefs(context).edit().clear().withOptions(value).putString(GENERATION, generation).apply()
            // The initial snapshot is silent. Otherwise the first scheduled run would miss the first interval.
            if (schedule(context, jobs, generation, value) &&
                jobs.schedule(job(context, INITIAL, generation).setMinimumLatency(0).build()) == JobScheduler.RESULT_SUCCESS) return true
        } catch (_: RuntimeException) {
            // A device may restrict scheduling. Roll back both jobs and the opt-in together.
        }
        disable(context, keepOptions = true)
        return false
    }

    @Synchronized
    fun disable(context: Context, keepOptions: Boolean = false) {
        val edit = prefs(context).edit().clear()
        if (keepOptions) edit.withOptions(options(context))
        edit.apply()
        val jobs = context.getSystemService(JobScheduler::class.java)
        runCatching { jobs?.cancel(INITIAL) }
        runCatching { jobs?.cancel(PERIODIC) }
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTICE) }
    }

    @Synchronized
    fun foreground(context: Context, active: Boolean) {
        foreground = active
        if (active && enabled(context)) context.getSystemService(NotificationManager::class.java)?.cancel(NOTICE)
    }

    private fun active(context: Context, generation: String) =
        prefs(context).getString(GENERATION, null) == generation && allowed(context)

    private fun SharedPreferences.Editor.result(value: CheckResult) =
        putString("result", value.name).putLong("attempt", System.currentTimeMillis())

    @Synchronized
    private fun record(store: SharedPreferences, generation: String, result: CheckResult) {
        if (store.getString(GENERATION, null) == generation) store.edit().result(result).apply()
    }

    suspend fun run(context: Context, params: JobParameters) {
        val generation = params.extras.getString(GENERATION) ?: return
        check(context, generation, params.jobId == INITIAL, params.extras.getBoolean(MANUAL, false))
    }

    internal suspend fun check(
        context: Context, generation: String, initial: Boolean, manual: Boolean,
        load: () -> ServerSession? = { SessionStore(context).load() },
        fetch: suspend (ServerSession) -> List<BackgroundUnread> = ::fetchBackgroundUnread,
    ) = serial.withLock {
        val store = prefs(context)
        if (!active(context, generation)) {
            record(store, generation, CheckResult.Blocked)
            return@withLock
        }
        if (!manual && store.contains("snapshot") && options(context).silent()) {
            record(store, generation, CheckResult.Quiet)
            return@withLock
        }
        val session = runCatching { load() }.getOrNull()
        if (session == null) {
            record(store, generation, CheckResult.Session)
            return@withLock
        }
        // A new login or server must never inherit counts from the previous one.
        val owner = session.backgroundOwner()
        val previous = if (store.getString("owner", null) == owner)
            decodeBackgroundUnread(store.getString("snapshot", null))?.takeIf { it.isNotEmpty() } else null
        if (!manual && previous != null) {
            if (initial || System.currentTimeMillis() - store.getLong("last", 0) in 0L until 60_000L) return@withLock
            // A partial read can lower the baseline and reveal a later delivery (5 -> 1 -> 2).
            // Keep tracking muted and disabled categories too, since their settings can change.
            if (foreground && previous.all { it.direct == 0L && it.mentions == 0L }) {
                record(store, generation, CheckResult.Foreground)
                return@withLock
            }
        }
        if (!active(context, generation)) return@withLock
        val rows = try {
            fetch(session)
        } catch (e: ChatHttpException) {
            if (e.status == 401) synchronized(this) {
                if (store.getString(GENERATION, null) == generation) disable(context)
            } else record(store, generation, CheckResult.Server)
            return@withLock
        } catch (_: IncompleteMemberships) {
            record(store, generation, CheckResult.Incomplete)
            return@withLock
        } catch (_: IOException) {
            record(store, generation, CheckResult.Network)
            return@withLock
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            record(store, generation, CheckResult.Failed)
            return@withLock
        }
        val snapshot = encodeBackgroundUnread(rows)
        currentCoroutineContext().ensureActive()
        synchronized(this) {
            if (!active(context, generation)) return@withLock
            val policy = options(context)
            // Recheck after IO. A periodic task can straddle the quiet-hours boundary.
            val quiet = policy.silent()
            if (previous != null && !manual && quiet) {
                record(store, generation, CheckResult.Quiet)
                return@withLock
            }
            val notice = backgroundNotice(previous, rows, policy)
            val existing = target(store)
            val edit = store.edit()
            if (!foreground && !quiet && !manual && notice.target != null) {
                val key = UUID.randomUUID().toString()
                try {
                    notify(context, notice.delta, key)
                } catch (_: RuntimeException) {
                    record(store, generation, CheckResult.Failed)
                    return@withLock
                }
                edit.putString(KEY, key).putString(TARGET, encodeBackgroundUnread(listOf(notice.target)))
            } else if (existing != null && (previous == null ||
                rows.none { it.channelId == existing.channelId && policy.accepts(it) })) {
                context.getSystemService(NotificationManager::class.java)?.cancel(NOTICE)
                edit.remove(KEY).remove(TARGET)
            }
            edit.result(if (previous == null) CheckResult.Baseline else CheckResult.Updated)
                .putString("owner", owner).putString("snapshot", snapshot)
                .putLong("last", System.currentTimeMillis()).apply()
        }
    }

    // MainActivity is exported. Never route to a channel supplied by an incoming intent.
    // The only accepted value is an opaque, single-use key held in this installation.
    internal fun tap(intent: Intent): String? =
        if (intent.action == TAP) runCatching { intent.getStringExtra(KEY) }.getOrNull()?.takeIf { it.length == 36 }
        else null

    internal fun launch(context: Context, key: String): Intent =
        Intent(context, MainActivity::class.java).setAction(TAP).putExtra(KEY, key)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    private fun target(store: SharedPreferences) = decodeBackgroundUnread(store.getString(TARGET, null))?.singleOrNull()

    // Called on IO only, for a tap while signed in.
    internal fun destination(context: Context, key: String): BackgroundUnread? {
        val store = prefs(context)
        if (store.getString(KEY, null) != key) return null
        val owner = runCatching { SessionStore(context).load()?.backgroundOwner() }.getOrNull() ?: return null
        return synchronized(this) {
            if (store.getString(KEY, null) != key || store.getString("owner", null) != owner ||
                !enabled(context) || !allowed(context)) null
            else target(store)?.takeIf { options(context).accepts(it) }
        }
    }

    @Synchronized
    internal fun consume(context: Context, key: String): Boolean {
        val store = prefs(context)
        if (store.getString(KEY, null) != key || !enabled(context)) return false
        store.edit().remove(KEY).remove(TARGET).apply()
        return true
    }

    private fun notify(context: Context, delta: BackgroundDelta, key: String) {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) throw SecurityException()
        val ui = strings(context)
        val text = listOfNotNull(
            if (delta.direct > 0) ui.channelText("Личные сообщения", "Direct messages") + " · " + delta.direct else null,
            if (delta.mentions > 0) ui.channelText("Упоминания", "Mentions") + " · " + delta.mentions else null,
        ).joinToString("    ")
        val open = PendingIntent.getActivity(context, NOTICE, launch(context, key), PendingIntent.FLAG_IMMUTABLE or
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_ONE_SHOT)
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(text)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(open).setAutoCancel(true).build()
        context.getSystemService(NotificationManager::class.java)?.notify(NOTICE, notification)
    }
}

class UnreadJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val running = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                withContext(Dispatchers.IO) { BackgroundChecks.run(applicationContext, params) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep the last good snapshot. No wake-up for an immediate retry.
            } finally {
                if (running.remove(params.jobId, coroutineContext.job)) jobFinished(params, false)
            }
        }
        running.put(params.jobId, job)?.cancel()
        job.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        return false
    }

    override fun onDestroy() {
        running.clear()
        scope.cancel()
        super.onDestroy()
    }
}
